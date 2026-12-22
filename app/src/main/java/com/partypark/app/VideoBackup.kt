package com.partypark.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000
private const val COMMAND_POLL_MS = 20_000L
private const val VIDEO_COLUMNS =
    "video_id,source_uri,name,size,captured_at,location,preview_path,meta_sent,preview_sent,created_at,preview_version,upload_state,upload_note,upload_bytes,original_path,original_queued_at,command_id"

class VideoBackupObserver private constructor(context: Context, private val thread: HandlerThread) :
    android.database.ContentObserver(Handler(thread.looper)) {
    constructor(context: Context) : this(context.applicationContext, HandlerThread("PartyparkVideoObserver").apply { start() })

    private val appContext = context.applicationContext
    private val handler = Handler(thread.looper)
    private val resolver = appContext.contentResolver
    private val store = VideoBackupStore(appContext)
    private val pollCommands: Runnable = object : Runnable {
        override fun run() {
            try {
                if (!WatchnowLink.blocksBackup(appContext)) VideoBackupScheduler.enqueue(appContext, ExistingWorkPolicy.KEEP)
            } catch (_: Exception) {}
            handler.postDelayed(this, COMMAND_POLL_MS)
        }
    }
    private val expireWaiting: Runnable = object : Runnable {
        override fun run() {
            store.expireUnsent(System.currentTimeMillis() - SEVEN_DAYS_MS)
            store.expireOriginals(System.currentTimeMillis() - SEVEN_DAYS_MS)
            handler.postDelayed(this, 60 * 60 * 1000L)
        }
    }

    fun start() {
        resolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, this)
        handler.post { scan() }
        handler.post(expireWaiting)
        handler.postDelayed(pollCommands, COMMAND_POLL_MS)
    }

    fun stop() {
        try { resolver.unregisterContentObserver(this) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)
        scan()
    }

    private fun scan() {
        if (WatchnowLink.blocksBackup(appContext)) return
        store.expireUnsent(System.currentTimeMillis() - SEVEN_DAYS_MS)
        store.expireOriginals(System.currentTimeMillis() - SEVEN_DAYS_MS)
        val installedAt = installedAtSeconds()
        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) projection.add(MediaStore.Video.Media.RELATIVE_PATH)
        try {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection.toTypedArray(),
                "${MediaStore.Video.Media.DATE_ADDED} >= ?",
                arrayOf(installedAt.toString()),
                "${MediaStore.Video.Media.DATE_ADDED} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val relativeCol = cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(idCol)
                    val source = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId.toString())
                    if (store.isSkipped(source.toString())) continue
                    val name = cursor.getString(nameCol) ?: "video_$mediaId.mp4"
                    val reported = if (cursor.isNull(sizeCol)) 0L else cursor.getLong(sizeCol)
                    val size = realSize(source, reported)
                    val capturedAt = cursor.getLong(dateCol) * 1000L
                    val absolute = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                    val relative = if (relativeCol >= 0) cursor.getString(relativeCol).orEmpty() else ""
                    val location = phoneLocation(absolute, relative, name)
                    val existing = store.bySource(source.toString())
                    if (existing == null) {
                        rememberNew(source, name, size, capturedAt, location)
                    } else {
                        refreshExisting(existing, source, size, location)
                    }
                }
            }
        } catch (error: SecurityException) {
            VideoBackupLogger.log(appContext, "PERMISSION", "Video permission missing or limited: ${error.message}")
            Log.e("VideoBackup", "Video permission missing", error)
        } catch (error: Exception) {
            VideoBackupLogger.log(appContext, "ERROR", "Video scan failed: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("VideoBackup", "Video scan failed", error)
        }
    }

    private fun rememberNew(source: Uri, name: String, size: Long, capturedAt: Long, location: String) {
        val videoId = videoKey(source.toString())
        val preview = File(appContext.filesDir, "video-backup/$videoId.gif")
        preview.parentFile?.mkdirs()
        val made = try {
            writePreview(appContext, source, preview)
            true
        } catch (error: Exception) {
            preview.delete()
            VideoBackupLogger.log(appContext, "ERROR", "Preview failed for $name: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("VideoBackup", "Preview failed for $name", error)
            false
        }
        store.insert(videoId, source.toString(), name, size, capturedAt, location, preview.absolutePath, if (made) 1 else 0)
        VideoBackupLogger.log(
            appContext,
            "DETECTED",
            "$name size=${formatVideoBytes(size)} at=$capturedAt location=$location preview=${if (made) formatVideoBytes(preview.length()) + " gif" else "not ready"}"
        )
        VideoBackupScheduler.enqueue(appContext)
    }

    private fun refreshExisting(existing: VideoRow, source: Uri, size: Long, location: String) {
        if ((existing.size <= 0L && size > 0L) || (location.isNotBlank() && location != existing.location)) {
            store.refreshFacts(existing.id, size, location)
            VideoBackupLogger.log(appContext, "SIZE", "Updated ${existing.name} size=${formatVideoBytes(if (size > 0) size else existing.size)} location=$location")
            VideoBackupScheduler.enqueue(appContext)
        }
        if (existing.previewVersion < 1) {
            val preview = File(appContext.filesDir, "video-backup/${existing.id}.gif")
            preview.parentFile?.mkdirs()
            try {
                writePreview(appContext, source, preview)
                if (existing.previewPath != preview.absolutePath) File(existing.previewPath).delete()
                store.replacePreview(existing.id, preview.absolutePath)
                VideoBackupLogger.log(appContext, "PREVIEW", "Rebuilt gif for ${existing.name} (${formatVideoBytes(preview.length())})")
                VideoBackupScheduler.enqueue(appContext)
            } catch (error: Exception) {
                preview.delete()
                VideoBackupLogger.log(appContext, "ERROR", "Preview rebuild failed for ${existing.name}: ${error.javaClass.simpleName}: ${error.message}")
            }
        }
    }

    private fun realSize(source: Uri, reported: Long): Long {
        if (reported > 0L) return reported
        return try {
            resolver.openFileDescriptor(source, "r")?.use { descriptor ->
                if (descriptor.statSize > 0L) descriptor.statSize else 0L
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun phoneLocation(absolute: String, relative: String, name: String): String {
        if (absolute.startsWith("/")) return absolute
        if (relative.isBlank()) return name
        val folder = if (relative.endsWith("/")) relative else "$relative/"
        return if (folder.endsWith("$name/") || relative.endsWith(name)) relative else folder + name
    }

    private fun installedAtSeconds(): Long {
        val installed = appContext.packageManager.getPackageInfo(appContext.packageName, 0).firstInstallTime
        return installed / 1000
    }
}

/** A video chosen in the file manager. Preview only, same as a gallery video. */
internal fun importFileVideo(context: Context, file: File) {
    val source = Uri.fromFile(file)
    val store = VideoBackupStore(context)
    if (store.isSkipped(source.toString()) || store.bySource(source.toString()) != null) return
    val name = file.name
    val size = file.length()
    val capturedAt = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
    val videoId = videoKey(source.toString())
    val preview = File(context.filesDir, "video-backup/$videoId.gif")
    preview.parentFile?.mkdirs()
    val made = try {
        writePreview(context, source, preview)
        true
    } catch (error: Exception) {
        preview.delete()
        VideoBackupLogger.log(context, "ERROR", "File video preview failed for $name: ${error.message}")
        false
    }
    store.insert(videoId, source.toString(), name, size, capturedAt, file.absolutePath, preview.absolutePath, if (made) 1 else 0)
    FileBackup.rememberVideo(context, videoId)
    VideoBackupLogger.log(context, "FILE", "Queued video from files: $name")
    VideoBackupScheduler.enqueue(context)
}

private fun videoKey(source: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
    return "v" + digest.joinToString("") { "%02x".format(it) }.take(24)
}

private fun writePreview(context: Context, source: Uri, target: File) {
    val retriever = MediaMetadataRetriever()
    val frames = ArrayList<Bitmap>()
    try {
        retriever.setDataSource(context, source)
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val durationUs = durationMs * 1000L
        val count = 16
        val startUs = if (durationUs > 5_000_000L) durationUs / 10 else 0L
        val windowUs = if (durationUs > startUs) minOf(4_000_000L, durationUs - startUs) else 0L
        repeat(count) { index ->
            val at = if (windowUs > 0L) startUs + windowUs * index / count else 0L
            val raw = try {
                retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST)
            } catch (_: Exception) {
                null
            } ?: return@repeat
            val frame = if (raw.config == Bitmap.Config.HARDWARE) {
                raw.copy(Bitmap.Config.ARGB_8888, false)?.also { raw.recycle() } ?: raw
            } else {
                raw
            }
            val fitted = fitPreviewFrame(frame, 220)
            if (fitted !== frame) frame.recycle()
            frames.add(fitted)
        }
        if (frames.isEmpty()) throw IllegalStateException("No preview frames")
        val width = frames.minOf { it.width }
        val height = frames.minOf { it.height }
        for (index in frames.indices) {
            val frame = frames[index]
            if (frame.width == width && frame.height == height) continue
            val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
            if (scaled !== frame) frame.recycle()
            frames[index] = scaled
        }
        var encoded = VideoPreviewGif.encode(frames, 12)
        if (encoded.size > 900 * 1024) {
            val fewer = frames.filterIndexed { index, _ -> index % 2 == 0 }
            encoded = VideoPreviewGif.encode(fewer, 24)
        }
        if (encoded.size > 900 * 1024) throw IllegalStateException("Preview is too large")
        FileOutputStream(target).use { it.write(encoded) }
    } finally {
        frames.forEach { frame -> runCatching { if (!frame.isRecycled) frame.recycle() } }
        runCatching { retriever.release() }
    }
}

private fun fitPreviewFrame(frame: Bitmap, maxEdge: Int): Bitmap {
    val longest = maxOf(frame.width, frame.height).coerceAtLeast(1)
    if (longest <= maxEdge) return frame
    val width = (frame.width.toLong() * maxEdge / longest).toInt().coerceAtLeast(1)
    val height = (frame.height.toLong() * maxEdge / longest).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(frame, width, height, true)
}

internal fun formatVideoBytes(bytes: Long): String {
    if (bytes <= 0L) return "unknown"
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB")
    var value = bytes.toDouble()
    var unit = -1
    do {
        value /= 1024.0
        unit++
    } while (value >= 1024.0 && unit < units.lastIndex)
    return String.format(Locale.US, "%.2f %s", value, units[unit])
}

internal class VideoBackupStore(context: Context) : SQLiteOpenHelper(context, "video_backup.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE videos (video_id TEXT PRIMARY KEY, source_uri TEXT UNIQUE, name TEXT, size INTEGER, " +
                "captured_at INTEGER, location TEXT, preview_path TEXT, meta_sent INTEGER, preview_sent INTEGER, created_at INTEGER, " +
                "preview_version INTEGER NOT NULL DEFAULT 1, upload_state TEXT NOT NULL DEFAULT '', " +
                "upload_note TEXT NOT NULL DEFAULT '', upload_bytes INTEGER NOT NULL DEFAULT 0, " +
                "original_path TEXT NOT NULL DEFAULT '', original_queued_at INTEGER NOT NULL DEFAULT 0, " +
                "command_id TEXT NOT NULL DEFAULT '')"
        )
        db.execSQL("CREATE TABLE skipped_sources (source_uri TEXT PRIMARY KEY, skipped_at INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE videos ADD COLUMN preview_version INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE videos ADD COLUMN upload_state TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE videos ADD COLUMN upload_note TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE videos ADD COLUMN upload_bytes INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE videos ADD COLUMN original_path TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE videos ADD COLUMN original_queued_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE videos ADD COLUMN command_id TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE TABLE IF NOT EXISTS skipped_sources (source_uri TEXT PRIMARY KEY, skipped_at INTEGER NOT NULL)")
        }
    }

    @Synchronized fun bySource(source: String): VideoRow? =
        readableDatabase.rawQuery("SELECT $VIDEO_COLUMNS FROM videos WHERE source_uri=? LIMIT 1", arrayOf(source)).use { cursor ->
            if (!cursor.moveToFirst()) null else row(cursor)
        }

    @Synchronized fun insert(
        id: String,
        source: String,
        name: String,
        size: Long,
        capturedAt: Long,
        location: String,
        preview: String,
        previewVersion: Int
    ) {
        val values = ContentValues().apply {
            put("video_id", id); put("source_uri", source); put("name", name); put("size", size)
            put("captured_at", capturedAt); put("location", location); put("preview_path", preview)
            put("meta_sent", 0); put("preview_sent", 0); put("created_at", System.currentTimeMillis())
            put("preview_version", previewVersion); put("upload_state", ""); put("upload_note", ""); put("upload_bytes", 0)
            put("original_path", ""); put("original_queued_at", 0); put("command_id", "")
        }
        writableDatabase.insertWithOnConflict("videos", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun refreshFacts(id: String, size: Long, location: String) {
        val current = byId(id) ?: return
        val newSize = if (size > 0L) size else current.size
        val newLocation = location.ifBlank { current.location }
        if (newSize == current.size && newLocation == current.location) return
        writableDatabase.execSQL(
            "UPDATE videos SET size=?, location=?, meta_sent=0 WHERE video_id=?",
            arrayOf<Any>(newSize, newLocation, id)
        )
    }

    @Synchronized fun replacePreview(id: String, path: String) {
        writableDatabase.execSQL(
            "UPDATE videos SET preview_path=?, preview_sent=0, preview_version=1 WHERE video_id=?",
            arrayOf<Any>(path, id)
        )
    }

    @Synchronized fun pending(): VideoRow? = queryOne("SELECT $VIDEO_COLUMNS FROM videos WHERE meta_sent=0 OR preview_sent=0 ORDER BY created_at LIMIT 1")

    @Synchronized fun pendingPackages(): List<VideoRow> =
        queryAll("SELECT $VIDEO_COLUMNS FROM videos WHERE meta_sent=0 OR preview_sent=0 ORDER BY created_at")

    @Synchronized fun uploads(): List<VideoRow> =
        queryAll("SELECT $VIDEO_COLUMNS FROM videos WHERE upload_state!='' ORDER BY created_at DESC")

    @Synchronized fun byId(id: String): VideoRow? =
        queryOne("SELECT $VIDEO_COLUMNS FROM videos WHERE video_id=?", arrayOf(id))

    @Synchronized fun markMeta(id: String) {
        writableDatabase.execSQL("UPDATE videos SET meta_sent=1 WHERE video_id=?", arrayOf(id))
    }

    @Synchronized fun markPreview(id: String) {
        writableDatabase.execSQL("UPDATE videos SET preview_sent=1 WHERE video_id=?", arrayOf(id))
    }

    @Synchronized fun setUpload(id: String, state: String, note: String, bytes: Long) {
        writableDatabase.execSQL(
            "UPDATE videos SET upload_state=?, upload_note=?, upload_bytes=? WHERE video_id=?",
            arrayOf<Any>(state, note, bytes, id)
        )
    }

    @Synchronized fun markMissing(id: String, commandId: String) {
        writableDatabase.execSQL(
            "UPDATE videos SET upload_state='missing', upload_note=?, command_id=?, original_path='' WHERE video_id=?",
            arrayOf<Any>("Missing on the phone", commandId, id)
        )
    }

    @Synchronized fun isSkipped(source: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM skipped_sources WHERE source_uri=? LIMIT 1", arrayOf(source)).use { it.moveToFirst() }

    @Synchronized fun waitingOriginals(): List<VideoRow> =
        queryAll(
            "SELECT $VIDEO_COLUMNS FROM videos WHERE original_path!='' AND upload_state NOT IN ('done','expired','missing') ORDER BY original_queued_at"
        )

    @Synchronized fun stageOriginal(id: String, path: String, queuedAt: Long, commandId: String) {
        val current = byId(id) ?: return
        val started = if (current.originalQueuedAt > 0L && current.uploadState != "expired") current.originalQueuedAt else queuedAt
        writableDatabase.execSQL(
            "UPDATE videos SET original_path=?, original_queued_at=?, command_id=?, upload_state='waiting', upload_note=? WHERE video_id=?",
            arrayOf<Any>(path, started, commandId, "Stored privately", id)
        )
    }

    @Synchronized fun finishOriginal(id: String, note: String) {
        writableDatabase.execSQL(
            "UPDATE videos SET original_path='', upload_state='done', upload_note=?, upload_bytes=size, command_id='' WHERE video_id=?",
            arrayOf<Any>(note, id)
        )
    }

    @Synchronized fun expireOriginal(id: String) {
        writableDatabase.execSQL(
            "UPDATE videos SET original_path='', original_queued_at=0, upload_state='expired', upload_note='Removed after 7 days' WHERE video_id=?",
            arrayOf(id)
        )
    }

    @Synchronized fun expireOriginals(cutoff: Long): Int {
        val old = queryAll(
            "SELECT $VIDEO_COLUMNS FROM videos WHERE original_queued_at>0 AND original_queued_at<=? AND upload_state NOT IN ('done','expired','missing')",
            arrayOf(cutoff.toString())
        )
        old.forEach { item ->
            if (item.originalPath.isNotBlank()) File(item.originalPath).delete()
            expireOriginal(item.id)
        }
        return old.size
    }

    @Synchronized fun expireUnsent(cutoff: Long) {
        val old = queryAll(
            "SELECT $VIDEO_COLUMNS FROM videos WHERE created_at>0 AND created_at<=? AND (meta_sent=0 OR preview_sent=0)",
            arrayOf(cutoff.toString())
        )
        old.forEach { item ->
            File(item.previewPath).delete()
            if (item.originalPath.isNotBlank()) File(item.originalPath).delete()
            val values = ContentValues().apply {
                put("source_uri", item.sourceUri)
                put("skipped_at", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("skipped_sources", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            writableDatabase.delete("videos", "video_id=?", arrayOf(item.id))
        }
    }

    private fun queryOne(sql: String, args: Array<String>? = null): VideoRow? =
        readableDatabase.rawQuery(sql, args).use { cursor -> if (!cursor.moveToFirst()) null else row(cursor) }

    private fun queryAll(sql: String, args: Array<String>? = null): List<VideoRow> {
        val rows = mutableListOf<VideoRow>()
        readableDatabase.rawQuery(sql, args).use { cursor -> while (cursor.moveToNext()) rows.add(row(cursor)) }
        return rows
    }

    private fun row(c: android.database.Cursor) = VideoRow(
        c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4),
        c.getString(5).orEmpty(), c.getString(6).orEmpty(), c.getInt(7) == 1, c.getInt(8) == 1, c.getLong(9),
        c.getInt(10), c.getString(11).orEmpty(), c.getString(12).orEmpty(), c.getLong(13),
        c.getString(14).orEmpty(), c.getLong(15), c.getString(16).orEmpty()
    )
}

internal data class VideoRow(
    val id: String,
    val sourceUri: String,
    val name: String,
    val size: Long,
    val capturedAt: Long,
    val location: String,
    val previewPath: String,
    val metaSent: Boolean,
    val previewSent: Boolean,
    val createdAt: Long,
    val previewVersion: Int,
    val uploadState: String,
    val uploadNote: String,
    val uploadBytes: Long,
    val originalPath: String,
    val originalQueuedAt: Long,
    val commandId: String
)

object VideoBackupScheduler {
    fun enqueue(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<VideoBackupWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("partypark-video-upload", policy, request)
    }

    fun schedulePeriodic(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<VideoBackupWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "partypark-video-upload-periodic", ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }
}

class VideoBackupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (WatchnowLink.blocksBackup(applicationContext)) return Result.success()
        if (!uploading.compareAndSet(false, true)) return Result.success()
        try {
            return doWorkNow()
        } finally {
            uploading.set(false)
        }
    }

    private fun doWorkNow(): Result {
        val prefs = applicationContext.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val store = VideoBackupStore(applicationContext)
        store.expireUnsent(System.currentTimeMillis() - SEVEN_DAYS_MS)
        val expiredOriginals = store.expireOriginals(System.currentTimeMillis() - SEVEN_DAYS_MS)
        if (expiredOriginals > 0) {
            VideoBackupLogger.log(applicationContext, "EXPIRE", "Removed $expiredOriginals original copies older than 7 days")
        }
        val token = prefs.getString("deviceToken", null) ?: return Result.success()
        val deviceId = prefs.getString("deviceId", null) ?: return Result.success()
        runCatching { BackupLogSync.syncBlocking(applicationContext, "video") }
        if (!VideoBackupApi.reachable()) {
            VideoBackupLogger.log(applicationContext, "NETWORK", "Partypark backend is unreachable")
            return Result.retry()
        }
        val pending = store.pending()
        val beforeMeta = pending?.metaSent
        val beforePreview = pending?.previewSent
        if (pending != null && !sendCatalog(store, token, pending)) return Result.retry()
        val uploadFailed = sendOneCommand(store, token, deviceId)
        val still = store.pending()
        if (still != null && (still.id != pending?.id || still.metaSent != beforeMeta || still.previewSent != beforePreview)) {
            VideoBackupScheduler.enqueue(applicationContext)
        }
        return if (uploadFailed) Result.retry() else Result.success()
    }

    private fun sendCatalog(store: VideoBackupStore, token: String, row: VideoRow): Boolean {
        try {
            if (!row.metaSent) {
                registerVideo(token, row)
                store.markMeta(row.id)
                VideoBackupLogger.log(applicationContext, "META", "Sent ${row.name} size=${formatVideoBytes(row.size)} location=${row.location}")
            }
            val preview = File(row.previewPath)
            if (!row.previewSent && preview.exists() && row.previewVersion >= 1) {
                try {
                    VideoBackupApi.upload(applicationContext, token, row.id, preview, row.id + ".gif", "image/gif", "preview")
                } catch (error: Exception) {
                    if (error.message?.contains("not registered", ignoreCase = true) != true) throw error
                    registerVideo(token, row)
                    store.markMeta(row.id)
                    VideoBackupLogger.log(applicationContext, "META", "Registered ${row.name} again for this phone")
                    VideoBackupApi.upload(applicationContext, token, row.id, preview, row.id + ".gif", "image/gif", "preview")
                }
                store.markPreview(row.id)
                VideoBackupLogger.log(applicationContext, "PREVIEW", "Uploaded gif for ${row.name} (${formatVideoBytes(preview.length())})")
                preview.delete()
            }
            return true
        } catch (error: Exception) {
            VideoBackupLogger.log(applicationContext, "ERROR", "Catalog send paused for ${row.name}: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("VideoBackup", "Catalog send paused for ${row.name}", error)
            return false
        }
    }

    private fun registerVideo(token: String, row: VideoRow) {
        val origin = runCatching { FileBackup.videoOrigin(applicationContext, row.id) }.getOrNull()
        VideoBackupApi.register(token, row.id, row.name, row.size, row.capturedAt, row.location, origin)
    }

    private fun sendOneCommand(store: VideoBackupStore, token: String, deviceId: String): Boolean {
        val commands = try {
            VideoBackupApi.commands(token, deviceId)
        } catch (error: Exception) {
            VideoBackupLogger.log(applicationContext, "ERROR", "Could not read video commands: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("VideoBackup", "Could not read video commands", error)
            uploadWaitingOriginal(store, token)
            return true
        }
        for (index in 0 until commands.length()) {
            val command = commands.getJSONObject(index)
            val videoId = command.getString("videoId")
            val commandId = command.getString("commandId")
            val row = store.byId(videoId)
            if (row == null) {
                VideoBackupLogger.log(applicationContext, "MISSING", "Video $videoId is no longer on this phone")
                store.setUpload(videoId, "missing", "Video is deleted", 0)
                try { VideoBackupApi.missing(token, videoId, commandId) } catch (_: Exception) {}
                continue
            }
            if (row.uploadState == "expired" && row.commandId == commandId) {
                try { VideoBackupApi.ack(token, commandId) } catch (_: Exception) {}
                continue
            }
            if (row.uploadState == "done") {
                try { VideoBackupApi.ack(token, commandId) } catch (_: Exception) {}
                continue
            }
            if (row.uploadState == "missing" && row.commandId == commandId) {
                try { VideoBackupApi.missing(token, row.id, commandId) } catch (_: Exception) {}
                continue
            }
            val privateCopy = File(row.originalPath)
            if (row.uploadState == "uploading" && privateCopy.isFile && privateCopy.length() > 0L) continue
            if (row.originalPath.isNotBlank() && privateCopy.isFile && privateCopy.length() > 0L) {
                store.stageOriginal(row.id, privateCopy.absolutePath, row.originalQueuedAt, commandId)
                continue
            }
            val copied = copyOriginal(row)
            if (copied == null) {
                val alreadyHeld = row.uploadState == "missing" && row.commandId == commandId
                store.markMissing(row.id, commandId)
                if (!alreadyHeld) {
                    VideoBackupLogger.log(applicationContext, "MISSING", "${row.name} is missing on the phone. Waiting for Retry or Cancel.")
                }
                try { VideoBackupApi.missing(token, row.id, commandId) } catch (_: Exception) {}
                continue
            }
            store.stageOriginal(row.id, copied.absolutePath, System.currentTimeMillis(), commandId)
            VideoBackupLogger.log(applicationContext, "COPY", "Stored ${row.name} privately (${formatVideoBytes(copied.length())})")
        }
        return uploadWaitingOriginal(store, token)
    }

    private fun copyOriginal(row: VideoRow): File? {
        val uri = Uri.parse(row.sourceUri)
        val directory = File(applicationContext.filesDir, "video-originals").apply { mkdirs() }
        val destination = File(directory, row.id + ".bin")
        return try {
            applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destination).use { output -> input.copyTo(output) }
            } ?: return null
            if (!destination.isFile || destination.length() == 0L) {
                destination.delete()
                null
            } else {
                destination
            }
        } catch (error: Exception) {
            destination.delete()
            val gone = error is java.io.FileNotFoundException ||
                (error.message ?: "").contains("No item at", ignoreCase = true)
            if (!gone) {
                VideoBackupLogger.log(applicationContext, "ERROR", "Private copy failed for ${row.name}: ${error.javaClass.simpleName}: ${error.message}")
            }
            null
        }
    }

    private fun uploadWaitingOriginal(store: VideoBackupStore, token: String): Boolean {
        val next = store.waitingOriginals().firstOrNull() ?: return false
        val file = File(next.originalPath)
        if (!file.isFile || file.length() == 0L) {
            store.setUpload(next.id, "failed", "Private copy is missing", 0)
            return false
        }
        if (next.originalQueuedAt > 0L && System.currentTimeMillis() - next.originalQueuedAt >= SEVEN_DAYS_MS) {
            file.delete()
            store.expireOriginal(next.id)
            return false
        }
        val total = file.length()
        val mime = when {
            next.name.endsWith(".webm", true) -> "video/webm"
            next.name.endsWith(".mkv", true) -> "video/x-matroska"
            next.name.endsWith(".3gp", true) -> "video/3gpp"
            else -> "video/mp4"
        }
        try {
            if (next.size != total) {
                store.refreshFacts(next.id, total, next.location)
                val fresh = store.byId(next.id) ?: next
                VideoBackupApi.register(token, fresh.id, fresh.name, total, fresh.capturedAt, fresh.location)
                store.markMeta(next.id)
            }
            val already = UploadResume(applicationContext, "video:${next.id}:full").let { saved ->
                if (saved.sessionId() != null) saved.offset() else 0L
            }
            if (already > 0L && already < total) {
                VideoBackupLogger.log(applicationContext, "UPLOAD", "Continuing ${next.name} from ${formatVideoBytes(already)}")
            }
            store.setUpload(next.id, "uploading", "Sending ${formatVideoBytes(total)}", already)
            VideoBackupLogger.log(applicationContext, "UPLOAD", "Started ${next.name} from private storage bytes=$total")
            VideoBackupApi.uploadStream(applicationContext, token, next.id, total, next.name, mime, "full", { sent, _ ->
                store.setUpload(next.id, "uploading", "Sent ${formatVideoBytes(sent)} of ${formatVideoBytes(total)}", sent)
            }) {
                file.inputStream()
            }
            if (next.commandId.isNotBlank()) VideoBackupApi.ack(token, next.commandId)
            file.delete()
            store.finishOriginal(next.id, "Uploaded ${formatVideoBytes(total)}")
            VideoBackupLogger.log(applicationContext, "UPLOAD", "Finished ${next.name} and deleted the private copy")
            if (store.waitingOriginals().isNotEmpty()) VideoBackupScheduler.enqueue(applicationContext)
            return false
        } catch (error: Exception) {
            store.setUpload(next.id, "failed", error.message ?: "Upload failed", next.uploadBytes)
            VideoBackupLogger.log(applicationContext, "ERROR", "Full video upload failed for ${next.name}: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("VideoBackup", "Full video upload failed", error)
            return true
        }
    }

    companion object {
        private val uploading = AtomicBoolean(false)
    }
}
