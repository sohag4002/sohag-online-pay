package com.sohagonline.payment

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.sohagonline.payment.data.AppPrefs
import com.sohagonline.payment.data.DatabaseHelper
import com.sohagonline.payment.data.SmsRecord
import com.sohagonline.payment.network.ApiClient
import java.util.concurrent.Executors

/**
 * Engine 4: System-bound NotificationListenerService.
 * Android OS & MIUI/HyperOS/ColorOS wake this service instantly when any SMS notification arrives,
 * even when the screen is OFF and background broadcasts are throttled.
 */
class PaymentNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "PaymentNotifListener"
    }

    private val executor = Executors.newSingleThreadExecutor()

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "NotificationListenerService connected! Ensuring ForegroundService is alive...")
        PaymentForegroundService.startServiceAndSync(applicationContext)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == packageName) return // Ignore our own persistent notification

        val prefs = AppPrefs(applicationContext)
        if (!prefs.isConfigured()) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val body = when {
            !bigText.isNullOrBlank() -> bigText
            !text.isNullOrBlank() -> text
            else -> ""
        }

        if (title.isBlank() || body.isBlank()) return

        // Only process payment-related notifications (bKash, Nagad, Rocket, Upay, Banks, etc.)
        if (!SmsReceiver.isPaymentSms(title, body)) return

        // Ensure foreground service & watchdog are alive
        PaymentForegroundService.startService(applicationContext)

        executor.execute {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SohagOnline::NotifListenerWakeLock"
            )
            wakeLock?.acquire(25_000L)

            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifiLock = wm?.createWifiLock(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "SohagOnline::NotifListenerWifiLock"
            )
            try { wifiLock?.acquire() } catch (_: Exception) {}

            try {
                val db = DatabaseHelper.getInstance(applicationContext)
                if (db.isSmsDuplicate(title, body)) {
                    Log.d(TAG, "Notification SMS already processed ($title), skipping.")
                    return@execute
                }

                Log.i(TAG, "Screen-off/Notif Engine captured payment SMS from [$title]: $body")
                val record = SmsRecord(
                    address = title,
                    message = body,
                    timestamp = sbn.postTime,
                    status = SmsRecord.STATUS_PENDING
                )
                val insertedId = db.insertSms(record)

                val apiClient = ApiClient.getInstance(applicationContext)
                val response = apiClient.sendSms(title, body)
                if (response.isSuccess) {
                    db.updateStatus(insertedId, SmsRecord.STATUS_SUCCESS, response.message)
                } else {
                    db.updateStatus(insertedId, SmsRecord.STATUS_PENDING, response.message)
                }

                applicationContext.sendBroadcast(Intent(SmsReceiver.ACTION_REFRESH_UI))
            } catch (e: Exception) {
                Log.e(TAG, "Error in NotificationListener sync: ${e.message}", e)
            } finally {
                try { if (wakeLock?.isHeld == true) wakeLock.release() } catch (_: Exception) {}
                try { if (wifiLock?.isHeld == true) wifiLock.release() } catch (_: Exception) {}
            }
        }
    }
}
