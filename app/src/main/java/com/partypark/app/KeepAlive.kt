package com.partypark.app

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Brings the connection service back if HyperOS stops it. */
class KeepAliveWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("activated", false) || prefs.getBoolean("watchnowRemoved", false)) {
            return Result.success()
        }
        try {
            ContextCompat.startForegroundService(
                applicationContext,
                Intent(applicationContext, StreamService::class.java)
            )
        } catch (error: Exception) {
            Log.w("Partypark", "Could not restart the background connection", error)
        }
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                "partypark-keepalive",
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}
