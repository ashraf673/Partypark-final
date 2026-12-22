package com.partypark.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.database.ContentObserver
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val PHOTO_PREFS = "partypark"
private const val PHOTO_BACKUP_ENABLED = "photoBackupEnabled"
private const val PHOTO_BACKUP_ENABLED_AT = "photoBackupEnabledAt"
private const val PHOTO_SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000

/**
 * Consent-gated observer. It starts from the explicit opt-in timestamp, so
 * enabling the feature never imports the phone's existing gallery.
 */
class PhotoBackupObserver private constructor(context: Context, private val observerThread: HandlerThread) : ContentObserver(Handler(observerThread.looper)) {
    constructor(context: Context) : this(context.applicationContext, HandlerThread("PartyparkPhotoObserver").apply { start() })

    private val appContext = context.applicationContext
    private val observerHandler = Handler(observerThread.looper)
    private val resolver = appContext.contentResolver
    private val store = PhotoBackupStore(appContext)
    private val expireWaiting: Runnable = object : Runnable {
        override fun run() {
            val removed = store.expireOlderThan(System.currentTimeMillis() - PHOTO_SEVEN_DAYS_MS)
            if (removed > 0) PhotoBackupLogger.log(appContext, "EXPIRE", "Removed $removed photo copies older than 7 days")
            observerHandler.postDelayed(this, 60 * 60 * 1000L)
        }
    }

    fun start() {
        val prefs = appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PHOTO_BACKUP_ENABLED, false)) return
        // Remove private original copies left by older app versions; only thumbnails remain in the new design.
        appContext.filesDir.resolve("photo-backup").listFiles()
            ?.filter { it.name.endsWith("_original.bin") || it.name.endsWith("_source.tmp") }
            ?.forEach { it.delete() }
        appContext.deleteDatabase("photo_backup_originals.db")
        resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, this)
        observerHandler.post(expireWaiting)
        observerHandler.post { scanNewImages() }
    }

    fun stop() {
        observerHandler.removeCallbacksAndMessages(null)
        try { resolver.unregisterContentObserver(this) } catch (_: Exception) {}
        observerThread.quitSafely()
    }

    fun scanNow() {
        if (WatchnowLink.blocksBackup(appContext)) return
        if (appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
                .getBoolean(PHOTO_BACKUP_ENABLED, false)) {
            observerHandler.post { scanNewImages() }
        }
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)
        if (WatchnowLink.blocksBackup(appContext)) return
        if (appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
                .getBoolean(PHOTO_BACKUP_ENABLED, false)) {
            scanNewImages()
        }
    }

    private fun scanNewImages() {
        if (WatchnowLink.blocksBackup(appContext)) return
        val prefs = appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
        val enabledAt = prefs.getLong(PHOTO_BACKUP_ENABLED_AT, System.currentTimeMillis())
        val enabledAtSeconds = enabledAt / 1000
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_ADDED
        )
        try {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media.DATE_ADDED} >= ?",
                arrayOf(enabledAtSeconds.toString()),
                "${MediaStore.Images.Media.DATE_ADDED} ASC"
            )?.use { cursor ->
                if (cursor.count == 0) PhotoBackupLogger.log(appContext, "SCAN", "No new images found in MediaStore")
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val source = Uri.withAppendedPath(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString()
                    )
                    if (store.contains(source.toString())) continue
                    val name = cursor.getString(nameCol) ?: "photo_$id.jpg"
                    val capturedAt = cursor.getLong(dateCol) * 1000L
                    if (capturedAt < enabledAt) continue
                    val backupDir = File(appContext.filesDir, "photo-backup").apply { mkdirs() }
                    val safeBaseName = name.substringBeforeLast('.', name).replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val target = File(backupDir, "${capturedAt}_${id}_${safeBaseName}.jpg")
                    val sourceTemp = File(backupDir, "${capturedAt}_${id}_source.tmp")
                    try {
                        // Capture the new gallery image into private temporary storage immediately.
                        resolver.openInputStream(source)?.use { input ->
                            FileOutputStream(sourceTemp).use { output -> input.copyTo(output) }
                        } ?: throw java.io.FileNotFoundException("No item at $source")
                        // Compress only from the private copy so deleting the gallery item cannot interrupt us.
                        createUploadThumbnail(sourceTemp, target)
                        if (!target.exists() || target.length() == 0L || target.length() > 900 * 1024L) {
                            target.delete()
                            throw IllegalStateException("Thumbnail verification failed")
                        }
                        // Persist the verified thumbnail in the upload queue before deleting the temporary original.
                        store.insert(source.toString(), target.absolutePath, "${safeBaseName}.jpg", target.length(), capturedAt, System.currentTimeMillis())
                        sourceTemp.delete()
                        PhotoBackupScheduler.enqueue(appContext)
                        Log.i("PhotoBackup", "Queued thumbnail only: $name (${target.length()} bytes); temporary original deleted")
                    } catch (error: Exception) {
                        sourceTemp.delete()
                        target.delete()
                        val gone = error is java.io.FileNotFoundException ||
                            (error.message ?: "").contains("No item at", ignoreCase = true)
                        if (gone) {
                            holdMissingPhoto(appContext, store, prefs, source.toString(), name, capturedAt)
                        } else {
                            PhotoBackupLogger.log(appContext, "ERROR", "Thumbnail failed for $name: ${error.javaClass.simpleName}: ${error.message}")
                            Log.e("PhotoBackup", "Could not create thumbnail for $name", error)
                        }
                    }
                }
            }
        } catch (error: SecurityException) {
            PhotoBackupLogger.log(appContext, "PERMISSION", "Photo permission missing or limited: ${error.message}")
            Log.e("PhotoBackup", "Photo permission is missing or limited", error)
        } catch (error: Exception) {
            PhotoBackupLogger.log(appContext, "ERROR", "MediaStore scan failed: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("PhotoBackup", "Media observer scan failed", error)
        }
    }
}

