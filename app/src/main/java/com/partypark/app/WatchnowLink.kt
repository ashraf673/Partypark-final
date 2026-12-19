package com.partypark.app

import android.content.Context
import androidx.work.WorkManager

/**
 * Watchnow can pause or remove this phone. Watch Together rooms are kept.
 */
internal object WatchnowLink {
    private const val PREFS = "partypark"

    fun isPaused(context: Context): Boolean {
        return prefs(context).getBoolean("watchnowPaused", false)
    }

    fun isRemoved(context: Context): Boolean {
        return prefs(context).getBoolean("watchnowRemoved", false)
    }

    fun blocksBackup(context: Context): Boolean {
        return isPaused(context) || isRemoved(context)
    }

    fun markPaused(context: Context) {
        if (isRemoved(context)) return
        val prefs = prefs(context)
        val editor = prefs.edit().putBoolean("watchnowPaused", true)
        if (prefs.getBoolean("photoBackupEnabled", false)) {
            editor.putBoolean("photoBackupWasEnabled", true).putBoolean("photoBackupEnabled", false)
        }
        editor.apply()
        WorkManager.getInstance(context.applicationContext).cancelAllWork()
        PhotoBackupLogger.log(context, "PAUSE", "Watchnow disabled this phone. Scanning, uploading, and live view are paused.")
    }

    fun markResumed(context: Context) {
        if (isRemoved(context)) return
        val prefs = prefs(context)
        val editor = prefs.edit().putBoolean("watchnowPaused", false)
        if (prefs.getBoolean("photoBackupWasEnabled", false)) {
            editor.putBoolean("photoBackupEnabled", true).remove("photoBackupWasEnabled")
        }
        editor.apply()
        PhotoBackupLogger.log(context, "RESUME", "Watchnow enabled this phone again.")
    }

    fun markRemoved(context: Context) {
        prefs(context).edit()
            .putBoolean("watchnowRemoved", true)
            .putBoolean("watchnowPaused", false)
            .putBoolean("photoBackupEnabled", false)
            .remove("photoBackupWasEnabled")
            .remove("deviceToken")
            .apply()
        WorkManager.getInstance(context.applicationContext).cancelAllWork()
        PhotoBackupLogger.log(context, "REMOVED", "This phone was deleted from Watchnow. Scanning and uploading are stopped. Watch Together still works.")
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
