package com.partypark.app

import android.content.ClipData
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.util.Locale

class FileBackupLogActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var body: LinearLayout
    private var rawLog = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
            setBackgroundColor(0xFF1A0B2E.toInt())
        }
        root.addView(TextView(this).apply {
            text = "File log"
            textSize = 26f
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, dp(8)) }
        fun button(label: String, action: () -> Unit) {
            actions.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        button("Refresh") { syncThenShow() }
        button("Copy") {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Partypark file log", rawLog))
            Toast.makeText(this, "Full log copied", Toast.LENGTH_SHORT).show()
        }
        button("Share") {
            try {
                val file = FileBackupLogger.fileForShare(this)
                val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "Partypark file log")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, "Share file log"))
            } catch (error: Exception) {
                Toast.makeText(this, "Share failed: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
        button("Clear") {
            FileBackupLogger.clear(this)
            syncThenShow()
            Toast.makeText(this, "Log cleared", Toast.LENGTH_SHORT).show()
        }
        root.addView(actions)
        statusText = TextView(this).apply {
            setTextColor(0xFFB8AFC8.toInt())
            textSize = 13f
            text = "Refreshing…"
        }
        root.addView(statusText)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(24))
        }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        syncThenShow()
    }

    private fun syncThenShow() {
        statusText.text = "Refreshing…"
        Thread {
            runCatching { BackupLogSync.syncBlocking(this, "file") }
            val snapshot = runCatching { FileBackup.snapshot(this) }.getOrDefault(FileQueueSnapshot(emptyList(), emptyList(), emptyList()))
            val text = FileBackupLogger.read(this)
            runOnUiThread {
                rawLog = text
                render(snapshot, text)
            }
        }.start()
    }

    private fun render(snapshot: FileQueueSnapshot, logText: String) {
        body.removeAllViews()
        val queueBytes = snapshot.uploading.sumOf { it.size }
        val waitingBytes = snapshot.waiting.sumOf { it.size }
        val events = eventLines(logText)
        val errors = events.count { it.stage == "ERROR" }
        statusText.text = if (errors == 0) "No errors in this log." else "$errors error${if (errors == 1) "" else "s"} in this log."
        if (errors > 0) statusText.setTextColor(0xFFF87171.toInt()) else statusText.setTextColor(0xFFB8AFC8.toInt())

        body.addView(sectionLabel("Queue"))
        body.addView(summaryCard(
            "Files waiting to upload",
            "${snapshot.uploading.size} ${if (snapshot.uploading.size == 1) "file" else "files"} in queue",
            "Total size: ${formatBytes(queueBytes)}"
        ))
        addFileRows(snapshot.uploading, "Nothing is waiting to upload.")

        body.addView(sectionLabel("Waiting"))
        body.addView(summaryCard(
            "Over 20 MB, not uploaded",
            "${snapshot.waiting.size} ${if (snapshot.waiting.size == 1) "file" else "files"} waiting",
            "Total size: ${formatBytes(waitingBytes)}"
        ))
        addFileRows(snapshot.waiting, "No file is over 20 MB.")

        body.addView(sectionLabel("Overall"))
        body.addView(summaryCard(
            "Queue and waiting together",
            "${snapshot.uploading.size + snapshot.waiting.size} ${if (snapshot.uploading.size + snapshot.waiting.size == 1) "file" else "files"}",
            "Total size: ${formatBytes(queueBytes + waitingBytes)}"
        ))
        body.addView(TextView(this).apply {
            text = "${snapshot.folders.size} backup ${if (snapshot.folders.size == 1) "folder" else "folders"}"
            setTextColor(0xFFB8AFC8.toInt())
            textSize = 14f
            setPadding(dp(4), dp(8), dp(4), 0)
        })
        snapshot.folders.forEach { path ->
            body.addView(TextView(this).apply {
                text = path
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 14f
                setPadding(dp(4), dp(6), dp(4), 0)
            })
        }

        body.addView(sectionLabel(if (errors == 0) "Log" else "Log · $errors errors"))
        if (events.isEmpty()) {
            body.addView(TextView(this).apply {
                text = "No file events yet."
                setTextColor(0xFFB8AFC8.toInt())
                textSize = 15f
            })
            return
        }
        events.asReversed().forEach { event -> body.addView(eventCard(event)) }
    }

    private fun addFileRows(rows: List<FileQueueItem>, empty: String) {
        if (rows.isEmpty()) {
            body.addView(TextView(this).apply {
                text = empty
                setTextColor(0xFFB8AFC8.toInt())
                textSize = 14f
                setPadding(dp(4), dp(8), dp(4), 0)
            })
            return
        }
        rows.forEach { item ->
            body.addView(TextView(this).apply {
                text = item.name
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(4), dp(12), dp(4), 0)
            })
            body.addView(TextView(this).apply {
                val where = item.location.ifBlank { "Location not saved" }
                text = "${formatBytes(item.size)} · $where"
                setTextColor(0xFFB8AFC8.toInt())
                textSize = 13f
                setPadding(dp(4), dp(2), dp(4), 0)
            })
        }
    }

    private fun eventCard(event: LogEvent): LinearLayout {
        val error = event.stage == "ERROR"
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (error) 0xFF3B1228.toInt() else 0xFF2D1B4E.toInt())
            }
        }
        card.addView(TextView(this).apply {
            text = if (event.time.isBlank()) event.stage else "${event.time}   ${event.stage}"
            setTextColor(stageColor(event.stage))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = event.message
            setTextColor(0xFFF8FAFC.toInt())
            textSize = 15f
            setPadding(0, dp(6), 0, 0)
            setTextIsSelectable(true)
        })
        val reason = failureReason(event)
        if (reason != null) {
            card.addView(TextView(this).apply {
                text = "Reason: $reason"
                setTextColor(0xFFFCA5A5.toInt())
                textSize = 14f
                setPadding(0, dp(4), 0, 0)
                setTextIsSelectable(true)
            })
        }
        val params = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        card.layoutParams = params
        return card
    }

    private fun failureReason(event: LogEvent): String? {
        if (event.stage != "ERROR") return null
        val failed = Regex("^Upload failed for .+:\\s*(.+)$").find(event.message)?.groupValues?.getOrNull(1)
        return failed?.takeIf { it.isNotBlank() && it != event.message }
    }

    private fun stageColor(stage: String): Int = when (stage) {
        "ERROR" -> 0xFFF87171.toInt()
        "WAITING" -> 0xFFFBBF24.toInt()
        "UPLOAD", "QUEUE" -> 0xFF86EFAC.toInt()
        "PHOTO", "VIDEO" -> 0xFFA78BFA.toInt()
        else -> 0xFFCBD5E1.toInt()
    }

    private fun summaryCard(label: String, count: String, size: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xFF2D1B4E.toInt())
            }
        }
        card.addView(TextView(this).apply {
            text = label
            setTextColor(0xFFA78BFA.toInt())
            textSize = 14f
        })
        card.addView(TextView(this).apply {
            text = count
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = size
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 17f
            setPadding(0, dp(6), 0, 0)
        })
        return card
    }

    private fun sectionLabel(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(0xFFB8AFC8.toInt())
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(4), dp(18), dp(4), dp(8))
    }

    private fun eventLines(text: String): List<LogEvent> {
        val body = if (text.startsWith("Queue:")) {
            val split = text.indexOf("\n\n")
            if (split < 0) "" else text.substring(split + 2)
        } else text
        return body.lineSequence().mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@mapNotNull null
            val match = eventPattern.matchEntire(line)
            if (match == null) LogEvent("", "LOG", line)
            else LogEvent("${match.groupValues[1]} ${match.groupValues[2]}", match.groupValues[3], match.groupValues[4])
        }.toList()
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = -1
        do { value /= 1024.0; unit++ } while (value >= 1024.0 && unit < units.lastIndex)
        return String.format(Locale.US, "%.1f %s", value, units[unit])
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class LogEvent(val time: String, val stage: String, val message: String)

    companion object {
        private val eventPattern = Regex("""^(\d{4}-\d{2}-\d{2}) (\d{2}:\d{2}:\d{2})\.\d{3} \[([A-Z]+)\] (.*)$""")
    }
}
