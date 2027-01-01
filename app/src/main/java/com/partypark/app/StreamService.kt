package com.partypark.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.graphics.BitmapFactory
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import com.google.firebase.database.ktx.database
import com.google.firebase.ktx.Firebase
import org.webrtc.*

class StreamService : Service() {

    companion object {
        const val CHANNEL_ID = "partypark_stream"
        const val NOTIFICATION_ID = 1
    }

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var eglBase: EglBase? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var streamCamera = true
    private var streamMic = true
    private var streamRestarts = 0

    private val pendingViewerCandidates = mutableListOf<IceCandidate>()
    private var remoteAnswerSet = false
    private var isFrontCamera = true
    private var flashlightOn = false
    private var isStreaming = false

    private var viewerCandidatesListener: ChildEventListener? = null
    private var answerListener: ValueEventListener? = null
    private var signalingRef: com.google.firebase.database.DatabaseReference? = null
    private var commandRef: com.google.firebase.database.DatabaseReference? = null
    private var commandListener: ChildEventListener? = null
    private var presenceRef: com.google.firebase.database.DatabaseReference? = null
    private var connectionRef: com.google.firebase.database.DatabaseReference? = null
    private var connectionListener: ValueEventListener? = null


    private fun cameraLog(message: String, extra: String? = null) {
        try {
            val deviceId = getSharedPreferences("partypark", Context.MODE_PRIVATE).getString("deviceId", null) ?: return
            val entry = hashMapOf<String, Any>(
                "at" to System.currentTimeMillis(),
                "source" to "partypark",
                "message" to message
            )
            if (extra != null) entry["extra"] = extra.take(500)
            Firebase.database.reference.child("cameraLogs").child(deviceId).push().setValue(entry)
        } catch (_: Exception) {}
    }

    private var sawRelayPath = false

    private fun describeCandidate(sdp: String, who: String): String {
        val type = Regex("typ (\\w+)").find(sdp)?.groupValues?.get(1) ?: "unknown"
        val match = Regex("""candidate:\S+ \d+ (\w+) \d+ (\S+) (\d+)""").find(sdp)
        val proto = match?.groupValues?.get(1)?.lowercase() ?: ""
        val address = if (match != null) "${match.groupValues[2]}:${match.groupValues[3]}" else "unknown address"
        if (type == "relay") sawRelayPath = true
        val where = when (type) {
            "host" -> if (address.startsWith("192.168.") || address.startsWith("10.") || address.startsWith("172.")) "home Wi-Fi" else "local address"
            "srflx" -> "public internet"
            "prflx" -> "discovered address"
            "relay" -> "TURN relay"
            else -> type
        }
        return "$who path: $where $address via $proto"
    }

    private fun iceMeaning(state: PeerConnection.IceConnectionState?): String {
        return when (state) {
            PeerConnection.IceConnectionState.NEW -> "Phone is preparing the connection"
            PeerConnection.IceConnectionState.CHECKING -> "Phone is trying the network paths"
            PeerConnection.IceConnectionState.CONNECTED -> "Phone is connected to Watch Now"
            PeerConnection.IceConnectionState.COMPLETED -> "Phone finished choosing the best path"
            PeerConnection.IceConnectionState.DISCONNECTED -> "Phone lost the path. It may come back"
            PeerConnection.IceConnectionState.FAILED -> "Phone could not find a working path"
            PeerConnection.IceConnectionState.CLOSED -> "Phone closed the camera connection"
            else -> "Phone connection: ${state?.name}"
        }
    }

        private val fusedLocationClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var locationCallback: LocationCallback? = null
    private val mediaManager by lazy { MediaManager(this) }
    private var photoBackupObserver: PhotoBackupObserver? = null
    private var videoBackupObserver: VideoBackupObserver? = null
    private var disabledRef: com.google.firebase.database.DatabaseReference? = null
    private var disabledListener: ValueEventListener? = null
    private var lastRevocationCheckAt = 0L