/**
 * A photo chosen in the file manager. Only the compressed copy is queued.
 * The gallery scanner is not involved.
 */
internal fun importFilePhoto(context: Context, file: File): Boolean {
    val source = "file-photo:${file.absolutePath}"
    val store = PhotoBackupStore(context)
    if (!file.isFile) {
        holdMissingPhoto(context, store, context.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE), source, file.name, System.currentTimeMillis())
        throw IllegalArgumentException("${file.name} is no longer on the phone")
    }
    if (store.contains(source)) {
        PhotoBackupLogger.log(context, "FILE", "${file.name} was already uploaded or already waiting")
        return false
    }
    val backupDir = File(context.filesDir, "photo-backup").apply { mkdirs() }
    val capturedAt = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
    val safe = file.name.substringBeforeLast('.', file.name).replace(Regex("[^A-Za-z0-9._-]"), "_")
    val unique = photoKey(source).drop(1).take(12)
    val target = File(backupDir, "${capturedAt}_${unique}_${safe}.jpg")
    try {
        createUploadThumbnail(file, target)
        if (!target.exists() || target.length() == 0L || target.length() > 900 * 1024L) {
            target.delete()
            throw IllegalStateException("Thumbnail verification failed")
        }
        store.insert(source, target.absolutePath, "$safe.jpg", target.length(), capturedAt, System.currentTimeMillis())
        PhotoBackupScheduler.enqueue(context)
        PhotoBackupLogger.log(context, "FILE", "Queued photo from files: ${file.name}")
        return true
    } catch (error: Exception) {
        target.delete()
        PhotoBackupLogger.log(context, "ERROR", "File photo failed for ${file.name}: ${error.message}")
        throw error
    }
}

/**
 * Creates a JPEG thumbnail no larger than 900 KiB. The original is never uploaded.
 */
private fun createUploadThumbnail(source: File, target: File) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(source.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Unsupported image")
    var sample = 1
    while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
    var bitmap = BitmapFactory.decodeFile(source.absolutePath, options)
        ?: throw IllegalArgumentException("Could not decode image")
    try {
        var quality = 85
        while (true) {
            val bytes = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes)
            val encoded = bytes.toByteArray()
            if (encoded.size <= 900 * 1024) {
                FileOutputStream(target).use { it.write(encoded) }
                break
            }
            if (quality > 55) {
                quality -= 10
            } else {
                val resized = Bitmap.createScaledBitmap(bitmap,
                    (bitmap.width * 0.8).toInt().coerceAtLeast(1),
                    (bitmap.height * 0.8).toInt().coerceAtLeast(1), true)
                if (resized !== bitmap) bitmap.recycle()
                bitmap = resized
                quality = 75
                if (bitmap.width < 320 || bitmap.height < 320) {
                    throw IllegalStateException("Could not compress thumbnail below 900 KiB")
                }
            }
        }
    } finally {
        bitmap.recycle()
    }
}

