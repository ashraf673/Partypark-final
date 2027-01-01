package com.partypark.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.firebase.database.ktx.database
import com.google.firebase.ktx.Firebase
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** One photo or one timed video, sent to Watch Now. Live streaming is left unchanged. */
object RemoteCapture {
    private val busy = AtomicBoolean(false)
    private val recording = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)

    fun handle(context: Context, command: String) {
        val parts = command.split(':')
        if (parts.size < 2 || parts[0] != "remote") return
        if (parts[1] == "stop") {
            if (recording.get()) {
                stopRequested.set(true)
                log(context, "VIDEO", "Watch Now asked to stop and send what was recorded")
                status(context, "stopping", "Stopping the recording. What was recorded will be sent.", "video")
            } else {
                status(context, "idle", "No video is recording")
            }
            return
        }
        if (parts.size < 3) return
        RemoteCameraLogger.publishHistory(context)
        log(context, "COMMAND", command)
        if (!busy.compareAndSet(false, true)) {
            log(context, "BUSY", "Another remote capture is still running")
            status(context, "failed", "The phone is already taking a photo or video")
            return
        }
        Thread {
            try {
                (context as? StreamService)?.ensureCameraForeground()
                when (parts[1]) {
                    "photo" -> takePhoto(context, parts[2] == "front", parts.getOrNull(3) == "saver")
                    "video" -> {
                        val seconds = parts.getOrNull(3)?.toIntOrNull()?.coerceIn(1, 600) ?: 10
                        val saver = parts.getOrNull(4) == "saver"
                        takeVideo(context, parts[2] == "front", seconds, saver)
                    }
                    else -> status(context, "failed", "Unknown remote camera command")
                }
            } catch (error: Exception) {
                log(context, "ERROR", error.message ?: error.javaClass.simpleName)
                status(context, "failed", error.message ?: "Remote camera failed")
            } finally {
                busy.set(false)
                recording.set(false)
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun takePhoto(context: Context, front: Boolean, saver: Boolean) {
        val side = if (front) "front" else "back"
        val sizeLabel = if (saver) "small" else "normal"
        log(context, "PHOTO", "Opening the $side camera, $sizeLabel")
        status(context, "working", "Opening the $side camera")
        val file = File(context.cacheDir, "remote-${System.currentTimeMillis()}.jpg")
        val done = CountDownLatch(1)
        var failure: Exception? = null
        var provider: ProcessCameraProvider? = null
        var life: CaptureLife? = null
        val main = Handler(Looper.getMainLooper())
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                provider = future.get()
                val owner = CaptureLife().also { it.start(); life = it }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setJpegQuality(if (saver) 45 else 85)
                    .build()
                val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                provider?.unbindAll()
                provider?.bindToLifecycle(owner, selector, capture)
                log(context, "PHOTO", "Camera is open. Taking the picture")
                status(context, "working", "Taking the picture")
                capture.takePicture(
                    ImageCapture.OutputFileOptions.Builder(file).build(),
                    ContextCompat.getMainExecutor(context),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                            log(context, "PHOTO", "Picture saved, ${file.length()} bytes")
                            done.countDown()
                        }
                        override fun onError(exception: ImageCaptureException) {
                            failure = exception
                            done.countDown()
                        }
                    }
                )
            } catch (error: Exception) {
                failure = error
                done.countDown()
            }
        }, ContextCompat.getMainExecutor(context))
        if (!done.await(25, TimeUnit.SECONDS)) {
            throw IllegalStateException("The camera took too long. Stop the live camera and try again.")
        }
        main.post {
            runCatching { provider?.unbindAll() }
            runCatching { life?.stop() }
        }
        failure?.let { throw IllegalStateException(it.message ?: "The camera could not take the picture") }
        if (!file.isFile || file.length() <= 0L) throw IllegalStateException("The picture file was empty")
        if (saver) shrinkPhoto(context, file)
        try {
            log(context, "UPLOAD", "Sending ${file.length()} bytes to Watch Now")
            status(context, "uploading", "Sending the picture")
            uploadPhoto(context, file)
            log(context, "UPLOAD", "Picture upload finished")
            status(context, "saved", "Picture sent to Watch Now")
        } finally {
            file.delete()
        }
    }

    private fun shrinkPhoto(context: Context, file: File) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 640 || bounds.outHeight / sample > 640) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 45, it) }
        bitmap.recycle()
        log(context, "PHOTO", "Data saver reduced the picture to ${file.length()} bytes")
    }

    private class CaptureLife : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle = registry
        fun start() { registry.currentState = Lifecycle.State.RESUMED }
        fun stop() { registry.currentState = Lifecycle.State.DESTROYED }
    }

    @SuppressLint("MissingPermission")
    private fun takeVideo(context: Context, front: Boolean, seconds: Int, saver: Boolean) {
        val label = if (saver) "small" else "normal"
        log(context, "VIDEO", "$label ${if (front) "front" else "back"} camera for ${seconds}s")
        status(context, "working", "Opening the ${if (front) "front" else "back"} camera for a $label video", "video")
        recording.set(true)
        stopRequested.set(false)
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cameraId(manager, front)
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("This camera cannot record video")
        val targetW = if (saver) 320 else 640
        val targetH = if (saver) 240 else 480
        val size = closest(map.getOutputSizes(MediaRecorder::class.java), targetW, targetH)
        val orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val file = File(context.cacheDir, "remote-${System.currentTimeMillis()}.mp4")
        val recorder = if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        val texture = SurfaceTexture(false)
        texture.setDefaultBufferSize(size.width, size.height)
        val preview = Surface(texture)
        val thread = HandlerThread("remote-video").also { it.start() }
        val handler = Handler(thread.looper)
        var camera: CameraDevice? = null
        try {
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(size.width, size.height)
            recorder.setVideoFrameRate(if (saver) 15 else 24)
            recorder.setVideoEncodingBitRate(if (saver) 280_000 else 1_200_000)
            recorder.setOrientationHint(orientation)
            recorder.setMaxDuration(seconds * 1000)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            camera = open(manager, cameraId, handler)
            val session = session(camera, listOf(recorder.surface, preview), handler)
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recorder.surface)
                addTarget(preview)
            }
            session.setRepeatingRequest(request.build(), null, handler)
            if (stopRequested.get()) {
                status(context, "idle", "Recording cancelled before it started")
                return
            }
            val finished = CountDownLatch(1)
            recorder.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) finished.countDown()
            }
            val startedAt = System.currentTimeMillis()
            status(context, "recording", "Recording ${seconds}s", "video", seconds, startedAt)
            recorder.start()
            val deadline = startedAt + seconds * 1000L
            while (System.currentTimeMillis() < deadline) {
                if (stopRequested.get()) break
                if (finished.await(250, TimeUnit.MILLISECONDS)) break
            }
            val stoppedEarly = stopRequested.get()
            handler.post { runCatching { session.stopRepeating() } }
            Thread.sleep(300)
            runCatching { recorder.stop() }
            if (!file.isFile || file.length() < 1000L) {
                status(context, "failed", "The recording was too short to send", "video")
                return
            }
            val sending = if (stoppedEarly) "Sending the video recorded so far" else "Sending the video to Watch Now"
            status(context, "uploading", sending, "video")
            log(context, "UPLOAD", "Sending video, ${file.length()} bytes")
            uploadVideo(context, file, saver)
            log(context, "UPLOAD", "Video upload finished")
            status(
                context,
                "saved",
                if (stoppedEarly) "Sent the video recorded so far" else "Video sent to Watch Now",
                "video"
            )
        } finally {
            recording.set(false)
            runCatching { recorder.reset() }
            recorder.release()
            camera?.close()
            preview.release()
            texture.release()
            thread.quitSafely()
            file.delete()
        }
    }

    private fun uploadPhoto(context: Context, file: File) {
        val token = token(context)
        val name = "remote-${System.currentTimeMillis()}.jpg"
        PhotoBackupApi.uploadPhoto(context, token, file, name, System.currentTimeMillis(), "remote")
    }

    private fun uploadVideo(context: Context, file: File, saver: Boolean) {
        val token = token(context)
        val id = "rm${System.currentTimeMillis()}"
        val name = "remote-$id.mp4"
        val quality = if (saver) "Data saver" else "Normal"
        VideoBackupApi.register(token, id, name, file.length(), System.currentTimeMillis(), "Remote · $quality", "remote")
        val poster = videoPoster(context, file)
        if (poster != null) {
            try {
                VideoBackupApi.upload(context, token, id, poster, "remote-$id.jpg", "image/jpeg", "preview")
            } catch (error: Exception) {
                log(context, "UPLOAD", "Video preview was not sent: ${error.message ?: "failed"}")
            } finally {
                poster.delete()
            }
        }
        VideoBackupApi.upload(context, token, id, file, name, "video/mp4", "full")
    }

    private fun videoPoster(context: Context, video: File): File? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            val frame = retriever.getFrameAtTime(200_000, MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
            val out = File(context.cacheDir, "remote-poster-${System.currentTimeMillis()}.jpg")
            out.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 70, it) }
            frame.recycle()
            out.takeIf { it.length() > 0L }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun token(context: Context): String {
        return context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
            .getString("deviceToken", null)
            ?: throw IllegalStateException("This phone is not connected to Watch Now")
    }

    private fun cameraId(manager: CameraManager, front: Boolean): String {
        val wanted = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        return manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wanted
        } ?: manager.cameraIdList.firstOrNull()
            ?: throw IllegalStateException("No camera was found")
    }

    @SuppressLint("MissingPermission")
    private fun open(manager: CameraManager, id: String, handler: Handler): CameraDevice {
        val ready = CountDownLatch(1)
        var opened: CameraDevice? = null
        var failed: String? = null
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                opened = camera
                ready.countDown()
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                failed = "Camera disconnected"
                ready.countDown()
            }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                failed = "Camera is busy. Stop the live camera and try again."
                ready.countDown()
            }
        }, handler)
        if (!ready.await(8, TimeUnit.SECONDS) || opened == null) {
            throw IllegalStateException(failed ?: "The camera did not open")
        }
        return opened!!
    }

    private fun session(camera: CameraDevice, surfaces: List<android.view.Surface>, handler: Handler): CameraCaptureSession {
        val ready = CountDownLatch(1)
        var created: CameraCaptureSession? = null
        camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                created = session
                ready.countDown()
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {
                ready.countDown()
            }
        }, handler)
        if (!ready.await(8, TimeUnit.SECONDS) || created == null) {
            throw IllegalStateException("The camera could not start")
        }
        return created!!
    }

    private fun closest(sizes: Array<Size>?, width: Int, height: Int): Size {
        return sizes?.minByOrNull { abs(it.width - width) + abs(it.height - height) } ?: Size(width, height)
    }

    private fun log(context: Context, stage: String, message: String) {
        RemoteCameraLogger.log(context, stage, message)
    }

    private fun status(
        context: Context,
        state: String,
        message: String,
        kind: String? = null,
        plannedSeconds: Int? = null,
        startedAt: Long? = null
    ) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val owner = prefs.getString("ownerUid", null) ?: return
        val device = prefs.getString("deviceId", null) ?: return
        val payload = hashMapOf<String, Any>(
            "state" to state,
            "message" to message,
            "at" to System.currentTimeMillis(),
            "recording" to (state == "recording")
        )
        if (kind != null) payload["kind"] = kind
        if (plannedSeconds != null) payload["plannedSeconds"] = plannedSeconds
        if (startedAt != null) payload["startedAt"] = startedAt
        Firebase.database.reference.child("users").child(owner).child("devices").child(device)
            .child("remoteCamera")
            .setValue(payload)
    }
}
