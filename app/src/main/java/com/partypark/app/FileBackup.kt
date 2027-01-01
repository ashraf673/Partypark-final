package com.partypark.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.firebase.database.FirebaseDatabase
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live file browsing and folder pickup. Gallery photo and video scans are not used here.
 * A photo or video is handed to the backup that already exists. Other files are separate.
 */
internal object FileBackup {
    private const val ROOT = "/storage/emulated/0"
    private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000
    private const val LARGE_BYTES = 20L * 1024 * 1024
    private val PHOTO_EXT = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp")
    private val VIDEO_EXT = setOf("mp4", "mov", "mkv", "3gp", "webm", "avi", "m4v")
    private val scanning = AtomicBoolean(false)
    private val uploading = AtomicBoolean(false)
    private val work = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "partypark-files").apply { isDaemon = true }
    }

    fun handle(context: Context, command: String) {
        if (WatchnowLink.blocksBackup(context)) return
        val action = command.removePrefix("files:")
        val split = action.indexOf(':')
        if (split < 0) return
        val kind = action.substring(0, split)
        val path = action.substring(split + 1)
        val fileName = path.lineSequence().firstOrNull { it.isNotBlank() }?.substringAfterLast('/')?.take(80).orEmpty()
        FileBackupLogger.log(context, "COMMAND", if (fileName.isBlank()) kind else "$kind $fileName")
        // One file command at a time. Camera folders are large; overlapping uploads
        // were decoding several photos and rewriting the whole folder list at once.
        work.execute {
            try {
                if (!canReadStorage()) {
                    askForStorage(context)
                    FileBackupLogger.log(context, "PERMISSION", "All files access is not allowed")
                    publish(context, path, "Allow all files access in Partypark, then open File manager again", emptyList())
                    return@execute
                }
                when (kind) {
                    "list" -> {
                        val entries = list(path)
                        val total = if (path.isBlank()) File(ROOT).listFiles()?.size ?: entries.size else File(path).listFiles()?.size ?: entries.size
                        val note = if (total > entries.size) "Showing the 400 newest. ${total - entries.size} older items are not in this list." else ""
                        FileBackupLogger.log(context, "LIST", "$path (${entries.size} of $total)")
                        publish(context, path, note, entries)
                    }
                    "upload" -> uploadOne(context, File(path))
                    "upload-many" -> uploadMany(context, path)
                    "approve" -> approveWaiting(context, path)
                    "retry" -> retryMissing(context, path)
                    "cancel" -> cancelMissing(context, path)
                    "watch" -> {
                        watchFolder(context, path)
                        publishFolders(context)
                        publish(context, path, "Backup is on for this folder only. Files already here stay. New files saved in this folder are taken. Subfolders are not included.", list(path))
                    }
                    "folders" -> publishFolders(context)
                    "unwatch" -> {
                        val dir = File(path)
                        guard(dir)
                        store(context).writableDatabase.execSQL("DELETE FROM watched_folders WHERE path=?", arrayOf(dir.absolutePath))
                        FileBackupLogger.log(context, "UNWATCH", dir.absolutePath)
                        publishFolders(context)
                    }
                    else -> {
                        FileBackupLogger.log(context, "ERROR", "Unknown file command: $kind")
                        publish(context, commandFolder(path), "The phone did not understand that file command", runCatching { list(commandFolder(path)) }.getOrDefault(emptyList()))
                    }
                }
            } catch (error: Exception) {
                FileBackupLogger.log(context, "ERROR", error.message ?: "Could not do that")
                val folder = commandFolder(path)
                publish(context, folder, error.message ?: "Could not do that", runCatching { list(folder) }.getOrDefault(emptyList()))
            }
        }
    }

    fun scanWatched(context: Context) {
        if (WatchnowLink.blocksBackup(context)) return
        if (!scanning.compareAndSet(false, true)) return
        try {
            scanWatchedNow(context)
        } finally {
            scanning.set(false)
        }
    }

    private fun scanWatchedNow(context: Context) {
        expireManual(context)
        val db = store(context).writableDatabase
        val folders = ArrayList<String>()
        db.rawQuery("SELECT path FROM watched_folders", null).use { cursor ->
            while (cursor.moveToNext()) folders.add(cursor.getString(0))
        }
        for (folder in folders) {
            val dir = File(folder)
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (!child.isFile || seen(context, child.absolutePath)) continue
                try {
                    routeNewFile(context, child, manual = false)
                    markSeen(context, child.absolutePath)
                } catch (error: Exception) {
                    FileBackupLogger.log(context, "ERROR", "Could not take ${child.name}: ${error.message}")
                }
            }
        }
        uploadPending(context)
        FileBackupLogger.setQueue(context, queueSummary(context))
    }

    fun schedulePeriodic(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<FileBackupWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "partypark-file-upload-periodic",
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    private fun commandFolder(path: String): String {
        val first = path.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (!first.startsWith("/")) return ROOT
        val file = File(first)
        return if (file.isDirectory) file.absolutePath else (file.parent ?: ROOT)
    }

    private fun uploadOne(context: Context, file: File) {
        // Do not rebuild the folder list here. DCIM/Camera can hold hundreds of
        // photos, and sending that list on every file stalled later uploads.
        note(context, "Phone received ${file.name}")
        uploadSelected(context, file)
        note(context, "Finished ${file.name}. A photo goes to Photos → Photos from files, not Gallery.")
    }

    private fun uploadMany(context: Context, raw: String) {
        val paths = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        if (paths.isEmpty()) throw IllegalArgumentException("Select a file first")
        val parent = File(paths.first()).parent ?: ROOT
        note(context, "Phone received ${paths.size} file(s). They will upload one by one.")
        paths.forEachIndexed { index, item ->
            val file = File(item)
            try {
                note(context, "Queued ${index + 1} of ${paths.size}: ${file.name}")
                uploadSelected(context, file)
            } catch (error: Exception) {
                FileBackupLogger.log(context, "ERROR", "Could not take ${file.name}: ${error.message}")
                note(context, "Could not take ${file.name}: ${error.message}")
            }
        }
        note(context, "All ${paths.size} file(s) were queued. The phone uploads one at a time.")
    }

    private fun approveWaiting(context: Context, fileId: String) {
        val db = store(context).writableDatabase
        var source = ""
        var name = "File"
        var state = ""
        db.rawQuery("SELECT source_path, name, state FROM other_files WHERE file_id=?", arrayOf(fileId)).use { cursor ->
            if (!cursor.moveToFirst()) throw IllegalArgumentException("That waiting file is not on this phone")
            source = cursor.getString(0) ?: ""
            name = cursor.getString(1) ?: "File"
            state = cursor.getString(2) ?: ""
        }
        val file = File(source)
        if (!file.isFile) throw IllegalArgumentException("$name is no longer on the phone")
        if (state == "waiting") {
            db.execSQL("UPDATE other_files SET state='direct' WHERE file_id=?", arrayOf(fileId))
        }
        clearRetry(context, fileId)
        FileBackupLogger.log(context, "UPLOAD", "Approved $name (${formatBytes(file.length())})")
        val parent = file.parent ?: ROOT
        publish(context, parent, "Phone received the upload approval for $name", runCatching { list(parent) }.getOrDefault(emptyList()))
        uploadPending(context)
        publish(context, parent, "Phone finished the approved upload for $name. Refresh Waiting.", runCatching { list(parent) }.getOrDefault(emptyList()))
    }

    private fun uploadSelected(context: Context, file: File) {
        if (!file.isFile) throw IllegalArgumentException("Choose a file")
        guard(file)
        markSeen(context, file.absolutePath)
        FileBackupLogger.log(context, "UPLOAD", "Selected ${file.name}")
        routeNewFile(context, file, manual = true)
    }

    private fun routeNewFile(context: Context, file: File, manual: Boolean) {
        when (kindOf(file)) {
            "photo" -> {
                val queued = importFilePhoto(context, file)
                FileBackupLogger.log(
                    context,
                    "PHOTO",
                    if (queued) "Queued ${file.name} for Photos → Photos from files"
                    else "${file.name} was already uploaded or already waiting"
                )
            }
            "video" -> {
                importFileVideo(context, file)
                FileBackupLogger.log(context, "VIDEO", "Handed ${file.name} to videos")
            }
            else -> if (manual) storeManual(context, file) else storeAutomatic(context, file)
        }
    }

    private fun storeManual(context: Context, file: File) {
        val id = fileKey(file)
        val dir = File(context.filesDir, "other-files/$id").apply { mkdirs() }
        val copy = File(dir, safeName(file.name))
        file.copyTo(copy, overwrite = true)
        val db = store(context).writableDatabase
        db.execSQL(
            "INSERT OR REPLACE INTO other_files(file_id,source_path,local_path,name,size,saved_at,queued_at,location,state) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf(id, file.absolutePath, copy.absolutePath, file.name, file.length(), file.lastModified(), System.currentTimeMillis(), file.absolutePath, "manual")
        )
        FileBackupLogger.log(context, "QUEUE", "Private copy of ${file.name} (${formatBytes(file.length())}), kept 7 days")
        uploadPending(context)
    }

    private fun storeAutomatic(context: Context, file: File) {
        val id = fileKey(file)
        if (file.length() > LARGE_BYTES) {
            postWaiting(context, id, file)
            val db = store(context).writableDatabase
            db.execSQL(
                "INSERT OR REPLACE INTO other_files(file_id,source_path,local_path,name,size,saved_at,queued_at,location,state) VALUES(?,?,?,?,?,?,?,?,?)",
                arrayOf(id, file.absolutePath, "", file.name, file.length(), file.lastModified(), System.currentTimeMillis(), file.absolutePath, "waiting")
            )
            FileBackupLogger.log(context, "WAITING", "${file.name} is over 20 MB (${formatBytes(file.length())}) at ${file.absolutePath}")
            return
        }
        val db = store(context).writableDatabase
        db.execSQL(
            "INSERT OR IGNORE INTO other_files(file_id,source_path,local_path,name,size,saved_at,queued_at,location,state) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf(id, file.absolutePath, "", file.name, file.length(), file.lastModified(), System.currentTimeMillis(), file.absolutePath, "direct")
        )
        FileBackupLogger.log(context, "QUEUE", "Will upload ${file.name} (${formatBytes(file.length())}) without a private copy")
    }

    private fun expireManual(context: Context) {
        val cutoff = System.currentTimeMillis() - SEVEN_DAYS_MS
        val db = store(context).writableDatabase
        val old = ArrayList<Pair<String, String>>()
        db.rawQuery("SELECT file_id, local_path FROM other_files WHERE state='manual' AND queued_at>0 AND queued_at<=?", arrayOf(cutoff.toString())).use { cursor ->
            while (cursor.moveToNext()) old.add(cursor.getString(0) to cursor.getString(1))
        }
        for ((id, path) in old) {
            if (path.isNotBlank()) File(path).delete()
            File(context.filesDir, "other-files/$id").deleteRecursively()
            db.delete("other_files", "file_id=?", arrayOf(id))
        }
        if (old.isNotEmpty()) FileBackupLogger.log(context, "EXPIRE", "Removed ${old.size} private cop${if (old.size == 1) "y" else "ies"} older than 7 days")
    }

    private fun uploadPending(context: Context) {
        if (!uploading.compareAndSet(false, true)) return
        try {
            uploadPendingNow(context)
        } finally {
            uploading.set(false)
        }
    }

    private fun uploadPendingNow(context: Context) {
        val token = context.getSharedPreferences("partypark", Context.MODE_PRIVATE).getString("deviceToken", null) ?: return
        val db = store(context).writableDatabase
        val rows = ArrayList<Array<String>>()
        db.rawQuery("SELECT file_id,source_path,local_path,name,size,saved_at,location,state FROM other_files WHERE state IN ('manual','direct')", null).use { cursor ->
            while (cursor.moveToNext()) rows.add(Array(8) { cursor.getString(it) ?: "" })
        }
        for (row in rows) {
            val source = if (row[7] == "manual" && File(row[2]).isFile) File(row[2]) else File(row[1])
            if (!source.isFile) {
                holdMissingFile(context, row[0], row[3], row[4].toLongOrNull() ?: 0L, row[6], row[5].toLongOrNull() ?: 0L)
                continue
            }
            if (retryLater(context, row[0])) continue
            try {
                FileBackupLogger.log(context, "UPLOAD", "Started ${row[3]} (${formatBytes(row[4].toLongOrNull() ?: 0L)})")
                uploadOther(context, token, row[0], source, row[3], row[4].toLong(), row[6], row[5].toLong())
                if (row[7] == "manual") {
                    source.delete()
                    File(context.filesDir, "other-files/${row[0]}").deleteRecursively()
                }
                db.delete("other_files", "file_id=?", arrayOf(row[0]))
                clearRetry(context, row[0])
                FileBackupLogger.log(context, "UPLOAD", "Finished ${row[3]}")
            } catch (error: Exception) {
                val gone = error is java.io.FileNotFoundException ||
                    (error.message ?: "").contains("no longer", ignoreCase = true) ||
                    !source.isFile
                if (gone) {
                    holdMissingFile(context, row[0], row[3], row[4].toLongOrNull() ?: 0L, row[6], row[5].toLongOrNull() ?: 0L)
                } else {
                    val wait = noteFailure(context, row[0])
                    FileBackupLogger.log(context, "ERROR", "Upload failed for ${row[3]}: ${error.message}. Next try in ${wait / 1000} seconds.")
                }
            }
        }
    }

    private fun retryPrefs(context: Context) =
        context.getSharedPreferences("partypark_file_retry", Context.MODE_PRIVATE)

    private fun retryLater(context: Context, fileId: String): Boolean {
        return retryPrefs(context).getLong("$fileId:next", 0L) > System.currentTimeMillis()
    }

    private fun noteFailure(context: Context, fileId: String): Long {
        val prefs = retryPrefs(context)
        val count = (prefs.getInt(fileId, 0) + 1).coerceAtMost(8)
        val delay = minOf(20_000L shl (count - 1).coerceAtMost(4), 5 * 60_000L)
        prefs.edit().putInt(fileId, count).putLong("$fileId:next", System.currentTimeMillis() + delay).apply()
        return delay
    }

    private fun clearRetry(context: Context, fileId: String) {
        retryPrefs(context).edit().remove(fileId).remove("$fileId:next").apply()
    }

    private fun uploadOther(context: Context, token: String, id: String, file: File, name: String, size: Long, location: String, savedAt: Long) {
        val resume = UploadResume(context, "file:$id")
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        var sessionId = resume.sessionId()
        var offset = if (sessionId != null) resume.offset().coerceIn(0L, size) else 0L
        if (offset >= size) {
            resume.clear()
            sessionId = null
            offset = 0L
        }
        if (sessionId != null && offset > 0L) {
            FileBackupLogger.log(context, "UPLOAD", "Continuing $name from ${formatBytes(offset)}")
        }
        var driveId: String? = null
        var restarted = false
        var completedSession: String? = null
        while (true) {
            try {
                if (sessionId == null) {
                    val session = JSONObject(String(http(
                        "/v1/files/upload-sessions", "POST", token,
                        JSONObject().put("fileId", id).put("fileName", name).put("mimeType", mime).put("byteSize", size)
                            .put("location", location).put("savedAt", savedAt).toString().toByteArray()
                    )))
                    sessionId = session.getString("sessionId")
                    offset = 0L
                    resume.save(sessionId, 0L)
                }
                val activeSession = sessionId ?: throw IllegalStateException("Upload session was not created")
                file.inputStream().use { input ->
                    skipFully(input, offset)
                    var sent = offset
                    while (sent < size) {
                        val chunk = ByteArray(minOf(2L * 1024 * 1024, size - sent).toInt())
                        var filled = 0
                        while (filled < chunk.size) {
                            val count = input.read(chunk, filled, chunk.size - filled)
                            if (count < 0) break
                            filled += count
                        }
                        if (filled == 0) throw IllegalStateException("Could not read the file")
                        val payload = if (filled == chunk.size) chunk else chunk.copyOf(filled)
                        val end = sent + filled - 1
                        val (status, bytes) = putChunk(context, name, token, activeSession, payload, mime, "bytes $sent-$end/$size")
                        if (status == 404 || status == 400 || status == 409 || status == 410) throw SessionExpired()
                        if (status == 200 || status == 201) {
                            driveId = JSONObject(String(bytes)).optString("id").takeIf { it.isNotBlank() }
                        } else if (status != 308) {
                            throw IllegalStateException("File upload failed ($status)")
                        }
                        sent += filled
                        resume.save(activeSession, sent)
                    }
                }
                completedSession = activeSession
                break
            } catch (expired: SessionExpired) {
                resume.clear()
                sessionId = null
                offset = 0L
                driveId = null
                if (restarted) throw IllegalStateException("Upload session expired")
                restarted = true
                FileBackupLogger.log(context, "UPLOAD", "Upload session for $name expired. Starting again.")
            }
        }
        val confirmed = driveId ?: throw IllegalStateException("Upload was not confirmed")
        val sessionForComplete = completedSession ?: throw IllegalStateException("Upload session was not created")
        http(
            "/v1/files/upload-sessions/$sessionForComplete/complete", "POST", token,
            JSONObject().put("driveFileId", confirmed).toString().toByteArray()
        )
        resume.clear()
    }

    private fun putChunk(
        context: Context, name: String, token: String, sessionId: String, body: ByteArray, mime: String, range: String
    ): Pair<Int, ByteArray> {
        var last: Exception? = null
        repeat(2) { attempt ->
            try {
                return request("/v1/files/upload-sessions/$sessionId", "PUT", token, body, mime, range)
            } catch (error: Exception) {
                last = error
                val dropped = error is java.io.IOException || error.message?.contains("reset", true) == true
                if (!dropped || attempt == 1) throw error
                FileBackupLogger.log(context, "UPLOAD", "Connection dropped for $name. Trying the same part again.")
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

    private fun retryMissing(context: Context, fileId: String) {
        val db = store(context).writableDatabase
        db.execSQL("UPDATE other_files SET state='direct' WHERE file_id=? AND state='missing'", arrayOf(fileId))
        clearRetry(context, fileId)
        FileBackupLogger.log(context, "RETRY", "Trying the missing file again")
        uploadPending(context)
    }

    private fun cancelMissing(context: Context, fileId: String) {
        store(context).writableDatabase.delete("other_files", "file_id=? AND state='missing'", arrayOf(fileId))
        val token = context.getSharedPreferences("partypark", Context.MODE_PRIVATE).getString("deviceToken", null) ?: return
        runCatching { http("/v1/files/$fileId/cancel", "POST", token, "{}".toByteArray()) }
        FileBackupLogger.log(context, "CANCEL", "Will not retry the missing file")
    }

    private fun holdMissingFile(context: Context, fileId: String, name: String, size: Long, location: String, savedAt: Long) {
        val db = store(context).writableDatabase
        val updated = db.compileStatement("UPDATE other_files SET state='missing' WHERE file_id=? AND state!='missing'").use { statement ->
            statement.bindString(1, fileId)
            statement.executeUpdateDelete()
        }
        if (updated == 0) return
        FileBackupLogger.log(context, "MISSING", "$name is missing on the phone. Waiting for Retry or Cancel.")
        val token = context.getSharedPreferences("partypark", Context.MODE_PRIVATE).getString("deviceToken", null) ?: return
        val body = JSONObject()
            .put("fileId", fileId)
            .put("fileName", name)
            .put("byteSize", size)
            .put("location", location)
            .put("savedAt", savedAt)
        runCatching { http("/v1/files/missing", "POST", token, body.toString().toByteArray()) }
    }

    private fun postWaiting(context: Context, id: String, file: File) {
        val token = context.getSharedPreferences("partypark", Context.MODE_PRIVATE).getString("deviceToken", null) ?: return
        val body = JSONObject()
            .put("fileId", id)
            .put("fileName", file.name)
            .put("byteSize", file.length())
            .put("location", file.absolutePath)
            .put("savedAt", file.lastModified())
        http("/v1/files/waiting", "POST", token, body.toString().toByteArray())
    }

    private fun watchFolder(context: Context, path: String) {
        val dir = File(path)
        guard(dir)
        if (!dir.isDirectory) throw IllegalArgumentException("Choose a folder")
        val db = store(context).writableDatabase
        db.execSQL("INSERT OR REPLACE INTO watched_folders(path, started_at) VALUES(?,?)", arrayOf(dir.absolutePath, System.currentTimeMillis()))
        dir.listFiles()?.forEach { child -> if (child.isFile) markSeen(context, child.absolutePath) }
        FileBackupLogger.log(context, "WATCH", "Backup this folder only, not subfolders: ${dir.absolutePath}")
        FileBackupLogger.setQueue(context, queueSummary(context))
    }

    private fun seen(context: Context, path: String): Boolean {
        return store(context).readableDatabase.rawQuery("SELECT 1 FROM seen_files WHERE path=? LIMIT 1", arrayOf(path)).use { it.moveToFirst() }
    }

    private fun markSeen(context: Context, path: String) {
        store(context).writableDatabase.execSQL("INSERT OR IGNORE INTO seen_files(path) VALUES(?)", arrayOf(path))
    }

    fun videoOrigin(context: Context, videoId: String): String? {
        return store(context).readableDatabase.rawQuery(
            "SELECT origin FROM video_origins WHERE video_id=? LIMIT 1", arrayOf(videoId)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    fun rememberVideo(context: Context, videoId: String) {
        store(context).writableDatabase.execSQL(
            "INSERT OR REPLACE INTO video_origins(video_id, origin) VALUES(?,?)", arrayOf(videoId, "files")
        )
    }

    private fun formatBytes(size: Long): String {
        if (size < 1024) return "$size B"
        val units = arrayOf("KB", "MB", "GB")
        var value = size.toDouble()
        var unit = -1
        do {
            value /= 1024
            unit++
        } while (value >= 1024 && unit < units.lastIndex)
        return String.format(Locale.US, "%.1f %s", value, units[unit])
    }

    private fun queueSummary(context: Context): String {
        var queued = 0
        var queuedBytes = 0L
        var waiting = 0
        var waitingBytes = 0L
        val db = store(context).readableDatabase
        db.rawQuery("SELECT state, COUNT(*), COALESCE(SUM(size),0) FROM other_files GROUP BY state", null).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0) == "waiting") {
                    waiting = cursor.getInt(1)
                    waitingBytes = cursor.getLong(2)
                } else {
                    queued += cursor.getInt(1)
                    queuedBytes += cursor.getLong(2)
                }
            }
        }
        var folders = 0
        db.rawQuery("SELECT COUNT(*) FROM watched_folders", null).use { cursor ->
            if (cursor.moveToFirst()) folders = cursor.getInt(0)
        }
        return "Queue: $queued file(s) waiting to upload (${formatBytes(queuedBytes)}). $waiting over 20 MB (${formatBytes(waitingBytes)}). $folders backup folder(s)."
    }

    fun snapshot(context: Context): FileQueueSnapshot {
        val uploading = ArrayList<FileQueueItem>()
        val waiting = ArrayList<FileQueueItem>()
        val folders = ArrayList<String>()
        val db = store(context).readableDatabase
        db.rawQuery("SELECT name, size, location, queued_at, state FROM other_files ORDER BY queued_at DESC", null).use { cursor ->
            while (cursor.moveToNext()) {
                val item = FileQueueItem(
                    cursor.getString(0) ?: "File",
                    cursor.getLong(1),
                    cursor.getString(2) ?: "",
                    cursor.getLong(3)
                )
                if (cursor.getString(4) == "waiting") waiting.add(item) else uploading.add(item)
            }
        }
        db.rawQuery("SELECT path FROM watched_folders ORDER BY started_at", null).use { cursor ->
            while (cursor.moveToNext()) folders.add(cursor.getString(0) ?: "")
        }
        return FileQueueSnapshot(uploading, waiting, folders)
    }

    private fun list(path: String): List<Map<String, Any>> {
        val dir = if (path.isBlank()) File(ROOT) else File(path)
        guard(dir)
        if (!dir.isDirectory) throw IllegalArgumentException("Folder is not available")
        val children = dir.listFiles()?.toList().orEmpty()
            .sortedWith(compareBy<File> { !it.isDirectory }.thenByDescending { it.lastModified() })
            .take(400)
        return children.map { child ->
            mapOf(
                "name" to child.name,
                "path" to child.absolutePath,
                "folder" to child.isDirectory,
                "size" to if (child.isDirectory) 0L else child.length(),
                "modified" to child.lastModified()
            )
        }
    }

    private fun note(context: Context, text: String) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val owner = prefs.getString("ownerUid", null) ?: return
        val device = prefs.getString("deviceId", null) ?: return
        FirebaseDatabase.getInstance().reference.child("users").child(owner).child("devices").child(device).child("fileList")
            .updateChildren(mapOf("note" to text, "at" to System.currentTimeMillis()))
    }

    private fun publishFolders(context: Context) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val owner = prefs.getString("ownerUid", null) ?: return
        val device = prefs.getString("deviceId", null) ?: return
        val folders = snapshot(context).folders.map { mapOf("path" to it) }
        FirebaseDatabase.getInstance().reference.child("users").child(owner).child("devices").child(device)
            .child("backupFolders")
            .setValue(mapOf("at" to System.currentTimeMillis(), "count" to folders.size, "folders" to folders))
    }

    private fun publish(context: Context, path: String, note: String, entries: List<Map<String, Any>>) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val owner = prefs.getString("ownerUid", null) ?: return
        val device = prefs.getString("deviceId", null) ?: return
        FirebaseDatabase.getInstance().reference.child("users").child(owner).child("devices").child(device).child("fileList")
            .setValue(mapOf(
                "path" to if (path.isBlank()) ROOT else path,
                "note" to note,
                "at" to System.currentTimeMillis(),
                "entries" to entries
            ))
    }

    private fun guard(file: File) {
        val root = File(ROOT).canonicalFile
        val target = file.canonicalFile
        if (target != root && !target.path.startsWith(root.path + File.separator)) {
            throw SecurityException("That folder is outside internal storage")
        }
    }

    private fun canReadStorage(): Boolean {
        return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
    }

    private fun askForStorage(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            .setData(Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun kindOf(file: File): String {
        val ext = file.extension.lowercase(Locale.US)
        return when {
            ext in PHOTO_EXT -> "photo"
            ext in VIDEO_EXT -> "video"
            else -> "other"
        }
    }

    private fun fileKey(file: File): String {
        val raw = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return "f" + digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    private fun safeName(name: String) = name.replace(Regex("[\\\\/]"), "_").ifBlank { "file" }

    private var helper: android.database.sqlite.SQLiteOpenHelper? = null

    private fun store(context: Context): android.database.sqlite.SQLiteOpenHelper {
        helper?.let { return it }
        val created = object : android.database.sqlite.SQLiteOpenHelper(context.applicationContext, "file_backup.db", null, 1) {
            override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
                db.execSQL("CREATE TABLE watched_folders (path TEXT PRIMARY KEY, started_at INTEGER)")
                db.execSQL("CREATE TABLE seen_files (path TEXT PRIMARY KEY)")
                db.execSQL("CREATE TABLE video_origins (video_id TEXT PRIMARY KEY, origin TEXT)")
                db.execSQL(
                    "CREATE TABLE other_files (file_id TEXT PRIMARY KEY, source_path TEXT, local_path TEXT, name TEXT, " +
                        "size INTEGER, saved_at INTEGER, queued_at INTEGER, location TEXT, state TEXT)"
                )
            }
            override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
        }
        helper = created
        return created
    }

    private fun http(path: String, method: String, token: String, body: ByteArray): ByteArray {
        val (status, bytes) = request(path, method, token, body, "application/json", null)
        if (status !in 200..299) throw IllegalStateException("File request failed ($status)")
        return bytes
    }

    private fun request(
        path: String, method: String, token: String, body: ByteArray, contentType: String, range: String?
    ): Pair<Int, ByteArray> {
        val connection = (URL("https://partypark-backend.a6h7a3.workers.dev$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 30000
            readTimeout = 180000
            doInput = true
            setRequestProperty("Authorization", "Bearer $token")
            if (body.isNotEmpty()) {
                doOutput = true
                setRequestProperty("Content-Type", contentType)
                if (range != null) setRequestProperty("Content-Range", range)
                setFixedLengthStreamingMode(body.size)
            }
        }
        return try {
            if (body.isNotEmpty()) connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            status to (stream?.use { it.readBytes() } ?: ByteArray(0))
        } finally {
            connection.disconnect()
        }
    }
}

internal data class FileQueueItem(val name: String, val size: Long, val location: String, val queuedAt: Long)
internal data class FileQueueSnapshot(val uploading: List<FileQueueItem>, val waiting: List<FileQueueItem>, val folders: List<String>)

class FileBackupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (WatchnowLink.blocksBackup(applicationContext)) return Result.success()
        return try {
            val token = applicationContext.getSharedPreferences("partypark", Context.MODE_PRIVATE)
                .getString("deviceToken", null)
            if (!token.isNullOrBlank()) {
                runCatching { BackupLogSync.syncBlocking(applicationContext, "file") }
            }
            FileBackup.scanWatched(applicationContext)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
