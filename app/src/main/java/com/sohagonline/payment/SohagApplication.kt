package com.sohagonline.payment

import android.app.Application
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.sohagonline.payment.worker.CleanupWorker
import java.util.concurrent.TimeUnit

class SohagApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        Log.d("SohagApplication", "Application initialized.")

        // Start 24/7 Foreground Service
        PaymentForegroundService.startService(this)

        // Arm 3-minute Doze-proof AlarmManager watchdog
        ServiceWatchdogReceiver.scheduleWatchdog(this)

        // Schedule 15-minute WorkManager watchdog & cleanup
        schedulePeriodicWatchdog()
    }

    private fun schedulePeriodicWatchdog() {
        try {
            val workRequest = PeriodicWorkRequestBuilder<CleanupWorker>(15, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                CleanupWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                workRequest
            )

            // Also schedule a network-aware sync job so when internet drops & returns, WorkManager wakes the app
            val networkWork = PeriodicWorkRequestBuilder<CleanupWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()

            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "sohag_network_watchdog_work",
                ExistingPeriodicWorkPolicy.UPDATE,
                networkWork
            )
        } catch (e: Exception) {
            Log.e("SohagApplication", "Failed to schedule periodic watchdog: ${e.message}")
        }
    }
}
