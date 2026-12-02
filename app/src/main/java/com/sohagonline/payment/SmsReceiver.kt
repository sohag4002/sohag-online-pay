package com.sohagonline.payment

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Telephony
import android.telephony.SmsMessage
import android.util.Log
import com.sohagonline.payment.data.AppPrefs
import com.sohagonline.payment.data.DatabaseHelper
import com.sohagonline.payment.data.SmsRecord
import com.sohagonline.payment.network.ApiClient
import java.util.concurrent.Executors

class SmsReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SmsReceiver"
        const val ACTION_REFRESH_UI = "com.sohagonline.payment.REFRESH_UI"

        // Approved payment gateway & all Bangladeshi bank addresses
        val PAYMENT_SENDERS = setOf(
            "bkash", "nagad", "16167", "16216", "rocket", "upay", "16495",
            "islami", "ibbl", "tap", "09638900800", "01401195496", "mcash", "3737",
            "citybank", "city touch", "citytouch", "dbbl", "dutchbangla", "brac", "ebl",
            "bankasia", "16205", "basic", "abbank", "abbl", "agrani", "sonali", "janata",
            "pubali", "rupali", "jamuna", "ific", "ucb", "sebl", "southeast", "prime",
            "dhaka", "mtbl", "ncc", "onebank", "trust", "meghna", "modhumoti", "nrbc",
            "midland", "exim", "aibl", "fsibl", "sibl", "union", "mercantile", "premier",
            "uttara", "padma", "scb", "hsbc", "cellfin", "16259", "surecash", "okwallet",
            "26969", "16221", "16241", "16256", "16268", "16247", "bank"
        )

        // Payment & banking keywords
        private val PAYMENT_KEYWORDS = listOf(
            "trxid", "trx id", "txnid", "transaction id", "received tk", "cash in",
            "payment received", "cashin", "credited", "deposited", "beftn", "npsb",
            "rtgs", "a/c", "acct", "balance tk", "fee tk", "successful", "bdt", "tk."
        )

        fun isPaymentSms(sender: String, message: String): Boolean {
            val lowerSender = sender.lowercase().trim()
            val lowerMsg = message.lowercase()

            // 1. Matches recognized wallet/bank sender
            if (PAYMENT_SENDERS.any { lowerSender.contains(it) }) return true

            // 2. Starts with standard shortcode or BD number + has payment keyword
            if (lowerSender.startsWith("16") || lowerSender.startsWith("26") ||
                lowerSender.startsWith("01") || lowerSender.startsWith("+8801")) {
                if (PAYMENT_KEYWORDS.any { lowerMsg.contains(it) }) return true
            }

            // 3. Any sender whose message clearly contains transaction or bank credit indicators
            if (lowerMsg.contains("trxid") || lowerMsg.contains("trx id") || lowerMsg.contains("txnid") ||
                ((lowerMsg.contains("received") || lowerMsg.contains("credited") || lowerMsg.contains("deposited")) &&
                    (lowerMsg.contains("tk") || lowerMsg.contains("bdt")))) {
                return true
            }

            return false
        }
    }

    private val executor = Executors.newSingleThreadExecutor()

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION &&
            action != "android.provider.Telephony.SMS_DELIVER") return

        val prefs = AppPrefs(context)
        if (!prefs.isConfigured()) {
            Log.w(TAG, "SMS received but app is not configured yet.")
            return
        }

        // Ensure background foreground service is running
        PaymentForegroundService.startService(context)

        // Hold WakeLock, WifiLock and goAsync so CPU & Wi-Fi stay awake when screen is off
        val pendingResult = goAsync()
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SohagOnline::SmsReceiverWakeLock"
        )
        wakeLock?.acquire(30_000L)

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        val wifiLock = wifiManager?.createWifiLock(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "SohagOnline::SmsReceiverWifiLock"
        )
        try { wifiLock?.acquire() } catch (_: Exception) {}

        executor.execute {
            try {
                // Official, crash-free Android SMS extraction across all devices and formats
                val messages: Array<SmsMessage>? = try {
                    Telephony.Sms.Intents.getMessagesFromIntent(intent)
                } catch (e: Exception) {
                    Log.w(TAG, "getMessagesFromIntent failed, falling back to manual pdus: ${e.message}")
                    null
                }

                val messagesBySender = mutableMapOf<String, StringBuilder>()

                if (messages != null && messages.isNotEmpty()) {
                    for (sms in messages) {
                        val sender = sms.displayOriginatingAddress ?: sms.originatingAddress ?: continue
                        val body = sms.displayMessageBody ?: sms.messageBody ?: continue

                        if (!messagesBySender.containsKey(sender)) {
                            messagesBySender[sender] = StringBuilder()
                        }
                        messagesBySender[sender]?.append(body)
                    }
                } else {
                    // Fallback to manual PDU extraction if getMessagesFromIntent returned null
                    val bundle = intent.extras
                    if (bundle != null) {
                        val format = bundle.getString("format")
                        val pdus = bundle.get("pdus") as? Array<*>
                        if (pdus != null) {
                            for (pdu in pdus) {
                                val pduBytes = pdu as? ByteArray ?: continue
                                val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    SmsMessage.createFromPdu(pduBytes, format)
                                } else {
                                    @Suppress("DEPRECATION")
                                    SmsMessage.createFromPdu(pduBytes)
                                } ?: continue

                                val sender = sms.originatingAddress ?: continue
                                val body = sms.messageBody ?: continue
                                if (!messagesBySender.containsKey(sender)) {
                                    messagesBySender[sender] = StringBuilder()
                                }
                                messagesBySender[sender]?.append(body)
                            }
                        }
                    }
                }

                val db = DatabaseHelper.getInstance(context)
                val apiClient = ApiClient.getInstance(context)

                // Process each incoming SMS
                for ((sender, bodyBuilder) in messagesBySender) {
                    val fullBody = bodyBuilder.toString().trim()
                    val cleanSender = sender.trim()

                    Log.d(TAG, "Incoming SMS from [$cleanSender]: $fullBody")

                    // Check if sender/body is a payment SMS
                    if (!isPaymentSms(cleanSender, fullBody)) {
                        Log.d(TAG, "Ignored non-payment SMS from $cleanSender")
                        continue
                    }

                    // Check for duplicate
                    if (db.isSmsDuplicate(cleanSender, fullBody)) {
                        Log.d(TAG, "Duplicate SMS already processed for $cleanSender, skipping.")
                        continue
                    }

                    // Save to local database with PENDING status
                    val record = SmsRecord(
                        address = cleanSender,
                        message = fullBody,
                        status = SmsRecord.STATUS_PENDING
                    )
                    val insertedId = db.insertSms(record)

                    // Auto-clean database: purge records older than 48 hours
                    db.purgeOldRecords(48)

                    // Immediately send to server
                    try {
                        val response = apiClient.sendSms(cleanSender, fullBody)
                        Log.d(TAG, "Server sync result for #$insertedId: ${response.message}")

                        if (response.isSuccess) {
                            db.updateStatus(insertedId, SmsRecord.STATUS_SUCCESS, response.message)
                        } else {
                            db.updateStatus(insertedId, SmsRecord.STATUS_PENDING, response.message)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error posting SMS to server: ${e.message}", e)
                        db.updateStatus(insertedId, SmsRecord.STATUS_PENDING, e.message ?: "Failed")
                    }

                    // Notify UI to update
                    context.sendBroadcast(Intent(ACTION_REFRESH_UI))
                }
            } catch (e: Exception) {
                Log.e(TAG, "General error in SmsReceiver onReceive: ${e.message}", e)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                } catch (_: Exception) {}
                try {
                    if (wifiLock?.isHeld == true) {
                        wifiLock.release()
                    }
                } catch (_: Exception) {}
                pendingResult.finish()
            }
        }
    }
}
