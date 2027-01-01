package com.partypark.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_USER_UNLOCKED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON"
        ) return
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try {
                bringUp(app, action)
            } catch (error: Exception) {
                Log.e("Partypark", "Failed to start service after boot", error)
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun bringUp(app: Context, action: String) {
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        val userManager = app.getSystemService(UserManager::class.java)
        while (userManager != null && !userManager.isUserUnlocked && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(200)
        }
        if (userManager != null && !userManager.isUserUnlocked) {
            Log.w("Partypark", "Phone is still locked after $action")
            return
        }
        // HyperOS often rejects a service started in the same instant as boot.
        // Stay inside this broadcast so the start is still allowed.
        val fromBoot = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        val pause = if (fromBoot) 2_500L else 0L
        val remain = deadline - SystemClock.elapsedRealtime()
        if (pause > 0 && remain > 400) Thread.sleep(minOf(pause, remain - 200))

        val prefs = app.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("activated", false) || prefs.getBoolean("watchnowRemoved", false)) return
        try {
            KeepAliveWorker.schedule(app)
            KeepAliveWorker.scheduleSoon(app)
        } catch (error: Exception) {
            Log.w("Partypark", "Could not schedule the boot retry", error)
        }
        ContextCompat.startForegroundService(app, Intent(app, StreamService::class.java))
        Log.d("Partypark", "Stream service started after $action")
    }
}
