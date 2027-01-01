package com.partypark.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

internal object VideoBackupApi {
    private const val BASE_URL = "https://partypark-backend.a6h7a3.workers.dev"
    const val CHUNK_SIZE = 2 * 1024 * 1024

    private fun request(
        path: String,
        method: String,
        token: String? = null,
        body: ByteArray? = null,
        contentType: String = "application/json",
        contentRange: String? = null
    ): Pair<Int, ByteArray> {
        val connection = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 30000
            readTimeout = 180000
            doInput = true
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", contentType)
                if (contentRange != null) setRequestProperty("Content-Range", contentRange)
                setFixedLengthStreamingMode(body.size)
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            return status to (stream?.use { it.readBytes() } ?: ByteArray(0))
        } finally {
            connection.disconnect()
        }
    }

    private fun json(path: String, method: String, token: String?, data: JSONObject? = null): JSONObject {
        val (status, bytes) = request(path, method, token, data?.toString()?.toByteArray())
        val result = if (bytes.isNotEmpty()) JSONObject(String(bytes, Charsets.UTF_8)) else JSONObject()
        if (status !in 200..299) throw IllegalStateException(result.optString("error").ifBlank { "Video API failed ($status)" })
        return result
    }

    fun reachable(): Boolean {
        return try {
            request("/health", "GET").first in 200..299
        } catch (_: Exception) {
            false
        }
    }

    fun register(token: String, videoId: String, name: String, size: Long, capturedAt: Long, location: String, origin: String? = null) {
        val body = JSONObject()
            .put("videoId", videoId)
            .put("fileName", name)
            .put("byteSize", size)
            .put("capturedAt", capturedAt)
            .put("location", location)
        if (origin == "files" || origin == "remote") body.put("origin", origin)
        json("/v1/videos", "POST", token, body)
    }

    fun upload(context: Context, token: String, videoId: String, file: File, fileName: String, mimeType: String, kind: String): String {
        return uploadStream(context, token, videoId, file.length(), fileName, mimeType, kind) { file.inputStream() }
    }

    fun uploadStream(
        context: Context,
        token: String,
        videoId: String,
        total: Long,
        fileName: String,
        mimeType: String,
        kind: String,
        onProgress: ((sent: Long, total: Long) -> Unit)? = null,
        open: () -> java.io.InputStream
    ): String {
        val resume = UploadResume(context, "video:$videoId:$kind")
        var sessionId = resume.sessionId()
        var offset = if (sessionId != null) resume.offset().coerceIn(0L, total) else 0L
        if (offset >= total) {
            resume.clear()
            sessionId = null
            offset = 0L
        }
        var driveFileId: String? = null
        var restarted = false
        var completedSession: String? = null
        while (true) {
            try {
                if (sessionId == null) {
                    val session = json("/v1/videos/upload-sessions", "POST", token, JSONObject()
                        .put("videoId", videoId)
                        .put("fileName", fileName)
                        .put("mimeType", mimeType)
                        .put("byteSize", total)
                        .put("kind", kind))
                    sessionId = session.getString("sessionId")
                    offset = 0L
                    resume.save(sessionId, 0L)
                }
                val activeSession = sessionId ?: throw IllegalStateException("Upload session was not created")
                open().use { input ->
                    skipFully(input, offset)
                    var sent = offset
                    while (sent < total) {
                        val size = minOf(CHUNK_SIZE.toLong(), total - sent).toInt()
                        val chunk = ByteArray(size)
                        var filled = 0
                        while (filled < size) {
                            val count = input.read(chunk, filled, size - filled)
                            if (count < 0) break
                            filled += count
                        }
                        if (filled == 0) throw IllegalStateException("Could not read video data")
                        val payload = if (filled == chunk.size) chunk else chunk.copyOf(filled)
                        val end = sent + filled - 1
                        val (status, bytes) = putWithRetry(
                            "/v1/videos/upload-sessions/$activeSession",
                            token,
                            payload,
                            mimeType,
                            "bytes $sent-$end/$total"
                        )
                        if (status == 404 || status == 400 || status == 409 || status == 410) throw SessionExpired()
                        if (status == 200 || status == 201) {
                            driveFileId = JSONObject(String(bytes, Charsets.UTF_8)).optString("id").ifBlank { null }
                        } else if (status != 308) {
                            val error = if (bytes.isNotEmpty()) JSONObject(String(bytes, Charsets.UTF_8)).optString("error") else ""
                            throw IllegalStateException(error.ifBlank { "Video upload failed ($status)" })
                        }
                        sent += filled
                        resume.save(activeSession, sent)
                        onProgress?.invoke(sent, total)
                    }
                }
                completedSession = activeSession
                break
            } catch (expired: SessionExpired) {
                resume.clear()
                sessionId = null
                offset = 0L
                driveFileId = null
                if (restarted) throw IllegalStateException("Video upload session expired")
                restarted = true
            }
        }
        val id = driveFileId ?: throw IllegalStateException("Drive did not confirm the video")
        val sessionForComplete = completedSession ?: throw IllegalStateException("Upload session was not created")
        json("/v1/videos/upload-sessions/$sessionForComplete/complete", "POST", token, JSONObject().put("driveFileId", id))
        resume.clear()
        return id
    }

    private fun putWithRetry(path: String, token: String, body: ByteArray, mime: String, range: String): Pair<Int, ByteArray> {
        var last: Exception? = null
        repeat(2) { attempt ->
            try {
                return request(path, "PUT", token, body, mime, range)
            } catch (error: Exception) {
                last = error
                val dropped = error is java.io.IOException || error.message?.contains("reset", true) == true
                if (!dropped || attempt == 1) throw error
                try { Thread.sleep(2000) } catch (_: InterruptedException) {}
            }
        }
        throw last ?: IllegalStateException("Upload failed")
    }

    private fun skipFully(input: java.io.InputStream, bytes: Long) {
        var left = bytes
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            if (input.read() < 0) throw IllegalStateException("Could not resume the upload")
            left -= 1
        }
    }

    fun commands(token: String, deviceId: String): org.json.JSONArray {
        return json("/v1/devices/$deviceId/video-commands", "GET", token).optJSONArray("commands")
            ?: org.json.JSONArray()
    }

    fun missing(token: String, videoId: String, commandId: String) {
        json("/v1/videos/$videoId/missing", "POST", token, JSONObject().put("commandId", commandId))
    }

    fun ack(token: String, commandId: String) {
        json("/v1/videos/commands/$commandId/ack", "POST", token, JSONObject())
    }
}

internal class SessionExpired : Exception()

internal class UploadResume(context: Context, private val key: String) {
    private val prefs = context.applicationContext.getSharedPreferences("partypark_upload_resume", Context.MODE_PRIVATE)

    fun sessionId(): String? = prefs.getString("$key:session", null)?.takeIf { it.isNotBlank() }

    fun offset(): Long = prefs.getLong("$key:offset", 0L)

    fun save(sessionId: String, offset: Long) {
        prefs.edit().putString("$key:session", sessionId).putLong("$key:offset", offset).apply()
    }

    fun clear() {
        prefs.edit().remove("$key:session").remove("$key:offset").apply()
    }
}
