package com.partypark.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000

class VideoBackupObserver private constructor(context: Context, private val thread: HandlerThread) :
    android.database.ContentObserver(Handler(thread.looper)) {
    constructor(context: Context) : this(context.applicationContext, HandlerThread("PartyparkVideoObserver").apply { start() })

    private val appContext = context.applicationContext
    private val handler = Handler(thread.looper)
    private val resolver = appContext.contentResolver
    private val store = VideoBackupStore(appContext)

    fun start() {
        resolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, this)
        handler.post { scan() }
    }

    fun stop() {
        try { resolver.unregisterContentObserver(this) } catch (_: Exception) {}
        thread.quitSafely()
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)
        scan()
    }

    private fun scan() {
        store.expireUnsent(System.currentTimeMillis() - SEVEN_DAYS_MS)
        val installedAt = installedAtSeconds()
        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) projection.add(MediaStore.Video.Media.RELATIVE_PATH)
        else projection.add(MediaStore.Video.Media.DATA)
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
                val placeCol = cursor.getColumnIndex(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Video.Media.RELATIVE_PATH else MediaStore.Video.Media.DATA)
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(idCol)
                    val source = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId.toString())
                    if (store.contains(source.toString())) continue
                    val name = cursor.getString(nameCol) ?: "video_$mediaId.mp4"
                    val size = cursor.getLong(sizeCol)
                    val capturedAt = cursor.getLong(dateCol) * 1000L
                    val place = if (placeCol >= 0) cursor.getString(placeCol).orEmpty() else ""
                    val location = if (place.endsWith(name) || place.isBlank()) place.ifBlank { name } else place + name
                    val videoId = videoKey(source.toString())
                    val preview = File(appContext.filesDir, "video-backup/$videoId.jpg")
                    preview.parentFile?.mkdirs()
                    try {
                        writePreview(appContext, source, preview)
                        store.insert(videoId, source.toString(), name, size, capturedAt, location, preview.absolutePath)
                        VideoBackupScheduler.enqueue(appContext)
                    } catch (error: Exception) {
                        preview.delete()
                        Log.e("VideoBackup", "Preview failed for $name", error)
                    }
                }
            }
        } catch (error: SecurityException) {
            Log.e("VideoBackup", "Video permission missing", error)
        } catch (error: Exception) {
            Log.e("VideoBackup", "Video scan failed", error)
        }
    }

    private fun installedAtSeconds(): Long {
        val installed = appContext.packageManager.getPackageInfo(appContext.packageName, 0).firstInstallTime
        return installed / 1000
    }
}

private fun videoKey(source: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
    return "v" + digest.joinToString("") { "%02x".format(it) }.take(24)
}

private fun writePreview(context: Context, source: Uri, target: File) {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, source)
        val durationUs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.times(1000L) ?: 0L
        val frames = ArrayList<Bitmap>()
        repeat(8) { index ->
            val at = if (durationUs > 0L) durationUs * index / 8 else 0L
            val frame = retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return@repeat
            val width = 160
            val height = (frame.height * width / frame.width.coerceAtLeast(1)).coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
            if (scaled !== frame) frame.recycle()
            frames.add(scaled)
        }
        if (frames.isEmpty()) throw IllegalStateException("No preview frames")
        val cellW = 160
        val cellH = frames.maxOf { it.height }
        val sheet = Bitmap.createBitmap(cellW * 4, cellH * 2, Bitmap.Config.RGB_565)
        val canvas = Canvas(sheet)
        canvas.drawColor(android.graphics.Color.BLACK)
        frames.forEachIndexed { index, frame ->
            canvas.drawBitmap(frame, (index % 4) * cellW.toFloat(), (index / 4) * cellH.toFloat(), null)
            frame.recycle()
        }
        var quality = 70
        var encoded: ByteArray
        do {
            val bytes = ByteArrayOutputStream()
            sheet.compress(Bitmap.CompressFormat.JPEG, quality, bytes)
            encoded = bytes.toByteArray()
            quality -= 10
        } while (encoded.size > 900 * 1024 && quality >= 30)
        sheet.recycle()
        if (encoded.size > 900 * 1024) throw IllegalStateException("Preview is too large")
        FileOutputStream(target).use { it.write(encoded) }
    } finally {
        try { retriever.release() } catch (_: Exception) {}
    }
}

