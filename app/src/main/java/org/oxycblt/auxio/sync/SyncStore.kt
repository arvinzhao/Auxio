/*
 * Copyright (c) 2026 Auxio Project
 * SyncStore.kt is part of Auxio.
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
import android.content.SharedPreferences
import java.io.File
import java.util.UUID
import org.json.JSONObject

/**
 * Persistent storage backing the playlist sync feature.
 *
 * Stores this device's identity, the paired computers' tokens, the shared playlist snapshot
 * document, the mapping between cross-device playlist IDs and local playlist UIDs, and the
 * mapping between cross-device song IDs and the local songs' paths. Small values are serialized
 * into a single [SharedPreferences] using [JSONObject]; the (potentially large) HTML snapshot
 * document lives in the app's external files directory.
 */
class SyncStore(context: Context) {
    private val context: Context = context.applicationContext
    private val prefs: SharedPreferences =
        context.getSharedPreferences("sync", Context.MODE_PRIVATE)

    // The song mappings, kept in memory while a sync runs.
    private val trackLock = Any()
    private val idsByPath = HashMap<String, String>()
    private val pathsById = HashMap<String, String>()
    private var loadedTracks = false
    private var tracksDirty = false

    /** A unique ID for this device that survives restarts. */
    val deviceId: String
        get() =
            prefs.getString(KEY_DEVICE_ID, null)
                ?: UUID.randomUUID().toString().also {
                    prefs.edit().putString(KEY_DEVICE_ID, it).apply()
                }

    /** A human-readable name for this device, used for pairing responses and mDNS. */
    val deviceName: String
        get() = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Auxio"

    /** The token issued to the given paired device, or null if never paired. */
    fun getToken(pcDeviceId: String): String? = tokens().opt(pcDeviceId) as? String

    /** Persist the [token] issued to the device with ID [pcDeviceId]. */
    fun putToken(pcDeviceId: String, token: String) {
        val obj = tokens()
        obj.put(pcDeviceId, token)
        prefs.edit().putString(KEY_TOKENS, obj.toString()).apply()
    }

    /** All tokens currently issued, mapped from PC device ID to token. */
    fun allTokens(): Map<String, String> {
        val obj = tokens()
        val out = mutableMapOf<String, String>()
        for (key in obj.keys()) {
            out[key] = obj.optString(key)
        }
        return out
    }

    // --- Song identity mapping ---

    /**
     * The cross-device ID of the song at [path], which a playlist document keeps it by, or null
     * if this device never saw one for it.
     */
    fun trackIdForPath(path: String): String? = synchronized(trackLock) {
        loadTracks()
        idsByPath[path]
    }

    /** The path of the local song the cross-device song [fileId] is of, or null. */
    fun pathForTrackId(fileId: String): String? = synchronized(trackLock) {
        loadTracks()
        pathsById[fileId]
    }

    /** Remember that the song at [path] is [fileId] in the shared document. */
    fun bindTrackPath(path: String, fileId: String) {
        if (path.isEmpty() || fileId.isEmpty()) return
        synchronized(trackLock) {
            loadTracks()
            if (idsByPath[path] == fileId) return
            idsByPath[path] = fileId
            pathsById[fileId] = path
            tracksDirty = true
        }
    }

    /**
     * Keep the song IDs bound since the last flush. The mappings are kept in memory while a sync
     * runs, since a library's worth of them would be slow to write one by one.
     */
    fun flushTracks() {
        synchronized(trackLock) {
            if (!tracksDirty) return
            tracksDirty = false
            val ids = JSONObject()
            for ((path, id) in idsByPath) {
                ids.put(path, id)
            }
            prefs.edit().putString(KEY_TRACK_IDS, ids.toString()).apply()
        }
    }

    private fun loadTracks() {
        if (loadedTracks) return
        loadedTracks = true
        val obj = JSONObject(prefs.getString(KEY_TRACK_IDS, null) ?: "{}")
        for (path in obj.keys()) {
            val id = obj.optString(path).takeIf { it.isNotEmpty() } ?: continue
            idsByPath[path] = id
            pathsById[id] = path
        }
    }

    // --- Playlist identity mapping ---

    /**
     * The cross-device playlist ID bound to the given local playlist [uid] string, creating and
     * persisting a fresh binding if none exists yet.
     */
    fun playlistIdForUid(uid: String): String {
        val obj = JSONObject(prefs.getString(KEY_PLAYLIST_IDS, null) ?: "{}")
        obj.optString(uid).takeIf { it.isNotEmpty() }?.let {
            return it
        }
        val id = UUID.randomUUID().toString()
        bindPlaylist(id, uid)
        return id
    }

