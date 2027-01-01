package com.partypark.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What the remote camera did, from the command to the upload. */
internal object RemoteCameraLogger {
    private const val MAX_BYTES = 1024L * 1024L
    private fun file(context: Context) = File(context.applicationContext.filesDir, "remote-camera-debug.log")

    @Synchronized fun log(context: Context, stage: String, message: String) {
        try {
            val f = file(context)
            if (f.exists() && f.length() > MAX_BYTES) {
                val old = f.readLines().takeLast(1500)
                f.writeText(old.joinToString("\n", postfix = "\n"))
            }
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            f.appendText("$time [$stage] $message\n")
            BackupLogSync.note(context, "remote")
        } catch (_: Exception) { }
    }

    @Synchronized fun read(context: Context): String =
        try { file(context).takeIf { it.exists() }?.readText() ?: "No remote camera events yet. Take a photo or video from Watch Now." }
        catch (e: Exception) { "Could not read the remote camera log: ${e.javaClass.simpleName}" }

    @Synchronized fun raw(context: Context): String =
        try { file(context).takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }

    @Synchronized fun replace(context: Context, text: String) {
        try { file(context).writeText(text) } catch (_: Exception) { }
    }

    @Synchronized fun clear(context: Context) {
        try { file(context).writeText("") } catch (_: Exception) { }
        BackupLogSync.cleared(context, "remote")
    }

    fun fileForShare(context: Context): File {
        val out = File(context.cacheDir, "partypark-remote-camera-log.txt")
        out.writeText(read(context))
        return out
    }
}
