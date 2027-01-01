package com.partypark.app

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Keeps the phone's photo, video, and file logs identical to the copy Watchnow reads. */
internal object BackupLogSync {
    private val executor = Executors.newSingleThreadExecutor()
    private val ticket = AtomicLong()

    fun note(context: Context, kind: String) {
        val app = context.applicationContext
        val mine = ticket.incrementAndGet()
        executor.execute {
            try { Thread.sleep(1200) } catch (_: InterruptedException) { return@execute }
            if (mine != ticket.get()) return@execute
            try { sync(app, kind) } catch (_: Exception) { }
        }
    }

    fun cleared(context: Context, kind: String) {
        val app = context.applicationContext
        ticket.incrementAndGet()
        executor.execute {
            try { push(app, kind, "") } catch (_: Exception) { }
        }
    }

    fun syncBlocking(context: Context, kind: String) {
        sync(context.applicationContext, kind)
    }

    private fun sync(context: Context, kind: String) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("deviceId", null) ?: return
        val token = prefs.getString("deviceToken", null) ?: return
        val remote = PhotoBackupApi.fetchDeviceLog(deviceId, token, kind)
        val remoteText = remote.optString("text")
        val remoteAt = remote.optLong("updatedAt")
        val seen = prefs.getLong(seenKey(kind), 0L)
        val local = raw(context, kind)
        if (remoteAt > seen && remoteText.isEmpty()) {
            replace(context, kind, "")
            prefs.edit().putLong(seenKey(kind), remoteAt).apply()
            return
        }
        if (remoteAt > seen && local.isEmpty() && remoteText.isNotEmpty()) {
            replace(context, kind, remoteText)
            prefs.edit().putLong(seenKey(kind), remoteAt).apply()
            return
        }
        if (local != remoteText) push(context, kind, local)
        else prefs.edit().putLong(seenKey(kind), remoteAt).apply()
    }

    private fun push(context: Context, kind: String, text: String) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("deviceId", null) ?: return
        val token = prefs.getString("deviceToken", null) ?: return
        val trimmed = if (text.length > 700000) text.takeLast(700000) else text
        val saved = PhotoBackupApi.putDeviceLog(deviceId, token, kind, trimmed)
        prefs.edit().putLong(seenKey(kind), saved.optLong("updatedAt")).apply()
    }

    private fun seenKey(kind: String) = "log_seen_$kind"

    private fun raw(context: Context, kind: String): String = when (kind) {
        "video" -> VideoBackupLogger.raw(context)
        "file" -> FileBackupLogger.raw(context)
        "remote" -> RemoteCameraLogger.raw(context)
        else -> PhotoBackupLogger.raw(context)
    }

    private fun replace(context: Context, kind: String, text: String) {
        when (kind) {
            "video" -> VideoBackupLogger.replace(context, text)
            "file" -> FileBackupLogger.replace(context, text)
            "remote" -> RemoteCameraLogger.replace(context, text)
            else -> PhotoBackupLogger.replace(context, text)
        }
    }
}
