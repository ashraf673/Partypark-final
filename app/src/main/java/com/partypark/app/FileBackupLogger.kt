package com.partypark.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local file-manager log. Never records tokens or file bytes. */
internal object FileBackupLogger {
    private const val MAX_BYTES = 1024L * 1024L
    private fun file(context: Context) = File(context.applicationContext.filesDir, "file-backup-debug.log")

    @Synchronized fun log(context: Context, stage: String, message: String) {
        try {
            val current = raw(context)
            val summary = summaryLine(current)
            val body = events(current)
            write(context, summary, body + line(stage, message))
            BackupLogSync.note(context, "file")
        } catch (_: Exception) { }
    }

    @Synchronized fun setQueue(context: Context, summary: String) {
        try {
            val current = raw(context)
            if (summaryLine(current) == summary) return
            write(context, summary, events(current))
            BackupLogSync.note(context, "file")
        } catch (_: Exception) { }
    }

    @Synchronized fun read(context: Context): String =
        try {
            raw(context).ifBlank { "Queue: nothing waiting.\n\nNo file events yet." }
        } catch (e: Exception) { "Could not read file log: ${e.javaClass.simpleName}" }

    @Synchronized fun raw(context: Context): String =
        try { file(context).takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }

    @Synchronized fun replace(context: Context, text: String) {
        try { file(context).writeText(text) } catch (_: Exception) { }
    }

    @Synchronized fun clear(context: Context) {
        try { file(context).writeText("") } catch (_: Exception) { }
        BackupLogSync.cleared(context, "file")
    }

    fun fileForShare(context: Context): File {
        val out = File(context.cacheDir, "partypark-file-backup-log.txt")
        out.writeText(read(context))
        return out
    }

    private fun line(stage: String, message: String): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        return "$time [$stage] $message\n"
    }

    private fun summaryLine(current: String): String {
        val first = current.lineSequence().firstOrNull().orEmpty()
        return if (first.startsWith("Queue:")) first else "Queue: nothing waiting."
    }

    private fun events(current: String): String {
        if (!current.startsWith("Queue:")) return current
        val split = current.indexOf("\n\n")
        return if (split < 0) "" else current.substring(split + 2)
    }

    private fun write(context: Context, summary: String, body: String) {
        val f = file(context)
        var events = body
        if (events.length > MAX_BYTES) events = events.takeLast(MAX_BYTES.toInt())
        f.writeText(if (events.isBlank()) "$summary\n" else "$summary\n\n$events")
    }
}
