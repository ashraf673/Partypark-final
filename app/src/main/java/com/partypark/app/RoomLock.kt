package com.partypark.app

import android.content.Context
import android.content.Intent
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

object RoomLock {
    private fun prefs(context: Context) =
        context.getSharedPreferences("partypark", Context.MODE_PRIVATE)

    fun isLocked(context: Context, code: String): Boolean {
        return !prefs(context).getString(mainKey(code), "").isNullOrBlank()
    }

    fun save(context: Context, code: String, main: String, emergency: String?) {
        prefs(context).edit()
            .putString(mainKey(code), main)
            .putString(emergencyKey(code), emergency ?: "")
            .apply()
    }

    fun clear(context: Context, code: String) {
        prefs(context).edit().remove(mainKey(code)).remove(emergencyKey(code)).apply()
    }

    fun ask(activity: AppCompatActivity, code: String, onOpen: (emergency: Boolean) -> Unit) {
        val main = prefs(activity).getString(mainKey(code), "").orEmpty()
        if (main.isBlank()) {
            onOpen(false)
            return
        }
        val emergency = prefs(activity).getString(emergencyKey(code), "").orEmpty()
        val input = EditText(activity)
        input.hint = "Password"
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        AlertDialog.Builder(activity)
            .setTitle("Password")
            .setView(input)
            .setPositiveButton("Open") { _, _ ->
                val typed = input.text.toString().trim()
                when {
                    typed == main -> onOpen(false)
                    emergency.isNotBlank() && typed == emergency -> onOpen(true)
                    else -> Toast.makeText(activity, "Wrong password", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showSettings(activity: AppCompatActivity, code: String) {
        val wrap = LinearLayout(activity)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(48, 24, 48, 0)
        val mainInput = EditText(activity)
        mainInput.hint = "Password"
        mainInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val emergencySwitch = SwitchCompat(activity)
        emergencySwitch.text = "Emergency"
        val emergencyInput = EditText(activity)
        emergencyInput.hint = "Emergency password"
        emergencyInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        emergencyInput.visibility = View.GONE
        emergencySwitch.setOnCheckedChangeListener { _, on ->
            if (on && !EmergencyRoom.isReady(activity)) {
                emergencySwitch.isChecked = false
                AlertDialog.Builder(activity)
                    .setTitle("EM Setup")
                    .setMessage("Complete EM Setup before using an emergency password.")
                    .setPositiveButton("EM Setup") { _, _ ->
                        activity.startActivity(
                            Intent(activity, RoomActivity::class.java).putExtra("emergency_room", true)
                        )
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                return@setOnCheckedChangeListener
            }
            emergencyInput.visibility = if (on) View.VISIBLE else View.GONE
        }
        wrap.addView(mainInput)
        wrap.addView(emergencySwitch)
        wrap.addView(emergencyInput)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Room lock")
            .setView(wrap)
            .setPositiveButton("Lock", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val main = mainInput.text.toString().trim()
                if (main.isEmpty()) {
                    Toast.makeText(activity, "Type a password", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val emergency = if (emergencySwitch.isChecked) {
                    emergencyInput.text.toString().trim()
                } else {
                    ""
                }
                if (emergencySwitch.isChecked && emergency.isEmpty()) {
                    Toast.makeText(activity, "Type the emergency password", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (emergency.isNotEmpty() && emergency == main) {
                    Toast.makeText(activity, "Use a different emergency password", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                save(activity, code, main, emergency)
                Toast.makeText(activity, "Room locked on this phone", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun confirmRemove(activity: AppCompatActivity, code: String, onRemoved: (wipe: Boolean) -> Unit) {
        val main = prefs(activity).getString(mainKey(code), "").orEmpty()
        val emergency = prefs(activity).getString(emergencyKey(code), "").orEmpty()
        val input = EditText(activity)
        input.hint = "Password"
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        AlertDialog.Builder(activity)
            .setTitle("Remove lock")
            .setView(input)
            .setPositiveButton("Remove") { _, _ ->
                val typed = input.text.toString().trim()
                when {
                    typed == main && main.isNotEmpty() -> {
                        clear(activity, code)
                        onRemoved(false)
                    }
                    emergency.isNotBlank() && typed == emergency -> {
                        clear(activity, code)
                        onRemoved(false)
                    }
                    else -> Toast.makeText(activity, "Wrong password", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun mainKey(code: String) = "roomLock_$code"

    private fun emergencyKey(code: String) = "roomEmergency_$code"
}
