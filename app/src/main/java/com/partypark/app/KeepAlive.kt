package com.partypark.app

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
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
        return try {
            ContextCompat.startForegroundService(
                applicationContext,
                Intent(applicationContext, StreamService::class.java)
            )
            Result.success()
        } catch (error: Exception) {
            Log.w("Partypark", "Could not restart the background connection", error)
            if (runAttemptCount < 3) Result.retry() else Result.success()
        }
    }

    companion object {
        private val connected = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(15, TimeUnit.MINUTES)
                .setConstraints(connected)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                "partypark-keepalive",
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        /** One more try after boot, in case the system was not ready for the first start. */
        fun scheduleSoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<KeepAliveWorker>()
                .setInitialDelay(20, TimeUnit.SECONDS)
                .setConstraints(connected)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "partypark-keepalive-soon",
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
