package com.partypark.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

internal object VideoBackupApi {
    private const val BASE_URL = "https://partypark-backend.a6h7a3.workers.dev"
    const val CHUNK_SIZE = 8 * 1024 * 1024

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
        if (origin == "files") body.put("origin", "files")
        json("/v1/videos", "POST", token, body)
    }

    fun upload(token: String, videoId: String, file: File, fileName: String, mimeType: String, kind: String): String {
        return uploadStream(token, videoId, file.length(), fileName, mimeType, kind) { file.inputStream() }
    }

    fun uploadStream(
        token: String,
        videoId: String,
        total: Long,
        fileName: String,
        mimeType: String,
        kind: String,
        onProgress: ((sent: Long, total: Long) -> Unit)? = null,
        open: () -> java.io.InputStream
    ): String {
        val session = json("/v1/videos/upload-sessions", "POST", token, JSONObject()
            .put("videoId", videoId)
            .put("fileName", fileName)
            .put("mimeType", mimeType)
            .put("byteSize", total)
            .put("kind", kind))
        val sessionId = session.getString("sessionId")
        var driveFileId: String? = null
        open().use { input ->
            var offset = 0L
            while (offset < total) {
                val size = minOf(CHUNK_SIZE.toLong(), total - offset).toInt()
                val chunk = ByteArray(size)
                var filled = 0
                while (filled < size) {
                    val count = input.read(chunk, filled, size - filled)
                    if (count < 0) break
                    filled += count
                }
                if (filled == 0) throw IllegalStateException("Could not read video data")
                val payload = if (filled == chunk.size) chunk else chunk.copyOf(filled)
                val end = offset + filled - 1
                val (status, bytes) = request(
                    "/v1/videos/upload-sessions/$sessionId",
                    "PUT",
                    token,
                    payload,
                    mimeType,
                    "bytes $offset-$end/$total"
                )
                if (status == 200 || status == 201) {
                    driveFileId = JSONObject(String(bytes, Charsets.UTF_8)).optString("id").ifBlank { null }
                } else if (status != 308) {
                    val error = if (bytes.isNotEmpty()) JSONObject(String(bytes, Charsets.UTF_8)).optString("error") else ""
                    throw IllegalStateException(error.ifBlank { "Video upload failed ($status)" })
                }
                offset += filled
                onProgress?.invoke(offset, total)
            }
        }
        val id = driveFileId ?: throw IllegalStateException("Drive did not confirm the video")
        json("/v1/videos/upload-sessions/$sessionId/complete", "POST", token, JSONObject().put("driveFileId", id))
        return id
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
