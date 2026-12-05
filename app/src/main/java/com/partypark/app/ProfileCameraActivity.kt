package com.partypark.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File

class ProfileCameraActivity : AppCompatActivity() {

    private var lensFacing = CameraSelector.LENS_FACING_FRONT
    private var flashMode = ImageCapture.FLASH_MODE_OFF
    private var imageCapture: ImageCapture? = null
    private var saving = false

    private val galleryLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        if (ProfilePhoto.saveFromUri(this, uri)) {
            setResult(RESULT_OK)
            finish()
        } else {
            Toast.makeText(this, "Could not use that photo", Toast.LENGTH_LONG).show()
        }
    }

    private val galleryPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.any { it } || hasGalleryPermission()
        if (granted) {
            galleryLauncher.launch("image/*")
        } else {
            Toast.makeText(this, "Photo access is needed to choose from gallery", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile_camera)
        findViewById<TextView>(R.id.profile_camera_back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.profile_camera_flash).setOnClickListener { cycleFlash() }
        findViewById<View>(R.id.profile_camera_shutter).setOnClickListener { takePhoto() }
        findViewById<TextView>(R.id.profile_camera_switch).setOnClickListener { switchCamera() }
        findViewById<TextView>(R.id.profile_camera_gallery).setOnClickListener { chooseFromGallery() }
        startCamera()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = try {
                future.get()
            } catch (_: Exception) {
                Toast.makeText(this, "Camera could not open", Toast.LENGTH_LONG).show()
                return@addListener
            }
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(findViewById<PreviewView>(R.id.profile_camera_preview).surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setFlashMode(flashMode)
                .build()
            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview, imageCapture)
            } catch (_: Exception) {
                Toast.makeText(this, "This camera is not available", Toast.LENGTH_LONG).show()
            }
            updateFlashLabel()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun cycleFlash() {
        flashMode = when (flashMode) {
            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_ON
            ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_AUTO
            else -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = flashMode
        updateFlashLabel()
    }

    private fun updateFlashLabel() {
        findViewById<TextView>(R.id.profile_camera_flash).text = when (flashMode) {
            ImageCapture.FLASH_MODE_ON -> "Flash on"
            ImageCapture.FLASH_MODE_AUTO -> "Flash auto"
            else -> "Flash off"
        }
    }

    private fun switchCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        startCamera()
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        if (saving) return
        saving = true
        val file = File(cacheDir, "profile_capture.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                saving = false
                if (ProfilePhoto.saveFromFile(this@ProfileCameraActivity, file)) {
                    setResult(RESULT_OK)
                    finish()
                } else {
                    Toast.makeText(this@ProfileCameraActivity, "Could not save photo", Toast.LENGTH_LONG).show()
                }
            }

            override fun onError(exception: ImageCaptureException) {
                saving = false
                Toast.makeText(this@ProfileCameraActivity, "Could not take photo", Toast.LENGTH_LONG).show()
            }
        })
    }

    private fun chooseFromGallery() {
        val needed = galleryPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            galleryLauncher.launch("image/*")
        } else {
            galleryPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun hasGalleryPermission(): Boolean {
        return galleryPermissions().any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun galleryPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= 34) {
            listOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
        } else if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
}