    private var factoryInitialized = false
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusRunnable = object : Runnable {
        override fun run() {
            updateDeviceStatus()
            checkDeviceRevocation()
            Thread {
                if (WatchnowLink.blocksBackup(applicationContext)) return@Thread
                sweepExpiredQueues(applicationContext)
                runCatching { FileBackup.scanWatched(applicationContext) }
            }.start()
            statusHandler.postDelayed(this, 15000)
        }
    }
    private val noticeLines = arrayOf(
        "Make a party with friends",
        "Watch movie together",
        "Listen songs with friends"
    )
    private var noticeIndex = 0
    private var noticeStarted = false
    private var shouldRestart = false
    private val noticeHandler = Handler(Looper.getMainLooper())
    private val noticeRunnable = object : Runnable {
        override fun run() {
            noticeIndex = (noticeIndex + 1) % noticeLines.size
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, createNotification())
            noticeHandler.postDelayed(this, 5 * 60 * 1000L)
        }
    }
    private val restartStream = Runnable {
        if (!isStreaming) return@Runnable
        if (streamRestarts >= 3) {
            Log.e("Partypark", "Live stream did not recover")
            return@Runnable
        }
        streamRestarts += 1
        Log.w("Partypark", "Live stream dropped. Starting it again.")
        startStreaming(streamCamera, streamMic)
    }
    private val appIcon by lazy { BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher) }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startInForeground(
                camera = isStreaming && streamCamera,
                mic = isStreaming && streamMic,
                location = locationCallback != null
            )
        ) {
            shouldRestart = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (WatchnowLink.isRemoved(this)) {
            shouldRestart = false
            stopSelf()
            return START_NOT_STICKY
        }
        cancelScheduledRestart()
        if (!noticeStarted) {
            noticeStarted = true
            noticeHandler.postDelayed(noticeRunnable, 5 * 60 * 1000L)
        }

        if (!WatchnowLink.isPaused(this)) {
            syncPhotoBackupObserver()
            if (videoBackupObserver == null) videoBackupObserver = VideoBackupObserver(applicationContext).also { it.start() }
            VideoBackupScheduler.schedulePeriodic(applicationContext)
            FileBackup.schedulePeriodic(applicationContext)
        }
        listenForCommands()
        listenForDisabled()
        monitorDevicePresence()
        KeepAliveWorker.schedule(this)
        statusHandler.removeCallbacks(statusRunnable)
        statusHandler.post(statusRunnable)

        return START_STICKY
    }

    private fun granted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    internal fun ensureCameraForeground() {
        startInForeground(camera = true)
    }

    private fun startInForeground(camera: Boolean = false, mic: Boolean = false, location: Boolean = false): Boolean {
        val notification = createNotification()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification)
            shouldRestart = true
            return true
        }
        for (type in foregroundTypes(camera, mic, location)) {
            try {
                startForeground(NOTIFICATION_ID, notification, type)
                shouldRestart = true
                return true
            } catch (error: Exception) {
                Log.e("Partypark", "Could not set the background service type $type", error)
            }
        }
        return false
    }

    private fun foregroundTypes(camera: Boolean, mic: Boolean, location: Boolean): List<Int> {
        var extra = 0
        if (camera && granted(Manifest.permission.CAMERA)) extra = extra or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (mic && granted(Manifest.permission.RECORD_AUDIO)) extra = extra or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (location && (granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION))) {
            extra = extra or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or extra
        if (Build.VERSION.SDK_INT < 34) return listOf(dataSync)
        val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or extra
        // specialUse is allowed from boot. dataSync, camera, and microphone are not, on Android 15.
        return listOf(special, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, dataSync)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun monitorDevicePresence() {
        val prefs = getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val ownerUid = prefs.getString("ownerUid", null) ?: return
        val deviceId = prefs.getString("deviceId", null) ?: return

        val device = Firebase.database.reference
            .child("users").child(ownerUid).child("devices").child(deviceId)
        presenceRef = device
        connectionRef = Firebase.database.getReference(".info/connected")

        connectionListener?.let { listener -> connectionRef?.removeEventListener(listener) }
        connectionListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val connected = snapshot.getValue(Boolean::class.java) == true
                if (!connected) return

                device.onDisconnect().cancel().addOnCompleteListener {
                    if (snapshot.getValue(Boolean::class.java) != true) return@addOnCompleteListener
                    if (WatchnowLink.isRemoved(this@StreamService)) return@addOnCompleteListener
                    device.onDisconnect().updateChildren(
                        mapOf(
                            "online" to false,
                            "lastSeen" to com.google.firebase.database.ServerValue.TIMESTAMP
                        )
                    ).addOnCompleteListener {
                        updateDeviceStatus()
                    }
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w("Partypark", "Presence connection listener cancelled", error.toException())
            }
        }
        connectionRef?.addValueEventListener(connectionListener!!)
    }

    private fun checkDeviceRevocation() {
        if (WatchnowLink.isRemoved(this)) return
        val now = System.currentTimeMillis()
        if (now - lastRevocationCheckAt < 60000L) return
        lastRevocationCheckAt = now
        val prefs = getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("deviceId", null) ?: return
        val token = prefs.getString("deviceToken", null)?.takeIf { it.isNotBlank() } ?: return
        Thread {
            val link = try {
                PhotoBackupApi.deviceLink(deviceId, token)
            } catch (_: Exception) {
                return@Thread
            }
            statusHandler.post {
                when {
                    link.removed -> {
                        WatchnowLink.markRemoved(this)
                        stopWatchnowWork()
                        presenceRef?.onDisconnect()?.cancel()
                        stopSelf()
                    }
                    link.paused -> {
                        if (!WatchnowLink.isPaused(this)) {
                            WatchnowLink.markPaused(this)
                            stopWatchnowWork()
                        }
                    }
                    WatchnowLink.isPaused(this) -> {
                        WatchnowLink.markResumed(this)
                        resumeWatchnowWork()
                    }
                }
            }
        }.start()
    }

    private fun stopWatchnowWork() {
        stopStreaming()
        stopLocationUpdates()
        photoBackupObserver?.stop()
        photoBackupObserver = null
        videoBackupObserver?.stop()
        videoBackupObserver = null
        androidx.work.WorkManager.getInstance(applicationContext).cancelAllWork()
        if (!WatchnowLink.isRemoved(this)) KeepAliveWorker.schedule(this)
    }

    private fun resumeWatchnowWork() {
        if (WatchnowLink.blocksBackup(this)) return
        syncPhotoBackupObserver()
        if (videoBackupObserver == null) videoBackupObserver = VideoBackupObserver(applicationContext).also { it.start() }
        VideoBackupScheduler.schedulePeriodic(applicationContext)
        FileBackup.schedulePeriodic(applicationContext)
    }

    private fun listenForDisabled() {
        if (WatchnowLink.isRemoved(this)) return
        val prefs = getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val ownerUid = prefs.getString("ownerUid", null) ?: return
        val deviceId = prefs.getString("deviceId", null) ?: return
        if (disabledListener != null) return
        disabledRef = Firebase.database.reference.child("users").child(ownerUid).child("devices").child(deviceId).child("disabled")
        disabledListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (!snapshot.exists() || WatchnowLink.isRemoved(this@StreamService)) return
                val disabled = snapshot.getValue(Boolean::class.java) == true
                if (disabled) {
                    if (!WatchnowLink.isPaused(this@StreamService)) {
                        WatchnowLink.markPaused(this@StreamService)
                        stopWatchnowWork()
                    }
                } else if (WatchnowLink.isPaused(this@StreamService)) {
                    WatchnowLink.markResumed(this@StreamService)
                    resumeWatchnowWork()
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w("Partypark", "Disabled listener cancelled", error.toException())
            }
        }
        disabledRef?.addValueEventListener(disabledListener!!)
    }

    private fun syncPhotoBackupObserver() {
        val enabled = getSharedPreferences("partypark", Context.MODE_PRIVATE)
            .getBoolean("photoBackupEnabled", false)
        if (enabled && photoBackupObserver == null) {
            photoBackupObserver = PhotoBackupObserver(applicationContext).also { it.start() }
            PhotoBackupScheduler.schedulePeriodic(applicationContext)
        } else if (!enabled) {
            photoBackupObserver?.stop()
            photoBackupObserver = null
        }
    }

    private fun updateDeviceStatus() {
        if (WatchnowLink.isRemoved(this)) return
        try {
            val prefs = getSharedPreferences("partypark", Context.MODE_PRIVATE)
            val ownerUid = prefs.getString("ownerUid", null) ?: return
            val deviceId = prefs.getString("deviceId", null) ?: return

            val batteryStatus = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val batteryPct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1

            val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = connectivityManager.activeNetwork
            val capabilities = connectivityManager.getNetworkCapabilities(network)

            var networkType = "unknown"
            var signalBars = 0

            if (capabilities != null) {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    networkType = "wifi"
                    signalBars = wifiBars(capabilities)
                } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    networkType = "mobile"
                    try {
                        val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                        val signalStrength = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            telephonyManager.signalStrength?.level ?: 0
                        } else {
                            0
                        }
                        signalBars = signalStrength.coerceIn(0, 4)
                    } catch (e: Exception) {
                        signalBars = 0
                    }
                }
            }

            val status = mutableMapOf<String, Any>(
                "online" to true,
                "networkType" to networkType,
                "signalBars" to signalBars,
                "lastSeen" to com.google.firebase.database.ServerValue.TIMESTAMP
            )
            if (batteryPct >= 0) status["battery"] = batteryPct
            val email = prefs.getString("personalEmail", "")?.trim().orEmpty()
            if (email.isNotEmpty()) status["personalEmail"] = email

            // Write only if this phone is still registered. A transaction used to
            // abort when the record was not cached yet, so Online, battery, and
            // network stopped updating while commands still worked.
            val deviceRef = Firebase.database.reference
                .child("users")
                .child(ownerUid)
                .child("devices")
                .child(deviceId)

            deviceRef.child("name").get().addOnSuccessListener { name ->
                if (!name.exists() || WatchnowLink.isRemoved(this)) return@addOnSuccessListener
                deviceRef.updateChildren(status).addOnFailureListener { error ->
                    Log.w("Partypark", "Device status update failed", error)
                }
            }.addOnFailureListener { error ->
                Log.w("Partypark", "Device status check failed", error)
            }

        } catch (e: Exception) {
            Log.e("Partypark", "Status update failed", e)
        }
    }

    private fun wifiBars(capabilities: NetworkCapabilities): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        val strength = capabilities.signalStrength
        if (strength == NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED || strength >= 0) return 0
        return when {
            strength >= -55 -> 4
            strength >= -67 -> 3
            strength >= -75 -> 2
            strength >= -85 -> 1
            else -> 0
        }
    }

    private fun scanMedia() {
        val prefs = getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val ownerUid = prefs.getString("ownerUid", null)
        val deviceId = prefs.getString("deviceId", null)
        if (ownerUid == null || deviceId == null) {
            Log.e("Partypark", "Cannot scan media: device is not activated")
            return
        }
        if (!prefs.getBoolean("photoBackupEnabled", false)) {
            Log.i("Partypark", "Photo backup is not enabled; manual scan skipped")
            return
        }

        val statusRef = Firebase.database.reference.child("users").child(ownerUid)
            .child("devices").child(deviceId).child("mediaScan")
        statusRef.setValue(mapOf("status" to "scanning", "startedAt" to System.currentTimeMillis()))
        syncPhotoBackupObserver()
        photoBackupObserver?.scanNow()
        PhotoBackupScheduler.enqueue(applicationContext)

        // The observer queues only images created after the user's opt-in timestamp.
        statusRef.setValue(mapOf(
            "status" to "queued",
            "message" to "Checking newly created photos",
            "updatedAt" to System.currentTimeMillis()
        ))
    }

    private fun ensureFactory() {
        if (factoryInitialized) return
        val options = PeerConnectionFactory.InitializationOptions.builder(this)
            .setEnableInternalTracer(true)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(options)
        factoryInitialized = true
    }

    private var streamCloseReason = "closed"

    private fun startStreaming(includeCamera: Boolean = true, includeMic: Boolean = true) {
        cameraLog(when {
            includeCamera && includeMic -> "Phone is opening the camera and microphone"
            includeCamera -> "Phone is opening the camera only"
            else -> "Phone is opening the microphone only"
        })
        streamCamera = includeCamera
        streamMic = includeMic
        sawRelayPath = false
        statusHandler.removeCallbacks(restartStream)
        streamCloseReason = "replaced by a new stream"
        cleanupStreaming()

        try {
            startInForeground(camera = includeCamera, mic = includeMic, location = locationCallback != null)
            val prefs = getSharedPreferences("partypark", Context.MODE_PRIVATE)
            val deviceId = prefs.getString("deviceId", null)
            if (deviceId == null) {
                cameraLog("Phone has no device id, so the camera cannot start")
                stopStreaming("no device id")
                return
            }
            signalingRef = Firebase.database.reference.child("signaling").child(deviceId)

            signalingRef?.removeValue()
            remoteAnswerSet = false
            pendingViewerCandidates.clear()

            ensureFactory()

            eglBase = EglBase.create()

            val encoderFactory = DefaultVideoEncoderFactory(eglBase?.eglBaseContext, true, true)
            val decoderFactory = DefaultVideoDecoderFactory(eglBase?.eglBaseContext)

            peerConnectionFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory()

            val audioConstraints = MediaConstraints()
            audioConstraints.mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            audioConstraints.mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            if (includeMic) {
                val audioSource = peerConnectionFactory?.createAudioSource(audioConstraints)
                localAudioTrack = peerConnectionFactory?.createAudioTrack("audio", audioSource)
                localAudioTrack?.setEnabled(true)
                cameraLog("Phone microphone is open")
            }

            if (includeCamera) {
                videoCapturer = createCameraCapturer()
                if (videoCapturer == null) {
                    cameraLog("Phone camera did not open. HyperOS may be blocking the camera")
                    Log.e("Partypark", "Camera not available")
                    stopStreaming("camera did not open")
                    return
                }
                val videoSource = peerConnectionFactory?.createVideoSource(false)
                surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase?.eglBaseContext)
                videoCapturer?.initialize(surfaceTextureHelper, this, videoSource?.capturerObserver)
                videoCapturer?.startCapture(640, 480, 30)
                localVideoTrack = peerConnectionFactory?.createVideoTrack("video", videoSource)
                cameraLog("Phone camera is open at 640x480")
            }

            val iceServers = listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                    .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer(),
                PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443")
                    .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer(),
                PeerConnection.IceServer.builder("turns:openrelay.metered.ca:443")
                    .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer()
            )
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers)

            peerConnection = peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate) {
                    cameraLog(describeCandidate(candidate.sdp, "Phone"))
                    signalingRef?.child("senderCandidates")?.push()?.setValue(mapOf(
                        "sdpMid" to candidate.sdpMid,
                        "sdpMLineIndex" to candidate.sdpMLineIndex,
                        "sdp" to candidate.sdp
                    ))
                }
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
                override fun onAddStream(stream: MediaStream) {}
                override fun onRemoveStream(stream: MediaStream) {}
                override fun onDataChannel(p0: DataChannel?) {}
                override fun onIceConnectionReceivingChange(p0: Boolean) {}
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    cameraLog(iceMeaning(state))
                    when (state) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            streamRestarts = 0
                            statusHandler.removeCallbacks(restartStream)
                            scheduleSendCheck()
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            statusHandler.removeCallbacks(restartStream)
                            statusHandler.postDelayed(restartStream, 2000)
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            statusHandler.removeCallbacks(restartStream)
                            statusHandler.postDelayed(restartStream, 8000)
                        }
                        else -> Unit
                    }
                }
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) {
                        cameraLog(if (sawRelayPath) "Phone found a TURN relay path" else "Phone found no TURN relay. A different network can fail")
                    }
                }
                override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
            })

            val streamId = "partypark-live"
            localAudioTrack?.let { peerConnection?.addTrack(it, listOf(streamId)) }
            localVideoTrack?.let { peerConnection?.addTrack(it, listOf(streamId)) }

            viewerCandidatesListener = object : ChildEventListener {
                override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                    val mid = snapshot.child("sdpMid").getValue(String::class.java) ?: return
                    val lineIndex = snapshot.child("sdpMLineIndex").getValue(Int::class.java) ?: return
                    val candidateSdp = snapshot.child("sdp").getValue(String::class.java) ?: return
                    val candidate = IceCandidate(mid, lineIndex, candidateSdp)
                    cameraLog(describeCandidate(candidateSdp, "Watch Now"))

                    if (remoteAnswerSet) {
                        peerConnection?.addIceCandidate(candidate)
                    } else {
                        pendingViewerCandidates.add(candidate)
                    }
                }
                override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
                override fun onChildRemoved(snapshot: DataSnapshot) {}
                override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
                override fun onCancelled(error: DatabaseError) {}
            }
            signalingRef?.child("viewerCandidates")?.addChildEventListener(viewerCandidatesListener!!)

            val constraints = MediaConstraints()
            peerConnection?.createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    peerConnection?.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            cameraLog("Phone sent its offer to Watch Now")
                            signalingRef?.child("offer")?.setValue(mapOf(
                                "type" to sdp.type.canonicalForm(),
                                "sdp" to sdp.description,
                                "ts" to System.currentTimeMillis()
                            ))
                        }
                        override fun onSetFailure(error: String?) {
                            Log.e("Partypark", "Could not apply the local stream offer: $error")
                            cameraLog("Phone could not send the offer", error)
                        }
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    }, sdp)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(p0: String?) {
                    Log.e("Partypark", "Create offer failed: $p0")
                    cameraLog("Phone could not create the offer", p0)
                }
                override fun onSetFailure(p0: String?) {}
            }, constraints)

            answerListener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    val answerMap = snapshot.value as? Map<*, *> ?: return
                    val type = answerMap["type"] as? String ?: return
                    val sdp = answerMap["sdp"] as? String ?: return
                    val answer = SessionDescription(SessionDescription.Type.fromCanonicalForm(type), sdp)
                    peerConnection?.setRemoteDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            cameraLog("Phone accepted the Watch Now answer")
                            remoteAnswerSet = true
                            pendingViewerCandidates.forEach { candidate ->
                                peerConnection?.addIceCandidate(candidate)
                            }
                            pendingViewerCandidates.clear()
                        }
                        override fun onSetFailure(error: String?) {
                            Log.e("Partypark", "Could not apply the viewer answer: $error")
                            cameraLog("Phone rejected the Watch Now answer", error)
                        }
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    }, answer)
                }
                override fun onCancelled(error: DatabaseError) {}
            }
            signalingRef?.child("answer")?.addValueEventListener(answerListener!!)

            isStreaming = true
            Log.d("Partypark", "Streaming started")
            cameraLog("Phone camera stream is running")

        } catch (e: Exception) {
            Log.e("Partypark", "Stream start failed", e)
            cameraLog("Phone camera failed to start", e.message)
            stopStreaming("start failed")
        }
    }

    private var sendCheck: Runnable? = null

    private fun scheduleSendCheck() {
        sendCheck?.let { statusHandler.removeCallbacks(it) }
        val check = Runnable {
            val connection = peerConnection
            if (!isStreaming || connection == null) return@Runnable
            try {
                connection.getStats { report ->
                    var video = 0L
                    var audio = 0L
                    for (stat in report.statsMap.values) {
                        if (stat.type != "outbound-rtp") continue
                        val bytes = statNumber(stat.members["bytesSent"])
                        when (stat.members["kind"]) {
                            "video" -> video = bytes
                            "audio" -> audio = bytes
                        }
                    }
                    if (video > 0L || audio > 0L) {
                        cameraLog("Phone is sending the live picture ($video video bytes, $audio audio bytes)")
                    } else {
                        cameraLog("Phone is connected but has not sent any picture yet")
                    }
                }
            } catch (error: Exception) {
                cameraLog("Phone could not read the send status", error.message)
            }
        }
        sendCheck = check
        statusHandler.postDelayed(check, 4000)
    }

    private fun statNumber(value: Any?): Long {
        return when (value) {
            is Number -> value.toLong()
            is java.math.BigInteger -> value.toLong()
            else -> value?.toString()?.toLongOrNull() ?: 0L
        }
    }

    private fun stopStreaming(reason: String = "stop command") {
        streamCloseReason = reason
        cleanupStreaming()
        runCatching { startInForeground(location = locationCallback != null) }
    }

    private fun cleanupStreaming() {
        if (isStreaming || peerConnection != null) cameraLog("Phone closed the stream: $streamCloseReason")
        isStreaming = false
        sendCheck?.let { statusHandler.removeCallbacks(it) }
        statusHandler.removeCallbacks(restartStream)
        try {
            viewerCandidatesListener?.let { signalingRef?.child("viewerCandidates")?.removeEventListener(it) }
            answerListener?.let { signalingRef?.child("answer")?.removeEventListener(it) }
        } catch (e: Exception) {}
        viewerCandidatesListener = null
        answerListener = null
        try { signalingRef?.removeValue() } catch (e: Exception) {}
        signalingRef = null

        try {
            videoCapturer?.stopCapture()
            videoCapturer?.dispose()
            videoCapturer = null
        } catch (e: Exception) {}

        try {
            surfaceTextureHelper?.dispose()
            surfaceTextureHelper = null
        } catch (e: Exception) {}

        try {
            peerConnection?.close()
            peerConnection = null
        } catch (e: Exception) {}
        statusHandler.removeCallbacks(restartStream)

        try {
            peerConnectionFactory?.dispose()
            peerConnectionFactory = null
        } catch (e: Exception) {}

        try {
            eglBase?.release()
            eglBase = null
        } catch (e: Exception) {}

        localVideoTrack = null
        localAudioTrack = null
        remoteAnswerSet = false
        pendingViewerCandidates.clear()

        Log.d("Partypark", "Streaming cleaned up")
    }

    private fun listenForCommands() {
        val deviceId = getSharedPreferences("partypark", Context.MODE_PRIVATE)
            .getString("deviceId", null) ?: return
        if (commandListener != null && commandRef != null) return

        commandRef = Firebase.database.reference.child("commands").child(deviceId)
        commandListener = object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                val command = snapshot.getValue(String::class.java) ?: return
                handleCommand(command)
                snapshot.ref.removeValue()
            }
            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) {
                Log.e("Partypark", "Command listener cancelled", error.toException())
                commandRef?.removeEventListener(this)
                commandListener = null
                commandRef = null
                statusHandler.postDelayed({ listenForCommands() }, 15000)
            }
        }
        commandRef?.addChildEventListener(commandListener!!)
    }

    private fun handleCommand(command: String) {
        when (command) {
            "pause_watchnow" -> {
                WatchnowLink.markPaused(this)
                stopWatchnowWork()
                return
            }
            "resume_watchnow" -> {
                if (!WatchnowLink.isRemoved(this)) {
                    WatchnowLink.markResumed(this)
                    resumeWatchnowWork()
                }
                return
            }
            "watchnow_removed" -> {
                WatchnowLink.markRemoved(this)
                stopWatchnowWork()
                presenceRef?.onDisconnect()?.cancel()
                stopSelf()
                return
            }
        }
        if (command.startsWith("remote:")) {
            RemoteCapture.handle(this, command)
            return
        }
        if (WatchnowLink.blocksBackup(this)) return
        if (command.startsWith("photos:retry:")) {
            val photoId = command.removePrefix("photos:retry:")
            PhotoBackupStore(this).releaseHeld(photoId)
            photoBackupObserver?.scanNow()
            return
        }
        if (command.startsWith("photos:cancel:")) {
            return
        }
        if (command.startsWith("files:")) {
            FileBackup.handle(this, command)
            return
        }
        when (command) {
            "start_stream" -> { cameraLog("Phone received: start camera and microphone"); startStreaming() }
            "start_stream_audio" -> { cameraLog("Phone received: start microphone only"); startStreaming(includeCamera = false, includeMic = true) }
            "start_stream_video" -> { cameraLog("Phone received: start camera only"); startStreaming(includeCamera = true, includeMic = false) }
            "stop_stream" -> { cameraLog("Phone received: stop the camera"); stopStreaming() }
            "switch_camera" -> switchCamera()
            "flashlight" -> toggleFlashlight()
            "mic_off" -> localAudioTrack?.setEnabled(false)
            "mic_on" -> localAudioTrack?.setEnabled(true)
            "camera_off" -> localVideoTrack?.setEnabled(false)
            "camera_on" -> localVideoTrack?.setEnabled(true)
            "locate" -> requestOneLocation()
            "scan_media" -> scanMedia()
        }
    }

    private fun switchCamera() {
        videoCapturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFront: Boolean) {
                isFrontCamera = isFront
            }
            override fun onCameraSwitchError(error: String?) {
                Log.e("Partypark", "Camera switch failed: $error")
            }
        })
    }

    private fun toggleFlashlight() {
        try {
            val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val enumerator = Camera2Enumerator(this)
            val names = enumerator.deviceNames
            val cameraId = names.firstOrNull { enumerator.isFrontFacing(it) == isFrontCamera && cameraHasFlash(cameraManager, it) }
                ?: names.firstOrNull { cameraHasFlash(cameraManager, it) }
                ?: return
            flashlightOn = !flashlightOn
            cameraManager.setTorchMode(cameraId, flashlightOn)
        } catch (e: Exception) {
            flashlightOn = false
            Log.e("Partypark", "Flashlight failed", e)
        }
    }

    private fun cameraHasFlash(cameraManager: CameraManager, cameraId: String): Boolean {
        return try {
            cameraManager.getCameraCharacteristics(cameraId)
                .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestOneLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val prefs = getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val ownerUid = prefs.getString("ownerUid", null) ?: return
        val deviceId = prefs.getString("deviceId", null) ?: return
        stopLocationUpdates()
        runCatching {
            startInForeground(
                camera = isStreaming && streamCamera,
                mic = isStreaming && streamMic,
                location = true
            )
        }

        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMaxUpdates(1)
            .setDurationMillis(15000L)
            .build()
        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                Firebase.database.reference
                    .child("users")
                    .child(ownerUid)
                    .child("devices")
                    .child(deviceId)
                    .child("location")
                    .setValue(mapOf(
                        "lat" to location.latitude,
                        "lng" to location.longitude,
                        "timestamp" to System.currentTimeMillis()
                    ))
                stopLocationUpdates()
                refreshForeground()
            }
        }
        fusedLocationClient.requestLocationUpdates(locationRequest, locationCallback!!, Looper.getMainLooper())
        noticeHandler.postDelayed(stopLocationRunnable, 20000L)
    }

    private fun stopLocationUpdates() {
        noticeHandler.removeCallbacks(stopLocationRunnable)
        locationCallback?.let { fusedLocationClient.removeLocationUpdates(it) }
        locationCallback = null
    }

    private val stopLocationRunnable = Runnable {
        stopLocationUpdates()
        refreshForeground()
    }

    private fun refreshForeground() {
        runCatching {
            if (isStreaming) startInForeground(streamCamera, streamMic, location = false)
            else startInForeground()
        }
    }

    private fun createCameraCapturer(): CameraVideoCapturer? {
        return try {
            val enumerator = Camera2Enumerator(this)
            for (name in enumerator.deviceNames) {
                if (enumerator.isFrontFacing(name)) {
                    return enumerator.createCapturer(name, null)
                }
            }
            for (name in enumerator.deviceNames) {
                if (!enumerator.isFrontFacing(name)) {
                    return enumerator.createCapturer(name, null)
                }
            }
            null
        } catch (e: Exception) {
            Log.e("Partypark", "Camera capturer failed", e)
            null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Partypark Streaming",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val openApp = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Partypark")
            .setContentText(noticeLines[noticeIndex])
            .setSmallIcon(R.drawable.ic_people)
            .setLargeIcon(appIcon)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!WatchnowLink.isRemoved(this)) {
            scheduleConnectionRestart()
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun cancelScheduledRestart() {
        try {
            val restart = Intent(applicationContext, StreamService::class.java)
            val pending = PendingIntent.getForegroundService(
                applicationContext,
                42,
                restart,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            ) ?: return
            getSystemService(AlarmManager::class.java).cancel(pending)
            pending.cancel()
        } catch (_: Exception) {
        }
    }

    private fun scheduleConnectionRestart() {
        try {
            val restart = Intent(applicationContext, StreamService::class.java)
            val pending = PendingIntent.getForegroundService(
                applicationContext,
                42,
                restart,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarm = getSystemService(AlarmManager::class.java)
            alarm.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 8000L,
                pending
            )
        } catch (error: Exception) {
            Log.w("Partypark", "Could not schedule connection restart", error)
        }
    }

    override fun onDestroy() {
        noticeHandler.removeCallbacks(noticeRunnable)
        noticeStarted = false
        photoBackupObserver?.stop()
        photoBackupObserver = null
        videoBackupObserver?.stop()
        videoBackupObserver = null
        statusHandler.removeCallbacks(statusRunnable)
        statusHandler.removeCallbacks(restartStream)
        stopLocationUpdates()
        streamCloseReason = "service destroyed"
        cleanupStreaming()
        commandListener?.let { listener -> commandRef?.removeEventListener(listener) }
        commandListener = null
        commandRef = null
        disabledListener?.let { listener -> disabledRef?.removeEventListener(listener) }
        disabledListener = null
        disabledRef = null
        connectionListener?.let { listener -> connectionRef?.removeEventListener(listener) }
        connectionListener = null
        connectionRef = null
        if (shouldRestart && !WatchnowLink.isRemoved(this)) scheduleConnectionRestart()
        super.onDestroy()
    }
}