internal class VideoBackupStore(context: Context) : SQLiteOpenHelper(context, "video_backup.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE videos (video_id TEXT PRIMARY KEY, source_uri TEXT UNIQUE, name TEXT, size INTEGER, " +
                "captured_at INTEGER, location TEXT, preview_path TEXT, meta_sent INTEGER, preview_sent INTEGER, created_at INTEGER)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized fun contains(source: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM videos WHERE source_uri=? LIMIT 1", arrayOf(source)).use { it.moveToFirst() }

    @Synchronized fun insert(id: String, source: String, name: String, size: Long, capturedAt: Long, location: String, preview: String) {
        val values = ContentValues().apply {
            put("video_id", id); put("source_uri", source); put("name", name); put("size", size)
            put("captured_at", capturedAt); put("location", location); put("preview_path", preview)
            put("meta_sent", 0); put("preview_sent", 0); put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("videos", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun pending(): VideoRow? {
        readableDatabase.rawQuery(
            "SELECT video_id,source_uri,name,size,captured_at,location,preview_path,meta_sent,preview_sent,created_at FROM videos WHERE meta_sent=0 OR preview_sent=0 ORDER BY created_at LIMIT 1",
            null
        ).use { c ->
            if (!c.moveToFirst()) return null
            return row(c)
        }
    }

    @Synchronized fun byId(id: String): VideoRow? {
        readableDatabase.rawQuery(
            "SELECT video_id,source_uri,name,size,captured_at,location,preview_path,meta_sent,preview_sent,created_at FROM videos WHERE video_id=?",
            arrayOf(id)
        ).use { c -> if (!c.moveToFirst()) return null else return row(c) }
    }

    @Synchronized fun markMeta(id: String) {
        writableDatabase.execSQL("UPDATE videos SET meta_sent=1 WHERE video_id=?", arrayOf(id))
    }

    @Synchronized fun markPreview(id: String) {
        writableDatabase.execSQL("UPDATE videos SET preview_sent=1 WHERE video_id=?", arrayOf(id))
    }

    @Synchronized fun expireUnsent(cutoff: Long) {
        val old = mutableListOf<VideoRow>()
        readableDatabase.rawQuery(
            "SELECT video_id,source_uri,name,size,captured_at,location,preview_path,meta_sent,preview_sent,created_at FROM videos WHERE created_at<? AND (meta_sent=0 OR preview_sent=0)",
            arrayOf(cutoff.toString())
        ).use { c -> while (c.moveToNext()) old.add(row(c)) }
        old.forEach { row ->
            File(row.previewPath).delete()
            writableDatabase.delete("videos", "video_id=?", arrayOf(row.id))
        }
    }

    private fun row(c: android.database.Cursor) = VideoRow(
        c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4),
        c.getString(5), c.getString(6), c.getInt(7) == 1, c.getInt(8) == 1, c.getLong(9)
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
    val createdAt: Long
)

object VideoBackupScheduler {
    fun enqueue(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<VideoBackupWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork("partypark-video-upload", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun schedulePeriodic(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<VideoBackupWorker>(15, TimeUnit.MINUTES).setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "partypark-video-upload-periodic", ExistingPeriodicWorkPolicy.KEEP, request
        )
    }
}

class VideoBackupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val store = VideoBackupStore(applicationContext)
        store.expireUnsent(System.currentTimeMillis() - SEVEN_DAYS_MS)
        val token = prefs.getString("deviceToken", null) ?: return Result.success()
        val deviceId = prefs.getString("deviceId", null) ?: return Result.success()
        if (!VideoBackupApi.reachable()) return Result.success()
        val pending = store.pending()
        if (pending != null) sendCatalog(store, token, pending)
        sendOneCommand(store, token, deviceId)
        if (store.pending() != null) VideoBackupScheduler.enqueue(applicationContext)
        return Result.success()
    }

    private fun sendCatalog(store: VideoBackupStore, token: String, row: VideoRow) {
        try {
            if (!row.metaSent) {
                VideoBackupApi.register(token, row.id, row.name, row.size, row.capturedAt, row.location)
                store.markMeta(row.id)
            }
            val preview = File(row.previewPath)
            if (!row.previewSent && preview.exists()) {
                VideoBackupApi.upload(token, row.id, preview, row.id + ".jpg", "image/jpeg", "preview")
                store.markPreview(row.id)
                preview.delete()
            } else if (!preview.exists()) {
                store.markPreview(row.id)
            }
        } catch (error: Exception) {
            Log.e("VideoBackup", "Catalog send paused for ${row.name}", error)
        }
    }

    private fun sendOneCommand(store: VideoBackupStore, token: String, deviceId: String) {
        val commands = try { VideoBackupApi.commands(token, deviceId) } catch (error: Exception) {
            Log.e("VideoBackup", "Could not read video commands", error)
            return
        }
        if (commands.length() == 0) return
        val command = commands.getJSONObject(0)
        val videoId = command.getString("videoId")
        val commandId = command.getString("commandId")
        val row = store.byId(videoId)
        val uri = row?.sourceUri?.let { Uri.parse(it) }
        val descriptor = uri?.let {
            try { applicationContext.contentResolver.openAssetFileDescriptor(it, "r") } catch (_: Exception) { null }
        }
        if (row == null || descriptor == null) {
            try { VideoBackupApi.missing(token, videoId, commandId) } catch (_: Exception) {}
            return
        }
        try {
            val mime = when {
                row.name.endsWith(".webm", true) -> "video/webm"
                row.name.endsWith(".mkv", true) -> "video/x-matroska"
                row.name.endsWith(".3gp", true) -> "video/3gpp"
                else -> "video/mp4"
            }
            val total = if (descriptor.length > 0) descriptor.length else row.size
            VideoBackupApi.uploadStream(token, videoId, total, row.name, mime, "full") {
                descriptor.createInputStream()
            }
            VideoBackupApi.ack(token, commandId)
        } catch (error: Exception) {
            Log.e("VideoBackup", "Full video upload failed", error)
        } finally {
            try { descriptor.close() } catch (_: Exception) {}
        }
    }
}
