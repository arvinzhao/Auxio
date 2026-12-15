/*
 * Copyright (c) 2026 Auxio Project
 * SyncManager.kt is part of Auxio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Auxio.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.oxycblt.auxio.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import fi.iki.elonen.NanoHTTPD
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.oxycblt.auxio.BuildConfig
import org.oxycblt.auxio.R
import org.oxycblt.auxio.music.MusicRepository
import org.oxycblt.auxio.music.resolve
import org.oxycblt.musikr.Library
import org.oxycblt.musikr.Music
import org.oxycblt.musikr.Playlist
import org.oxycblt.musikr.Song
import timber.log.Timber as L

/**
 * Coordinates the playlist synchronization feature.
 *
 * Owns the embedded [SyncServer] and the mDNS registration. Sync is built around a single shared
 * HTML snapshot document ([PlaylistSnapshot]) that both devices keep: a sync merges the two, so a
 * playlist either side made is kept, a playlist either side deleted is gone from both, and within
 * a playlist the songs either side added are added and the songs either side deleted are deleted.
 * Songs themselves never travel; each device plays them from its own library, so a playlist can
 * hold songs this device doesn't have, which are shown as entries of the shared document only.
 *
 * Pairing requests are surfaced through [pairRequests] for confirmation by an activity.
 */
