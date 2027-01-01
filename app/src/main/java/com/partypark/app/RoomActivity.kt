package com.partypark.app

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupMenu
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import com.google.firebase.database.ktx.database
import com.google.firebase.ktx.Firebase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class RoomActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("partypark", Context.MODE_PRIVATE) }
    private val db = Firebase.database.reference

    private lateinit var lobbyLayout: LinearLayout
    private lateinit var roomLayout: LinearLayout
    private lateinit var roomCodeText: TextView
    private lateinit var roomNameText: TextView
    private lateinit var onlineCount: TextView
    private lateinit var fsChat: LinearLayout
    private lateinit var typingText: TextView
    private lateinit var replyBar: LinearLayout
    private lateinit var replyPreview: TextView
    private lateinit var chatList: RecyclerView
    private lateinit var roomsList: RecyclerView
    private lateinit var roomsEmpty: TextView
    private lateinit var messageInput: EditText
    private lateinit var playerWebView: KeepAliveWebView
    private lateinit var playerPlaceholder: TextView
    private lateinit var playerContainer: FrameLayout
    private lateinit var seekHint: TextView
    private lateinit var gestureLayer: View
    private lateinit var playerControls: LinearLayout
    private lateinit var playPauseBtn: TextView
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var playerSeek: SeekBar
    private lateinit var streamExtractor: StreamExtractor

    private var pendingYoutubeId: String? = null

    private var exoPlayer: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var playbackService: PlaybackService? = null
    private var playbackBound = false

    private val playbackConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? PlaybackService.LocalBinder ?: return
            if (isFinishing || isDestroyed) return
            playbackService = local.service
            exoPlayer?.removeListener(exoListener)
            exoPlayer = local.service.player
            setupExoPlayer()
            if (!inBackground) local.service.removePlaybackNotification()
            if (loadedUrl != null && exoPlayer?.playbackState == Player.STATE_ENDED) onTrackEnded()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            playerView?.player = null
            exoPlayer?.removeListener(exoListener)
            exoPlayer = null
            playbackService = null
        }
    }

    private fun bindPlaybackService() {
        if (playbackBound) return
        playbackBound = bindService(
            Intent(this, PlaybackService::class.java),
            playbackConnection,
            Context.BIND_AUTO_CREATE
        )
    }

    private var currentRoomCode: String? = null
    private var loadedUrl: String? = null
    private var usingExo = false
    private var usingVlc = false
    private var vlcWantsPlay = false
    private var libVlc: LibVLC? = null
    private var vlcPlayer: MediaPlayer? = null
    private var vlcLayout: VLCVideoLayout? = null
    private var directPlayUrl: String? = null
    private var directReferer: String? = null
    private var vlcTriedForUrl: String? = null
    private var vlcStartMs = 0L
    private var vlcSeekedStart = false
    private val videoQueue = mutableListOf<String>()
    private val playHistory = mutableListOf<String>()
    private val titles = HashMap<String, String>()
    private val titleLookups = HashSet<String>()
    private var captionsOn = false
    private var playbackSpeed = 1f
    private var inBackground = false
    private var backgroundPlay = false
    private var suppressSync = false
    private var pausedForReturn = false
    private var userPaused = false
    private var localBuffering = false
    private var reportedBuffer = false
    private var sawPlayback = false
    private var clockPosition = 0.0
    private var clockAt = 0L
    private var holdRoomClockUntil = 0L
    private val slowNames = mutableListOf<String>()
    private lateinit var bufferSpinner: ProgressBar
    private lateinit var bufferCaution: ImageView
    private lateinit var videoTitle: TextView
    private val hideOverlay = Runnable {
        overlayHidden = true
        if (::fsChat.isInitialized) fsChat.visibility = View.GONE
    }
    private var wipeRoom = false
    private var emergencyMode = false
    private lateinit var bgToggle: TextView
    private var extractorBusyForPlayback = false
    private var lastStreamReloadAt = 0L
    private lateinit var queueText: TextView
    private lateinit var ytPlayCover: View
    private var youtubeMode = false
    private var youtubePlaying = false
    private var youtubePositionSeconds = 0.0
    private var youtubeDurationSeconds = 0.0
    private var fullscreen = false
    private var controlsVisible = false
    private var userSeeking = false
    private var applyingRemote = false
    private var acceptLocalEvents = false
    private var lastAppliedTs = 0L
    private var lastBy: String? = null
    private var driveFallbackId: String? = null
    private var driveRetried = false
    private var driveResourceKey: String? = null

    private var playerListener: ValueEventListener? = null
    private var messageListener: ChildEventListener? = null
    private var queueListener: ValueEventListener? = null
    private var historyListener: ValueEventListener? = null
    private var membersListener: ValueEventListener? = null
    private var typingListener: ValueEventListener? = null
    private var listeningCode: String? = null
    private var replyTo: ChatMessage? = null
    private lateinit var playerSettings: ImageView
    private var forcedFullscreen = false
    private var lastSkipTs = 0L
    private var lastNoticeTs = 0L
    private var creatorId = ""
    private var everyoneAdmin = false
    private val adminIds = mutableSetOf<String>()
    private val onlineMembers = mutableListOf<OnlineMember>()
    private val memberPhotos = HashMap<String, String>()
    private var roomMetaListener: ValueEventListener? = null
    private var kickedListener: ValueEventListener? = null
    private var clockListener: ValueEventListener? = null
    private var bufferListener: ValueEventListener? = null
    private var overlayArmed = false
    private var overlayHidden = true
    private val overlayMessages = mutableListOf<ChatMessage>()
    private val typingNames = mutableListOf<String>()
    private val armOverlay = Runnable { overlayArmed = true }
    private val typingIdle = Runnable { clearTyping() }

    private val messages = mutableListOf<ChatMessage>()
    private val roomItems = mutableListOf<RoomEntry>()
    private lateinit var chatAdapter: ChatAdapter
    private lateinit var roomAdapter: RoomListAdapter

    private val hideHint = Runnable { seekHint.visibility = View.GONE }
    private val hideControls = Runnable { hidePlayerControls() }

    private val gestureDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (loadedUrl == null) return false
                val delta = if (e.x < gestureLayer.width / 2f) -10.0 else 10.0
                if (usingExo) seekBy(delta)
                else if (youtubeMode) seekYoutube(delta)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (loadedUrl == null) return false
                if (fullscreen && fsChat.visibility == View.VISIBLE && e.x > gestureLayer.width * 0.45f) {
                    overlayHidden = true
                    fsChat.visibility = View.GONE
                    playerContainer.removeCallbacks(hideOverlay)
                    return true
                }
                togglePlayerControls()
                return true
            }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_room)

        lobbyLayout = findViewById(R.id.lobby_layout)
        roomLayout = findViewById(R.id.room_layout)
        roomCodeText = findViewById(R.id.room_code_text)
        roomNameText = findViewById(R.id.room_name_text)
        onlineCount = findViewById(R.id.online_count)
        fsChat = findViewById(R.id.fs_chat)
        typingText = findViewById(R.id.typing_text)
        replyBar = findViewById(R.id.reply_bar)
        replyPreview = findViewById(R.id.reply_preview)
        chatList = findViewById(R.id.chat_list)
        roomsList = findViewById(R.id.rooms_list)
        roomsEmpty = findViewById(R.id.rooms_empty)
        messageInput = findViewById(R.id.message_input)
        playerWebView = findViewById(R.id.player_webview)
        playerPlaceholder = findViewById(R.id.player_placeholder)
        playerContainer = findViewById(R.id.player_container)
        streamExtractor = StreamExtractor(playerContainer)
        seekHint = findViewById(R.id.seek_hint)
        gestureLayer = findViewById(R.id.gesture_layer)
        playerControls = findViewById(R.id.player_controls)
        playPauseBtn = findViewById(R.id.play_pause_btn)
        positionText = findViewById(R.id.position_text)
        durationText = findViewById(R.id.duration_text)
        playerSeek = findViewById(R.id.player_seek)
        queueText = findViewById(R.id.queue_text)
        findViewById<TextView>(R.id.view_queue_btn).setOnClickListener { showQueueDialog() }
        ytPlayCover = findViewById(R.id.yt_play_cover)

        chatAdapter = ChatAdapter(
            messages,
            { myDeviceId() },
            { showMessageMenu(it) },
            { showReactors(it) },
            { memberPhotos[it] },
            { showProfile(it.senderId, it.name) }
        )
        chatList.layoutManager = LinearLayoutManager(this)
        chatList.adapter = chatAdapter

        roomAdapter = RoomListAdapter(roomItems, { entry ->
            RoomLock.ask(this, entry.code) { emergency ->
                if (emergency) openEmergencyRoom() else joinRoom(entry.code)
            }
        }, { entry, anchor ->
            showRoomCardMenu(entry, anchor)
        })
        roomsList.layoutManager = LinearLayoutManager(this)
        roomsList.adapter = roomAdapter

        setupWebView()
        bindPlaybackService()
        setupPlayerControls()
        gestureLayer.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            true
        }

        findViewById<MaterialButton>(R.id.create_room_btn).setOnClickListener { showCreateDialog() }
        findViewById<MaterialButton>(R.id.join_room_btn).setOnClickListener { showJoinDialog() }
        findViewById<ImageView>(R.id.room_menu_btn).setOnClickListener { showRoomMenu(it) }
        findViewById<MaterialButton>(R.id.load_btn).setOnClickListener { showMediaSources(replace = true) }
        findViewById<MaterialButton>(R.id.add_btn).setOnClickListener { showMediaSources(replace = false) }
        playerSettings = findViewById(R.id.player_settings)
        playerSettings.setOnClickListener { showPlayerSettings() }
        bufferSpinner = findViewById(R.id.buffer_spinner)
        bufferCaution = findViewById(R.id.buffer_caution)
        bufferCaution.setOnClickListener { showSlowMembers() }
        videoTitle = findViewById(R.id.video_title)
        findViewById<ImageView>(R.id.fullscreen_btn).setOnClickListener { toggleManualFullscreen() }
        findViewById<ImageView>(R.id.prev_btn).setOnClickListener { playPrevious() }
        findViewById<ImageView>(R.id.next_btn).setOnClickListener { playNextFromQueue(fromUser = true) }
        bgToggle = findViewById(R.id.bg_toggle)
        refreshBgButton()
        bgToggle.setOnClickListener {
            val on = !bgEnabled()
            prefs.edit().putBoolean("bg_play_enabled", on).apply()
            refreshBgButton()
            if (!on) {
                backgroundPlay = false
                PlaybackService.stop(this)
            }
        }
        findViewById<LinearLayout>(R.id.members_btn).setOnClickListener {
            if (emergencyMode) editEmergencyCount() else showMembers()
        }
        findViewById<MaterialButton>(R.id.send_btn).setOnClickListener { sendMessage() }
        findViewById<TextView>(R.id.reply_cancel).setOnClickListener { clearReply() }
        messageInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                pulseTyping(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        refreshRooms()
        playerContainer.postDelayed(heartbeat, 4000)
        playerContainer.post(progressTick)
        RoomSession.onToggle = { onPlayPauseClicked() }
        RoomSession.onNext = { playNextFromQueue(fromUser = true) }
        RoomSession.onPrevious = { playPrevious() }
        RoomSession.onLeave = { leaveRoom() }
        RoomSession.onAppBackground = { onMinimizedAppHidden() }
        RoomSession.onAppForeground = { onMinimizedAppShown() }

        val openCode = intent.getStringExtra("room_code")
        wipeRoom = intent.getBooleanExtra("wipe_room", false)
        live = this
        if (intent.getBooleanExtra("emergency_room", false)) {
            openEmergencyRoom()
        } else if (!openCode.isNullOrBlank()) {
            lobbyLayout.visibility = View.GONE
            roomLayout.visibility = View.VISIBLE
            joinRoom(openCode)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val code = intent.getStringExtra("room_code")
        if (!code.isNullOrBlank()) switchToRoom(code)
    }

    private fun switchToRoom(code: String) {
        roomMinimized = false
        if (code == currentRoomCode && ::roomLayout.isInitialized && roomLayout.visibility == View.VISIBLE && !emergencyMode) {
            return
        }
        val old = currentRoomCode
        if (old != null && old != code && !emergencyMode) markOffline(old)
        emergencyMode = false
        stopListening()
        stopPlaybackCompletely()
        joinRoom(code)
    }

    private fun stopPlaybackCompletely() {
        if (::streamExtractor.isInitialized) streamExtractor.cancel()
        pendingYoutubeId = null
        sawPlayback = false
        userPaused = false
        pausedForReturn = false
        backgroundPlay = false
        usingExo = false
        stopVlc()
        youtubeMode = false
        youtubePlaying = false
        youtubePositionSeconds = 0.0
        youtubeDurationSeconds = 0.0
        loadedUrl = null
        if (::playerWebView.isInitialized) {
            playerWebView.keepPlayingInBackground = false
            playerWebView.onPause()
            playerWebView.loadUrl("about:blank")
        }
        exoPlayer?.playWhenReady = false
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        PlaybackService.stop(this)
    }

    private fun silenceSideAudio() {
        if (::streamExtractor.isInitialized) streamExtractor.cancel()
        if (::playerWebView.isInitialized && usingExo) {
            playerWebView.keepPlayingInBackground = false
            playerWebView.onPause()
            playerWebView.loadUrl("about:blank")
        }
    }

    override fun onResume() {
        super.onResume()
        if (lobbyLayout.visibility == View.VISIBLE) refreshRooms()
        getSystemService(android.app.NotificationManager::class.java).cancel(88021)
    }

    override fun onPause() {
        if (roomMinimized) {
            keepPlaybackAlive()
            super.onPause()
            return
        }
        val wasPlaying = mediaIsPlaying()
        if (bgEnabled() && wasPlaying) {
            backgroundPlay = true
            playerWebView.keepPlayingInBackground = true
            playerWebView.onResume()
            if (usingExo) {
                exoPlayer?.setForegroundMode(true)
                exoPlayer?.playWhenReady = true
            } else if (usingVlc && vlcWantsPlay) {
                vlcPlayer?.play()
            }
            PlaybackService.start(this, displayTitle(), true)
        } else if (wasPlaying && !userPaused) {
            backgroundPlay = false
            pausedForReturn = true
            suppressSync = true
            if (usingExo) exoPlayer?.playWhenReady = false
            else if (usingVlc) vlcPlayer?.pause()
            else playerWebView.evaluateJavascript(
                "if(window.player&&player.pauseVideo){window.suppressUntil=Date.now()+4000;player.pauseVideo();}",
                null
            )
            playerContainer.postDelayed({ suppressSync = false }, 1500)
        } else {
            backgroundPlay = false
            PlaybackService.stop(this)
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        inBackground = true
        if (backgroundPlay) refreshNotification()
        AppForeground.stop()
    }

    override fun onStart() {
        AppForeground.start()
        roomMinimized = false
        if (RoomSession.active) {
            RoomSession.minimized = false
            RoomSession.publish()
        }
        inBackground = false
        if (::playerWebView.isInitialized) playerWebView.keepPlayingInBackground = false
        exoPlayer?.setForegroundMode(false)
        if (pausedForReturn && !userPaused) {
            pausedForReturn = false
            suppressSync = true
            if (usingExo) exoPlayer?.playWhenReady = true
            else if (usingVlc) {
                vlcWantsPlay = true
                vlcPlayer?.play()
            } else playerWebView.evaluateJavascript(
                "if(window.player&&player.playVideo){window.suppressUntil=Date.now()+2500;player.playVideo();}",
                null
            )
            if (::playerContainer.isInitialized) {
                playerContainer.postDelayed({
                    suppressSync = false
                    catchUpToRoom()
                }, 600)
            }
        } else {
            pausedForReturn = false
        }
        playbackService?.removePlaybackNotification()
        super.onStart()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation()
    }

    private var roomMinimized = false
    private var lastBackAt = 0L
    private var holdChrome = false

    @Deprecated("Back goes to the room list first")
    override fun onBackPressed() {
        if (fullscreen) {
            val now = System.currentTimeMillis()
            if (now - lastBackAt < 2000) {
                holdChrome = true
                setWatchFullscreen(false)
            } else {
                lastBackAt = now
                Toast.makeText(this, "Rotate to portrait to exit full screen", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (roomLayout.visibility == View.VISIBLE) {
            minimizeRoom()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = playerWebView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(playerWebView, true)
        playerWebView.webChromeClient = WebChromeClient()
        playerWebView.webViewClient = WebViewClient()
        playerWebView.addJavascriptInterface(YtBridge(), "Android")
    }

    private val exoListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (inBackground) syncBackgroundService(isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_BUFFERING) {
                setLocalBuffering(true)
            } else if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                if (playbackState == Player.STATE_READY && exoPlayer?.isPlaying == true) sawPlayback = true
                setLocalBuffering(false)
            }
            if (playbackState == Player.STATE_READY) {
                driveFallbackId = null
                driveRetried = false
                pendingYoutubeId = null
                acceptLocalEvents = true
                playerPlaceholder.visibility = View.GONE
            }
            if (playbackState == Player.STATE_ENDED) onTrackEnded()
        }

        override fun onPlayerError(error: PlaybackException) {
            val yt = pendingYoutubeId
            if (yt != null) {
                pendingYoutubeId = null
                playYoutubeEmbed(yt, (exoPlayer?.currentPosition ?: 0L) / 1000.0, true)
                return
            }
            val id = driveFallbackId
            if (id != null && !driveRetried) {
                driveRetried = true
                val key = driveResourceKey?.let { "&resourcekey=$it" } ?: ""
                playWithExoPlayer(
                    "https://drive.google.com/uc?export=download&id=$id&confirm=t$key",
                    (exoPlayer?.currentPosition ?: 0L) / 1000.0,
                    true
                )
                return
            }
            val damaged = directPlayUrl
            if (damaged != null && isGlitchError(error) && vlcTriedForUrl != damaged) {
                vlcTriedForUrl = damaged
                playWithVlc(damaged, (exoPlayer?.currentPosition ?: 0L) / 1000.0, !userPaused, directReferer)
                return
            }
            driveFallbackId = null
            recoverStoppedStream()
        }
    }

    private fun setupExoPlayer() {
        val sharedPlayer = exoPlayer ?: return
        sharedPlayer.removeListener(exoListener)
        sharedPlayer.addListener(exoListener)
        if (playerView == null) {
            playerView = PlayerView(this).apply {
                player = sharedPlayer
                useController = false
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                visibility = View.GONE
            }
            playerContainer.addView(playerView, 0)
        } else {
            playerView?.player = sharedPlayer
        }
    }

    private fun mediaIsPlaying(): Boolean {
        if (!::roomLayout.isInitialized || roomLayout.visibility != View.VISIBLE) return false
        if (loadedUrl.isNullOrBlank()) return false
        return if (usingVlc) {
            vlcWantsPlay
        } else if (usingExo) {
            exoPlayer?.playWhenReady == true && exoPlayer?.playbackState != Player.STATE_IDLE
        } else if (youtubeMode) {
            youtubePlaying
        } else {
            playPauseBtn.text == "Pause"
        }
    }

    private fun syncBackgroundService(playing: Boolean) {
        if (!inBackground || !bgEnabled()) return
        backgroundPlay = true
        PlaybackService.start(this, displayTitle(), playing)
    }

    private fun bgEnabled(): Boolean = prefs.getBoolean("bg_play_enabled", false)

    private fun refreshBgButton() {
        if (!::bgToggle.isInitialized) return
        val on = bgEnabled()
        bgToggle.text = if (on) "BG On" else "BG Off"
        bgToggle.setTextColor(if (on) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())
    }

    private fun playbackQuality(): String = prefs.getString("playback_quality", "auto") ?: "auto"

    private fun displayTitle(): String {
        val url = loadedUrl ?: return "Partypark"
        return titles[url] ?: "Now playing"
    }

    private fun refreshNotification() {
        if (!inBackground || !backgroundPlay || !bgEnabled()) return
        val playing = mediaIsPlaying()
        PlaybackService.start(this, displayTitle(), playing)
    }

    private fun showCreateDialog() {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(dp(20), dp(8), dp(20), 0)
        val input = EditText(this)
        input.hint = "Room name"
        val toggle = androidx.appcompat.widget.SwitchCompat(this)
        toggle.text = "Admin permission to everyone"
        toggle.setPadding(0, dp(12), 0, 0)
        wrap.addView(input)
        wrap.addView(toggle)
        AlertDialog.Builder(this)
            .setTitle("Create Room")
            .setView(wrap)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Room" }
                createRoom(name, toggle.isChecked)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showJoinDialog() {
        val input = EditText(this)
        input.hint = "Room code"
        AlertDialog.Builder(this)
            .setTitle("Join Room")
            .setView(input)
            .setPositiveButton("Join") { _, _ ->
                val code = input.text.toString().trim().uppercase()
                if (code.isNotEmpty()) joinRoom(code)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createRoom(name: String, everyone: Boolean) {
        val code = (1..6).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".random() }.joinToString("")
        val myName = myName()
        val myId = myDeviceId()
        val roomData = mapOf(
            "name" to name,
            "createdAt" to System.currentTimeMillis(),
            "creatorId" to myId,
            "everyoneAdmin" to everyone,
            "members" to mapOf(myId to myMemberData(myName))
        )
        db.child("rooms").child(code).setValue(roomData).addOnSuccessListener {
            postJoin(code, myName)
            enterRoom(code, name)
        }.addOnFailureListener {
            Toast.makeText(this, "Failed: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun joinRoom(code: String) {
        db.child("rooms").child(code).get().addOnSuccessListener { snap ->
            if (!snap.exists()) {
                Toast.makeText(this, "Room not found", Toast.LENGTH_SHORT).show()
                removeLocalRoom(code)
                refreshRooms()
                return@addOnSuccessListener
            }
            val name = snap.child("name").getValue(String::class.java) ?: "Room"
            val myName = prefs.getString("deviceName", "Guest") ?: "Guest"
            db.child("rooms").child(code).child("members").child(myDeviceId())
                .get()
                .addOnSuccessListener { member ->
                    val wasOnline = member.child("online").getValue(Boolean::class.java) == true
                    db.child("rooms").child(code).child("members").child(myDeviceId())
                        .setValue(myMemberData(myName))
                    watchMyPresence(code)
                    PersonalAccountSync.retireOldRoomMembers(this)
                    if (!wasOnline && !wipeRoom) postJoin(code, myName)
                    enterRoom(code, name)
                }
        }
    }

    private fun enterRoom(code: String, name: String) {
        saveJoined(code, name)
        currentRoomCode = code
        roomNameText.text = name
        roomCodeText.text = code
        publishMini(0L, 0L, false)
        lobbyLayout.visibility = View.GONE
        roomLayout.visibility = View.VISIBLE
        messages.clear()
        chatAdapter.notifyDataSetChanged()
        loadedUrl = null
        lastAppliedTs = 0L
        hidePlayerControls()
        showPlayerBox(false)
        overlayMessages.clear()
        overlayHidden = true
        overlayArmed = false
        fsChat.removeAllViews()
        fsChat.visibility = View.GONE
        clearReply()
        playerContainer.removeCallbacks(armOverlay)
        playerContainer.postDelayed(armOverlay, 1200)
        listenToRoom(code)
        publishMyPhoto()
        applyOrientation()
        if (wipeRoom) {
            wipeRoom = false
            playerContainer.post { clearRoomQuietly() }
        }
    }

    private fun openEmergencyRoom() {
        emergencyMode = true
        EmergencyRoom.markReady(this)
        currentRoomCode = EmergencyRoom.code(this)
        roomNameText.text = EmergencyRoom.name(this)
        roomCodeText.text = currentRoomCode
        publishMini(0L, 0L, false)
        lobbyLayout.visibility = View.GONE
        roomLayout.visibility = View.VISIBLE
        messages.clear()
        messages.addAll(EmergencyRoom.messages(this))
        chatAdapter.notifyDataSetChanged()
        if (messages.isNotEmpty()) chatList.scrollToPosition(messages.lastIndex)
        onlineCount.text = EmergencyRoom.members(this).toString()
        hidePlayerControls()
        val savedUrl = EmergencyRoom.url(this)
        if (savedUrl.isBlank()) {
            loadedUrl = null
            showPlayerBox(false)
        } else {
            loadedUrl = savedUrl
            acceptLocalEvents = true
            loadVideo(savedUrl, EmergencyRoom.position(this), true)
        }
        applyOrientation()
    }

    private fun editEmergencyCount() {
        val input = EditText(this)
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        input.setText(EmergencyRoom.members(this).toString())
        AlertDialog.Builder(this)
            .setTitle("Online")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val count = input.text.toString().trim().toIntOrNull() ?: 0
                EmergencyRoom.saveMembers(this, count)
                onlineCount.text = count.coerceAtLeast(0).toString()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun reportRoomListenerError(error: DatabaseError) {
        android.util.Log.w("PartyparkRoom", "Room listener cancelled: ${error.message}", error.toException())
        if (isFinishing || isDestroyed) return
        Toast.makeText(
            this,
            "Room connection error. Check room access and reconnect if needed.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun listenToRoom(code: String) {
        stopListening()
        listeningCode = code

        messageListener = object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                upsertMessage(messageFrom(snapshot))
            }
            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {
                upsertMessage(messageFrom(snapshot))
            }
            override fun onChildRemoved(snapshot: DataSnapshot) {
                val key = snapshot.key ?: return
                val index = messages.indexOfFirst { it.key == key }
                if (index >= 0) {
                    messages.removeAt(index)
                    chatAdapter.notifyItemRemoved(index)
                }
                overlayMessages.removeAll { it.key == key }
                renderOverlay()
            }
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("messages").addChildEventListener(messageListener!!)

        playerListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                onPlayerSnapshot(snapshot)
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("player").addValueEventListener(playerListener!!)

        queueListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val remote = mutableListOf<String>()
                for (child in snapshot.children) {
                    child.getValue(String::class.java)?.let { remote.add(it) }
                }
                if (remote != videoQueue) {
                    videoQueue.clear()
                    videoQueue.addAll(remote)
                    updateQueueText()
                }
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("queue").addValueEventListener(queueListener!!)

        historyListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val remote = mutableListOf<String>()
                for (child in snapshot.children) {
                    child.getValue(String::class.java)?.let { remote.add(it) }
                }
                if (remote != playHistory) {
                    playHistory.clear()
                    playHistory.addAll(remote)
                }
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("history").addValueEventListener(historyListener!!)

        membersListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                onlineMembers.clear()
                memberPhotos.clear()
                val myAccount = prefs.getString("personalUid", "")?.trim().orEmpty()
                val myEmail = prefs.getString("personalEmail", "")?.trim().orEmpty()
                for (child in snapshot.children) {
                    val photo = child.child("photo").getValue(String::class.java)
                    if (!photo.isNullOrBlank()) memberPhotos[child.key ?: ""] = photo
                    val memberAccount = child.child("accountUid").getValue(String::class.java)?.trim().orEmpty()
                    val memberEmail = child.child("accountEmail").getValue(String::class.java)?.trim().orEmpty()
                    val sameAccount = (myAccount.isNotEmpty() && memberAccount == myAccount) ||
                        (myEmail.isNotEmpty() && memberEmail.equals(myEmail, ignoreCase = true))
                    if (sameAccount && child.key != myDeviceId()) {
                        child.ref.removeValue()
                        continue
                    }
                    if (child.child("online").getValue(Boolean::class.java) != true) continue
                    onlineMembers.add(
                        OnlineMember(
                            child.key ?: "",
                            child.child("name").getValue(String::class.java) ?: "Guest",
                            child.child("avatar").getValue(String::class.java) ?: ""
                        )
                    )
                }
                onlineCount.text = onlineMembers.size.toString()
                if (::chatAdapter.isInitialized) chatAdapter.notifyDataSetChanged()
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("members").addValueEventListener(membersListener!!)

        roomMetaListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                creatorId = snapshot.child("creatorId").getValue(String::class.java) ?: creatorId
                everyoneAdmin = snapshot.child("everyoneAdmin").getValue(Boolean::class.java) == true
                adminIds.clear()
                for (child in snapshot.child("admins").children) {
                    if (child.getValue(Boolean::class.java) == true) child.key?.let { adminIds.add(it) }
                }
                val roomName = snapshot.child("name").getValue(String::class.java)
                if (!roomName.isNullOrBlank()) {
                    roomNameText.text = roomName
                    val position = when {
                        usingVlc -> vlcPlayer?.time ?: 0L
                        usingExo -> exoPlayer?.currentPosition ?: 0L
                        else -> RoomSession.positionMs
                    }
                    val duration = when {
                        usingVlc -> vlcPlayer?.length?.takeIf { it > 0L } ?: RoomSession.durationMs
                        usingExo -> exoPlayer?.duration?.takeIf { it > 0L } ?: RoomSession.durationMs
                        else -> RoomSession.durationMs
                    }
                    publishMini(position, duration, mediaIsPlaying())
                }
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).addValueEventListener(roomMetaListener!!)

        kickedListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (snapshot.getValue(Boolean::class.java) == true) {
                    Toast.makeText(this@RoomActivity, "You were removed from the room", Toast.LENGTH_SHORT).show()
                    removeLocalRoom(code)
                    leaveRoom()
                }
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("kicked").child(myDeviceId()).addValueEventListener(kickedListener!!)

        clockListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val incomingAt = longOf(snapshot, "at")
                // Firebase callbacks can arrive after a newer local/remote clock update.
                if (incomingAt <= 0L || incomingAt < clockAt) return
                clockPosition = numberOf(snapshot, "position")
                clockAt = incomingAt
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("clock").addValueEventListener(clockListener!!)

        bufferListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val now = System.currentTimeMillis()
                slowNames.clear()
                for (child in snapshot.children) {
                    val at = child.child("at").getValue(Long::class.java)
                        ?: child.child("at").getValue(Double::class.java)?.toLong()
                        ?: 0L
                    if (now - at > 20000) continue
                    slowNames.add(child.child("name").getValue(String::class.java) ?: "Someone")
                }
                refreshCaution()
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("buffering").addValueEventListener(bufferListener!!)

        typingListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val now = System.currentTimeMillis()
                typingNames.clear()
                for (child in snapshot.children) {
                    if (child.key == myDeviceId()) continue
                    val at = child.child("at").getValue(Long::class.java)
                        ?: child.child("at").getValue(Double::class.java)?.toLong()
                        ?: 0L
                    if (now - at > 4000) continue
                    typingNames.add(child.child("name").getValue(String::class.java) ?: "Someone")
                }
                showTyping()
            }
            override fun onCancelled(error: DatabaseError) { reportRoomListenerError(error) }
        }
        db.child("rooms").child(code).child("typing").addValueEventListener(typingListener!!)
    }

    private fun onPlayerSnapshot(snapshot: DataSnapshot) {
        val url = snapshot.child("url").getValue(String::class.java)
        if (url.isNullOrBlank()) {
            if (loadedUrl != null || playerContainer.visibility == View.VISIBLE) stopLocalVideo()
            showPlayerBox(false)
            return
        }
        showPlayerBox(true)
        val position = numberOf(snapshot, "position")
        val playing = snapshot.child("playing").getValue(Boolean::class.java) ?: true
        val actionTs = longOf(snapshot, "actionTs")
        val by = snapshot.child("by").getValue(String::class.java)
        lastBy = by

        // Ignore stale room commands even when local playback has drifted.
        // A seek/play/pause from an older action must never override a newer action.
        if (url == loadedUrl && by != myDeviceId() && actionTs > 0L && actionTs <= lastAppliedTs) return

        // The latest room state overrides any pending local resume after returning.
        userPaused = !playing
        pausedForReturn = false

        if (url != loadedUrl) {
            loadedUrl = url
            lastAppliedTs = actionTs
            val elapsed = if (playing && actionTs > 0) {
                ((System.currentTimeMillis() - actionTs) / 1000.0).coerceAtLeast(0.0)
            } else 0.0
            acceptLocalEvents = false
            showRemoteNotice(snapshot, by, actionTs)
            loadVideo(url, position + elapsed, playing)
            playerContainer.postDelayed({ acceptLocalEvents = true }, 12000)
            return
        }

        if (by == myDeviceId()) return
        showRemoteNotice(snapshot, by, actionTs)
        val rawElapsed = if (playing && actionTs > 0) {
            (System.currentTimeMillis() - actionTs) / 1000.0
        } else 0.0
        val elapsed = rawElapsed.coerceIn(0.0, 4.0)
        val target = position + elapsed
        lastAppliedTs = actionTs.coerceAtLeast(lastAppliedTs)
        considerRemote(target, playing)
    }

    private fun considerRemote(target: Double, playing: Boolean) {
        if (usingVlc) {
            val now = (vlcPlayer?.time ?: 0L) / 1000.0
            if (vlcWantsPlay == playing && kotlin.math.abs(now - target) < 1.5) return
            applyRemote(target, playing)
            return
        }
        if (usingExo) {
            val now = (exoPlayer?.currentPosition ?: 0L) / 1000.0
            val samePlay = exoPlayer?.playWhenReady == playing
            if (samePlay && kotlin.math.abs(now - target) < 1.5) return
            applyRemote(target, playing)
            return
        }
        if (!youtubeMode) return
        playerWebView.evaluateJavascript(
            "(function(){if(!window.player||!player.getCurrentTime)return '';" +
                "var on=player.getPlayerState&&player.getPlayerState()==1?1:0;" +
                "return player.getCurrentTime()+','+on;})()"
        ) { raw ->
            val parts = raw?.trim()?.trim('"')?.split(',')
            val now = parts?.getOrNull(0)?.toDoubleOrNull()
            val isPlaying = parts?.getOrNull(1) == "1"
            if (now != null && isPlaying == playing && kotlin.math.abs(now - target) < 1.5) return@evaluateJavascript
            applyRemote(target, playing)
        }
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            syncHeartbeat()
            playerContainer.postDelayed(this, 4000)
        }
    }

    private fun syncHeartbeat() {
        if (emergencyMode) return
        if (System.currentTimeMillis() < holdRoomClockUntil) return
        if (currentRoomCode == null || loadedUrl == null || localBuffering || !sawPlayback) return
        val playing = when {
            usingVlc -> vlcWantsPlay && vlcPlayer?.isPlaying == true
            usingExo -> exoPlayer?.isPlaying == true
            youtubeMode -> youtubePlaying
            else -> playPauseBtn.text == "Pause"
        }
        if (!playing) return
        if (usingVlc) {
            publishClock((vlcPlayer?.time ?: 0L) / 1000.0)
            return
        }
        if (usingExo) {
            publishClock((exoPlayer?.currentPosition ?: 0L) / 1000.0)
            return
        }
        if (!youtubeMode) return
        playerWebView.evaluateJavascript(
            "(function(){if(!window.player||!player.getCurrentTime||!player.getPlayerState)return '';" +
                "if(player.getPlayerState()!=1)return '';return ''+player.getCurrentTime();})()"
        ) { raw ->
            val t = raw?.trim()?.trim('"')?.toDoubleOrNull() ?: return@evaluateJavascript
            publishClock(t)
        }
    }

    private fun publishClock(position: Double) {
        if (emergencyMode) return
        val code = currentRoomCode ?: return
        val at = System.currentTimeMillis()
        clockPosition = position
        clockAt = at
        db.child("rooms").child(code).child("clock").setValue(mapOf("position" to position, "at" to at))
    }

    private fun pushState(position: Double, playing: Boolean, notice: String? = null) {
        if (emergencyMode) {
            EmergencyRoom.savePlayback(this, loadedUrl, position)
            return
        }
        if (applyingRemote) return
        val code = currentRoomCode ?: return
        val url = loadedUrl ?: return
        val ts = System.currentTimeMillis()
        lastAppliedTs = ts
        lastBy = myDeviceId()
        db.child("rooms").child(code).child("player").updateChildren(mapOf(
            "url" to url,
            "position" to position,
            "playing" to playing,
            "actionTs" to ts,
            "by" to myDeviceId(),
            "notice" to (notice ?: ""),
            "skip" to ""
        ))
    }

    private fun showRemoteNotice(snapshot: DataSnapshot, by: String?, actionTs: Long) {
        if (by == myDeviceId()) return
        val notice = snapshot.child("notice").getValue(String::class.java)
        if (notice.isNullOrBlank() || actionTs <= lastNoticeTs) return
        lastNoticeTs = actionTs
        flash(notice)
    }

    private fun applyRemote(position: Double, playing: Boolean) {
        applyingRemote = true
        holdRoomClockUntil = System.currentTimeMillis() + 3000
        clockPosition = position
        clockAt = System.currentTimeMillis()
        if (usingVlc) {
            vlcWantsPlay = playing
            vlcPlayer?.time = (position * 1000).toLong()
            if (playing) vlcPlayer?.play() else vlcPlayer?.pause()
        } else if (usingExo) {
            exoPlayer?.seekTo((position * 1000).toLong())
            if (playing) {
                exoPlayer?.volume = 1f
                exoPlayer?.playWhenReady = true
            } else {
                silenceSideAudio()
                exoPlayer?.pause()
                exoPlayer?.volume = 0f
            }
        } else if (youtubeMode) {
            val playJs = if (playing) "player.playVideo();" else "player.pauseVideo();"
            val js = "if(window.player&&player.seekTo){window.suppressUntil=Date.now()+1800;player.seekTo($position,true);$playJs}"
            playerWebView.evaluateJavascript(js, null)
        }
        playerContainer.postDelayed({ applyingRemote = false }, 1200)
    }

    private fun seekYoutube(deltaSec: Double) {
        // Keep the current playback state across both forward and backward seeks.
        // YouTube's allowSeekAhead=false can leave a backward seek stalled.
        val resumeAfterSeek = youtubePlaying
        val js = "(function(){if(!window.player||!player.getCurrentTime)return '';" +
            "var t=Math.max(0,player.getCurrentTime()+(" + deltaSec + "));" +
            "window.suppressUntil=Date.now()+3000;" +
            "player.seekTo(t,true);" +
            (if (resumeAfterSeek) "player.playVideo();" else "") +
            "return ''+t;})()"
        holdRoomClockUntil = System.currentTimeMillis() + 3000
        playerWebView.evaluateJavascript(js) { raw ->
            val t = raw?.trim()?.trim('"')?.toDoubleOrNull() ?: return@evaluateJavascript
            youtubePositionSeconds = t
            clockPosition = t
            clockAt = System.currentTimeMillis()
            publishClock(t)
            val notice = if (deltaSec > 0) "+10 by ${myName()}" else "-10 by ${myName()}"
            pushState(t, resumeAfterSeek, notice)
            flash(notice)
        }
    }

    private fun seekBy(deltaSec: Double) {
        if (loadedUrl == null) return
        if (usingVlc) {
            val now = (vlcPlayer?.time ?: 0L) / 1000.0
            val duration = (vlcPlayer?.length ?: 0L) / 1000.0
            var target = (now + deltaSec).coerceAtLeast(0.0)
            if (duration > 0) target = target.coerceAtMost(duration)
            holdRoomClockUntil = System.currentTimeMillis() + 6000
            clockPosition = target
            clockAt = System.currentTimeMillis()
            publishClock(target)
            val notice = if (deltaSec > 0) "+10 by ${myName()}" else "-10 by ${myName()}"
            val resume = vlcWantsPlay && !userPaused
            pushState(target, resume, notice)
            applyingRemote = true
            vlcPlayer?.time = (target * 1000).toLong()
            if (resume) vlcPlayer?.play()
            playerContainer.postDelayed({ applyingRemote = false }, 400)
            flash(notice)
            return
        }
        if (usingExo) {
            val now = (exoPlayer?.currentPosition ?: 0L) / 1000.0
            val duration = (exoPlayer?.duration ?: 0L) / 1000.0
            var target = (now + deltaSec).coerceAtLeast(0.0)
            if (duration > 0) target = target.coerceAtMost(duration)
            holdRoomClockUntil = System.currentTimeMillis() + 3000
            clockPosition = target
            clockAt = System.currentTimeMillis()
            publishClock(target)
            val notice = if (deltaSec > 0) "+10 by ${myName()}" else "-10 by ${myName()}"
            val resume = exoPlayer?.playWhenReady == true && !userPaused
            pushState(target, resume, notice)
            applyingRemote = true
            holdRoomClockUntil = System.currentTimeMillis() + 6000
            silenceSideAudio()
            exoPlayer?.seekTo((target * 1000).toLong())
            if (resume) exoPlayer?.play()
            playerContainer.postDelayed({ applyingRemote = false }, 400)
            flash(notice)
        }
    }

    private fun flash(text: String) {
        seekHint.text = text
        seekHint.visibility = View.VISIBLE
        seekHint.bringToFront()
        seekHint.removeCallbacks(hideHint)
        seekHint.postDelayed(hideHint, 1800)
    }

    private fun sendMessage() {
        val text = messageInput.text.toString().trim()
        if (text.isEmpty()) return
        if (emergencyMode) {
            val msg = ChatMessage(
                key = java.util.UUID.randomUUID().toString(),
                name = myName(),
                senderId = myDeviceId(),
                text = text,
                ts = System.currentTimeMillis(),
                kind = "chat",
                replyName = replyTo?.name,
                replyText = replyTo?.text,
                reactions = emptyMap(),
                avatar = Profile.avatar(this)
            )
            messages.add(msg)
            chatAdapter.notifyItemInserted(messages.lastIndex)
            chatList.scrollToPosition(messages.lastIndex)
            EmergencyRoom.saveMessages(this, messages)
            messageInput.text.clear()
            clearReply()
            return
        }
        val code = currentRoomCode ?: return
        val myName = prefs.getString("deviceName", "Guest") ?: "Guest"
        val payload = hashMapOf<String, Any>(
            "name" to myName,
            "senderId" to myDeviceId(),
            "avatar" to Profile.avatar(this),
            "text" to text,
            "kind" to "chat",
            "ts" to System.currentTimeMillis()
        )
        replyTo?.let {
            payload["replyName"] = it.name
            payload["replyText"] = it.text
        }
        db.child("rooms").child(code).child("messages").push().setValue(payload)
        messageInput.text.clear()
        clearReply()
        clearTyping()
    }

    private fun showRoomMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add("Settings")
        popup.menu.add("Clear chat")
        popup.menu.add("Clear video")
        popup.menu.add("Clear room")
        popup.menu.add("Share")
        popup.menu.add("Leave")
        popup.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Settings" -> showRoomSettings()
                "Clear chat" -> confirmClear("Clear chat", "Remove every message in this room?") { clearChat() }
                "Clear video" -> confirmClear("Clear video", "Remove the video from this room?") { clearVideo() }
                "Clear room" -> confirmClear("Clear room", "Remove the video and every message?") {
                    clearVideo()
                    clearChat()
                }
                "Share" -> shareRoom()
                "Leave" -> confirmLeaveRoom()
            }
            true
        }
        popup.show()
    }

    private fun confirmClear(title: String, message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Clear") { _, _ -> onYes() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun clearChat() {
        if (emergencyMode) {
            messages.clear()
            overlayMessages.clear()
            chatAdapter.notifyDataSetChanged()
            EmergencyRoom.saveMessages(this, messages)
            renderOverlay()
            return
        }
        val code = currentRoomCode ?: return
        db.child("rooms").child(code).child("messages").removeValue()
        messages.clear()
        overlayMessages.clear()
        chatAdapter.notifyDataSetChanged()
        renderOverlay()
    }

    private fun clearVideo() {
        if (emergencyMode) {
            EmergencyRoom.savePlayback(this, "", 0.0)
            stopLocalVideo()
            showPlayerBox(false)
            return
        }
        val code = currentRoomCode ?: return
        db.child("rooms").child(code).child("player").setValue(mapOf(
            "url" to "",
            "position" to 0.0,
            "playing" to false,
            "actionTs" to System.currentTimeMillis(),
            "by" to myDeviceId(),
            "skip" to ""
        ))
        db.child("rooms").child(code).child("queue").removeValue()
        db.child("rooms").child(code).child("history").removeValue()
        stopLocalVideo()
        showPlayerBox(false)
    }

    private fun stopLocalVideo() {
        loadedUrl = null
        youtubeMode = false
        sawPlayback = false
        localBuffering = false
        reportedBuffer = false
        videoQueue.clear()
        playHistory.clear()
        updateQueueText()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        if (::playerWebView.isInitialized) playerWebView.loadUrl("about:blank")
        playerView?.visibility = View.GONE
        hidePlayerControls()
        if (::bufferSpinner.isInitialized) bufferSpinner.visibility = View.GONE
    }

    private fun showPlayerBox(show: Boolean) {
        if (!::playerContainer.isInitialized) return
        if (!show && fullscreen) {
            forcedFullscreen = false
            holdChrome = true
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            setWatchFullscreen(false)
        }
        playerContainer.visibility = if (show) View.VISIBLE else View.GONE
        val queue = findViewById<View>(R.id.queue_text)
        queue.visibility = if (show && !fullscreen) View.VISIBLE else View.GONE
    }

    private fun showRoomCardMenu(entry: RoomEntry, anchor: View) {
        val popup = PopupMenu(this, anchor)
        val label = if (RoomLock.isLocked(this, entry.code)) "Remove lock" else "Room lock"
        popup.menu.add(label)
        popup.menu.add("Delete")
        popup.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Room lock" -> RoomLock.showSettings(this, entry.code)
                "Remove lock" -> RoomLock.confirmRemove(this, entry.code) { wipe ->
                    if (wipe) wipeRoomContent(entry.code)
                }
                "Delete" -> confirmDelete(entry)
            }
            true
        }
        popup.show()
    }

    private fun wipeRoomContent(code: String) {
        db.child("rooms").child(code).child("messages").removeValue()
        db.child("rooms").child(code).child("queue").removeValue()
        db.child("rooms").child(code).child("history").removeValue()
        db.child("rooms").child(code).child("player").setValue(mapOf(
            "url" to "",
            "position" to 0.0,
            "playing" to false,
            "actionTs" to System.currentTimeMillis(),
            "by" to myDeviceId(),
            "skip" to ""
        ))
    }

    private fun clearRoomQuietly() {
        clearVideo()
        clearChat()
    }

    private fun rememberTitle(url: String) {
        val known = titles[url]
        if (!known.isNullOrBlank()) {
            if (::videoTitle.isInitialized && controlsVisible) videoTitle.text = known
            return
        }
        Thread {
            val found = VideoTitles.lookup(url) ?: return@Thread
            titles[url] = found
            runOnUiThread {
                if (!isDestroyed && ::videoTitle.isInitialized && controlsVisible) videoTitle.text = found
                if (!isDestroyed && RoomSession.active) {
                    RoomSession.title = found
                    RoomSession.publish()
                }
            }
        }.start()
    }

    private fun showMediaSources(replace: Boolean) {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(dp(20), dp(8), dp(20), 0)
        val input = EditText(this)
        input.hint = "Paste a video link"
        val paste = MaterialButton(this)
        paste.text = if (replace) "Use this link" else "Add this link"
        val youtube = MaterialButton(this)
        youtube.text = "YouTube"
        val playlist = MaterialButton(this)
        playlist.text = "Playlist"
        wrap.addView(input)
        wrap.addView(paste)
        wrap.addView(youtube)
        wrap.addView(playlist)
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (replace) "Load Video" else "Add Video")
            .setView(wrap)
            .setNegativeButton("Cancel", null)
            .create()
        paste.setOnClickListener {
            val url = input.text.toString().trim()
            if (url.isEmpty()) return@setOnClickListener
            dialog.dismiss()
            if (replace) loadAndSync(url) else addToQueue(url)
        }
        youtube.setOnClickListener {
            dialog.dismiss()
            openYoutubePicker()
        }
        playlist.setOnClickListener {
            dialog.dismiss()
            pickFromPlaylists()
        }
        dialog.show()
    }

    private fun openYoutubePicker() {
        PickBus.onRoomPick = { url, title, top ->
            runOnUiThread {
                titles[url] = title
                if (top) videoQueue.add(0, url) else videoQueue.add(url)
                updateQueueText()
                syncQueue()
                Toast.makeText(this, "Queue: ${videoQueue.size}", Toast.LENGTH_SHORT).show()
                if (loadedUrl.isNullOrBlank()) playNextFromQueue()
            }
        }
        startActivity(Intent(this, YoutubePickActivity::class.java)
            .putExtra(YoutubePickActivity.EXTRA_MODE, YoutubePickActivity.MODE_ROOM))
    }

    private fun pickFromPlaylists() {
        val lists = PlaylistStore.load(this)
        if (lists.isEmpty()) {
            Toast.makeText(this, "No playlists yet. Create one from Home.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = lists.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Playlist")
            .setItems(names) { _, which -> askPlaylistMode(lists[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askPlaylistMode(playlist: UserPlaylist) {
        if (playlist.videos.isEmpty()) {
            Toast.makeText(this, "This playlist is empty", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(playlist.name)
            .setItems(arrayOf("Add whole playlist", "Choose videos")) { _, which ->
                if (which == 0) {
                    playlist.videos.forEach { titles[it.url] = it.title }
                    addMany(playlist.videos.map { it.url })
                } else {
                    chooseVideos(playlist)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseVideos(playlist: UserPlaylist) {
        val labels = playlist.videos.map { it.title.ifBlank { it.url } }.toTypedArray()
        val checked = BooleanArray(labels.size)
        AlertDialog.Builder(this)
            .setTitle(playlist.name)
            .setMultiChoiceItems(labels, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton("Done") { _, _ ->
                val picked = playlist.videos.filterIndexed { index, _ -> checked[index] }
                picked.forEach { titles[it.url] = it.title }
                addMany(picked.map { it.url })
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addMany(urls: List<String>) {
        if (urls.isEmpty()) return
        videoQueue.addAll(urls)
        updateQueueText()
        syncQueue()
        Toast.makeText(this, "Added ${urls.size}", Toast.LENGTH_SHORT).show()
        if (loadedUrl.isNullOrBlank()) playNextFromQueue()
    }

    private fun onTrackEnded() {
        playNextFromQueue()
    }

    private fun addToQueue(url: String) {
        videoQueue.add(url)
        updateQueueText()
        syncQueue()
        Toast.makeText(this, "Added. Queue: ${videoQueue.size}", Toast.LENGTH_SHORT).show()
        if (loadedUrl.isNullOrBlank()) playNextFromQueue()
    }

    private fun playNextFromQueue(fromUser: Boolean = false) {
        if (videoQueue.isEmpty()) {
            if (fromUser) Toast.makeText(this, "No next video", Toast.LENGTH_SHORT).show()
            return
        }
        val current = loadedUrl
        if (!current.isNullOrBlank()) playHistory.add(current)
        val next = videoQueue.removeAt(0)
        updateQueueText()
        syncQueue()
        syncHistory()
        if (fromUser) loadAndSync(next, "${myName()} changed the next video")
        else loadAndSync(next)
        refreshNotification()
    }

    private fun playPrevious() {
        if (playHistory.isEmpty()) {
            Toast.makeText(this, "No previous video", Toast.LENGTH_SHORT).show()
            return
        }
        val previous = playHistory.removeAt(playHistory.lastIndex)
        val current = loadedUrl
        if (!current.isNullOrBlank()) videoQueue.add(0, current)
        updateQueueText()
        syncQueue()
        syncHistory()
        loadAndSync(previous, "${myName()} changed the previous video")
        refreshNotification()
    }

    private fun syncHistory() {
        if (emergencyMode) return
        val code = currentRoomCode ?: return
        db.child("rooms").child(code).child("history").setValue(playHistory.toList())
    }

    
    private fun showQueueDialog() {
        if (videoQueue.isEmpty()) {
            Toast.makeText(this, "Queue is empty", Toast.LENGTH_SHORT).show()
            return
        }
        rememberPlaylistTitles()
        val dialogView = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@RoomActivity)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                600
            )
        }
        val queueItems = videoQueue.toMutableList()
        var touchHelper: ItemTouchHelper? = null
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            inner class H(v: View) : RecyclerView.ViewHolder(v) {
                val title: TextView = v.findViewById(R.id.video_title)
                val handle: TextView = v.findViewById(R.id.drag_handle)
            }
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = android.view.LayoutInflater.from(parent.context).inflate(R.layout.item_playlist_video, parent, false)
                return H(v)
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val h = holder as H
                val url = queueItems[position]
                h.title.text = knownTitle(url) ?: "Loading title…"
                h.itemView.findViewById<TextView>(R.id.video_url).text = url
                if (knownTitle(url) == null && titleLookups.add(url)) {
                    Thread {
                        val found = VideoTitles.lookup(url)
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            titles[url] = found?.takeIf { !VideoTitles.needsLookup(it, url) }
                                ?: url.substringAfterLast('/').substringBefore('?').take(48).ifBlank { "Video" }
                            val index = queueItems.indexOf(url)
                            if (index >= 0) notifyItemChanged(index)
                        }
                    }.start()
                }
                h.handle.setOnTouchListener { _, e ->
                    if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) touchHelper?.startDrag(h)
                    false
                }
            }
            override fun getItemCount() = queueItems.size
            fun move(from: Int, to: Int) {
                if (from == to || from !in queueItems.indices || to !in queueItems.indices) return
                val item = queueItems.removeAt(from)
                queueItems.add(to, item)
                notifyItemMoved(from, to)
            }
        }
        val callback = object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                adapter.move(vh.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, dir: Int) {}
            override fun isLongPressDragEnabled() = false
        }
        touchHelper = ItemTouchHelper(callback)
        list.adapter = adapter
        touchHelper.attachToRecyclerView(list)
        dialogView.addView(list)
        AlertDialog.Builder(this)
            .setTitle("Queue")
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                videoQueue.clear()
                videoQueue.addAll(queueItems)
                updateQueueText()
                syncQueue()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateQueueText() {
        if (::queueText.isInitialized) queueText.text = "Queue: ${videoQueue.size}"
    }

    private fun syncQueue() {
        if (emergencyMode) return
        val code = currentRoomCode ?: return
        db.child("rooms").child(code).child("queue").setValue(videoQueue.toList())
    }

    private fun showPlayerSettings() {
        val speeds = arrayOf("0.5x", "0.75x", "1x", "1.25x", "1.5x", "2x")
        val speedValues = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val items = arrayOf(
            "Speed: ${playbackSpeed}x",
            if (captionsOn) "Captions: On" else "Captions: Off",
            "Quality: ${qualityLabel()}"
        )
        AlertDialog.Builder(this)
            .setTitle("Player settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this)
                        .setTitle("Playback speed")
                        .setItems(speeds) { _, i ->
                            playbackSpeed = speedValues[i]
                            applySpeed()
                        }
                        .show()
                    1 -> {
                        captionsOn = !captionsOn
                        applyCaptions()
                        Toast.makeText(this, if (captionsOn) "Captions on" else "Captions off", Toast.LENGTH_SHORT).show()
                    }
                    2 -> AlertDialog.Builder(this)
                        .setTitle("Quality")
                        .setItems(arrayOf("144p", "High", "Auto")) { _, i ->
                            val value = arrayOf("144", "high", "auto")[i]
                            prefs.edit().putString("playback_quality", value).apply()
                            reloadCurrentQuality()
                        }
                        .show()
                }
            }
            .show()
    }

    private fun qualityLabel(): String = when (prefs.getString("playback_quality", "auto")) {
        "144" -> "144p"
        "high" -> "High"
        else -> "Auto"
    }

    private fun reloadCurrentQuality() {
        val url = loadedUrl ?: return
        val id = youtubeId(url) ?: return
        val pos = if (usingExo) (exoPlayer?.currentPosition ?: 0L) / 1000.0 else 0.0
        val playing = if (usingExo) exoPlayer?.playWhenReady == true else if (youtubeMode) youtubePlaying else playPauseBtn.text == "Pause"
        playYoutube(id, pos, playing)
    }

    private fun applySpeed() {
        if (usingVlc) {
            vlcPlayer?.rate = playbackSpeed
        } else if (usingExo) {
            exoPlayer?.setPlaybackSpeed(playbackSpeed)
        } else if (youtubeMode) {
            playerWebView.evaluateJavascript(
                "if(window.player&&player.setPlaybackRate)player.setPlaybackRate($playbackSpeed);",
                null
            )
        }
    }

    private fun applyCaptions() {
        if (youtubeMode) {
            val js = if (captionsOn) {
                "if(window.player){try{player.loadModule('captions');player.setOption('captions','track',{languageCode:'en'});}catch(e){}}"
            } else {
                "if(window.player){try{player.unloadModule('captions');player.setOption('captions','track',{});}catch(e){}}"
            }
            playerWebView.evaluateJavascript(js, null)
        }
        ytPlayCover.visibility = if (youtubeMode && !captionsOn) View.GONE else ytPlayCover.visibility
    }

    private fun loadAndSync(url: String, notice: String? = null) {
        if (emergencyMode) {
            loadedUrl = url
            acceptLocalEvents = true
            EmergencyRoom.savePlayback(this, url, 0.0)
            if (!notice.isNullOrBlank()) flash(notice)
            loadVideo(url, 0.0, true)
            return
        }
        val code = currentRoomCode ?: return
        loadedUrl = url
        acceptLocalEvents = false
        lastBy = myDeviceId()
        val ts = System.currentTimeMillis()
        lastAppliedTs = ts
        if (!notice.isNullOrBlank()) {
            lastNoticeTs = ts
            flash(notice)
        }
        db.child("rooms").child(code).child("player").setValue(mapOf(
            "url" to url,
            "position" to 0.0,
            "playing" to true,
            "actionTs" to ts,
            "by" to myDeviceId(),
            "notice" to (notice ?: ""),
            "skip" to ""
        ))
        loadVideo(url, 0.0, true)
        playerContainer.postDelayed({ acceptLocalEvents = true }, 12000)
    }

    private fun loadVideo(url: String, startSec: Double, playing: Boolean) {
        vlcTriedForUrl = null
        showPlayerBox(true)
        rememberTitle(url)
        playerPlaceholder.visibility = View.GONE
        driveFallbackId = null
        youtubeMode = false
        val yt = youtubeId(url)
        val vimeo = vimeoId(url)
        val daily = dailymotionId(url)
        val drive = driveId(url)
        when {
            isDirectVideo(url) -> playWithExoPlayer(url, startSec, playing)
            yt != null -> playYoutube(yt, startSec, playing)
            vimeo != null -> playEmbed("https://player.vimeo.com/video/$vimeo?autoplay=1&playsinline=1")
            daily != null -> playEmbed("https://www.dailymotion.com/embed/video/$daily?autoplay=1")
            drive != null -> playDrive(drive, startSec, playing)
            else -> playPage(url)
        }
    }

    private fun playDrive(id: String, startSec: Double, playing: Boolean) {
        driveFallbackId = id
        driveRetried = false
        driveResourceKey = resourceKeyFrom(loadedUrl)
        pendingYoutubeId = null
        playerPlaceholder.visibility = View.VISIBLE
        playerPlaceholder.text = "Loading video…"
        streamExtractor.extractDrive(id) { direct ->
            if (loadedUrl == null || driveId(loadedUrl!!) != id) return@extractDrive
            val key = driveResourceKey?.let { "&resourcekey=$it" } ?: ""
            val download = "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t$key"
            playWithExoPlayer(direct ?: download, startSec, playing, "https://drive.google.com/")
        }
    }

    private fun showWeb() {
        usingExo = false
        stopVlc()
        exoPlayer?.playWhenReady = false
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        playerView?.visibility = View.GONE
        playerWebView.resumeTimers()
        playerWebView.onResume()
        playerWebView.visibility = View.VISIBLE
    }

    private fun playWithExoPlayer(url: String, startSec: Double, playing: Boolean, referer: String? = null) {
        playExtracted(url, null, startSec, playing, referer)
    }

    private fun playExtracted(
        videoUrl: String,
        audioUrl: String?,
        startSec: Double,
        playing: Boolean,
        referer: String?
    ) {
        stopVlc()
        directPlayUrl = videoUrl
        directReferer = referer
        usingExo = true
        youtubeMode = false
        quietWebPlayers()
        playerView?.visibility = View.VISIBLE
        val startMs = (startSec * 1000).toLong().coerceAtLeast(0L)
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(StreamExtractor.UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20000)
            .setReadTimeoutMs(20000)
        if (referer != null) {
            http.setDefaultRequestProperties(mapOf("Referer" to referer, "Origin" to referer.trimEnd('/')))
        }
        val separateAudio = audioUrl?.takeIf { !isMuxedVideo(videoUrl) }
        val video = createMediaSource(videoUrl, http)
        val source = if (separateAudio == null) {
            video
        } else {
            MergingMediaSource(true, true, video, createMediaSource(separateAudio, http))
        }
        exoPlayer?.playWhenReady = false
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        exoPlayer?.setMediaSource(source, startMs)
        exoPlayer?.prepare()
        exoPlayer?.playWhenReady = playing
    }

    private fun createMediaSource(url: String, http: DefaultHttpDataSource.Factory): MediaSource {
        val normalized = url.substringBefore('#').lowercase()
        val item = MediaItem.fromUri(url)
        return when {
            Regex("\\.m3u8(?:$|[?])").containsMatchIn(normalized) ->
                HlsMediaSource.Factory(http).createMediaSource(item)
            Regex("\\.mpd(?:$|[?])").containsMatchIn(normalized) ->
                DashMediaSource.Factory(http).createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(http).createMediaSource(item)
        }
    }

    private fun isMuxedVideo(url: String): Boolean {
        val itag = Regex("[?&]itag=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return itag == 18 || itag == 22 || itag == 37
    }

    private fun quietWebPlayers() {
        if (::streamExtractor.isInitialized) streamExtractor.cancel()
        if (!::playerWebView.isInitialized) return
        playerWebView.onPause()
        playerWebView.loadUrl("about:blank")
        playerWebView.visibility = View.GONE
    }

    private fun playYoutube(id: String, startSec: Double, playing: Boolean) {
        pendingYoutubeId = id
        youtubePlaying = false
        youtubePositionSeconds = startSec.coerceAtLeast(0.0)
        youtubeDurationSeconds = 0.0
        youtubeMode = false
        usingExo = true
        extractorBusyForPlayback = true
        playerPlaceholder.visibility = View.VISIBLE
        playerPlaceholder.text = "Loading video…"
        if (::playerWebView.isInitialized) {
            playerWebView.onPause()
            playerWebView.loadUrl("about:blank")
            playerWebView.visibility = View.GONE
        }
        streamExtractor.extractYoutube(id, playbackQuality()) { video, audio ->
            extractorBusyForPlayback = false
            if (loadedUrl == null || youtubeId(loadedUrl!!) != id) return@extractYoutube
            if (video == null) {
                playYoutubeEmbed(id, startSec, playing)
            } else {
                playExtracted(video, audio, startSec, playing, "https://www.youtube.com/")
            }
        }
    }

    private fun playYoutubeEmbed(id: String, startSec: Double, playing: Boolean) {
        pendingYoutubeId = null
        youtubePlaying = false
        youtubePositionSeconds = startSec.coerceAtLeast(0.0)
        youtubeDurationSeconds = 0.0
        showWeb()
        youtubeMode = true
        playerPlaceholder.visibility = View.GONE
        val start = startSec.toInt().coerceAtLeast(0)
        val autoplay = if (playing) 1 else 0
        val quality = when (playbackQuality()) {
            "144" -> "tiny"
            "high" -> "hd1080"
            else -> "default"
        }
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="referrer" content="strict-origin-when-cross-origin">
              <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
              <style>
                html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}
                #wrap{position:relative;width:100%;height:100%;background:#000}
                #player{width:100%;height:100%}
                #cover{display:none!important}
              </style>
            </head>
            <body>
              <div id="wrap">
                <div id="player"></div>
                <div id="cover"></div>
              </div>
              <script src="https://www.youtube.com/iframe_api"></script>
              <script>
                var player;
                window.suppressUntil = 0;
                function cover(show){var c=document.getElementById('cover'); if(c) c.style.display=show?'block':'none';}
                function onYouTubeIframeAPIReady() {
                  player = new YT.Player('player', {
                    width: '100%',
                    height: '100%',
                    videoId: '$id',
                    playerVars: {
                      autoplay: $autoplay,
                      playsinline: 1,
                      controls: 0,
                      disablekb: 1,
                      fs: 0,
                      rel: 0,
                      modestbranding: 1,
                      iv_load_policy: 3,
                      cc_load_policy: 0,
                      start: $start,
                      origin: '$APP_ORIGIN'
                    },
                    events: {
                      onReady: function(e){
                        try { e.target.setPlaybackQuality('$quality'); } catch (err) {}
                        if ($autoplay === 1) e.target.playVideo();
                      },
                      onStateChange: onPlayerStateChange
                    }
                  });
                }
                function onPlayerStateChange(e) {
                  cover(e.data !== 1);
                  if (!player || !player.getCurrentTime) return;
                  try { Android.onPlayback(player.getCurrentTime(), e.data === YT.PlayerState.PLAYING); } catch (err) {}
                  if (Date.now() < window.suppressUntil) return;
                  if (e.data === YT.PlayerState.PLAYING) Android.onBuffer(false);
                  else if (e.data === YT.PlayerState.BUFFERING) Android.onBuffer(true);
                  if (e.data === YT.PlayerState.ENDED) Android.onEnded();
                }
                setInterval(function() {
                  if (!player || !player.getPlayerState) return;
                  var state = player.getPlayerState();
                  Android.onBuffer(state === YT.PlayerState.BUFFERING);
                  try { Android.onPlayback(player.getCurrentTime(), state === YT.PlayerState.PLAYING); } catch (err) {}
                }, 1000);
              </script>
            </body>
            </html>
        """.trimIndent()
        playerWebView.loadDataWithBaseURL(APP_ORIGIN, html, "text/html", "UTF-8", null)
    }

    private fun playEmbed(embedUrl: String) {
        youtubePlaying = false
        youtubePositionSeconds = 0.0
        youtubeDurationSeconds = 0.0
        showWeb()
        youtubeMode = false
        val safe = embedUrl.replace("\"", "")
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="referrer" content="strict-origin-when-cross-origin">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <style>html,body{margin:0;background:#000;height:100%}iframe{border:0;width:100%;height:100%}</style>
            </head>
            <body>
              <iframe src="$safe" allow="autoplay; encrypted-media; picture-in-picture" allowfullscreen></iframe>
            </body>
            </html>
        """.trimIndent()
        playerWebView.loadDataWithBaseURL(APP_ORIGIN, html, "text/html", "UTF-8", null)
    }

    private fun playPage(url: String) {
        showWeb()
        youtubeMode = false
        playerWebView.loadUrl(url)
    }

    @Suppress("DEPRECATION")
    private fun showRotateHint() {
        AlertDialog.Builder(this)
            .setTitle("Full screen")
            .setMessage("Rotate your phone to landscape mode to enter full screen. Only the movie will play. Rotate back to portrait to exit.")
            .setPositiveButton("OK", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun applyOrientation() {
        val inRoom = roomLayout.visibility == View.VISIBLE
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (!landscape && !forcedFullscreen) holdChrome = false
        setWatchFullscreen(inRoom && !loadedUrl.isNullOrBlank() && !holdChrome && (landscape || forcedFullscreen))
    }

    private fun toggleManualFullscreen() {
        if (currentRoomCode == null) return
        if (fullscreen) {
            forcedFullscreen = false
            holdChrome = true
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            setWatchFullscreen(false)
        } else {
            forcedFullscreen = true
            holdChrome = false
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            setWatchFullscreen(true)
        }
    }

    @Suppress("DEPRECATION")
    private fun setWatchFullscreen(on: Boolean) {
        if (on == fullscreen) return
        fullscreen = on
        val header = findViewById<View>(R.id.room_header)
        val buttons = findViewById<View>(R.id.video_buttons)
        val queue = findViewById<View>(R.id.queue_text)
        val messageBar = findViewById<View>(R.id.message_bar)
        val playerLp = playerContainer.layoutParams as LinearLayout.LayoutParams
        if (on) {
            supportActionBar?.hide()
            header.visibility = View.GONE
            buttons.visibility = View.GONE
            queue.visibility = View.GONE
            chatList.visibility = View.GONE
            messageBar.visibility = View.GONE
            findViewById<View>(R.id.typing_text).visibility = View.GONE
            findViewById<View>(R.id.reply_bar).visibility = View.GONE
            playerLp.height = 0
            playerLp.weight = 1f
            hidePlayerControls()
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        } else {
            supportActionBar?.show()
            header.visibility = View.VISIBLE
            buttons.visibility = View.VISIBLE
            queue.visibility = View.VISIBLE
            chatList.visibility = View.VISIBLE
            messageBar.visibility = View.VISIBLE
            if (replyTo != null) replyBar.visibility = View.VISIBLE
            showTyping()
            playerLp.height = dp(220)
            playerLp.weight = 0f
            overlayHidden = true
            fsChat.visibility = View.GONE
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
        playerContainer.layoutParams = playerLp
    }

    private fun setupPlayerControls() {
        playerContainer.keepScreenOn = true
        playPauseBtn.setOnClickListener { onPlayPauseClicked() }
        playerSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) positionText.text = formatTime(progress.toLong())
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                userSeeking = true
                playerControls.removeCallbacks(hideControls)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                userSeeking = false
                val sec = seekBar.progress / 1000.0
                holdRoomClockUntil = System.currentTimeMillis() + 3000
                clockPosition = sec
                clockAt = System.currentTimeMillis()
                publishClock(sec)
                if (usingVlc) {
                    pushState(sec, vlcWantsPlay)
                    applyingRemote = true
                    vlcPlayer?.time = seekBar.progress.toLong()
                    if (vlcWantsPlay) vlcPlayer?.play()
                    playerContainer.postDelayed({ applyingRemote = false }, 400)
                } else if (usingExo) {
                    pushState(sec, exoPlayer?.playWhenReady == true)
                    applyingRemote = true
                    exoPlayer?.seekTo(seekBar.progress.toLong())
                    playerContainer.postDelayed({ applyingRemote = false }, 400)
                } else if (youtubeMode) {
                    val js = "if(window.player&&player.seekTo){window.suppressUntil=Date.now()+1800;player.seekTo($sec,true);}"
                    playerWebView.evaluateJavascript(js, null)
                    pushState(sec, youtubePlaying)
                }
                scheduleHideControls()
            }
        })
    }

    private val progressTick = object : Runnable {
        override fun run() {
            val hasMedia = !loadedUrl.isNullOrBlank()
            if (hasMedia && !inBackground && !userSeeking) refreshProgress()
            val delayMs = if (hasMedia) 500L else 2000L
            playerContainer.postDelayed(this, delayMs)
        }
    }

    private fun refreshProgress() {
        if (userSeeking) return
        if (usingVlc) {
            bindTimes(vlcPlayer?.time ?: 0L, vlcPlayer?.length ?: 0L, vlcWantsPlay)
            return
        }
        if (usingExo) {
            bindTimes(exoPlayer?.currentPosition ?: 0L, exoPlayer?.duration ?: 0L, playbackShownPlaying())
            return
        }
        if (!youtubeMode) return
        playerWebView.evaluateJavascript(
            "(function(){if(!window.player||!player.getCurrentTime||!player.getDuration)return '';" +
                "var st=player.getPlayerState?player.getPlayerState():-1;" +
                "return player.getCurrentTime()+','+player.getDuration()+','+(st===1?'1':'0');})()"
        ) { raw ->
            if (userSeeking) return@evaluateJavascript
            val parts = raw?.trim()?.trim('"')?.split(',') ?: return@evaluateJavascript
            val pos = parts.getOrNull(0)?.toDoubleOrNull() ?: return@evaluateJavascript
            val dur = parts.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            youtubePositionSeconds = pos
            youtubeDurationSeconds = dur
            youtubePlaying = parts.getOrNull(2) == "1"
            bindTimes((pos * 1000).toLong(), (dur * 1000).toLong(), youtubePlaying)
        }
    }

    private fun bindTimes(positionMs: Long, durationMs: Long, playing: Boolean) {
        if (durationMs > 0) {
            val max = durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            if (playerSeek.max != max) playerSeek.max = max
            playerSeek.progress = positionMs.coerceIn(0L, max.toLong()).toInt()
            durationText.text = formatTime(durationMs)
        }
        positionText.text = formatTime(positionMs.coerceAtLeast(0L))
        playPauseBtn.text = if (playing) "Pause" else "Play"
        if (emergencyMode) EmergencyRoom.savePlayback(this, loadedUrl, positionMs / 1000.0)
        publishMini(positionMs, durationMs, playing)
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun togglePlayerControls() {
        if (controlsVisible) hidePlayerControls() else showPlayerControls()
    }

    private fun showPlayerControls() {
        if (loadedUrl == null) return
        controlsVisible = true
        playerControls.visibility = View.VISIBLE
        playerSettings.visibility = View.VISIBLE
        videoTitle.text = displayTitle()
        videoTitle.visibility = View.VISIBLE
        refreshCaution()
        playerControls.bringToFront()
        playerSettings.bringToFront()
        bufferCaution.bringToFront()
        videoTitle.bringToFront()
        refreshProgress()
        scheduleHideControls()
    }

    private fun hidePlayerControls() {
        controlsVisible = false
        if (::playerControls.isInitialized) {
            playerControls.removeCallbacks(hideControls)
            playerControls.visibility = View.GONE
        }
        if (::playerSettings.isInitialized) playerSettings.visibility = View.GONE
        if (::videoTitle.isInitialized) videoTitle.visibility = View.GONE
        refreshCaution()
    }

    private fun scheduleHideControls() {
        playerControls.removeCallbacks(hideControls)
        val playing = when {
            usingVlc -> vlcPlayer?.isPlaying == true
            usingExo -> exoPlayer?.isPlaying == true
            else -> playPauseBtn.text == "Pause"
        }
        if (playing) playerControls.postDelayed(hideControls, 3000)
    }

    private fun playbackShownPlaying(): Boolean {
        return when {
            usingVlc -> vlcWantsPlay
            usingExo -> {
                val player = exoPlayer
                player != null &&
                    player.playWhenReady &&
                    player.playbackState != Player.STATE_IDLE &&
                    player.playbackState != Player.STATE_ENDED
            }
            youtubeMode -> youtubePlaying
            else -> ::playPauseBtn.isInitialized && playPauseBtn.text == "Pause"
        }
    }

    private fun recoverStoppedStream() {
        val url = loadedUrl ?: return
        val now = System.currentTimeMillis()
        val pos = (exoPlayer?.currentPosition ?: 0L) / 1000.0
        if (now - lastStreamReloadAt < 20000L) {
            exoPlayer?.playWhenReady = false
            playPauseBtn.text = "Play"
            Toast.makeText(this, "Playback stopped. Tap Play to try again.", Toast.LENGTH_SHORT).show()
            return
        }
        lastStreamReloadAt = now
        Toast.makeText(this, "Stream stopped. Loading it again from here.", Toast.LENGTH_SHORT).show()
        loadVideo(url, pos, !userPaused)
    }

    private fun onPlayPauseClicked() {
        if (loadedUrl == null) return
        if (usingVlc) {
            val playingNow = vlcWantsPlay
            val pos = (vlcPlayer?.time ?: 0L) / 1000.0
            userPaused = playingNow
            vlcWantsPlay = !playingNow
            if (playingNow) vlcPlayer?.pause() else {
                sawPlayback = true
                vlcPlayer?.play()
            }
            val notice = if (playingNow) "${myName()} paused the video" else "${myName()} played the video"
            pushState(pos, !playingNow, notice)
            flash(notice)
            playPauseBtn.text = if (playingNow) "Play" else "Pause"
            scheduleHideControls()
            refreshNotification()
            return
        }
        if (usingExo) {
            val player = exoPlayer
            val playingNow = playbackShownPlaying()
            val pos = (player?.currentPosition ?: 0L) / 1000.0
            userPaused = playingNow
            if (playingNow) {
                player?.pause()
                player?.volume = 0f
                silenceSideAudio()
            } else if (player == null || player.playbackState == Player.STATE_IDLE || player.playerError != null) {
                sawPlayback = true
                lastStreamReloadAt = 0L
                loadVideo(loadedUrl ?: return, pos, true)
            } else {
                sawPlayback = true
                player.volume = 1f
                player.play()
            }
            val notice = if (playingNow) "${myName()} paused the video" else "${myName()} played the video"
            pushState(pos, !playingNow, notice)
            flash(notice)
            playPauseBtn.text = if (playingNow) "Play" else "Pause"
        } else if (youtubeMode) {
            val willPause = youtubePlaying
            userPaused = willPause
            if (!willPause) sawPlayback = true
            playerWebView.evaluateJavascript(
                "(function(){if(!window.player||!player.getPlayerState)return '';" +
                    "var st=player.getPlayerState();var t=player.getCurrentTime();" +
                    "window.suppressUntil=Date.now()+1800;" +
                    "if(st===1){player.pauseVideo();return t+',0';}player.playVideo();return t+',1';})()"
            ) { raw ->
                val parts = raw?.trim()?.trim('"')?.split(',') ?: return@evaluateJavascript
                val t = parts.getOrNull(0)?.toDoubleOrNull() ?: return@evaluateJavascript
                val playing = parts.getOrNull(1) == "1"
                userPaused = !playing
                if (playing) sawPlayback = true
                val notice = if (playing) "${myName()} played the video" else "${myName()} paused the video"
                pushState(t, playing, notice)
                flash(notice)
                playPauseBtn.text = if (playing) "Pause" else "Play"
            }
        }
        scheduleHideControls()
        refreshNotification()
    }

    private fun shareRoom() {
        val code = currentRoomCode ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, code)
        }
        startActivity(Intent.createChooser(intent, "Share room"))
    }

    private fun confirmLeaveRoom() {
        AlertDialog.Builder(this)
            .setMessage("Do you want to leave the room?")
            .setPositiveButton("Leave") { _, _ -> leaveRoom() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun minimizeRoom() {
        if (currentRoomCode == null && !emergencyMode) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        roomMinimized = true
        val position = when {
            usingVlc -> vlcPlayer?.time ?: 0L
            usingExo -> exoPlayer?.currentPosition ?: 0L
            else -> 0L
        }
        val duration = when {
            usingVlc -> vlcPlayer?.length?.takeIf { it > 0L } ?: 0L
            usingExo -> exoPlayer?.duration?.takeIf { it > 0L } ?: 0L
            else -> 0L
        }
        publishMini(position, duration, mediaIsPlaying())
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    private fun keepPlaybackAlive() {
        if (!mediaIsPlaying()) return
        playerWebView.keepPlayingInBackground = true
        playerWebView.onResume()
        if (usingExo) {
            exoPlayer?.setForegroundMode(true)
            exoPlayer?.playWhenReady = true
        } else if (usingVlc && vlcWantsPlay) {
            vlcPlayer?.play()
        }
    }

    private fun onMinimizedAppHidden() {
        if (!roomMinimized) return
        val wasPlaying = mediaIsPlaying()
        if (bgEnabled() && wasPlaying) {
            backgroundPlay = true
            keepPlaybackAlive()
            PlaybackService.start(this, displayTitle(), true)
            return
        }
        pauseLocalPlayback()
    }

    private fun pauseLocalPlayback() {
        backgroundPlay = false
        pausedForReturn = true
        suppressSync = true
        exoPlayer?.playWhenReady = false
        exoPlayer?.pause()
        if (usingVlc) {
            vlcWantsPlay = false
            vlcPlayer?.pause()
        }
        if (::playerWebView.isInitialized) {
            playerWebView.keepPlayingInBackground = false
            playerWebView.onPause()
            playerWebView.evaluateJavascript(
                "(function(){var nodes=document.querySelectorAll('video,audio');for(var i=0;i<nodes.length;i++){nodes[i].pause();nodes[i].muted=true;}})()",
                null
            )
        }
        PlaybackService.stop(this)
        if (::playerContainer.isInitialized) playerContainer.postDelayed({ suppressSync = false }, 1500)
    }

    private fun onMinimizedAppShown() {
        if (!roomMinimized) return
        if (pausedForReturn && !userPaused) {
            pausedForReturn = false
            suppressSync = true
            if (usingExo) exoPlayer?.playWhenReady = true
            else if (usingVlc) {
                vlcWantsPlay = true
                vlcPlayer?.play()
            } else playerWebView.evaluateJavascript(
                "if(window.player&&player.playVideo){window.suppressUntil=Date.now()+2500;player.playVideo();}",
                null
            )
            if (::playerContainer.isInitialized) {
                playerContainer.postDelayed({
                    suppressSync = false
                    catchUpToRoom()
                }, 600)
            }
        }
        backgroundPlay = false
        PlaybackService.stop(this)
    }

    private fun publishMini(positionMs: Long, durationMs: Long, playing: Boolean) {
        if (currentRoomCode == null && !emergencyMode) return
        RoomSession.active = true
        RoomSession.minimized = roomMinimized
        RoomSession.roomName = if (::roomNameText.isInitialized) roomNameText.text.toString().ifBlank { "Room" } else "Room"
        val name = if (loadedUrl == null) "Nothing playing" else displayTitle()
        RoomSession.title = if (name == "Partypark") "Nothing playing" else name
        RoomSession.positionMs = positionMs.coerceAtLeast(0L)
        RoomSession.durationMs = durationMs.coerceAtLeast(0L)
        RoomSession.playing = playing
        RoomSession.publish()
    }

    private fun leaveRoom() {
        roomMinimized = false
        RoomSession.clear()
        val code = currentRoomCode
        if (code != null && !emergencyMode) markOffline(code)
        holdChrome = false
        setWatchFullscreen(false)
        stopListening()
        currentRoomCode = null
        messages.clear()
        chatAdapter.notifyDataSetChanged()
        stopPlaybackCompletely()
        finish()
    }

    private fun confirmDelete(entry: RoomEntry) {
        AlertDialog.Builder(this)
            .setTitle("Delete room")
            .setMessage("Delete ${entry.name}? This removes it for everyone.")
            .setPositiveButton("Delete") { _, _ ->
                db.child("rooms").child(entry.code).removeValue()
                removeLocalRoom(entry.code)
                refreshRooms()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun stopListening() {
        val code = listeningCode ?: return
        playerListener?.let { db.child("rooms").child(code).child("player").removeEventListener(it) }
        messageListener?.let { db.child("rooms").child(code).child("messages").removeEventListener(it) }
        queueListener?.let { db.child("rooms").child(code).child("queue").removeEventListener(it) }
        historyListener?.let { db.child("rooms").child(code).child("history").removeEventListener(it) }
        membersListener?.let { db.child("rooms").child(code).child("members").removeEventListener(it) }
        typingListener?.let { db.child("rooms").child(code).child("typing").removeEventListener(it) }
        roomMetaListener?.let { db.child("rooms").child(code).removeEventListener(it) }
        kickedListener?.let {
            db.child("rooms").child(code).child("kicked").child(myDeviceId()).removeEventListener(it)
        }
        clockListener?.let { db.child("rooms").child(code).child("clock").removeEventListener(it) }
        bufferListener?.let { db.child("rooms").child(code).child("buffering").removeEventListener(it) }
        clearBufferReport()
        playerListener = null
        messageListener = null
        queueListener = null
        historyListener = null
        membersListener = null
        typingListener = null
        roomMetaListener = null
        kickedListener = null
        clockListener = null
        bufferListener = null
        listeningCode = null
    }

    private fun setLocalBuffering(on: Boolean) {
        if (!::bufferSpinner.isInitialized) return
        if (System.currentTimeMillis() < holdRoomClockUntil) return
        if (on == localBuffering) return
        localBuffering = on
        bufferSpinner.visibility = if (on) View.VISIBLE else View.GONE
        if (on) bufferSpinner.bringToFront()
        val code = currentRoomCode
        if (!sawPlayback || code == null || emergencyMode) return
        if (on) {
            reportedBuffer = true
            db.child("rooms").child(code).child("buffering").child(myDeviceId())
                .setValue(mapOf("name" to myName(), "at" to System.currentTimeMillis()))
        } else if (reportedBuffer) {
            reportedBuffer = false
            clearBufferReport()
            catchUpToRoom()
        }
    }

    private fun clearBufferReport() {
        if (emergencyMode) return
        val code = currentRoomCode ?: return
        db.child("rooms").child(code).child("buffering").child(myDeviceId()).removeValue()
    }

    private fun catchUpToRoom() {
        if (System.currentTimeMillis() < holdRoomClockUntil) return
        if (clockAt <= 0L || loadedUrl == null || userPaused) return
        val elapsed = ((System.currentTimeMillis() - clockAt) / 1000.0).coerceIn(0.0, 60.0)
        val target = clockPosition + elapsed
        if (usingVlc) {
            val local = (vlcPlayer?.time ?: 0L) / 1000.0
            if (kotlin.math.abs(target - local) > 3.0) {
                applyingRemote = true
                vlcWantsPlay = true
                vlcPlayer?.time = (target * 1000).toLong()
                vlcPlayer?.play()
                playerContainer.postDelayed({ applyingRemote = false }, 1200)
            }
            return
        }
        if (usingExo) {
            val local = (exoPlayer?.currentPosition ?: 0L) / 1000.0
            if (kotlin.math.abs(target - local) > 3.0) {
                applyingRemote = true
                exoPlayer?.seekTo((target * 1000).toLong())
                exoPlayer?.playWhenReady = true
                playerContainer.postDelayed({ applyingRemote = false }, 1200)
            }
            return
        }
        if (!youtubeMode) return
        playerWebView.evaluateJavascript(
            "(function(){if(!window.player||!player.getCurrentTime)return '';return ''+player.getCurrentTime();})()"
        ) { raw ->
            val now = raw?.trim()?.trim('"')?.toDoubleOrNull() ?: return@evaluateJavascript
            if (kotlin.math.abs(target - now) <= 3.0) return@evaluateJavascript
            applyingRemote = true
            val js = "if(window.player&&player.seekTo){window.suppressUntil=Date.now()+1800;player.seekTo($target,true);player.playVideo();}"
            playerWebView.evaluateJavascript(js, null)
            playerContainer.postDelayed({ applyingRemote = false }, 1200)
        }
    }

    private fun refreshCaution() {
        if (!::bufferCaution.isInitialized) return
        bufferCaution.visibility = if (controlsVisible && slowNames.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun showSlowMembers() {
        val body = if (slowNames.isEmpty()) "The connection is fine now" else slowNames.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("Slow connection")
            .setMessage(body)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun refreshRooms() {
        val codes = joinedRooms()
        if (codes.isEmpty()) {
            roomItems.clear()
            roomAdapter.notifyDataSetChanged()
            roomsEmpty.visibility = View.VISIBLE
            return
        }
        var pending = codes.size
        val found = mutableListOf<RoomEntry>()
        for (code in codes) {
            db.child("rooms").child(code).get().addOnCompleteListener { task ->
                val snap = task.result
                if (task.isSuccessful && snap != null && snap.exists()) {
                    val name = snap.child("name").getValue(String::class.java)
                        ?: prefs.getString("roomName_$code", "Room")
                        ?: "Room"
                    found.add(RoomEntry(code, name))
                } else if (task.isSuccessful) {
                    removeLocalRoom(code)
                }
                pending--
                if (pending == 0) {
                    roomItems.clear()
                    roomItems.addAll(found)
                    roomAdapter.notifyDataSetChanged()
                    roomsEmpty.visibility = if (roomItems.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun joinedRooms(): MutableList<String> {
        val raw = prefs.getString("joinedRooms", "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
    }

    private fun saveJoined(code: String, name: String) {
        val list = joinedRooms()
        list.remove(code)
        list.add(0, code)
        prefs.edit().putString("joinedRooms", list.joinToString(",")).putString("roomName_$code", name).apply()
    }

    private fun removeLocalRoom(code: String) {
        val list = joinedRooms()
        list.remove(code)
        prefs.edit().putString("joinedRooms", list.joinToString(",")).remove("roomName_$code").apply()
    }

    private fun myDeviceId(): String {
        return prefs.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("deviceId", it).apply()
        }
    }

    private fun numberOf(snapshot: DataSnapshot, key: String): Double {
        val value = snapshot.child(key).value
        return if (value is Number) value.toDouble() else 0.0
    }

    private fun longOf(snapshot: DataSnapshot, key: String): Long {
        val value = snapshot.child(key).value
        return if (value is Number) value.toLong() else 0L
    }

    private fun isDirectVideo(url: String): Boolean {
        val path = url.lowercase().substringBefore('#')
        return Regex("\\.(mp4|webm|mkv|mov|m4v|ogv|m3u8|mpd)($|\\?)").containsMatchIn(path)
    }

    private fun youtubeId(url: String): String? {
        val patterns = listOf(
            Regex("youtu\\.be/([\\w-]{11})"),
            Regex("[?&]v=([\\w-]{11})"),
            Regex("youtube\\.com/embed/([\\w-]{11})"),
            Regex("youtube\\.com/shorts/([\\w-]{11})"),
            Regex("youtube\\.com/live/([\\w-]{11})")
        )
        return patterns.firstNotNullOfOrNull { it.find(url)?.groupValues?.get(1) }
    }

    private fun vimeoId(url: String): String? {
        return Regex("vimeo\\.com/(?:video/)?(\\d+)").find(url)?.groupValues?.get(1)
    }

    private fun dailymotionId(url: String): String? {
        return Regex("(?:dailymotion\\.com/(?:embed/)?video|dai\\.ly)/([a-zA-Z0-9]+)").find(url)?.groupValues?.get(1)
    }

    private fun driveId(url: String): String? {
        if (!url.contains("drive.google.com") && !url.contains("docs.google.com") && !url.contains("drive.usercontent.google.com")) {
            return null
        }
        return Regex("/d/([a-zA-Z0-9_-]+)").find(url)?.groupValues?.get(1)
            ?: Regex("[?&]id=([a-zA-Z0-9_-]+)").find(url)?.groupValues?.get(1)
    }

    private fun resourceKeyFrom(url: String?): String? {
        if (url == null) return null
        return Regex("[?&]resourcekey=([^&#]+)").find(url)?.groupValues?.get(1)
    }


    private fun isGlitchError(error: PlaybackException): Boolean {
        return error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
    }

    private fun playWithVlc(url: String, startSec: Double, playing: Boolean, referer: String?) {
        try {
            usingVlc = true
            usingExo = false
            youtubeMode = false
            vlcWantsPlay = playing
            vlcStartMs = (startSec * 1000).toLong().coerceAtLeast(0L)
            vlcSeekedStart = vlcStartMs == 0L
            quietWebPlayers()
            exoPlayer?.playWhenReady = false
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
            playerView?.visibility = View.GONE
            val layout = vlcLayout ?: VLCVideoLayout(this).also {
                it.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                playerContainer.addView(it, 0)
                vlcLayout = it
            }
            layout.visibility = View.VISIBLE
            val lib = libVlc ?: LibVLC(this, arrayListOf("--avcodec-hw=none", "--network-caching=2000")).also {
                libVlc = it
            }
            if (referer != null) lib.setUserAgent(StreamExtractor.UA, StreamExtractor.UA)
            val player = vlcPlayer ?: MediaPlayer(lib).also { created ->
                created.attachViews(layout, null, false, false)
                created.setEventListener { event ->
                    runOnUiThread {
                        if (!usingVlc) return@runOnUiThread
                        when (event.type) {
                            MediaPlayer.Event.Buffering -> {
                                val playing = created.isPlaying
                                setLocalBuffering(!playing && event.buffering < 90f)
                            }
                            MediaPlayer.Event.Playing -> {
                                setLocalBuffering(false)
                                sawPlayback = true
                                acceptLocalEvents = true
                                playerPlaceholder.visibility = View.GONE
                                if (!vlcSeekedStart) {
                                    vlcSeekedStart = true
                                    if (vlcStartMs > 0L) created.time = vlcStartMs
                                }
                                if (::playPauseBtn.isInitialized && vlcWantsPlay) playPauseBtn.text = "Pause"
                            }
                            MediaPlayer.Event.Paused -> setLocalBuffering(false)
                            MediaPlayer.Event.EndReached -> onTrackEnded()
                            MediaPlayer.Event.EncounteredError -> {
                                usingVlc = false
                                vlcWantsPlay = false
                                created.stop()
                                vlcLayout?.visibility = View.GONE
                                recoverStoppedStream()
                            }
                        }
                    }
                }
                vlcPlayer = created
                created
            }
            player.stop()
            val media = Media(lib, Uri.parse(url))
            media.setHWDecoderEnabled(false, false)
            media.addOption(":codec=avcodec")
            media.addOption(":avcodec-hw=none")
            media.addOption(":avcodec-error-resilience=1")
            media.addOption(":http-user-agent=" + StreamExtractor.UA)
            if (referer != null) media.addOption(":http-referrer=$referer")
            player.media = media
            media.release()
            playerPlaceholder.visibility = View.GONE
            if (playing) player.play() else player.pause()
        } catch (error: Exception) {
            usingVlc = false
            vlcWantsPlay = false
            recoverStoppedStream()
        }
    }

    private fun stopVlc() {
        usingVlc = false
        vlcWantsPlay = false
        vlcPlayer?.stop()
        vlcLayout?.visibility = View.GONE
    }

    private fun releaseVlc() {
        stopVlc()
        vlcPlayer?.detachViews()
        vlcPlayer?.release()
        vlcPlayer = null
        libVlc?.release()
        libVlc = null
        vlcLayout?.let { playerContainer.removeView(it) }
        vlcLayout = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        if (::playerContainer.isInitialized) {
            playerContainer.removeCallbacks(heartbeat)
            playerContainer.removeCallbacks(progressTick)
            playerContainer.removeCallbacks(armOverlay)
        }
        if (::playerControls.isInitialized) playerControls.removeCallbacks(hideControls)
        if (::messageInput.isInitialized) messageInput.removeCallbacks(typingIdle)
        currentRoomCode?.let { markOffline(it) }
        if (::streamExtractor.isInitialized) streamExtractor.cancel()
        PickBus.onRoomPick = null
        if (!backgroundPlay || !bgEnabled()) PlaybackService.stop(this)
        stopListening()
        releaseVlc()
        exoPlayer?.removeListener(exoListener)
        playerView?.player = null
        exoPlayer = null
        if (playbackBound) {
            unbindService(playbackConnection)
            playbackBound = false
        }
        playbackService = null
        if (live === this) live = null
        if (RoomSession.onLeave != null) RoomSession.clear()
        super.onDestroy()
    }

    inner class YtBridge {
        @JavascriptInterface
        fun onPlayback(position: Double, playing: Boolean) {
            runOnUiThread {
                if (!youtubeMode) return@runOnUiThread
                youtubePositionSeconds = position.coerceAtLeast(0.0)
                youtubePlaying = playing
                // The WebView's YouTube overlay already handles the paused-state cover.
                // Keep the separate Android overlay hidden to avoid drawing a second black circle.
                ytPlayCover.visibility = View.GONE
                if (::playPauseBtn.isInitialized) playPauseBtn.text = if (playing) "Pause" else "Play"
            }
        }

        @JavascriptInterface
        fun onBuffer(buffering: Boolean) {
            runOnUiThread {
                if (!youtubeMode) return@runOnUiThread
                if (!buffering) sawPlayback = true
                setLocalBuffering(buffering)
            }
        }

        @JavascriptInterface
        fun onEnded() {
            runOnUiThread { onTrackEnded() }
        }
    }

    private fun rememberPlaylistTitles() {
        PlaylistStore.load(this).forEach { playlist ->
            playlist.videos.forEach { video ->
                if (!VideoTitles.needsLookup(video.title, video.url)) titles[video.url] = video.title
            }
        }
    }

    private fun knownTitle(url: String): String? {
        val cached = titles[url]
        if (!cached.isNullOrBlank() && !VideoTitles.needsLookup(cached, url)) return cached
        return null
    }

    private fun myMemberData(name: String): Map<String, Any> {
        return mapOf(
            "name" to name,
            "online" to true,
            "avatar" to Profile.avatar(this),
            "accountUid" to (prefs.getString("personalUid", "") ?: ""),
            "accountEmail" to (prefs.getString("personalEmail", "") ?: ""),
            "seen" to System.currentTimeMillis()
        )
    }

    private fun watchMyPresence(code: String) {
        db.child("rooms").child(code).child("members").child(myDeviceId())
            .onDisconnect()
            .updateChildren(mapOf("online" to false))
    }

    private fun postJoin(code: String, name: String) {
        db.child("rooms").child(code).child("messages").push().setValue(
            mapOf(
                "name" to name,
                "senderId" to myDeviceId(),
                "text" to "$name joined the room",
                "kind" to "join",
                "ts" to System.currentTimeMillis()
            )
        )
    }

    private fun markOffline(code: String) {
        if (emergencyMode) return
        db.child("rooms").child(code).child("members").child(myDeviceId()).child("online").setValue(false)
        db.child("rooms").child(code).child("typing").child(myDeviceId()).removeValue()
    }

    private fun pulseTyping(text: String) {
        if (emergencyMode) return
        val code = currentRoomCode ?: return
        messageInput.removeCallbacks(typingIdle)
        if (text.isBlank()) {
            clearTyping()
            return
        }
        val myName = prefs.getString("deviceName", "Guest") ?: "Guest"
        db.child("rooms").child(code).child("typing").child(myDeviceId()).setValue(
            mapOf("name" to myName, "at" to System.currentTimeMillis())
        )
        messageInput.postDelayed(typingIdle, 2500)
    }

    private fun clearTyping() {
        if (emergencyMode) return
        val code = currentRoomCode ?: return
        db.child("rooms").child(code).child("typing").child(myDeviceId()).removeValue()
    }

    private fun showTyping() {
        if (!::typingText.isInitialized) return
        if (typingNames.isEmpty() || fullscreen) {
            typingText.visibility = View.GONE
        } else {
            typingText.visibility = View.VISIBLE
            typingText.text = when (typingNames.size) {
                1 -> "${typingNames[0]} is typing"
                2 -> "${typingNames[0]} and ${typingNames[1]} are typing"
                else -> "${typingNames[0]} and ${typingNames.size - 1} others are typing"
            }
        }
        if (fullscreen && fsChat.visibility == View.VISIBLE) renderOverlay()
    }

    private fun clearReply() {
        replyTo = null
        if (::replyBar.isInitialized) replyBar.visibility = View.GONE
    }

    private fun publishMyPhoto() {
        if (emergencyMode) return
        val code = currentRoomCode ?: return
        val id = myDeviceId()
        Thread {
            val photo = ProfilePhoto.tinyBase64(this) ?: ""
            runOnUiThread {
                if (currentRoomCode != code) return@runOnUiThread
                db.child("rooms").child(code).child("members").child(id).child("photo").setValue(photo)
            }
        }.start()
    }

    private fun showProfile(id: String, name: String) {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.gravity = android.view.Gravity.CENTER_HORIZONTAL
        wrap.setPadding(dp(24), dp(20), dp(24), dp(8))
        val face = ImageView(this)
        val size = dp(220)
        face.layoutParams = LinearLayout.LayoutParams(size, size)
        face.setImageBitmap(ProfilePhoto.circle(memberPhotos[id], name, size))
        val label = TextView(this)
        label.text = name.ifBlank { "Guest" }
        label.setTextColor(android.graphics.Color.WHITE)
        label.textSize = 20f
        label.gravity = android.view.Gravity.CENTER
        label.setPadding(0, dp(14), 0, 0)
        wrap.addView(face)
        wrap.addView(label)
        AlertDialog.Builder(this)
            .setView(wrap)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showMembers() {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(dp(16), dp(8), dp(16), dp(8))
        if (onlineMembers.isEmpty()) {
            val empty = TextView(this)
            empty.text = "Nobody is online"
            empty.setTextColor(android.graphics.Color.WHITE)
            wrap.addView(empty)
        }
        for (member in onlineMembers) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.setPadding(0, dp(8), 0, dp(8))
            val face = ImageView(this)
            val faceSize = dp(36)
            face.layoutParams = LinearLayout.LayoutParams(faceSize, faceSize)
            face.setImageBitmap(ProfilePhoto.circle(memberPhotos[member.id], member.name, faceSize))
            face.setOnClickListener { showProfile(member.id, member.name) }
            val label = TextView(this)
            label.text = member.name
            label.setTextColor(android.graphics.Color.WHITE)
            label.textSize = 16f
            label.setPadding(dp(10), 0, dp(8), 0)
            label.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            label.setOnClickListener { showProfile(member.id, member.name) }
            row.addView(face)
            row.addView(label)
            if (canKick(member.id)) {
                val kick = TextView(this)
                kick.text = "Kick"
                kick.setTextColor(0xFFF87171.toInt())
                kick.textSize = 14f
                kick.setOnClickListener { kickMember(member) }
                row.addView(kick)
            }
            wrap.addView(row)
        }
        AlertDialog.Builder(this)
            .setTitle("Online (${onlineMembers.size})")
            .setView(wrap)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun canKick(targetId: String): Boolean {
        if (targetId.isBlank() || targetId == myDeviceId() || targetId == creatorId) return false
        if (everyoneAdmin) return true
        if (myDeviceId() == creatorId) return true
        return adminIds.contains(myDeviceId())
    }

    private fun kickMember(member: OnlineMember) {
        val code = currentRoomCode ?: return
        db.child("rooms").child(code).child("kicked").child(member.id).setValue(true)
        db.child("rooms").child(code).child("members").child(member.id).removeValue()
        db.child("rooms").child(code).child("admins").child(member.id).removeValue()
        Toast.makeText(this, "${member.name} removed", Toast.LENGTH_SHORT).show()
    }

    private fun showRoomSettings() {
        val options = mutableListOf("Rename")
        if (myDeviceId() == creatorId) options.add("Promote as admin")
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(options.toTypedArray()) { _, which ->
                if (options[which] == "Rename") renameRoom() else promoteAdmins()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun renameRoom() {
        val code = currentRoomCode ?: return
        val input = EditText(this)
        input.setText(roomNameText.text)
        AlertDialog.Builder(this)
            .setTitle("Rename room")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Room" }
                if (emergencyMode) {
                    EmergencyRoom.saveName(this, name)
                    roomNameText.text = name
                    return@setPositiveButton
                }
                db.child("rooms").child(code).child("name").setValue(name)
                roomNameText.text = name
                prefs.edit().putString("roomName_$code", name).apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promoteAdmins() {
        val code = currentRoomCode ?: return
        if (onlineMembers.isEmpty()) {
            Toast.makeText(this, "Nobody else is here", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = onlineMembers.map { it.name }.toTypedArray()
        val checked = onlineMembers.map { adminIds.contains(it.id) }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Promote as admin")
            .setMultiChoiceItems(labels, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton("Save") { _, _ ->
                onlineMembers.forEachIndexed { index, member ->
                    val ref = db.child("rooms").child(code).child("admins").child(member.id)
                    if (checked[index] && member.id != creatorId) ref.setValue(true) else ref.removeValue()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun messageFrom(snapshot: DataSnapshot): ChatMessage {
        val reactions = linkedMapOf<String, Pair<String, String>>()
        for (child in snapshot.child("reactions").children) {
            val id = child.key ?: continue
            val emoji = child.child("emoji").getValue(String::class.java)
                ?: child.getValue(String::class.java)
                ?: continue
            val name = child.child("name").getValue(String::class.java) ?: "Someone"
            reactions[id] = emoji to name
        }
        val ts = snapshot.child("ts").getValue(Long::class.java)
            ?: snapshot.child("ts").getValue(Double::class.java)?.toLong()
            ?: 0L
        return ChatMessage(
            key = snapshot.key ?: "",
            name = snapshot.child("name").getValue(String::class.java) ?: "",
            senderId = snapshot.child("senderId").getValue(String::class.java) ?: "",
            text = snapshot.child("text").getValue(String::class.java) ?: "",
            ts = ts,
            kind = snapshot.child("kind").getValue(String::class.java) ?: "chat",
            replyName = snapshot.child("replyName").getValue(String::class.java),
            replyText = snapshot.child("replyText").getValue(String::class.java),
            reactions = reactions,
            avatar = snapshot.child("avatar").getValue(String::class.java) ?: ""
        )
    }

    private fun upsertMessage(msg: ChatMessage): Boolean {
        val index = messages.indexOfFirst { it.key == msg.key && msg.key.isNotEmpty() }
        if (index >= 0) {
            messages[index] = msg
            chatAdapter.notifyItemChanged(index)
            val overlayIndex = overlayMessages.indexOfFirst { it.key == msg.key }
            if (overlayIndex >= 0) {
                overlayMessages[overlayIndex] = msg
                renderOverlay()
            }
            return false
        }
        messages.add(msg)
        chatAdapter.notifyItemInserted(messages.lastIndex)
        chatList.scrollToPosition(messages.lastIndex)
        if (overlayArmed && fullscreen && msg.kind == "chat") {
            overlayHidden = false
            overlayMessages.add(msg)
            while (overlayMessages.size > 6) overlayMessages.removeAt(0)
            renderOverlay()
            playerContainer.removeCallbacks(hideOverlay)
            playerContainer.postDelayed(hideOverlay, 4000)
        }
        return true
    }

    private fun renderOverlay() {
        if (!::fsChat.isInitialized) return
        fsChat.removeAllViews()
        if (!fullscreen || overlayHidden || overlayMessages.isEmpty()) {
            fsChat.visibility = View.GONE
            return
        }
        fsChat.visibility = View.VISIBLE
        val mineId = myDeviceId()
        val myName = prefs.getString("deviceName", "Guest") ?: "Guest"
        for (msg in overlayMessages) {
            val mine = msg.senderId == mineId || (msg.senderId.isEmpty() && msg.name == myName)
            val column = LinearLayout(this)
            column.orientation = LinearLayout.VERTICAL
            column.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            column.gravity = android.view.Gravity.END
            if (!mine) {
                val whoRow = LinearLayout(this)
                whoRow.orientation = LinearLayout.HORIZONTAL
                whoRow.gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
                val face = ImageView(this)
                val faceSize = dp(22)
                face.layoutParams = LinearLayout.LayoutParams(faceSize, faceSize)
                face.setImageBitmap(ProfilePhoto.circle(memberPhotos[msg.senderId], msg.name, faceSize))
                face.setOnClickListener { showProfile(msg.senderId, msg.name) }
                val who = TextView(this)
                who.text = msg.name
                who.setTextColor(0xFFF0AB9D.toInt())
                who.textSize = 11f
                who.setPadding(dp(6), 0, 0, 0)
                who.setOnClickListener { showProfile(msg.senderId, msg.name) }
                whoRow.addView(face)
                whoRow.addView(who)
                column.addView(whoRow)
            }
            val bubble = TextView(this)
            bubble.text = msg.text
            bubble.setTextColor(android.graphics.Color.WHITE)
            bubble.textSize = 14f
            bubble.maxWidth = dp(200)
            bubble.setPadding(dp(10), dp(6), dp(10), dp(6))
            bubble.setBackgroundResource(if (mine) R.drawable.bg_bubble_mine else R.drawable.bg_bubble_other)
            column.addView(bubble)
            fsChat.addView(column)
        }
        if (typingNames.isNotEmpty()) {
            val typing = TextView(this)
            typing.text = "${typingNames.joinToString(", ")} is typing"
            typing.setTextColor(0xFFC4B5FD.toInt())
            typing.textSize = 12f
            fsChat.addView(typing)
        }
    }

    private fun showMessageMenu(msg: ChatMessage) {
        if (msg.kind == "join" || fullscreen) return
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(dp(16), dp(12), dp(16), dp(4))
        val time = TextView(this)
        time.text = if (msg.ts > 0) SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(msg.ts)) else ""
        time.gravity = android.view.Gravity.CENTER
        time.setTextColor(android.graphics.Color.WHITE)
        time.textSize = 14f
        wrap.addView(time)
        val reactions = LinearLayout(this)
        reactions.orientation = LinearLayout.HORIZONTAL
        reactions.gravity = android.view.Gravity.CENTER
        val dialog = AlertDialog.Builder(this).setView(wrap).create()
        fun addEmoji(emoji: String) {
            val button = TextView(this)
            button.text = emoji
            button.textSize = 22f
            button.setPadding(dp(10), dp(8), dp(10), dp(8))
            button.setOnClickListener {
                react(msg, emoji)
                dialog.dismiss()
            }
            reactions.addView(button)
        }
        QUICK_REACTIONS.forEach { addEmoji(it) }
        val more = ImageView(this)
        more.setImageResource(R.drawable.ic_add)
        more.setPadding(dp(8), dp(8), dp(8), dp(8))
        more.setOnClickListener {
            dialog.dismiss()
            AlertDialog.Builder(this)
                .setTitle("Reaction")
                .setItems(MORE_REACTIONS.toTypedArray()) { _, which -> react(msg, MORE_REACTIONS[which]) }
                .show()
        }
        reactions.addView(more)
        wrap.addView(reactions)
        val actions = LinearLayout(this)
        actions.orientation = LinearLayout.HORIZONTAL
        fun action(label: String, onClick: () -> Unit) {
            val button = TextView(this)
            button.text = label
            button.setTextColor(android.graphics.Color.WHITE)
            button.textSize = 14f
            button.setPadding(dp(12), dp(12), dp(12), dp(12))
            button.setOnClickListener {
                dialog.dismiss()
                onClick()
            }
            actions.addView(button)
        }
        action("Reply") {
            replyTo = msg
            replyPreview.text = "Reply to ${msg.name}: ${msg.text}"
            replyBar.visibility = View.VISIBLE
        }
        action("Delete") {
            val mine = msg.senderId == myDeviceId() || (msg.senderId.isEmpty() && msg.name == myName())
            if (!mine) {
                Toast.makeText(this, "You can only delete your own message", Toast.LENGTH_SHORT).show()
            } else if (emergencyMode) {
                messages.removeAll { it.key == msg.key }
                chatAdapter.notifyDataSetChanged()
                EmergencyRoom.saveMessages(this, messages)
            } else {
                val code = currentRoomCode ?: return@action
                db.child("rooms").child(code).child("messages").child(msg.key).removeValue()
            }
        }
        action("Copy") {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("message", msg.text))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        }
        wrap.addView(actions)
        dialog.show()
    }

    private fun react(msg: ChatMessage, emoji: String) {
        if (emergencyMode) {
            val index = messages.indexOfFirst { it.key == msg.key }
            if (index < 0) return
            val reactions = msg.reactions.toMutableMap()
            if (reactions[myDeviceId()]?.first == emoji) reactions.remove(myDeviceId())
            else reactions[myDeviceId()] = emoji to myName()
            messages[index] = msg.copy(reactions = reactions)
            chatAdapter.notifyItemChanged(index)
            EmergencyRoom.saveMessages(this, messages)
            return
        }
        val code = currentRoomCode ?: return
        if (msg.key.isEmpty()) return
        val ref = db.child("rooms").child(code).child("messages").child(msg.key)
            .child("reactions").child(myDeviceId())
        val current = msg.reactions[myDeviceId()]?.first
        if (current == emoji) ref.removeValue()
        else ref.setValue(mapOf("emoji" to emoji, "name" to myName()))
    }

    private fun showReactors(msg: ChatMessage) {
        if (msg.reactions.isEmpty()) return
        val lines = msg.reactions.values.map { "${it.first}  ${it.second}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Reactions")
            .setItems(lines, null)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun myName(): String = prefs.getString("deviceName", "Guest") ?: "Guest"

    companion object {
        private const val APP_ORIGIN = "https://partypark.app"
        private val QUICK_REACTIONS = listOf("\uD83D\uDC4D", "\u2764\uFE0F", "\uD83D\uDE02", "\uD83D\uDE22")
        private val MORE_REACTIONS = listOf("\uD83D\uDD25", "\uD83D\uDC4F", "\uD83D\uDE2E", "\uD83C\uDF89", "\uD83D\uDE4F", "\uD83D\uDE0E", "\uD83E\uDD23", "\uD83D\uDE0D")
        private var live: RoomActivity? = null

        fun bringToFront(context: Context, code: String): Boolean {
            val activity = live ?: return false
            if (activity.isFinishing || activity.isDestroyed) return false
            context.startActivity(
                Intent(context, RoomActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            activity.switchToRoom(code)
            return true
        }

        fun forceLeave() {
            live?.leaveRoom()
        }
    }
}

data class ChatMessage(
    val key: String,
    val name: String,
    val senderId: String,
    val text: String,
    val ts: Long,
    val kind: String,
    val replyName: String?,
    val replyText: String?,
    val reactions: Map<String, Pair<String, String>>,
    val avatar: String
)

data class OnlineMember(val id: String, val name: String, val avatar: String)

data class RoomEntry(val code: String, val name: String)

class ChatAdapter(
    private val items: List<ChatMessage>,
    private val myId: () -> String,
    private val onLongPress: (ChatMessage) -> Unit,
    private val onReaction: (ChatMessage) -> Unit,
    private val photoOf: (String) -> String?,
    private val onProfile: (ChatMessage) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    override fun getItemViewType(position: Int): Int {
        val msg = items[position]
        if (msg.kind == "join") return 2
        return if (msg.senderId == myId() || (msg.senderId.isEmpty() && false)) 0 else 1
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = android.view.LayoutInflater.from(parent.context)
        val layout = when (viewType) {
            0 -> R.layout.item_chat_mine
            2 -> R.layout.item_chat_join
            else -> R.layout.item_chat_other
        }
        return object : RecyclerView.ViewHolder(inflater.inflate(layout, parent, false)) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val msg = items[position]
        val view = holder.itemView
        val textView: TextView? = if (view is TextView) view else view.findViewById(R.id.chat_text)
        textView?.text = msg.text
        view.findViewById<TextView>(R.id.chat_name)?.apply {
            text = msg.name
            setOnClickListener { onProfile(msg) }
        }
        view.findViewById<ImageView>(R.id.chat_avatar)?.apply {
            val size = (28 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            setImageBitmap(ProfilePhoto.circle(photoOf(msg.senderId), msg.name, size))
            setOnClickListener { onProfile(msg) }
        }
        val reply = view.findViewById<TextView>(R.id.chat_reply)
        if (reply != null) {
            if (msg.replyText.isNullOrBlank()) {
                reply.visibility = View.GONE
            } else {
                reply.visibility = View.VISIBLE
                reply.text = "${msg.replyName}: ${msg.replyText}"
            }
        }
        val reactions = view.findViewById<TextView>(R.id.chat_reactions)
        if (reactions != null) {
            if (msg.reactions.isEmpty()) {
                reactions.visibility = View.GONE
            } else {
                reactions.visibility = View.VISIBLE
                reactions.text = msg.reactions.values.groupBy { it.first }
                    .entries.joinToString("  ") { "${it.key} ${it.value.size}" }
                reactions.setOnClickListener { onReaction(msg) }
            }
        }
        if (msg.kind != "join") {
            view.setOnLongClickListener {
                onLongPress(msg)
                true
            }
        }
    }

    override fun getItemCount() = items.size
}

class RoomListAdapter(
    private val items: List<RoomEntry>,
    private val onOpen: (RoomEntry) -> Unit,
    private val onMore: (RoomEntry, View) -> Unit
) : RecyclerView.Adapter<RoomListAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.room_item_name)
        val code: TextView = view.findViewById(R.id.room_item_code)
        val more: TextView = view.findViewById(R.id.room_item_more)
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
        val view = android.view.LayoutInflater.from(parent.context)
            .inflate(R.layout.item_room, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.name.text = item.name
        holder.code.text = item.code
        holder.itemView.setOnClickListener { onOpen(item) }
        holder.more.setOnClickListener { onMore(item, holder.more) }
    }

    override fun getItemCount() = items.size
}
