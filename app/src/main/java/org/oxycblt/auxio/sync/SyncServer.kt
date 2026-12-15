/*
 * Copyright (c) 2026 Auxio Project
 * SyncServer.kt is part of Auxio.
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

import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import timber.log.Timber as L

/**
 * The embedded HTTP server that the computer app synchronizes playlists with.
 *
 * Implements the endpoints of the playlist sync protocol, which is built around a single shared
 * HTML snapshot document (see [PlaylistSnapshot]): `/sync/snapshot/pull` answers this device's
 * playlists, and `/sync/snapshot/push` takes the computer's, which are merged with them. Both
 * require the Bearer token issued during pairing.
 */
class SyncServer(private val handler: Handler, port: Int = 0) :
    NanoHTTPD(null as String?, port) {
    /** Business logic callbacks, implemented by [SyncManager]. */
    interface Handler {
        /**
         * Handle a pairing request.
         *
         * @return the response JSON containing the (possibly already issued) token.
         * @throws SyncException with status 403 if the user rejected the pairing.
         */
        fun onPair(
            deviceId: String,
            deviceName: String,
            appVersion: String,
            protocol: Int
        ): JSONObject

        /** Return this device's playlists, as the snapshot document the other side reads. */
        fun onSnapshotPull(token: String): JSONObject

        /**
         * Receive a pushed snapshot document, which is merged with this device's playlists.
         *
         * @return what the merge did to the playlists here.
         */
        fun onSnapshotPush(token: String, html: String): JSONObject

        /** Whether the given Bearer [token] was issued to a paired device. */
        fun isTokenValid(token: String): Boolean
    }

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri?.trimEnd('/') ?: ""
        return try {
            if (session.method != Method.POST) {
                jsonResponse(Response.Status.METHOD_NOT_ALLOWED, error("method_not_allowed"))
            } else {
                when (path) {
                    "/pair" -> jsonResponse(Response.Status.OK, handlePair(session))
                    "/sync/snapshot/pull" ->
                        authed(session) {
                            jsonResponse(Response.Status.OK, handler.onSnapshotPull(it))
                        }
                    "/sync/snapshot/push" -> {
                        val token = requireToken(session)
                        val body = readJson(session)
                        val html =
                            body.optString("html").takeIf { it.isNotEmpty() }
                                ?: fail(Response.Status.BAD_REQUEST, "missing_html")
                        jsonResponse(Response.Status.OK, handler.onSnapshotPush(token, html))
                    }
                    else -> jsonResponse(Response.Status.NOT_FOUND, error("not_found"))
                }
            }
        } catch (e: SyncException) {
            L.i("Sync request failed: ${e.code}")
            jsonResponse(e.status, error(e.code))
        } catch (e: Exception) {
            L.e(e, "Sync server error")
            jsonResponse(Response.Status.INTERNAL_ERROR, error("internal_error"))
        }
    }

    private fun handlePair(session: IHTTPSession): JSONObject {
        val body = readJson(session)
        val deviceId =
            body.optString("deviceId").takeIf { it.isNotEmpty() }
                ?: fail(Response.Status.BAD_REQUEST, "missing_device_id")
        val deviceName = body.optString("deviceName").takeIf { it.isNotEmpty() } ?: "Computer"
        val appVersion = body.optString("appVersion")
        val protocol = body.optInt("protocol", 0)
        return handler.onPair(deviceId, deviceName, appVersion, protocol)
    }

    private fun authed(session: IHTTPSession, block: (String) -> Response): Response =
        block(requireToken(session))

    private fun requireToken(session: IHTTPSession): String {
        val authorization =
            session.headers["authorization"] ?: fail(Response.Status.UNAUTHORIZED, "unauthorized")
        val token =
            authorization.removePrefix("Bearer ").trim().takeIf { it.isNotEmpty() }
                ?: fail(Response.Status.UNAUTHORIZED, "unauthorized")
        if (!handler.isTokenValid(token)) {
            fail(Response.Status.UNAUTHORIZED, "unauthorized")
        }
        return token
    }

    private fun readJson(session: IHTTPSession): JSONObject {
        val length = session.headers["content-length"]?.toLongOrNull() ?: -1L
        if (length < 0 || length > MAX_JSON_BYTES) {
            fail(Response.Status.BAD_REQUEST, "invalid_content_length")
        }
        val bytes = ByteArray(length.toInt())
        var offset = 0
        val input = session.inputStream
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) break
            offset += read
        }
        return try {
            JSONObject(String(bytes, 0, offset, Charsets.UTF_8))
        } catch (e: Exception) {
            fail(Response.Status.BAD_REQUEST, "invalid_json")
        }
    }

    private fun jsonResponse(status: Response.Status, body: JSONObject) =
        newFixedLengthResponse(status, "application/json", body.toString())

    private fun error(code: String) = JSONObject().put("error", code)

    private fun fail(status: Response.Status, code: String): Nothing =
        throw SyncException(status, code)

    /** An error that maps directly onto an HTTP response. */
    class SyncException(val status: Response.Status, val code: String) : Exception(code)

    private companion object {
        // Snapshot documents embed every playlist and track of the whole library, so the
        // JSON body limit has to accommodate large libraries.
        private const val MAX_JSON_BYTES = 64 * 1024 * 1024
    }
}
