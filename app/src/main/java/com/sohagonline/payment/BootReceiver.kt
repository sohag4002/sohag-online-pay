package com.sohagonline.payment

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.d(TAG, "System event received: $action")

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_REBOOT,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_POWER_CONNECTED -> {
                Log.i(TAG, "Ensuring PaymentForegroundService & Watchdog are active ($action)...")
                PaymentForegroundService.startServiceAndSync(context)
                ServiceWatchdogReceiver.scheduleWatchdog(context)
                ServiceWatchdogReceiver.enqueueNetworkConnectedSync(context)
            }
        }
    }
}
