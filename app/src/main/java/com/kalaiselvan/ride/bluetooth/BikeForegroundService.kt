package com.kalaiselvan.ride.bluetooth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.kalaiselvan.ride.MainActivity
import com.kalaiselvan.ride.R
import com.kalaiselvan.ride.logs.LogStore

class BikeForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockAcquireMs: Long = 0L
    private var batteryReceiver: BroadcastReceiver? = null
    private var lastBatteryLevelSent: Int = -1
    private var lastBatteryChargingSent: Boolean? = null

    companion object {
        private const val CHANNEL_ID = "myride_ble_channel"
        private const val CHANNEL_ID_ALERTS = "myride_alert_channel"
        const val NOTIFICATION_ID = 900
        const val NOTIFICATION_ID_ALERT = 901

        const val ACTION_START = "com.kalaiselvan.ride.action.START"
        const val ACTION_STOP = "com.kalaiselvan.ride.action.STOP"
        const val ACTION_UPDATE_NOTIFICATION = "com.kalaiselvan.ride.action.UPDATE_NOTIFICATION"
        const val EXTRA_STATUS_TEXT = "extra_status_text"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var instance: BikeForegroundService? = null
            private set

        @Volatile
        private var hasAlertedConnected: Boolean = false

        @Volatile
        private var hasLocationType: Boolean = false

        fun resetConnectionAlert() {
            hasAlertedConnected = false
        }

        fun promoteLocationTypeIfEligible(context: Context) {
            val svc = instance ?: return
            val engine = com.kalaiselvan.ride.telemetry.TelemetryEngine.getInstance(context)
            val hasBgLocation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            if (isRunning && !hasLocationType && (engine.isUiForeground || hasBgLocation)) {
                svc.promoteToFullForegroundTypes()
            }
        }

        fun renewWakeLockIfRunning() {
            val svc = instance ?: return
            if (isRunning) {
                svc.acquireWakeLock()
            }
        }

        fun start(context: Context, allowConnecting: Boolean = false) {
            val bm = context.getSystemService(android.bluetooth.BluetoothManager::class.java)
            if (bm?.adapter?.isEnabled != true) {
                LogStore.logEvent("BikeForegroundService.start skipped: Bluetooth is OFF")
                return
            }
            val engine = com.kalaiselvan.ride.telemetry.TelemetryEngine.getInstance(context)
            val isConnectingAllowed = allowConnecting &&
                (engine.state.value.isBtConnecting || engine.isActivelyReconnecting() || engine.isSlowRecoveryArmed() || engine.isPausedForBtCall())
            if (!engine.state.value.isBtConnected && !engine.state.value.isNavActive && !isConnectingAllowed) {
                // Do not start foreground service / show notification while completely idle/disconnected
                return
            }
            if (isRunning && instance != null) {
                // Already running: promote LOCATION FGS type if we are now in foreground, without re-alerting
                promoteLocationTypeIfEligible(context)
                return
            }
            val statusText = when {
                engine.state.value.isNavActive && engine.isActivelyReconnecting() -> "Navigating (Reconnecting...)"
                engine.state.value.isNavActive -> "Navigating..."
                engine.state.value.isBtConnected -> "Connected to Bike"
                engine.isActivelyReconnecting() -> "Reconnecting to Bike..."
                else -> "Connecting to Bike..."
            }
            val intent = Intent(context, BikeForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                LogStore.logEvent("BikeForegroundService.start blocked by OS: ${e.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, BikeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.stopService(intent)
            } catch (_: Exception) {}
        }

        fun updateNotification(context: Context, statusText: String) {
            val service = instance
            if (service != null && isRunning) {
                // Service is already running: execute directly in-process to bypass Android 12+ background start limits
                service.handleNotificationUpdateDirect(statusText)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        createNotificationChannel()

        // 1. Immediately call startForeground in onCreate to satisfy Android requirements
        val engine = com.kalaiselvan.ride.telemetry.TelemetryEngine.getInstance(this)
        val initialText = when {
            engine.state.value.isNavActive -> "Navigating..."
            engine.state.value.isBtConnected -> "Connected to Bike"
            else -> "Connecting to Bike..."
        }
        val initialNotif = buildNotification(initialText)
        try {
            startForegroundSafely(initialNotif)
        } catch (e: Exception) {
            LogStore.logEvent("BikeForegroundService startForeground in onCreate failed: ${e.message}")
            LogStore.logError("BikeFGS", "startForeground failed in onCreate; stopping service to prevent watchdog kill", e)
            stopSelf()
            return
        }

        // In standby mode, WakeLock is NOT held so the device CPU sleeps normally
        registerBatteryReceiver()
        LogStore.logEvent("BikeForegroundService started ($initialText)")

        // 2. Start engine and initiate autoConnect standby connection if not already active
        engine.start()
        if (!engine.state.value.isBtConnected && !engine.isGattBusyConnecting() && !engine.isActivelyReconnecting()) {
            engine.connect(isAutoConnect = true)
        }
        if (!engine.isUiForeground && BikeGattManager.instance?.isPhoneCallOngoing() != true) {
            BackgroundBleScanner.launchApp(this)
        }

        try {
            android.service.notification.NotificationListenerService.requestRebind(
                android.content.ComponentName(this, com.kalaiselvan.ride.notifications.BikeNotificationListenerService::class.java)
            )
        } catch (_: Exception) {}
        com.kalaiselvan.ride.crash.CrashAlertManager.startMonitoring(this)
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fullTypes = getForegroundServiceTypes()
            try {
                startForeground(NOTIFICATION_ID, notification, fullTypes)
                hasLocationType = (fullTypes and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) != 0
            } catch (se: SecurityException) {
                // Background start without ACCESS_BACKGROUND_LOCATION cannot claim LOCATION FGS type;
                // fall back to CONNECTED_DEVICE so BLE auto-connect survives in background.
                hasLocationType = false
                LogStore.logEvent("FGS location type blocked in background (${se.message}); falling back to CONNECTED_DEVICE")
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            }
        } else {
            hasLocationType = true
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun promoteToFullForegroundTypes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val fullTypes = getForegroundServiceTypes()
        if ((fullTypes and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) == 0) return
        val engine = com.kalaiselvan.ride.telemetry.TelemetryEngine.getInstance(this)
        val statusText = when {
            engine.state.value.isNavActive -> "Navigating..."
            engine.state.value.isBtConnected -> "Connected to Bike"
            else -> "Connecting to Bike..."
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification(statusText), fullTypes)
            hasLocationType = true
            LogStore.logEvent("BikeForegroundService promoted to LOCATION + CONNECTED_DEVICE FGS type")
            engine.startLocationTracking(forceRefresh = true)
            if (com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
                com.kalaiselvan.ride.navigation.OlaNavEngine.refreshLocationUpdates(this)
            }
        } catch (se: SecurityException) {
            LogStore.logEvent("BikeForegroundService promotion skipped: ${se.message}")
        }
    }

    private fun getForegroundServiceTypes(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            val hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasFine || hasCoarse) {
                type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            return type
        }
        return 0
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                com.kalaiselvan.ride.telemetry.TelemetryEngine.getInstance(this).stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_NOTIFICATION -> {
                val statusText = intent.getStringExtra(EXTRA_STATUS_TEXT) ?: "Waiting for bike ignition..."
                handleNotificationUpdateDirect(statusText)
                return START_STICKY
            }
            else -> {
                val engine = com.kalaiselvan.ride.telemetry.TelemetryEngine.getInstance(this)
                val fallbackText = when {
                    engine.state.value.isNavActive -> "Navigating..."
                    engine.state.value.isBtConnected -> "Connected to Bike"
                    else -> "Connecting to Bike..."
                }
                val statusText = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: fallbackText
                val notif = buildNotification(statusText)
                try {
                    startForegroundSafely(notif)
                } catch (e: Exception) {
                    LogStore.logError("BikeFGS", "Failed to start foreground in onStartCommand; stopping self", e)
                    LogStore.logEvent("BikeForegroundService startForeground in onStartCommand failed: ${e.message}")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!hasLocationType && engine.isUiForeground) {
                    promoteToFullForegroundTypes()
                }
                val isConnectedOrActive = (statusText.contains("Connected", ignoreCase = true) &&
                        !statusText.contains("Disconnected", ignoreCase = true) &&
                        !statusText.contains("Connecting", ignoreCase = true)) ||
                        statusText.contains("Live", ignoreCase = true) ||
                        statusText.contains("Ready", ignoreCase = true) ||
                        engine.state.value.isNavActive ||
                        engine.isActivelyReconnecting() ||
                        engine.isPausedForBtCall()
                if (isConnectedOrActive) {
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }
                if (!engine.state.value.isBtConnected && !engine.isGattBusyConnecting() && !engine.isActivelyReconnecting()) {
                    engine.connect(isAutoConnect = true)
                }
                return START_STICKY
            }
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val isConnectedStatus = (statusText.contains("Connected", ignoreCase = true) &&
                !statusText.contains("Disconnected", ignoreCase = true) &&
                !statusText.contains("Connecting", ignoreCase = true)) ||
                statusText.contains("Live", ignoreCase = true) ||
                statusText.contains("Ready", ignoreCase = true)

        val shouldAlertOnce = isConnectedStatus && !hasAlertedConnected
        if (shouldAlertOnce) {
            hasAlertedConnected = true
        }

        val channel = if (shouldAlertOnce) CHANNEL_ID_ALERTS else CHANNEL_ID

        val builder = NotificationCompat.Builder(this, channel)
            .setContentTitle("MyRide Telemetry Engine")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_qs_bike)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (shouldAlertOnce) {
            builder.setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
        } else {
            builder.setPriority(NotificationCompat.PRIORITY_LOW)
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return

            val channelLow = NotificationChannel(
                CHANNEL_ID,
                "MyRide Bluetooth Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps motorcycle TFT and ECU connection active in background"
            }
            manager.createNotificationChannel(channelLow)

            val channelHigh = NotificationChannel(
                CHANNEL_ID_ALERTS,
                "Bike Connection Alert",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifies when motorcycle ignition is turned ON"
                enableVibration(true)
            }
            manager.createNotificationChannel(channelHigh)
        }
    }

    private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null) {
                wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyRide:BleWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            val wasHeld = wakeLock?.isHeld == true
            if (!wasHeld || (nowElapsed - lastWakeLockAcquireMs) >= 60_000L) {
                if (wasHeld) {
                    wakeLock?.release()
                }
                wakeLock?.acquire(30 * 60 * 1000L) // Refresh 30-minute safety timeout continuously during long rides
                lastWakeLockAcquireMs = nowElapsed
                if (!wasHeld) {
                    LogStore.logEvent("WakeLock acquired for active ride/navigation (30m timeout)")
                }
            }
        } catch (e: Exception) {
            LogStore.logEvent("WakeLock acquire failed: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            lastWakeLockAcquireMs = 0L
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                LogStore.logEvent("WakeLock released: entering ultra-low-power standby")
            }
        } catch (_: Exception) {}
    }

    private fun registerBatteryReceiver() {
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                    val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val pct = if (level >= 0) (level * 100 / scale) else -1
                    val charging = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                    if (pct != lastBatteryLevelSent || charging != lastBatteryChargingSent) {
                        lastBatteryLevelSent = pct
                        lastBatteryChargingSent = charging
                        BikeGattManager.instance?.sendPhoneStatus()
                    }
                }
            }
        }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    fun handleNotificationUpdateDirect(statusText: String) {
        val engine = com.kalaiselvan.ride.telemetry.TelemetryEngine.getInstance(this)
        val isConnectedOrActive = (statusText.contains("Connected", ignoreCase = true) &&
                !statusText.contains("Disconnected", ignoreCase = true) &&
                !statusText.contains("Connecting", ignoreCase = true)) ||
                statusText.contains("Live", ignoreCase = true) ||
                statusText.contains("Ready", ignoreCase = true) ||
                engine.state.value.isNavActive ||
                engine.isActivelyReconnecting() ||
                engine.isPausedForBtCall() ||
                statusText.contains("Reconnecting", ignoreCase = true) ||
                statusText.contains("Paused during BT call", ignoreCase = true)

        if (isConnectedOrActive) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }

        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, buildNotification(statusText))
        } catch (e: Exception) {
            LogStore.logEvent("Failed to post notification update: ${e.message}")
        }
    }

    override fun onDestroy() {
        isRunning = false
        instance = null
        hasAlertedConnected = false
        hasLocationType = false
        super.onDestroy()
        batteryReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        LogStore.logEvent("BikeForegroundService stopped")
        BackgroundBleScanner.arm(applicationContext)
        com.kalaiselvan.ride.crash.CrashAlertManager.stopMonitoring()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        LogStore.logEvent("App swiped away from Recents: arming background BLE hardware scanner and persisting.")
        BackgroundBleScanner.arm(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
