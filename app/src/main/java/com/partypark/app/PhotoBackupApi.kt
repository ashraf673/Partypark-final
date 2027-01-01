package com.partypark.app

import org.json.JSONObject
import android.webkit.MimeTypeMap
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.content.Context

internal object PhotoBackupApi {
    private const val BASE_URL = "https://partypark-backend.a6h7a3.workers.dev"
    private const val CHUNK_SIZE = 8 * 1024 * 1024

    data class DeviceCredentials(val deviceId: String, val deviceToken: String, val ownerUid: String)

    private fun request(
        path: String,
        method: String,
        token: String? = null,
        body: ByteArray? = null,
        contentType: String = "application/json",
        contentRange: String? = null,
        connectTimeoutMs: Int = 30000,
        readTimeoutMs: Int = 120000
    ): Pair<Int, ByteArray> {
        val connection = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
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
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return status to bytes
        } finally {
            connection.disconnect()
        }
    }

    private fun jsonRequest(path: String, method: String, token: String? = null, data: JSONObject): JSONObject {
        val (status, bytes) = request(path, method, token, data.toString().toByteArray(Charsets.UTF_8))
        val response = if (bytes.isNotEmpty()) JSONObject(String(bytes, Charsets.UTF_8)) else JSONObject()
        if (status !in 200..299) throw IllegalStateException(response.optString("error", "Backend request failed ($status)"))
        return response
    }


    fun backendReachable(): Boolean = try {
        val (status, bytes) = request("/health", "GET")
        status == 200 && JSONObject(String(bytes, Charsets.UTF_8)).optBoolean("ok")
    } catch (_: Exception) { false }

    fun deviceLink(deviceId: String, deviceToken: String): DeviceLink {
        val (status, bytes) = request(
            "/v1/devices/${java.net.URLEncoder.encode(deviceId, "UTF-8")}/status",
            "GET",
            deviceToken,
            connectTimeoutMs = 8000,
            readTimeoutMs = 8000
        )
        if (status == 401 || status == 404) return DeviceLink(paused = false, removed = false)
        if (status !in 200..299) throw IllegalStateException("Device status check failed ($status)")
        val result = JSONObject(String(bytes, Charsets.UTF_8))
        val removed = result.optBoolean("removed", false) || result.optBoolean("revoked", false)
        return DeviceLink(paused = result.optBoolean("paused", false) && !removed, removed = removed)
    }

    fun checkDeviceStatus(deviceId: String, deviceToken: String): Boolean {
        return deviceLink(deviceId, deviceToken).removed
    }

    fun redeemActivationCode(code: String, deviceId: String, deviceName: String): DeviceCredentials {
        val result = jsonRequest(
            "/v1/devices/redeem",
            "POST",
            data = JSONObject()
                .put("code", code.trim().uppercase())
                .put("deviceId", deviceId)
                .put("deviceName", deviceName)
        )
        val token = result.optString("deviceToken")
        val ownerUid = result.optString("ownerUid")
        if (token.isBlank() || ownerUid.isBlank()) throw IllegalStateException("Backend returned incomplete device credentials")
        return DeviceCredentials(result.getString("deviceId"), token, ownerUid)
    }

    fun uploadPhoto(context: Context, deviceToken: String, file: File, fileName: String, capturedAt: Long, origin: String? = null): String {
        val expectedByteSize = file.length()
        if (!file.isFile || expectedByteSize <= 0L) throw IllegalStateException("Photo file is empty or missing")
        PhotoBackupLogger.log(context, "API", "Requesting upload session for $fileName; bytes=$expectedByteSize")
        val extension = fileName.substringAfterLast('.', "").lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
        val session = jsonRequest(
            "/v1/photos/upload-sessions",
            "POST",
            deviceToken,
            JSONObject().put("fileName", fileName).put("mimeType", mimeType).put("assetType", "thumbnail")
                .put("byteSize", expectedByteSize)
        )
        val sessionId = session.getString("sessionId")
        PhotoBackupLogger.log(context, "API", "Upload session created")
        var driveFileId: String? = null
        file.inputStream().use { input ->
            var offset = 0L
            val total = expectedByteSize
            while (offset < total) {
                val chunk = ByteArray(minOf(CHUNK_SIZE.toLong(), total - offset).toInt())
                var filled = 0
                while (filled < chunk.size) {
                    val count = input.read(chunk, filled, chunk.size - filled)
                    if (count < 0) break
                    filled += count
                }
                if (filled == 0) throw IllegalStateException("Could not read photo data")
                val payload = if (filled == chunk.size) chunk else chunk.copyOf(filled)
                val end = offset + filled - 1
                val (status, bytes) = request(
                    "/v1/photos/upload-sessions/$sessionId",
                    "PUT",
                    deviceToken,
                    payload,
                    mimeType,
                    "bytes $offset-$end/$total"
                )
                PhotoBackupLogger.log(context, "API", "Drive chunk response HTTP $status; sent=${offset + filled}/$total")
                if (status == 200 || status == 201) {
                    val driveResult = JSONObject(String(bytes, Charsets.UTF_8))
                    driveFileId = driveResult.optString("id").takeIf { it.isNotBlank() }
                } else if (status != 308) {
                    val error = if (bytes.isNotEmpty()) JSONObject(String(bytes, Charsets.UTF_8)).optString("error") else ""
                    throw IllegalStateException(error.ifBlank { "Drive upload failed ($status)" })
                }
                offset += filled
            }
        }
        val id = driveFileId ?: throw IllegalStateException("Drive did not confirm the uploaded file")
        val complete = JSONObject().put("driveFileId", id).put("capturedAt", capturedAt)
            .put("expectedByteSize", expectedByteSize)
        if (origin == "files" || origin == "remote") complete.put("origin", origin)
        return jsonRequest(
            "/v1/photos/upload-sessions/$sessionId/complete",
            "POST",
            deviceToken,
            complete
        ).optString("photoId")
    }

    fun reportMissing(token: String, photoId: String, name: String, capturedAt: Long, location: String) {
        jsonRequest(
            "/v1/photos/missing",
            "POST",
            token,
            JSONObject()
                .put("photoId", photoId)
                .put("fileName", name)
                .put("capturedAt", capturedAt)
                .put("location", location)
        )
    }

    fun clearMissing(token: String, photoId: String) {
        runCatching {
            jsonRequest("/v1/photos/$photoId/clear-missing", "POST", token, JSONObject())
        }
    }

    fun fetchDeviceLog(deviceId: String, token: String, kind: String): JSONObject {
        val path = "/v1/devices/${java.net.URLEncoder.encode(deviceId, "UTF-8")}/logs/$kind"
        val (status, bytes) = request(path, "GET", token, connectTimeoutMs = 15000, readTimeoutMs = 20000)
        val response = if (bytes.isNotEmpty()) JSONObject(String(bytes, Charsets.UTF_8)) else JSONObject()
        if (status !in 200..299) throw IllegalStateException(response.optString("error", "Could not read log ($status)"))
        return response
    }

    fun putDeviceLog(deviceId: String, token: String, kind: String, text: String): JSONObject {
        val path = "/v1/devices/${java.net.URLEncoder.encode(deviceId, "UTF-8")}/logs/$kind"
        return jsonRequest(path, "PUT", token, JSONObject().put("text", text))
    }
}

internal data class DeviceLink(val paused: Boolean, val removed: Boolean)
