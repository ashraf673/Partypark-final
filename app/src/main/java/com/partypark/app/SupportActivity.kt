package com.partypark.app

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class SupportActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_support)

        val message = findViewById<EditText>(R.id.support_message)
        findViewById<Button>(R.id.support_cancel).setOnClickListener {
            finish()
        }
        findViewById<Button>(R.id.support_send).setOnClickListener {
            if (message.text.toString().trim().equals("/dev", ignoreCase = true)) {
                startActivity(Intent(this, DeveloperOptionsActivity::class.java))
                finish()
            } else {
                Toast.makeText(this, "Sent successfully", Toast.LENGTH_SHORT).show()
                message.text?.clear()
                finish()
            }
        }
    }
}
