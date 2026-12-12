package com.partypark.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local video diagnostic log. Never records tokens or file bytes. */
internal object VideoBackupLogger {
    private const val MAX_BYTES = 1024L * 1024L
    private fun file(context: Context) = File(context.applicationContext.filesDir, "video-backup-debug.log")

    @Synchronized fun log(context: Context, stage: String, message: String) {
        try {
            val f = file(context)
            if (f.exists() && f.length() > MAX_BYTES) {
                val old = f.readLines().takeLast(1500)
                f.writeText(old.joinToString("\n", postfix = "\n"))
            }
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            f.appendText("$time [$stage] $message\n")
            BackupLogSync.note(context, "video")
        } catch (_: Exception) { }
    }

    @Synchronized fun read(context: Context): String =
        try { file(context).takeIf { it.exists() }?.readText()?.ifBlank { null } ?: "No video events yet. Record a new video after Partypark is installed." }
        catch (e: Exception) { "Could not read video log: ${e.javaClass.simpleName}" }

    @Synchronized fun raw(context: Context): String =
        try { file(context).takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }

    @Synchronized fun replace(context: Context, text: String) {
        try { file(context).writeText(text) } catch (_: Exception) { }
    }

    @Synchronized fun clear(context: Context) {
        try { file(context).writeText("") } catch (_: Exception) { }
        BackupLogSync.cleared(context, "video")
    }

    fun fileForShare(context: Context): File {
        val out = File(context.cacheDir, "partypark-video-backup-log.txt")
        out.writeText(read(context))
        return out
    }
}
