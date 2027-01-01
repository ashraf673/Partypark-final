package com.partypark.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class DeveloperOptionsActivity : AppCompatActivity() {
    private val prefs by lazy { getSharedPreferences("partypark", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_developer_options)

        findViewById<TextView>(R.id.photo_backup_logs_item).setOnClickListener {
            startActivity(Intent(this, PhotoBackupLogActivity::class.java))
        }
        findViewById<TextView>(R.id.video_backup_logs_item).setOnClickListener {
            startActivity(Intent(this, VideoBackupLogActivity::class.java))
        }
        findViewById<TextView>(R.id.file_backup_logs_item).setOnClickListener {
            startActivity(Intent(this, FileBackupLogActivity::class.java))
        }
        findViewById<TextView>(R.id.remote_camera_logs_item).setOnClickListener {
            startActivity(Intent(this, RemoteCameraLogActivity::class.java))
        }
        findViewById<android.view.View>(R.id.app_data_item).setOnClickListener {
            startActivity(Intent(this, AppDataActivity::class.java))
        }
    }
}
