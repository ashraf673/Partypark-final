package com.partypark.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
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

    fun handle(context: Context, command: String) {
        val parts = command.split(':')
        if (parts.size < 3 || parts[0] != "remote") return
        if (!busy.compareAndSet(false, true)) {
            status(context, "failed", "The phone is already taking a photo or video")
            return
        }
        Thread {
            try {
                (context as? StreamService)?.ensureCameraForeground()
                when (parts[1]) {
                    "photo" -> takePhoto(context, parts[2] == "front")
                    "video" -> {
                        val seconds = parts.getOrNull(3)?.toIntOrNull()?.coerceIn(1, 600) ?: 10
                        val saver = parts.getOrNull(4) == "saver"
                        takeVideo(context, parts[2] == "front", seconds, saver)
                    }
                    else -> status(context, "failed", "Unknown remote camera command")
                }
            } catch (error: Exception) {
                status(context, "failed", error.message ?: "Remote camera failed")
            } finally {
                busy.set(false)
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun takePhoto(context: Context, front: Boolean) {
        status(context, "working", "Opening the ${if (front) "front" else "back"} camera")
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cameraId(manager, front)
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("This camera cannot take a photo")
        val size = closest(map.getOutputSizes(ImageFormat.JPEG), 1280, 720)
        val orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val thread = HandlerThread("remote-photo").also { it.start() }
        val handler = Handler(thread.looper)
        var camera: CameraDevice? = null
        var reader: ImageReader? = null
        try {
            camera = open(manager, cameraId, handler)
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            val imageReady = CountDownLatch(1)
            var jpeg: ByteArray? = null
            reader.setOnImageAvailableListener({ images ->
                val image = images.acquireNextImage() ?: return@setOnImageAvailableListener
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                image.close()
                jpeg = bytes
                imageReady.countDown()
            }, handler)
            val session = session(camera, listOf(reader.surface), handler)
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.JPEG_ORIENTATION, orientation)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            status(context, "working", "Taking the picture")
            val captured = CountDownLatch(1)
            session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                    captured.countDown()
                }
            }, handler)
            if (!captured.await(8, TimeUnit.SECONDS) || !imageReady.await(8, TimeUnit.SECONDS)) {
                throw IllegalStateException("The camera did not return a picture")
            }
            val bytes = jpeg ?: throw IllegalStateException("The picture was empty")
            val file = File(context.cacheDir, "remote-${System.currentTimeMillis()}.jpg")
            file.writeBytes(bytes)
            try {
                uploadPhoto(context, file)
            } finally {
                file.delete()
            }
            status(context, "saved", "Picture sent to Watch Now")
        } finally {
            reader?.close()
            camera?.close()
            thread.quitSafely()
        }
    }

    @SuppressLint("MissingPermission")
    private fun takeVideo(context: Context, front: Boolean, seconds: Int, saver: Boolean) {
        val label = if (saver) "small" else "normal"
        status(context, "working", "Opening the ${if (front) "front" else "back"} camera for a $label video")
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
            val session = session(camera, listOf(recorder.surface), handler)
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recorder.surface)
            }
            session.setRepeatingRequest(request.build(), null, handler)
            val finished = CountDownLatch(1)
            recorder.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) finished.countDown()
            }
            status(context, "recording", "Recording ${seconds}s")
            recorder.start()
            finished.await(seconds + 15L, TimeUnit.SECONDS)
            runCatching { recorder.stop() }
            status(context, "uploading", "Sending the video to Watch Now")
            uploadVideo(context, file)
            status(context, "saved", "Video sent to Watch Now")
        } finally {
            runCatching { recorder.reset() }
            recorder.release()
            camera?.close()
            thread.quitSafely()
            file.delete()
        }
    }

    private fun uploadPhoto(context: Context, file: File) {
        val token = token(context)
        val name = "remote-${System.currentTimeMillis()}.jpg"
        PhotoBackupApi.uploadPhoto(context, token, file, name, System.currentTimeMillis(), "remote")
    }

    private fun uploadVideo(context: Context, file: File) {
        val token = token(context)
        val id = "rm${System.currentTimeMillis()}"
        val name = "remote-$id.mp4"
        VideoBackupApi.register(token, id, name, file.length(), System.currentTimeMillis(), "Remote camera", "remote")
        VideoBackupApi.upload(context, token, id, file, name, "video/mp4", "full")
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

    private fun status(context: Context, state: String, message: String) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val owner = prefs.getString("ownerUid", null) ?: return
        val device = prefs.getString("deviceId", null) ?: return
        Firebase.database.reference.child("users").child(owner).child("devices").child(device)
            .child("remoteCamera")
            .setValue(mapOf("state" to state, "message" to message, "at" to System.currentTimeMillis()))
    }
}
