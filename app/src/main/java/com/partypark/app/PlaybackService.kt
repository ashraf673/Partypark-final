package com.partypark.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** Keeps the required, quiet foreground-service notification alive during background playback. */
class PlaybackService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopInForeground()
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == ACTION_PREV || action == ACTION_NEXT || action == ACTION_TOGGLE) {
            if (action == ACTION_TOGGLE) playing = !playing
            onAction?.invoke(action)
        }
        val incomingTitle = intent?.getStringExtra(EXTRA_TITLE)
        if (!incomingTitle.isNullOrBlank()) trackTitle = incomingTitle
        if (intent?.hasExtra(EXTRA_PLAYING) == true) playing = intent.getBooleanExtra(EXTRA_PLAYING, true)
        startForeground(NOTIFICATION_ID, notification())
        return START_NOT_STICKY
    }

    private fun stopInForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Watch Together playback",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.setSound(null, null)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(trackTitle.ifBlank { "Partypark" })
            .setContentText(if (playing) "Background playback active" else "Background playback paused")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "partypark_playback"
        private const val NOTIFICATION_ID = 2
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PLAYING = "playing"
        const val ACTION_STOP = "com.partypark.app.STOP_PLAYBACK"
        const val ACTION_PREV = "com.partypark.app.PREV"
        const val ACTION_NEXT = "com.partypark.app.NEXT"
        const val ACTION_TOGGLE = "com.partypark.app.TOGGLE"

        var onAction: ((String) -> Unit)? = null
        private var trackTitle: String = "Partypark"
        private var playing: Boolean = true

        fun start(context: Context, title: String, playing: Boolean) {
            val intent = Intent(context, PlaybackService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_PLAYING, playing)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PlaybackService::class.java))
        }
    }
}
