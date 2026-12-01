package com.sohagonline.payment

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sohagonline.payment.data.AppPrefs
import com.sohagonline.payment.data.DatabaseHelper
import com.sohagonline.payment.data.SmsRecord
import com.sohagonline.payment.network.ApiClient
import java.util.concurrent.Executors

class PaymentForegroundService : Service() {

    companion object {
        private const val TAG = "PaymentService"
        const val CHANNEL_ID = "sohag_payment_service_channel_v2"
        const val NOTIFICATION_ID = 1001
        const val ACTION_SCAN_AND_SYNC = "com.sohagonline.payment.ACTION_SCAN_AND_SYNC"

        fun startService(context: Context) {
            val intent = Intent(context, PaymentForegroundService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start foreground service: ${e.message}")
                ServiceWatchdogReceiver.enqueueNetworkConnectedSync(context)
            }
        }

        fun startServiceAndSync(context: Context) {
            val intent = Intent(context, PaymentForegroundService::class.java).apply {
                action = ACTION_SCAN_AND_SYNC
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start/sync foreground service: ${e.message}")
                ServiceWatchdogReceiver.enqueueNetworkConnectedSync(context)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, PaymentForegroundService::class.java)
            context.stopService(intent)
        }
    }

    private val executor = java.util.concurrent.Executors.newFixedThreadPool(3)
    private val isScanning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var db: DatabaseHelper
    private lateinit var prefs: AppPrefs
    private lateinit var apiClient: ApiClient

    private var smsObserver: ContentObserver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenReceiver: android.content.BroadcastReceiver? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val retryRunnable = object : Runnable {
        override fun run() {
            // Keep Watchdog alarm armed
            ServiceWatchdogReceiver.scheduleWatchdog(applicationContext)

            // Ensure persistent wake lock stays held when configured
            ensurePersistentLocks()

            // 1. Scan SMS inbox (last 6 hours) in case any broadcast was missed or offline
            scanRecentInbox()

            // 2. Process any pending queue
            processPendingQueue()

            // 3. Hourly 48-hour database purge
            if (System.currentTimeMillis() - prefs.lastCleanTime > 3600 * 1000L) {
                db.purgeOldRecords(48)
                prefs.lastCleanTime = System.currentTimeMillis()
            }

            // 4. Update status notification
            updateNotification()

            handler.postDelayed(this, 15_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "PaymentForegroundService onCreate")
        db = DatabaseHelper.getInstance(this)
        prefs = AppPrefs(this)
        apiClient = ApiClient.getInstance(this)

        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SohagOnline::PersistentServiceLock"
        )?.apply {
            setReferenceCounted(false)
        }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifiManager?.createWifiLock(lockMode, "SohagOnline::PersistentWifiLock")?.apply {
            setReferenceCounted(false)
        }

        createNotificationChannel()
        startInForeground()
        ensurePersistentLocks()

        // Register ContentObserver to capture all SMS directly from the device SMS provider
        registerSmsObserver()

        // Register Network Callback to immediately sync when connectivity is restored
        registerNetworkCallback()

        // Register Screen On/Off receiver to enforce WakeLock & Alarm heartbeat on screen off
        registerScreenReceiver()

        // Arm Doze-proof 60-second AlarmManager watchdog
        ServiceWatchdogReceiver.scheduleWatchdog(this)

        // Start background retry & cleanup loop
        handler.post(retryRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "PaymentForegroundService onStartCommand (${intent?.action})")
        startInForeground()
        ensurePersistentLocks()

        if (smsObserver == null) {
            registerSmsObserver()
        }

        if (intent?.action == ACTION_SCAN_AND_SYNC) {
            scanRecentInbox()
            processPendingQueue()
        }

        return START_STICKY
    }