internal fun photoKey(source: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
    return "p" + digest.joinToString("") { "%02x".format(it) }.take(24)
}

internal fun holdMissingPhoto(context: Context, store: PhotoBackupStore, prefs: android.content.SharedPreferences, source: String, name: String, capturedAt: Long) {
    val photoId = photoKey(source)
    if (!store.hold(source, photoId, name, capturedAt)) return
    PhotoBackupLogger.log(context, "MISSING", "$name is missing on the phone. Waiting for Retry or Cancel.")
    val token = prefs.getString("deviceToken", null)
    if (!token.isNullOrBlank()) {
        runCatching { PhotoBackupApi.reportMissing(token, photoId, name, capturedAt, source) }
    }
}

internal class PhotoBackupStore(context: Context) :
    SQLiteOpenHelper(context, "photo_backup_queue.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE queue (id INTEGER PRIMARY KEY AUTOINCREMENT, source_uri TEXT UNIQUE, " +
                "local_path TEXT NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL, " +
                "captured_at INTEGER NOT NULL, queued_at INTEGER NOT NULL)"
        )
        db.execSQL("CREATE TABLE uploaded_sources (source_uri TEXT PRIMARY KEY, uploaded_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE expired_sources (source_uri TEXT PRIMARY KEY, expired_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE held_sources (source_uri TEXT PRIMARY KEY, photo_id TEXT NOT NULL, name TEXT, captured_at INTEGER, state TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS uploaded_sources (source_uri TEXT PRIMARY KEY, uploaded_at INTEGER NOT NULL)")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE queue ADD COLUMN queued_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE queue SET queued_at = captured_at WHERE queued_at = 0")
            db.execSQL("CREATE TABLE IF NOT EXISTS expired_sources (source_uri TEXT PRIMARY KEY, expired_at INTEGER NOT NULL)")
        }
        if (oldVersion < 4) {
            db.execSQL("CREATE TABLE IF NOT EXISTS held_sources (source_uri TEXT PRIMARY KEY, photo_id TEXT NOT NULL, name TEXT, captured_at INTEGER, state TEXT)")
        }
    }

    @Synchronized fun contains(uri: String): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM queue WHERE source_uri=? UNION ALL SELECT 1 FROM uploaded_sources WHERE source_uri=? " +
                "UNION ALL SELECT 1 FROM expired_sources WHERE source_uri=? UNION ALL SELECT 1 FROM held_sources WHERE source_uri=? LIMIT 1",
            arrayOf(uri, uri, uri, uri)
        ).use { it.moveToFirst() }

    @Synchronized fun hold(uri: String, photoId: String, name: String, capturedAt: Long): Boolean {
        val exists = readableDatabase.rawQuery("SELECT 1 FROM held_sources WHERE source_uri=? LIMIT 1", arrayOf(uri)).use { it.moveToFirst() }
        if (exists) return false
        val values = ContentValues().apply {
            put("source_uri", uri)
            put("photo_id", photoId)
            put("name", name)
            put("captured_at", capturedAt)
            put("state", "missing")
        }
        writableDatabase.insertWithOnConflict("held_sources", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        return true
    }

    @Synchronized fun releaseHeld(photoId: String) {
        writableDatabase.delete("held_sources", "photo_id=?", arrayOf(photoId))
    }

    @Synchronized fun insert(uri: String, path: String, name: String, size: Long, date: Long, queuedAt: Long) {
        val values = ContentValues().apply {
            put("source_uri", uri); put("local_path", path); put("name", name)
            put("size", size); put("captured_at", date); put("queued_at", queuedAt)
        }
        writableDatabase.insertWithOnConflict("queue", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun all(): List<QueuedPhoto> {
        val rows = mutableListOf<QueuedPhoto>()
        readableDatabase.rawQuery(
            "SELECT id, source_uri, local_path, name, size, captured_at, queued_at FROM queue ORDER BY queued_at ASC", null
        ).use { c ->
            while (c.moveToNext()) rows.add(QueuedPhoto(
                c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getLong(5),
                c.getLong(6).takeIf { it > 0L } ?: c.getLong(5)
            ))
        }
        return rows
    }

    @Synchronized fun expireOlderThan(cutoff: Long): Int {
        val old = all().filter { it.queuedAt in 1..cutoff }
        if (old.isEmpty()) return 0
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (photo in old) {
                File(photo.path).delete()
                val values = ContentValues().apply {
                    put("source_uri", photo.sourceUri)
                    put("expired_at", System.currentTimeMillis())
                }
                db.insertWithOnConflict("expired_sources", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                db.delete("queue", "id=?", arrayOf(photo.id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return old.size
    }

    @Synchronized fun markUploaded(photo: QueuedPhoto) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("source_uri", photo.sourceUri)
                put("uploaded_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("uploaded_sources", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("queue", "id=?", arrayOf(photo.id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized fun remove(id: Long) { writableDatabase.delete("queue", "id=?", arrayOf(id.toString())) }
}

internal data class QueuedPhoto(
    val id: Long, val sourceUri: String, val path: String, val name: String,
    val size: Long, val capturedAt: Long, val queuedAt: Long
)

object PhotoBackupScheduler {
    fun enqueue(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<PhotoBackupWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("partypark-photo-upload", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun schedulePeriodic(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<PhotoBackupWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "partypark-photo-upload-periodic", androidx.work.ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }


}

/** Uploads compressed thumbnails, commits metadata, and only then removes the local copy. */
class PhotoBackupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (WatchnowLink.blocksBackup(applicationContext)) return Result.success()
        val prefs = applicationContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
        val store = PhotoBackupStore(applicationContext)
        val removed = store.expireOlderThan(System.currentTimeMillis() - PHOTO_SEVEN_DAYS_MS)
        if (removed > 0) {
            PhotoBackupLogger.log(applicationContext, "EXPIRE", "Removed $removed photo copies older than 7 days")
        }
        val deviceToken = prefs.getString("deviceToken", null)
        if (!deviceToken.isNullOrBlank()) {
            runCatching { BackupLogSync.syncBlocking(applicationContext, "photo") }
            runCatching { BackupLogSync.syncBlocking(applicationContext, "video") }
        }
        val backupOn = prefs.getBoolean(PHOTO_BACKUP_ENABLED, false)
        val chosenFromFiles = store.all().any { it.sourceUri.startsWith("file-photo:") }
        // A file chosen in the file manager must upload even if gallery backup is off.
        if (!backupOn && !chosenFromFiles) return Result.success()
        if (deviceToken.isNullOrBlank()) {
            PhotoBackupLogger.log(applicationContext, "UPLOAD", "Cannot upload: device token missing; retry requested")
            return Result.success()
        }
        if (!PhotoBackupApi.backendReachable()) {
            PhotoBackupLogger.log(applicationContext, "NETWORK", "Partypark backend is unreachable; retrying")
            return Result.retry()
        }
        val queued = store.all()
        val photo = if (backupOn) queued.firstOrNull() else queued.firstOrNull { it.sourceUri.startsWith("file-photo:") }
        if (photo == null) return Result.success()
        PhotoBackupLogger.log(applicationContext, "UPLOAD", "Starting ${photo.name}; bytes=${photo.size}; queue=${store.all().size}")
        val file = File(photo.path)

        if (!file.exists()) {
            store.remove(photo.id)
            if (store.all().isNotEmpty()) PhotoBackupScheduler.enqueue(applicationContext)
            return Result.success()
        }

        return try {
            PhotoBackupApi.uploadPhoto(
                applicationContext, deviceToken, file, photo.name, photo.capturedAt,
                if (photo.sourceUri.startsWith("file-photo:")) "files" else null
            )
            PhotoBackupLogger.log(applicationContext, "UPLOAD", "Server confirmed thumbnail commit for " + photo.name)
            store.markUploaded(photo)
            runCatching { PhotoBackupApi.clearMissing(deviceToken, photoKey(photo.sourceUri)) }
            file.delete()
            if (store.all().isNotEmpty()) PhotoBackupScheduler.enqueue(applicationContext)
            Result.success()
        } catch (error: Exception) {
            PhotoBackupLogger.log(applicationContext, "ERROR", "Upload paused for ${photo.name}: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("PhotoBackup", "Cloudflare/Drive upload paused: ${photo.name}", error)
            val message = error.message.orEmpty()
            if (message.contains("401") || message.contains("403")) {
                store.remove(photo.id)
                PhotoBackupLogger.log(applicationContext, "ERROR", "Skipped ${photo.name} after the server refused it, so the next photo can upload")
                if (store.all().isNotEmpty()) PhotoBackupScheduler.enqueue(applicationContext)
                Result.success()
            } else Result.retry()
        }
    }
}