@Singleton
class SyncManager
@Inject
constructor(@ApplicationContext private val context: Context, private val repository: MusicRepository) :
    SyncServer.Handler {
    private val store: SyncStore by lazy { SyncStore(context) }
    private var server: SyncServer? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    /** Serializes reading this device's playlists and merging, so they never interleave. */
    private val snapshotLock = Any()

    private val _pairRequests = MutableStateFlow<PairRequest?>(null)

    /** The pending [PairRequest], or null if there is nothing to confirm. */
    val pairRequests: StateFlow<PairRequest?> = _pairRequests.asStateFlow()

    /** A pairing request from a computer that awaits user confirmation. */
    class PairRequest
    internal constructor(
        val deviceId: String,
        val deviceName: String,
        internal val deferred: CompletableDeferred<Boolean>,
    ) {
        /** Resolve the request with the user's [decision]. */
        fun complete(decision: Boolean): Boolean = deferred.complete(decision)
    }

    /** Resolve the given pairing [request] with the user's [decision]. */
    fun resolve(request: PairRequest, decision: Boolean) {
        request.complete(decision)
    }

    /**
     * Start the sync server and register the mDNS service. Does nothing if already started.
     */
    @Synchronized
    fun start() {
        if (server != null) {
            return
        }
        val instance = SyncServer(this)
        try {
            instance.start(SOCKET_TIMEOUT_MS, true)
        } catch (e: Exception) {
            L.e(e, "Failed to start the sync server")
            return
        }
        server = instance
        L.i("Sync server listening on port ${instance.listeningPort}")
        registerNsd(instance.listeningPort)
    }

    private fun registerNsd(port: Int) {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            L.w("NsdManager is unavailable, sync discovery will not work")
            return
        }
        val info =
            NsdServiceInfo().apply {
                serviceName = "${store.deviceName} (Auxio)"
                serviceType = SERVICE_TYPE
                setPort(port)
                try {
                    setAttribute("deviceId", store.deviceId)
                    setAttribute("deviceName", sanitizeTxt(store.deviceName))
                    setAttribute("protocol", PROTOCOL.toString())
                    setAttribute("appVersion", sanitizeTxt(BuildConfig.VERSION_NAME))
                } catch (e: Exception) {
                    L.w(e, "Failed to attach sync TXT records")
                }
            }
        val listener =
            object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    L.i("Sync service registered: ${serviceInfo.serviceName}")
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    L.w("Sync service registration failed: $errorCode")
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
        registrationListener = listener
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            L.e(e, "Failed to register the sync service")
        }
    }

    /**
     * Re-announce the mDNS service so that computers can (re-)discover this device, and return a
     * human-readable "ip:port" summary of the sync endpoint for manual fallback entry.
     */
    suspend fun rebroadcast(): String =
        withContext(Dispatchers.IO) {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            val listener = registrationListener
            if (nsd != null && listener != null) {
                try {
                    nsd.unregisterService(listener)
                } catch (e: Exception) {
                    L.w(e, "Failed to unregister the sync service before rebroadcasting")
                }
                // Unregistration is asynchronous; give the daemon a moment before re-registering.
                delay(400)
            }
            val port = server?.listeningPort
            if (port != null) {
                registerNsd(port)
            }
            "${localIpAddress()}:${port ?: -1}"
        }

    private fun localIpAddress(): String =
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
            ?: "unknown"

    // --- SyncServer.Handler ---

    override fun onPair(
        deviceId: String,
        deviceName: String,
        appVersion: String,
        protocol: Int
    ): JSONObject {
        if (protocol != PROTOCOL) {
            throw SyncServer.SyncException(NanoHTTPD.Response.Status.BAD_REQUEST, "protocol_mismatch")
        }
        // Already-paired devices are re-issued their token without any confirmation.
        store.getToken(deviceId)?.let {
            return JSONObject().put("token", it).put("deviceName", store.deviceName)
        }
        // A new device requires explicit user confirmation. If an older request is still
        // pending, reject it so its connection does not hang forever.
        _pairRequests.value?.complete(false)
        val request = PairRequest(deviceId, deviceName, CompletableDeferred())
        _pairRequests.value = request
        val accepted = runBlocking { request.deferred.await() }
        if (_pairRequests.value === request) {
            _pairRequests.value = null
        }
        if (!accepted) {
            L.i("Rejected pairing request from $deviceName ($deviceId)")
            throw SyncServer.SyncException(NanoHTTPD.Response.Status.FORBIDDEN, "rejected")
        }
        val token = UUID.randomUUID().toString()
        store.putToken(deviceId, token)
        L.i("Paired with $deviceName ($deviceId)")
        return JSONObject().put("token", token).put("deviceName", store.deviceName)
    }

    override fun onSnapshotPull(token: String): JSONObject {
        val document = synchronized(snapshotLock) { runBlocking { currentDoc() } }
        return JSONObject()
            .put("revision", document.revision)
            .put("updatedBy", document.updatedBy)
            .put("html", document.encode())
    }

    override fun onSnapshotPush(token: String, html: String): JSONObject {
        val incoming =
            PlaylistSnapshot.decode(html)
                ?: throw SyncServer.SyncException(
                    NanoHTTPD.Response.Status.BAD_REQUEST, "invalid_snapshot")
        return synchronized(snapshotLock) {
            runBlocking {
                val base = storedBase()
                val local = currentDoc(base)
                val merged = mergeSnapshots(base, local, incoming, System.currentTimeMillis())
                val stats = importDoc(merged)
                // What the two sides now agree on, which the next merge tells deletions by.
                store.writeSnapshot(merged.encode(), merged.revision, merged.updatedBy)
                L.i(
                    "Merged snapshot rev ${merged.revision}: " +
                        "${merged.playlists.size} playlists, ${merged.trackCount} tracks")
                stats
                    .put("status", "applied")
                    .put("snapshotRevision", merged.revision)
            }
        }
    }

    override fun isTokenValid(token: String): Boolean = store.allTokens().containsValue(token)

    // --- Snapshots ---

    /** The snapshot the two sides last agreed on, or null if they never did. */
    private fun storedBase(): PlaylistSnapshot? = store.readSnapshot()?.let { PlaylistSnapshot.decode(it) }

    /**
     * This device's side of a snapshot as its playlists are now: the songs it has, and the songs
     * of the computer's it doesn't have kept where the last agreement had them, since it has no
     * saying on those.
     */
    private suspend fun currentDoc(base: PlaylistSnapshot? = storedBase()): PlaylistSnapshot {
        val now = System.currentTimeMillis()
        val device = store.deviceName
        val library = awaitLibrary() ?: return base ?: PlaylistSnapshot(now, device, emptyList())

        val byPath = HashMap<String, Song>(library.songs.size)
        for (song in library.songs) {
            byPath[pathOf(song)] = song
        }
        val idByUid = HashMap<String, String>()
        for ((id, uid) in store.allPlaylistBindings()) {
            idByUid[uid] = id
        }
        val baseLists = base?.playlists?.associateBy { it.playlistId } ?: emptyMap()
        val playlists = ArrayList<SnapshotPlaylist>(library.playlists.size + 1)
        val deleted = LinkedHashMap<String, Long>()
        base?.deleted?.forEach { deleted[it.playlistId] = it.deletedAt }

        // What the computer's liked songs are is the computer's saying: here they're a playlist
        // like any other, kept as it gave them.
        baseLists[LIKED_ID]?.let { playlists.add(it) }

        val here = HashSet<String>()
        for (playlist in library.playlists) {
            val uid = playlist.uid.toString()
            here.add(uid)
            if (idByUid[uid] == LIKED_ID) {
                continue
            }
            val id = idByUid[uid] ?: store.playlistIdForUid(uid)
            val was = baseLists[id]
            val tracks = trackList(was, playlist, byPath)
            val updatedAt = if (was != null && sameContent(was, playlist.name.raw, tracks)) {
                was.updatedAt
            } else {
                now
            }
            playlists.add(SnapshotPlaylist(id, playlist.name.raw, updatedAt, tracks))
        }
        // Playlists bound here that the library no longer has were deleted on this device, which
        // the other side has to be told so it doesn't hand them back.
        for ((id, uid) in store.allPlaylistBindings()) {
            if (id == LIKED_ID || uid in here) {
                continue
            }
            deleted[id] = now
        }
        store.flushTracks()
        return PlaylistSnapshot(
            revision = now,
            updatedBy = device,
            playlists = playlists,
            deleted = deleted.map { SnapshotDeletion(it.key, it.value) })
    }

    /**
     * The songs of a playlist as it is here: the last agreement's, kept where they were while
     * this device still has them, and then those this device added.
     */
    private fun trackList(
        base: SnapshotPlaylist?,
        playlist: Playlist,
        byPath: Map<String, Song>,
    ): List<SnapshotTrack> {
        val out = ArrayList<SnapshotTrack>(playlist.songs.size)
        val here = HashSet<String>()
        for (song in playlist.songs) {
            here.add(pathOf(song))
        }
        val seen = HashSet<String>()
        for (track in base?.tracks ?: emptyList()) {
            if (!seen.add(track.fileId)) {
                continue
            }
            val path = store.pathForTrackId(track.fileId)
            val song = path?.let { byPath[it] }
            if (song == null) {
                if (track.fileId.startsWith(LOCAL_PREFIX)) {
                    continue // a song of this device's that went, so the playlist loses it
                }
                // A song of the computer's that this device doesn't have.
                out.add(track)
                continue
            }
            val songPath = pathOf(song)
            if (songPath !in here) {
                continue // taken out of the playlist here
            }
            val id = trackIdOf(song, songPath)
            seen.add(id)
            out.add(trackOf(song, songPath, id))
        }
        for (song in playlist.songs) {
            val path = pathOf(song)
            val id = trackIdOf(song, path)
            if (!seen.add(id)) {
                continue
            }
            out.add(trackOf(song, path, id))
        }
        return out
    }

    /**
     * Make the playlists those of the merged snapshot: renaming, rewriting, making and deleting
     * them so that they mirror it. Songs this device doesn't have are left out of its playlists,
     * but stay in the snapshot for the other side.
     */
    private suspend fun importDoc(document: PlaylistSnapshot): JSONObject {
        var added = 0
        var updated = 0
        var removed = 0
        var skipped = 0
        val library =
            awaitLibrary()
                ?: throw SyncServer.SyncException(
                    NanoHTTPD.Response.Status.CONFLICT, "library_not_ready")
        val byPath = HashMap<String, Song>(library.songs.size)
        val byTags = HashMap<String, MutableList<Song>>(library.songs.size)
        for (song in library.songs) {
            byPath[pathOf(song)] = song
            byTags.getOrPut(tagsKeyOf(song)) { ArrayList(1) }.add(song)
        }

        val seen = HashSet<String>(document.playlists.size)
        for (playlist in document.playlists) {
            seen.add(playlist.playlistId)
            val songs = ArrayList<Song>(playlist.tracks.size)
            val taken = HashSet<String>()
            for (track in playlist.tracks) {
                val song = resolveTrack(track, byPath, byTags)
                if (song == null) {
                    skipped++
                    continue
                }
                val path = pathOf(song)
                // The song is this one from now on, whichever side's ID it came by.
                store.bindTrackPath(path, track.fileId)
                if (taken.add(song.uid.toString())) {
                    songs.add(song)
                }
            }
            val existing =
                findBoundPlaylist(playlist.playlistId)
                    ?: repository.library?.findPlaylistByName(playlist.name)
            if (existing != null) {
                var changed = false
                if (existing.name.raw != playlist.name) {
                    repository.renamePlaylist(existing, playlist.name)
                    changed = true
                }
                val want = songs.map { it.uid.toString() }
                if (existing.songs.map { it.uid.toString() } != want) {
                    repository.rewritePlaylist(existing, songs)
                    changed = true
                }
                store.bindPlaylist(playlist.playlistId, existing.uid.toString())
                if (changed) {
                    updated++
                }
            } else {
                repository.createPlaylist(playlist.name, songs)
                repository.library?.findPlaylistByName(playlist.name)?.let {
                    store.bindPlaylist(playlist.playlistId, it.uid.toString())
                }
                added++
            }
        }
        // Playlists this device shared but the document no longer has were deleted on the other
        // side: mirror the deletion here.
        for ((id, uidString) in store.allPlaylistBindings()) {
            if (id in seen) {
                continue
            }
            val playlist = Music.UID.fromString(uidString)?.let { repository.library?.findPlaylist(it) }
            if (playlist != null) {
                repository.deletePlaylist(playlist)
                removed++
            }
            store.unbindPlaylistId(id)
        }
        store.flushTracks()
        return JSONObject()
            .put("added", added)
            .put("updated", updated)
            .put("removed", removed)
            .put("skipped", skipped)
    }

    /** Find the local [Playlist] bound to the given cross-device ID. */
    private fun findBoundPlaylist(playlistId: String): Playlist? {
        val uidString = store.uidForPlaylistId(playlistId) ?: return null
        val uid = Music.UID.fromString(uidString) ?: return null
        return repository.library?.findPlaylist(uid)
    }

    /** The song a track of the document is of here, by the path it was last found at or its tags. */
    private fun resolveTrack(
        track: SnapshotTrack,
        byPath: Map<String, Song>,
        byTags: Map<String, List<Song>>,
    ): Song? {
        store.pathForTrackId(track.fileId)?.let { byPath[it] }?.let {
            return it
        }
        for (song in byTags[tagsKey(track.title, track.artist, track.album)] ?: emptyList()) {
            if (near(track.durationSec, song.durationMs / 1000)) {
                return song
            }
        }
        return null
    }

    /** The song of this device at [path], as a track of the document. */
    private fun trackOf(song: Song, path: String, id: String): SnapshotTrack =
        SnapshotTrack(
            fileId = id,
            title = song.name.raw,
            artist = artistOf(song),
            album = song.album.name.resolve(context),
            durationSec = song.durationMs / 1000,
            fileSize = song.size,
            fileName = path.substringAfterLast('/'))

    /** The ID a song of this device is kept by in the document. */
    private fun trackIdOf(song: Song, path: String): String {
        store.trackIdForPath(path)?.let {
            return it
        }
        val id = "$LOCAL_PREFIX${song.uid}"
        store.bindTrackPath(path, id)
        return id
    }

    private fun pathOf(song: Song): String = song.path.components.unixString

    private fun artistOf(song: Song): String =
        song.artists.firstOrNull()?.name?.resolve(context) ?: context.getString(R.string.def_artist)

    private fun tagsKeyOf(song: Song): String =
        tagsKey(song.name.raw, artistOf(song), song.album.name.resolve(context))

    /** Whether a playlist is as the last agreement had it, name and songs in order. */
    private fun sameContent(
        base: SnapshotPlaylist,
        name: String,
        tracks: List<SnapshotTrack>,
    ): Boolean =
        base.name == name &&
            base.tracks.size == tracks.size &&
            base.tracks.zip(tracks).all { (was, now) -> was.fileId == now.fileId }

    /**
     * Wait for the music library to become available. If no indexing has been kicked off yet
     * (e.g. the app was just started), start one. Returns null if it did not load in time.
     */
    private suspend fun awaitLibrary(): Library? {
        if (repository.library == null) {
            if (repository.indexingState == null) {
                repository.requestIndex(true)
            }
            var polls = 0
            while (repository.library == null && polls < LIBRARY_POLLS) {
                delay(LIBRARY_POLL_INTERVAL_MS)
                polls++
            }
        }
        return repository.library
    }

    private fun sanitizeTxt(value: String): String = value.filter { it.code in 32..126 }.take(64)

    private companion object {
        /** The mDNS service type the computer app browses for. */
        const val SERVICE_TYPE = "_musicbox-sync._tcp"
        /** The protocol version this implementation speaks. */
        const val PROTOCOL = PlaylistSnapshot.PROTOCOL
        /** Prefix used for file IDs of songs that originate on this device. */
        const val LOCAL_PREFIX = "local:"
        /** The read timeout for sync connections. */
        const val SOCKET_TIMEOUT_MS = 30_000
        /**
         * How long to wait for the library to load before giving up. Indexing with the cache is
         * quick, but a first start on a large library can take a while.
         */
        const val LIBRARY_POLLS = 40
        const val LIBRARY_POLL_INTERVAL_MS = 500L
    }
}

/** Whether two lengths are the same song's: within the two seconds the protocol allows. */
private fun near(a: Long, b: Long): Boolean = a == 0L || b == 0L || abs(a - b) <= 2

/** What tells songs of the same title, artist and album: lower case, single spaces. */
private fun tagsKey(title: String, artist: String, album: String): String =
    "${normalize(title)}\u0000${normalize(artist)}\u0000${normalize(album)}"

private fun normalize(value: String): String =
    value.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
