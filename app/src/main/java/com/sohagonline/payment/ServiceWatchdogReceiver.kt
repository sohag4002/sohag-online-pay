package com.sohagonline.payment

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.sohagonline.payment.worker.CleanupWorker

class ServiceWatchdogReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "ServiceWatchdog"
        const val ACTION_WATCHDOG = "com.sohagonline.payment.ACTION_WATCHDOG"
        private const val WATCHDOG_INTERVAL_MS = 3 * 60 * 1000L // Every 3 minutes (Doze-proof)
        private const val REQUEST_CODE_WATCHDOG = 2001
        private const val REQUEST_CODE_RESTART = 2002

        fun scheduleWatchdog(context: Context) {
            try {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val intent = Intent(context, ServiceWatchdogReceiver::class.java).apply {
                    action = ACTION_WATCHDOG
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    REQUEST_CODE_WATCHDOG,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val triggerAt = SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                        alarmManager.setAndAllowWhileIdle(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP,
                            triggerAt,
                            pendingIntent
                        )
                    } else {
                        try {
                            alarmManager.setExactAndAllowWhileIdle(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                                triggerAt,
                                pendingIntent
                            )
                        } catch (_: SecurityException) {
                            alarmManager.setAndAllowWhileIdle(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                                triggerAt,
                                pendingIntent
                            )
                        }
                    }
                } else {
                    alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to schedule watchdog alarm: ${e.message}")
            }
        }

        fun triggerImmediateRestart(context: Context, delayMs: Long = 1000L) {
            try {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val intent = Intent(context, ServiceWatchdogReceiver::class.java).apply {
                    action = ACTION_WATCHDOG
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    REQUEST_CODE_RESTART,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val triggerAt = SystemClock.elapsedRealtime() + delayMs
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
                } else {
                    alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to schedule immediate restart: ${e.message}")
            }

            // Also enqueue WorkManager with NetworkType.CONNECTED so if offline, it auto-wakes when internet returns
            enqueueNetworkConnectedSync(context)
        }

        fun enqueueNetworkConnectedSync(context: Context) {
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

                val workRequest = OneTimeWorkRequestBuilder<CleanupWorker>()
                    .setConstraints(constraints)
                    .build()

                WorkManager.getInstance(context).enqueueUniqueWork(
                    "sohag_network_restore_sync",
                    ExistingWorkPolicy.REPLACE,
                    workRequest
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enqueue network restore work: ${e.message}")
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "Watchdog triggered (${intent.action}). Ensuring 24/7 service is alive...")

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SohagOnline::WatchdogWakeLock")
        wl?.acquire(15_000L)

        try {
            // Start or ping foreground service to scan inbox & flush queue
            PaymentForegroundService.startServiceAndSync(context)
            // Schedule next 3-minute Doze-proof alarm
            scheduleWatchdog(context)
        } catch (e: Exception) {
            Log.e(TAG, "Watchdog error: ${e.message}")
            enqueueNetworkConnectedSync(context)
            scheduleWatchdog(context)
        } finally {
            try {
                if (wl?.isHeld == true) wl.release()
            } catch (_: Exception) {}
        }
    }
}
