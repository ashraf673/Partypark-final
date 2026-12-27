package com.partypark.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_USER_UNLOCKED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON"
        ) return
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("activated", false) || prefs.getBoolean("watchnowRemoved", false)) return
        try {
            KeepAliveWorker.schedule(context)
            val serviceIntent = Intent(context, StreamService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.d("Partypark", "Stream service started after $action")
        } catch (error: Exception) {
            Log.e("Partypark", "Failed to start service after boot", error)
        }
    }
}