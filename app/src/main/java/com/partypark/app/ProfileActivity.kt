package com.partypark.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton

class ProfileActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("partypark", Context.MODE_PRIVATE) }

    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        showPhoto()
    }

    private val cameraMicLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraOk = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (cameraOk) {
            cameraLauncher.launch(Intent(this, ProfileCameraActivity::class.java))
        } else {
            Toast.makeText(this, "Camera permission is needed to set your photo", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)
        val nameInput = findViewById<EditText>(R.id.profile_name)
        nameInput.setText(Profile.name(this))
        showPhoto()
        findViewById<TextView>(R.id.profile_email).text = prefs.getString("personalEmail", "Not connected")?.ifBlank { "Not connected" } ?: "Not connected"
        findViewById<TextView>(R.id.profile_back).setOnClickListener { finish() }
        findViewById<android.view.View>(R.id.profile_avatar).setOnClickListener { openCamera() }
        findViewById<MaterialButton>(R.id.change_avatar).setOnClickListener { openCamera() }
        findViewById<MaterialButton>(R.id.save_profile).setOnClickListener {
            val name = nameInput.text.toString().trim().ifEmpty { "Guest" }
            prefs.edit().putString("deviceName", name).putString("avatar", Profile.avatar(this)).apply()
            Profile.pushToJoinedRooms(this)
            if (prefs.getString("personalUid", null) != null && ProfilePhoto.has(this)) {
                PersonalAccountSync.saveProfile(this, name)
            } else if (prefs.getString("personalUid", null) != null) {
                PersonalAccountSync.backup(this)
            }
            Toast.makeText(this, "Profile saved", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun showPhoto() {
        val photo = findViewById<ImageView>(R.id.profile_photo)
        val icon = findViewById<ImageView>(R.id.profile_camera)
        ProfilePhoto.show(this, photo, icon)
    }

    private fun openCamera() {
        val needed = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            cameraLauncher.launch(Intent(this, ProfileCameraActivity::class.java))
        } else {
            cameraMicLauncher.launch(needed.toTypedArray())
        }
    }
}
