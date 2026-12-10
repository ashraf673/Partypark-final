package com.partypark.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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

    private val galleryLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && ProfilePhoto.saveFromUri(this, uri)) {
            showPhoto()
            Toast.makeText(this, "Photo saved", Toast.LENGTH_SHORT).show()
        } else if (uri != null) {
            Toast.makeText(this, "Could not use that photo", Toast.LENGTH_LONG).show()
        }
    }

    private val galleryPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.any { it } || hasGalleryPermission()) {
            galleryLauncher.launch("image/*")
        } else {
            Toast.makeText(this, "Photo access is needed to choose from gallery", Toast.LENGTH_LONG).show()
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
        findViewById<android.view.View>(R.id.profile_avatar).setOnClickListener { chooseFromGallery() }
        findViewById<MaterialButton>(R.id.change_avatar).setOnClickListener { chooseFromGallery() }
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
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
        } else if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
}
