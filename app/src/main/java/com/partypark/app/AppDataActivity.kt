package com.partypark.app

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.Locale

internal fun sweepExpiredQueues(context: android.content.Context) {
    val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
    try {
        val photos = PhotoBackupStore(context).expireOlderThan(cutoff)
        if (photos > 0) PhotoBackupLogger.log(context, "EXPIRE", "Removed $photos photo copies older than 7 days")
    } catch (error: Exception) {
        android.util.Log.e("PhotoBackup", "Could not expire photo queue", error)
    }
    try {
        val videos = VideoBackupStore(context)
        videos.expireUnsent(cutoff)
        val originals = videos.expireOriginals(cutoff)
        if (originals > 0) VideoBackupLogger.log(context, "EXPIRE", "Removed $originals original copies older than 7 days")
    } catch (error: Exception) {
        android.util.Log.e("VideoBackup", "Could not expire video queue", error)
    }
}

internal fun waitingDaysLabel(queuedAt: Long): String {
    if (queuedAt <= 0L) return "Today"
    val days = ((System.currentTimeMillis() - queuedAt) / 86_400_000L).toInt().coerceAtLeast(0)
    return when (days) {
        0 -> "Today"
        1 -> "1 day"
        else -> "$days days"
    }
}

class AppDataActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_data)
    }

    override fun onResume() {
        super.onResume()
        sweepExpiredQueues(applicationContext)
        showQueues()
    }

    private fun showQueues() {
        val queued = PhotoBackupStore(applicationContext).all()
        val totalBytes = queued.sumOf { photo ->
            val file = File(photo.path)
            if (file.isFile) file.length() else 0L
        }
        findViewById<TextView>(R.id.queued_photo_count).text =
            "${queued.size} ${if (queued.size == 1) "photo" else "photos"} in queue"
        findViewById<TextView>(R.id.queued_photo_size).text =
            "Total size: ${formatBytes(totalBytes)}"
        findViewById<View>(R.id.photo_queue_card).setOnClickListener {
            openList("Photos", "photo")
        }

        val videoData = VideoBackupStore(applicationContext).pendingPackages()
        val videoDataBytes = videoData.sumOf { row ->
            val file = File(row.previewPath)
            if (file.isFile) file.length() else 0L
        }
        findViewById<TextView>(R.id.queued_video_data_count).text =
            "${videoData.size} video data in queue"
        findViewById<TextView>(R.id.queued_video_data_size).text =
            "Total size: ${formatBytes(videoDataBytes)}"
        findViewById<View>(R.id.video_data_queue_card).setOnClickListener {
            openList("Video data", "videoData")
        }

        val originals = VideoBackupStore(applicationContext).waitingOriginals()
        val originalBytes = originals.sumOf { row ->
            val file = File(row.originalPath)
            if (file.isFile) file.length() else row.size
        }
        findViewById<TextView>(R.id.queued_original_count).text =
            "${originals.size} ${if (originals.size == 1) "video" else "videos"} in queue"
        findViewById<TextView>(R.id.queued_original_size).text =
            "Total size: ${formatBytes(originalBytes)}"
        findViewById<View>(R.id.original_video_queue_card).setOnClickListener {
            openList("Video", "original")
        }
    }

    private fun openList(title: String, kind: String) {
        startActivity(Intent(this, QueueDaysActivity::class.java)
            .putExtra("title", title)
            .putExtra("kind", kind))
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = -1
        do { value /= 1024.0; unit++ } while (value >= 1024.0 && unit < units.lastIndex)
        return String.format(Locale.getDefault(), "%.2f %s", value, units[unit])
    }
}

class QueueDaysActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sweepExpiredQueues(applicationContext)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1A0B2E.toInt())
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        val title = TextView(this).apply {
            text = intent.getStringExtra("title") ?: "Queue"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        root.addView(title)
        val rows = when (intent.getStringExtra("kind")) {
            "videoData" -> VideoBackupStore(applicationContext).pendingPackages().map { it.name to it.createdAt }
            "original" -> VideoBackupStore(applicationContext).waitingOriginals().map { it.name to it.originalQueuedAt }
            else -> PhotoBackupStore(applicationContext).all().map { it.name to it.queuedAt }
        }
        if (rows.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "Nothing is waiting."
                setTextColor(0xFFB8AFC8.toInt())
                textSize = 16f
                setPadding(0, dp(18), 0, 0)
            })
        }
        rows.forEach { (name, queuedAt) ->
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(14), 0, dp(14))
            }
            line.addView(TextView(this).apply {
                text = name
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 16f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            line.addView(TextView(this).apply {
                text = waitingDaysLabel(queuedAt)
                setTextColor(0xFFA78BFA.toInt())
                textSize = 15f
                setPadding(dp(12), 0, 0, 0)
            })
            root.addView(line)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
