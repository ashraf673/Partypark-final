package com.partypark.app

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        findViewById<TextView>(R.id.improve_connectivity_item).setOnClickListener {
            startActivity(Intent(this, ConnectivityActivity::class.java))
        }
        findViewById<TextView>(R.id.support_item).setOnClickListener {
            startActivity(Intent(this, SupportActivity::class.java))
        }
        findViewById<TextView>(R.id.profile_item).setOnClickListener {
            startActivity(Intent(this, ProfileActivity::class.java))
        }
        findViewById<TextView>(R.id.em_setup_item).setOnClickListener {
            startActivity(Intent(this, RoomActivity::class.java).putExtra("emergency_room", true))
        }
        findViewById<TextView>(R.id.nav_home).setOnClickListener { finish() }
    }
}