    /** The local playlist UID string bound to the given [playlistId], or null. */
    fun uidForPlaylistId(playlistId: String): String? {
        val obj = JSONObject(prefs.getString(KEY_PLAYLIST_BINDINGS, null) ?: "{}")
        return obj.optString(playlistId).takeIf { it.isNotEmpty() }
    }

    /** Bind a cross-device [playlistId] to a local playlist [uid] string. */
    fun bindPlaylist(playlistId: String, uid: String) {
        val bindings = JSONObject(prefs.getString(KEY_PLAYLIST_BINDINGS, null) ?: "{}")
        bindings.put(playlistId, uid)
        prefs.edit().putString(KEY_PLAYLIST_BINDINGS, bindings.toString()).apply()
        // Maintain the reverse map as well.
        val ids = JSONObject(prefs.getString(KEY_PLAYLIST_IDS, null) ?: "{}")
        if (ids.optString(uid) != playlistId) {
            ids.put(uid, playlistId)
            prefs.edit().putString(KEY_PLAYLIST_IDS, ids.toString()).apply()
        }
    }

    /** Drop the binding for the given [playlistId] (e.g. the playlist was deleted). */
    fun unbindPlaylistId(playlistId: String) {
        val bindings = JSONObject(prefs.getString(KEY_PLAYLIST_BINDINGS, null) ?: "{}")
        val uid = bindings.optString(playlistId).takeIf { it.isNotEmpty() }
        bindings.remove(playlistId)
        prefs.edit().putString(KEY_PLAYLIST_BINDINGS, bindings.toString()).apply()
        if (uid != null) {
            val ids = JSONObject(prefs.getString(KEY_PLAYLIST_IDS, null) ?: "{}")
            ids.remove(uid)
            prefs.edit().putString(KEY_PLAYLIST_IDS, ids.toString()).apply()
        }
    }

    /** All playlistId → local UID string bindings currently known. */
    fun allPlaylistBindings(): Map<String, String> {
        val obj = JSONObject(prefs.getString(KEY_PLAYLIST_BINDINGS, null) ?: "{}")
        val out = mutableMapOf<String, String>()
        for (key in obj.keys()) {
            out[key] = obj.optString(key)
        }
        return out
    }

    // --- Shared playlist snapshot document ---

    /** The revision of the current snapshot document, or 0 if there is none. */
    var snapshotRevision: Long
        get() = prefs.getLong(KEY_SNAPSHOT_REVISION, 0)
        private set(value) {
            prefs.edit().putLong(KEY_SNAPSHOT_REVISION, value).apply()
        }

    /** The name of the device that produced the current snapshot. */
    var snapshotUpdatedBy: String
        get() = prefs.getString(KEY_SNAPSHOT_UPDATED_BY, null) ?: "unknown"
        private set(value) {
            prefs.edit().putString(KEY_SNAPSHOT_UPDATED_BY, value).apply()
        }

    /**
     * The snapshot the two sides last agreed on, or null if they never did: what a merge tells a
     * song that was deleted from one that was never there by.
     */
    fun readSnapshot(): String? = readSnapshotFile(SNAPSHOT_FILE)

    /**
     * Persist the given [html] as the snapshot the two sides agree on, recording its [revision]
     * and the producing device's [updatedBy] name.
     */
    fun writeSnapshot(html: String, revision: Long, updatedBy: String) {
        writeSnapshotFile(SNAPSHOT_FILE, html)
        snapshotRevision = revision
        snapshotUpdatedBy = updatedBy
    }

    private fun snapshotFile(name: String): File =
        File(context.getExternalFilesDir(null), name)

    private fun readSnapshotFile(name: String): String? =
        try {
            val file = snapshotFile(name)
            if (file.isFile) file.readText() else null
        } catch (e: Exception) {
            null
        }

    private fun writeSnapshotFile(name: String, html: String) {
        try {
            snapshotFile(name).writeText(html)
        } catch (e: Exception) {
            // Storage failures leave the previous document in place; the next sync retries.
        }
    }

    private fun tokens() = JSONObject(prefs.getString(KEY_TOKENS, null) ?: "{}")

    private companion object {
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_TOKENS = "tokens"
        const val KEY_TRACK_IDS = "trackIdsByPath"
        const val KEY_PLAYLIST_IDS = "playlistIdsByUid"
        const val KEY_PLAYLIST_BINDINGS = "uidsByPlaylistId"
        const val KEY_SNAPSHOT_REVISION = "snapshotRevision"
        const val KEY_SNAPSHOT_UPDATED_BY = "snapshotUpdatedBy"
        const val SNAPSHOT_FILE = "musicbox-playlists.html"
    }
}
