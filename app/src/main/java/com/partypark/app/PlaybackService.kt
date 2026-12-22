package com.partypark.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * Owns the room's primary ExoPlayer. The Activity only attaches/detaches its PlayerView;
 * the player is released here, when the service itself is actually destroyed.
 */
class PlaybackService : Service() {

    inner class LocalBinder : Binder() {
        val service: PlaybackService
            get() = this@PlaybackService
    }

    private val binder = LocalBinder()
    lateinit var player: ExoPlayer
        private set

    override fun onCreate() {
        super.onCreate()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(
                "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            )
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20000)
            .setReadTimeoutMs(20000)
        // Allow Media3 to try another available decoder when the preferred
        // device decoder cannot be initialized for this stream.
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, httpFactory)))
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    true
                )
                setWakeMode(C.WAKE_MODE_NETWORK)
                setSeekParameters(SeekParameters.EXACT)
            }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun removePlaybackNotification() {
        stopForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        val incomingTitle = intent?.getStringExtra(EXTRA_TITLE)
        if (!incomingTitle.isNullOrBlank()) trackTitle = incomingTitle
        if (intent?.hasExtra(EXTRA_PLAYING) == true) playing = intent.getBooleanExtra(EXTRA_PLAYING, true)
        startForeground(NOTIFICATION_ID, notification())
        return START_NOT_STICKY
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Use a new channel ID so devices that already created the old LOW channel
            // receive the hidden channel settings instead of retaining the old visibility.
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background audio",
                NotificationManager.IMPORTANCE_NONE
            ).apply {
                setSound(null, null)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(trackTitle.ifBlank { "Partypark" })
            .setContentText(if (playing) "Background playback active" else "Background playback paused")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    override fun onDestroy() {
        if (::player.isInitialized) {
            player.release()
        }
        super.onDestroy()
    }

    companion object {
        // New ID is intentional: Android does not let apps change an existing channel's
        // importance after creation.
        private const val CHANNEL_ID = "partypark_background_audio_hidden"
        private const val NOTIFICATION_ID = 2
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PLAYING = "playing"
        const val ACTION_STOP = "com.partypark.app.STOP_PLAYBACK"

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