    private fun ensurePersistentLocks() {
        try {
            if (prefs.isConfigured()) {
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire()
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire persistent locks: ${e.message}")
        }
    }

    private fun startInForeground() {
        val notification = buildNotification("⚡ সোহাগ অনলাইন পেমেন্ট গেটওয়ে ২৪/৭ সক্রিয়", "এসএমএস পর্যবেক্ষণ ও অটো সার্ভার সিঙ্ক চালু")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14/15+: use SPECIAL_USE to avoid 6-hour dataSync runtime cap
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, content: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val counts = if (::db.isInitialized) db.getCounts() else Triple(0, 0, 0)
        val statusText = "সফল: ${counts.second} | পেন্ডিং: ${counts.third} • ২৪/৭ অটো সিঙ্ক সক্রিয়"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(statusText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification() {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val notification = buildNotification("⚡ সোহাগ অনলাইন পেমেন্ট গেটওয়ে ২৪/৭ সক্রিয়", "")
            manager?.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Error updating notification: ${e.message}")
        }
    }

    /**
     * Engine 2: Real-time SMS ContentObserver.
     */
    private fun registerSmsObserver() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "READ_SMS permission not granted; cannot register SmsObserver.")
            return
        }

        try {
            smsObserver = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    Log.d(TAG, "SmsObserver detected SMS database change: $uri")
                    scanRecentInbox()
                }
            }
            contentResolver.registerContentObserver(
                Telephony.Sms.CONTENT_URI,
                true,
                smsObserver!!
            )
            Log.i(TAG, "SmsObserver successfully registered on Telephony.Sms.CONTENT_URI")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register SmsObserver: ${e.message}")
        }
    }

    /**
     * Engine 3: Inbox Polling & Scanning (6-hour lookback so offline/sleep gaps never lose SMS).
     */
    fun scanRecentInbox() {
        if (!prefs.isConfigured()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return
        if (!isScanning.compareAndSet(false, true)) return

        executor.execute {
            var foundNew = false
            val taskPm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val taskWakeLock = taskPm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SohagOnline::InboxScanLock")
            taskWakeLock?.acquire(25_000L)
            try {
                val sixHoursAgo = System.currentTimeMillis() - (6 * 3600 * 1000L)
                val scanSince = maxOf(sixHoursAgo, prefs.lastUserClearTime)
                val projection = arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE
                )

                val selection = "${Telephony.Sms.DATE} > ? AND ${Telephony.Sms.TYPE} = ?"
                val selectionArgs = arrayOf(scanSince.toString(), Telephony.Sms.MESSAGE_TYPE_INBOX.toString())

                contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    "${Telephony.Sms.DATE} DESC LIMIT 30"
                )?.use { cursor ->
                    val idxAddress = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                    val idxBody = cursor.getColumnIndex(Telephony.Sms.BODY)
                    val idxDate = cursor.getColumnIndex(Telephony.Sms.DATE)

                    while (cursor.moveToNext()) {
                        val sender = if (idxAddress != -1) cursor.getString(idxAddress) else null
                        val body = if (idxBody != -1) cursor.getString(idxBody) else null
                        val date = if (idxDate != -1) cursor.getLong(idxDate) else System.currentTimeMillis()

                        if (sender.isNullOrBlank() || body.isNullOrBlank()) continue

                        val cleanSender = sender.trim()
                        val cleanBody = body.trim()

                        if (!SmsReceiver.isPaymentSms(cleanSender, cleanBody)) continue
                        if (db.isSmsDuplicate(cleanSender, cleanBody)) continue

                        Log.i(TAG, "Inbox Scanner detected new SMS from [$cleanSender]: $cleanBody")

                        val record = SmsRecord(
                            address = cleanSender,
                            message = cleanBody,
                            timestamp = date,
                            status = SmsRecord.STATUS_PENDING
                        )
                        val insertedId = db.insertSms(record)
                        foundNew = true

                        try {
                            val response = apiClient.sendSms(cleanSender, cleanBody)
                            if (response.isSuccess) {
                                db.updateStatus(insertedId, SmsRecord.STATUS_SUCCESS, response.message)
                            } else {
                                db.updateStatus(insertedId, SmsRecord.STATUS_PENDING, response.message)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error sending inbox SMS #${insertedId}: ${e.message}")
                            db.updateStatus(insertedId, SmsRecord.STATUS_PENDING, e.message ?: "Failed")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error scanning SMS inbox: ${e.message}", e)
            } finally {
                isScanning.set(false)
                try { if (taskWakeLock?.isHeld == true) taskWakeLock.release() } catch (_: Exception) {}
            }

            if (foundNew) {
                sendBroadcast(Intent(SmsReceiver.ACTION_REFRESH_UI))
            }
        }
    }

    private fun processPendingQueue() {
        if (!prefs.isConfigured()) return

        executor.execute {
            val pendingList = db.getPendingSms(limit = 15)
            if (pendingList.isNotEmpty()) {
                Log.d(TAG, "Processing ${pendingList.size} pending SMS...")
                var changed = false
                val taskPm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                val taskWakeLock = taskPm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SohagOnline::QueueFlushLock")
                taskWakeLock?.acquire(25_000L)

                try {
                    for (sms in pendingList) {
                        try {
                            val response = apiClient.sendSms(sms.address, sms.message)
                            if (response.isSuccess) {
                                db.updateStatus(sms.id, SmsRecord.STATUS_SUCCESS, response.message)
                                changed = true
                            } else {
                                db.updateStatus(sms.id, SmsRecord.STATUS_PENDING, response.message)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to retry SMS #${sms.id}: ${e.message}")
                        }
                    }
                } finally {
                    try { if (taskWakeLock?.isHeld == true) taskWakeLock.release() } catch (_: Exception) {}
                }

                if (changed) {
                    sendBroadcast(Intent(SmsReceiver.ACTION_REFRESH_UI))
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                networkCallback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        super.onAvailable(network)
                        Log.d(TAG, "Internet connectivity restored! Triggering immediate sync & scan...")
                        scanRecentInbox()
                        processPendingQueue()
                    }

                    override fun onLost(network: Network) {
                        super.onLost(network)
                        Log.w(TAG, "Internet connection lost. Scheduling WorkManager restore sync...")
                        ServiceWatchdogReceiver.enqueueNetworkConnectedSync(applicationContext)
                    }
                }
                cm?.registerDefaultNetworkCallback(networkCallback!!)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun registerScreenReceiver() {
        try {
            screenReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            Log.d(TAG, "Screen turned OFF. Reinforcing WakeLock, WifiLock & 60s Alarm...")
                            ensurePersistentLocks()
                            ServiceWatchdogReceiver.scheduleWatchdog(applicationContext)
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            Log.d(TAG, "Screen turned ON. Triggering immediate inbox scan & queue flush...")
                            ensurePersistentLocks()
                            scanRecentInbox()
                            processPendingQueue()
                        }
                    }
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register screen receiver: ${e.message}")
        }
    }

    private fun releasePersistentLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.w(TAG, "App task removed from recent apps! Scheduling immediate resurrection...")
        ServiceWatchdogReceiver.triggerImmediateRestart(applicationContext, 1000L)
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.w(TAG, "PaymentForegroundService onDestroy. Scheduling resurrection...")
        handler.removeCallbacks(retryRunnable)

        try {
            if (smsObserver != null) {
                contentResolver.unregisterContentObserver(smsObserver!!)
            }
        } catch (_: Exception) {}

        try {
            if (networkCallback != null) {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(networkCallback!!)
            }
        } catch (_: Exception) {}

        try {
            if (screenReceiver != null) {
                unregisterReceiver(screenReceiver)
            }
        } catch (_: Exception) {}

        releasePersistentLocks()

        // Resurrect via AlarmManager + WorkManager
        ServiceWatchdogReceiver.triggerImmediateRestart(applicationContext, 1000L)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
