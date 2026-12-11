package com.kalaiselvan.ride.notifications

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.kalaiselvan.ride.bluetooth.BikeGattManager
import com.kalaiselvan.ride.bluetooth.CallStateResolver
import com.kalaiselvan.ride.logs.LogStore
import com.kalaiselvan.ride.preferences.AppPreferences
import com.kalaiselvan.ride.preferences.NavSource
import com.kalaiselvan.ride.preferences.SpeedUnit
import com.kalaiselvan.ride.telemetry.TelemetryEngine
import kotlinx.coroutines.*
import java.util.Locale

open class BikeNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "MyRideNotify"

        const val TYPE_CALL = 1
        const val TYPE_MAIL = 6

        const val STATUS_ADDED = 0
        const val STATUS_REMOVED = 2

        internal fun navAppDisplayName(pkg: String): String = when (pkg) {
            MAPS_PACKAGE -> "Google Maps"
            "com.google.android.apps.mapslite" -> "Google Maps Go"
            WAZE_PACKAGE -> "Waze"
            HERE_PACKAGE -> "HERE WeGo"
            else -> pkg
        }

        internal fun formatConflictAppNames(packages: Set<String>): String =
            packages.map { navAppDisplayName(it) }.sorted().joinToString(" & ")

        val CALL_PACKAGES = listOf(
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.sonymobile.android.dialer",
            "android.dialer",
            "com.android.server.telecom",
            "com.android.phone",
            "com.oneplus.dialer",
            "com.oppo.dialer",
            "com.vivo.dialer",
            "com.xiaomi.dialer",
            "com.android.incallui",
            "com.truecaller"
        )

        val MAIL_PACKAGES = listOf(
            "com.google.android.gm",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.whatsapp",
            "com.facebook.orca",
            "com.instagram.android",
            "jp.naver.line.android",
            "com.microsoft.office.outlook",
            "jp.co.yahoo.android.ymail",
            "org.telegram.messenger",
            "org.thoughtcrime.securesms",
            "com.truecaller"
        )

        const val MAPS_PACKAGE = "com.google.android.apps.maps"
        const val WAZE_PACKAGE = "com.waze"
        const val HERE_PACKAGE = "com.here.app.maps"

        val SUPPORTED_NAV_PACKAGES = setOf(
            MAPS_PACKAGE,
            "com.google.android.apps.mapslite",
            WAZE_PACKAGE,
            HERE_PACKAGE
        )

        fun isMapsPackage(pkg: String?): Boolean {
            if (pkg == null) return false
            val p = pkg.lowercase()
            return SUPPORTED_NAV_PACKAGES.contains(p) || (p.contains("google") && p.contains("maps"))
        }

        private const val PREFS_NAV_CACHE = "myride_nav_cache"
        private const val KEY_CACHED_NAV_MODE = "nav_cache_mode"
        private const val KEY_CACHED_NAV_ICON = "nav_cache_icon"
        private const val KEY_CACHED_NAV_DIST = "nav_cache_dist"
        private const val KEY_CACHED_NAV_UNIT = "nav_cache_unit"

        private val activeKeys = java.util.concurrent.ConcurrentHashMap<Int, MutableSet<String>>()
        private var activeNavNotifId: Int = -1
        private var lastNavKey: String = ""
        private var lastValidDist: Int = -1
        private var lastValidUnit: Int = 1
        private var lastValidIcon: Int = -1

        data class CachedNav(val mode: Int, val icon: Int, val distance: Int, val unit: Int)
        @Volatile var cachedNav: CachedNav? = null
            private set

        fun restoreCachedNavFromDisk(context: Context) {
            if (cachedNav == null) {
                try {
                    val sp = context.getSharedPreferences(PREFS_NAV_CACHE, Context.MODE_PRIVATE)
                    if (sp.contains(KEY_CACHED_NAV_MODE)) {
                        val mode = sp.getInt(KEY_CACHED_NAV_MODE, 0)
                        val icon = sp.getInt(KEY_CACHED_NAV_ICON, -1)
                        val dist = sp.getInt(KEY_CACHED_NAV_DIST, -1)
                        val unit = sp.getInt(KEY_CACHED_NAV_UNIT, 1)
                        if (icon >= 0 && dist >= 0) {
                            cachedNav = CachedNav(mode, icon, dist, unit)
                            lastValidDist = dist
                            lastValidUnit = unit
                            lastValidIcon = icon
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        private fun persistCachedNavToDisk(context: Context, nav: CachedNav?) {
            try {
                val sp = context.getSharedPreferences(PREFS_NAV_CACHE, Context.MODE_PRIVATE)
                val editor = sp.edit()
                if (nav != null) {
                    editor.putInt(KEY_CACHED_NAV_MODE, nav.mode)
                        .putInt(KEY_CACHED_NAV_ICON, nav.icon)
                        .putInt(KEY_CACHED_NAV_DIST, nav.distance)
                        .putInt(KEY_CACHED_NAV_UNIT, nav.unit)
                        .apply()
                } else {
                    editor.clear().apply()
                }
            } catch (_: Exception) {}
        }

        private var pendingClearJob: kotlinx.coroutines.Job? = null
        private var lastRebindAtMs = 0L
        private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default + kotlinx.coroutines.SupervisorJob())

        private fun scheduleDelayedClearNavigation(service: BikeNotificationListenerService, reason: String) {
            pendingClearJob?.cancel()
            pendingClearJob = serviceScope.launch {
                kotlinx.coroutines.delay(4000) // 4-second grace period
                val hasNav = try {
                    service.activeNotifications?.any {
                        isMapsPackage(it.packageName) && service.isNavigationNotification(it)
                    } == true
                } catch (e: Exception) {
                    false
                }
                val callActive = activeKeys[TYPE_CALL]?.isNotEmpty() == true || isCallInProgress(service)
                val isOlaNavigating = com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value
                if (!hasNav && !callActive && !isOlaNavigating) {
                    service.clearNavigation(reason)
                } else {
                    LogStore.logEvent("Delayed nav clear cancelled: activeNav=$hasNav, callActive=$callActive, olaNav=$isOlaNavigating")
                }
            }
        }

        private fun isCallInProgress(context: Context): Boolean {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            return am?.mode in listOf(
                android.media.AudioManager.MODE_IN_CALL,
                android.media.AudioManager.MODE_IN_COMMUNICATION,
                android.media.AudioManager.MODE_RINGTONE
            )
        }

        @Volatile
        var instance: BikeNotificationListenerService? = null
            private set

        fun hasActiveCallNotification(): Boolean = activeKeys[TYPE_CALL]?.isNotEmpty() == true

        fun clearCallKeys() {
            activeKeys[TYPE_CALL]?.clear()
        }

        fun hasActiveExternalNav(): Boolean = activeNavNotifId != -1 && cachedNav != null

        fun clearExternalNavCache(context: Context) {
            activeNavNotifId = -1
            lastNavKey = ""
            lastValidDist = -1
            lastValidUnit = 1
            lastValidIcon = -1
            cachedNav = null
            persistCachedNavToDisk(context, null)
        }

        /** Reads the real notification list again and drops call keys that no longer exist. */
        fun resyncCallKeysFromSystem() {
            val svc = instance ?: return
            try {
                val prefs = AppPreferences.getInstance(svc).userPreferences.value
                svc.rebuildActiveCallKeys(svc.activeNotifications ?: emptyArray(), prefs.callNotifications)
            } catch (e: Exception) {
                LogStore.logError("NotifListener", "Call key resync failed: ${e.message}", e)
            }
        }

        fun syncActiveNotificationsToBike() {
            val svc = instance ?: return
            try {
                val activeNotifs = svc.activeNotifications ?: emptyArray()
                val prefs = AppPreferences.getInstance(svc).userPreferences.value
                val hasActiveMapsNav = prefs.turnByTurnNav &&
                    prefs.navSource == NavSource.DEFAULT_MAP &&
                    activeNotifs.any { isMapsPackage(it.packageName) && svc.isNavigationNotification(it) }

                if (!hasActiveMapsNav && !com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
                    val hadStale = cachedNav != null || activeNavNotifId != -1
                    clearExternalNavCache(svc)
                    TelemetryEngine.getInstance(svc).updateNavigationState(false, "", 0, 0)
                    if (hadStale) {
                        LogStore.logEvent("Cleared stale cached external navigation (no active Maps notification)")
                    }
                    // Ensure the TFT clears any residual turn arrow on connect if no nav is active,
                    // but never during a call: that would wipe the TFT call screen.
                    if (BikeGattManager.instance?.isPhoneCallOngoing() != true) {
                        BikeGattManager.instance?.sendNavigationClear()
                    }
                }

                for (sbn in activeNotifs) {
                    svc.onNotificationPosted(sbn)
                }
            } catch (e: Exception) {
                LogStore.logError("NotifListener", "Error syncing active notifications to bike: ${e.message}", e)
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        LogStore.logEvent("BikeNotificationListenerService CONNECTED and ACTIVE")
        try {
            val activeNotifs = activeNotifications ?: emptyArray()
            val prefs = AppPreferences.getInstance(this).userPreferences.value
            val hasActiveMapsNav = prefs.turnByTurnNav &&
                prefs.navSource == NavSource.DEFAULT_MAP &&
                activeNotifs.any { isMapsPackage(it.packageName) && isNavigationNotification(it) }

            // Rebuild call tracking from the real notification list. A key left over from a call
            // that ended while the listener was dead would block TFT navigation forever.
            rebuildActiveCallKeys(activeNotifs, prefs.callNotifications)

            if (hasActiveMapsNav) {
                restoreCachedNavFromDisk(this)
            } else {
                // Wipe any stale persisted nav from an earlier ride so it never ghosts onto the TFT on reconnect
                clearExternalNavCache(this)
                if (!com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
                    TelemetryEngine.getInstance(this).updateNavigationState(false, "", 0, 0)
                }
            }

            for (sbn in activeNotifs) {
                onNotificationPosted(sbn)
            }
        } catch (e: Exception) {
            LogStore.logError("NotifListener", "Error checking active notifications on connect: ${e.message}", e)
        }
    }

    /** Keeps the call keys in step with the real notification list. */
    private fun rebuildActiveCallKeys(
        activeNotifs: Array<StatusBarNotification>,
        callNotificationsEnabled: Boolean
    ) {
        val set = activeKeys.computeIfAbsent(TYPE_CALL) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
        set.clear()
        if (callNotificationsEnabled) {
            for (n in activeNotifs) {
                if (categorizeNotification(n) == TYPE_CALL) {
                    set.add(n.key ?: "${n.packageName}|${n.id}")
                }
            }
        }
        LogStore.logEvent("Active call keys rebuilt: ${set.size} call notification(s)")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) instance = null
        LogStore.logEvent("BikeNotificationListenerService DISCONNECTED. Rebinding...")
        // Back off: a rebind that fails at once can loop and drain the battery.
        val now = android.os.SystemClock.elapsedRealtime()
        val waitMs = if (now - lastRebindAtMs < 5000L) 5000L else 500L
        lastRebindAtMs = now
        serviceScope.launch {
            kotlinx.coroutines.delay(waitMs)
            try {
                requestRebind(ComponentName(this@BikeNotificationListenerService, BikeNotificationListenerService::class.java))
            } catch (e: Exception) {
                LogStore.logError("NotifListener", "Rebind failed: ${e.message}", e)
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun categorizeNotification(sbn: StatusBarNotification): Int {
        val pkg = sbn.packageName?.lowercase() ?: return 0
        val notif = sbn.notification ?: return 0
        val cat = notif.category

        val isCallCategory = Notification.CATEGORY_CALL == cat
        val isMissedCall = Notification.CATEGORY_MISSED_CALL == cat
        val isDialer = (CALL_PACKAGES.any { pkg.contains(it) } ||
                pkg.contains("dialer") ||
                pkg.contains("telecom") ||
                pkg.contains("incall") ||
                (pkg.contains("phone") && !pkg.contains("google.android.apps.photos"))) &&
                !isMissedCall

        val isMsgCategory = Notification.CATEGORY_MESSAGE == cat ||
                Notification.CATEGORY_EMAIL == cat ||
                Notification.CATEGORY_SOCIAL == cat
        val isOngoingFlag = sbn.isOngoing || (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isCallCandidate = isCallCategory ||
                (isDialer && !isMsgCategory) ||
                (pkg.contains("whatsapp") && !isMsgCategory && notif.fullScreenIntent != null)

        // Only a REAL call counts. A finished-call notice ("Call ended") is also category CALL on
        // many phones, and counting it keeps the TFT on the call screen after the call.
        // A live call is ongoing, shows a full-screen intent, or the phone audio is in call mode.
        if (isCallCandidate) {
            val extras = notif.extras
            val combinedText = listOf(
                extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
                extras?.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()
            ).filterNotNull().joinToString(" ")
            val looksLive = !CallStateResolver.isFinishedCallNoticeText(combinedText) &&
                CallStateResolver.isLiveCallNotice(
                    ongoing = isOngoingFlag,
                    fullScreen = notif.fullScreenIntent != null,
                    audioInCall = isCallInProgress(this)
                )
            if (looksLive) {
                return TYPE_CALL
            }
            if (isCallCategory || CallStateResolver.isFinishedCallNoticeText(combinedText)) {
                LogStore.logDebug(
                    "NotifListener",
                    "Ignoring non-live call notice from $pkg (cat=$cat flags=0x${Integer.toHexString(notif.flags)})"
                )
                return 0
            }
            // Otherwise fall through so SMS/chat messages from multi-purpose apps still trigger TYPE_MAIL.
        }

        if (isMissedCall) return 0

        val isMailPkg = MAIL_PACKAGES.any { pkg.contains(it) } ||
                pkg.contains("mms") ||
                pkg.contains("messaging")

        if (isMailPkg || isMsgCategory) {
            return TYPE_MAIL
        }

        return 0
    }

    private fun clearNavigation(reason: String) {
        if (activeNavNotifId == -1 && lastNavKey.isEmpty() && lastValidDist == -1) {
            return
        }
        // NEVER clear bike navigation if in-app Ola navigation is active!
        if (com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
            LogStore.logEvent("Clear Navigation suppressed: OlaNavEngine is actively navigating")
            return
        }
        LogStore.logEvent("TFT Navigation Cleared ($reason)")
        activeNavNotifId = -1
        lastNavKey = ""
        lastValidDist = -1
        lastValidUnit = 1
        lastValidIcon = -1
        cachedNav = null
        persistCachedNavToDisk(this, null)
        TelemetryEngine.getInstance(this).updateNavigationState(false, "", 0, 0)
        BikeGattManager.instance?.sendNavigationClear()
    }

    private fun isNavigationNotification(sbn: StatusBarNotification): Boolean {
        if (!isMapsPackage(sbn.packageName)) return false
        val notif = sbn.notification ?: return false

        // Any ongoing notification from Maps or marked with CATEGORY_NAVIGATION, transport, or foreground service
        val isNavCategory = Notification.CATEGORY_NAVIGATION == notif.category || "transport" == notif.category
        val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 || sbn.isOngoing
        val isForeground = (notif.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0

        if (isNavCategory || isOngoing || isForeground) return true

        // Fallback: check if the notification extras contain navigation keywords or distance
        val extras = notif.extras ?: return false
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.lowercase() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.lowercase() ?: ""
        val hasNavKeywords = title.contains("turn") || title.contains("exit") || title.contains("head") ||
                title.contains("continue") || title.contains("onto") || title.contains("toward") ||
                text.contains("min") || text.contains("km") || text.contains(" m") || text.contains("mi")
        return hasNavKeywords || notif.getLargeIcon() != null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbnNotNull = sbn ?: return
        val pkg = sbnNotNull.packageName ?: return
        val prefs = AppPreferences.getInstance(this).userPreferences.value
        val notifKey = sbnNotNull.key ?: "${pkg}|${sbnNotNull.id}"

        val categoryType = categorizeNotification(sbnNotNull)

        if (categoryType != TYPE_CALL) {
            val callSet = activeKeys[TYPE_CALL]
            if (callSet != null && callSet.remove(notifKey) && callSet.isEmpty()) {
                if (BikeGattManager.instance?.isSystemCallOngoing() != true && !isCallInProgress(this)) {
                    LogStore.logEvent("TFT Call alert cleared on update ($pkg)")
                    BikeGattManager.instance?.sendNotification(TYPE_CALL, STATUS_REMOVED)
                    if (!com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
                        try {
                            activeNotifications?.firstOrNull { isMapsPackage(it.packageName) && isNavigationNotification(it) }?.let {
                                handleMapsNotification(it)
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        }
        if (categoryType != TYPE_MAIL) {
            activeKeys[TYPE_MAIL]?.remove(notifKey)
        }

        if (categoryType == TYPE_CALL && prefs.callNotifications) {
            val set = activeKeys.computeIfAbsent(TYPE_CALL) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
            val newlyAdded = set.add(notifKey)
            val gatt = BikeGattManager.instance
            if (newlyAdded || gatt?.isTftCallIndicatorShown != true) {
                LogStore.logEvent("TFT Call alert posted ($pkg)")
                gatt?.sendNotification(TYPE_CALL, STATUS_ADDED)
            }
        } else if (categoryType == TYPE_MAIL && prefs.smsNotifications) {
            val set = activeKeys.computeIfAbsent(TYPE_MAIL) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
            set.add(notifKey)
            LogStore.logEvent("TFT New Message/SMS alert posted ($pkg)")
            BikeGattManager.instance?.sendNotification(TYPE_MAIL, STATUS_ADDED)
        }

        if (isMapsPackage(pkg)) {
            LogStore.logEvent("Maps notification received (id=${sbnNotNull.id}, category=${sbnNotNull.notification?.category}, flags=0x${Integer.toHexString(sbnNotNull.notification?.flags ?: 0)}, ongoing=${sbnNotNull.isOngoing})")
            if (!prefs.turnByTurnNav) {
                LogStore.logEvent("Maps notification ignored: turnByTurnNav disabled in Settings")
                return
            }
            if (prefs.navSource != NavSource.DEFAULT_MAP) {
                LogStore.logEvent("Maps notification ignored: NavSource is ${prefs.navSource}")
                return
            }

            if (!isNavigationNotification(sbnNotNull)) {
                LogStore.logEvent("Maps notif skipped: not navigation category=${sbnNotNull.notification?.category}")
                return
            }

            handleMapsNotification(sbnNotNull)
            checkNavAppConflict()
        }
    }

    private var isNavConflictAlertActive = false
    private var lastConflictPackages: Set<String> = emptySet()
    private var navConflictChannelCreated = false

    private fun checkNavAppConflict() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val activeNavApps = (activeNotifications ?: emptyArray())
                .filter { isMapsPackage(it.packageName) && isNavigationNotification(it) }
                .map { it.packageName }
                .toSet()

            if (activeNavApps.size > 1) {
                if (!isNavConflictAlertActive || activeNavApps != lastConflictPackages) {
                    val channelId = "nav_conflict_channel"
                    if (!navConflictChannelCreated && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        val channel = android.app.NotificationChannel(
                            channelId,
                            "Navigation App Conflicts",
                            android.app.NotificationManager.IMPORTANCE_HIGH
                        ).apply {
                            description = "Alerts when multiple navigation apps are active simultaneously"
                        }
                        nm.createNotificationChannel(channel)
                        navConflictChannelCreated = true
                    }

                    val appNames = formatConflictAppNames(activeNavApps)
                    val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        Notification.Builder(this, channelId)
                    } else {
                        @Suppress("DEPRECATION")
                        Notification.Builder(this)
                    }
                    val notif = builder
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle("Multiple Navigation Apps Active")
                        .setContentText("$appNames are both navigating. Stop one to avoid TFT flickering.")
                        .setStyle(
                            Notification.BigTextStyle().bigText(
                                "$appNames are both actively navigating. Stop one of them so turn-by-turn directions on your TFT don't flicker."
                            )
                        )
                        .setAutoCancel(true)
                        .build()

                    nm.notify(9001, notif)
                    isNavConflictAlertActive = true
                    lastConflictPackages = activeNavApps
                    LogStore.logEvent("Multiple nav apps active simultaneously: $appNames")
                }
            } else if (isNavConflictAlertActive) {
                nm.cancel(9001)
                isNavConflictAlertActive = false
                lastConflictPackages = emptySet()
            }
        } catch (e: Exception) {
            LogStore.logError("NotifListener", "Error checking nav app conflict: ${e.message}", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
    }

    private fun handleMapsNotification(sbn: StatusBarNotification) {
        pendingClearJob?.cancel()
        pendingClearJob = null
        try {
            val notification = sbn.notification ?: return
            val extras = notification.extras ?: return

            // 1. Collect all available text fields from Maps notification
            val rawTexts = listOfNotNull(
                extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
                extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
                extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString(),
                extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString(),
                notification.tickerText?.toString()
            )

            val texts = mutableListOf<String>()
            for (raw in rawTexts) {
                val clean = raw.replace('\u00A0', ' ').replace('\u202F', ' ').trim()
                if (clean.isNotBlank() && clean !in texts) {
                    texts.add(clean)
                }
            }

            activeNavNotifId = sbn.id

            // 2. Extract custom RemoteViews text & accessibility contentDescriptions from icons/views
            val rv = notification.bigContentView ?: notification.contentView
            fun extractFromRemoteViews() {
                if (rv == null) return
                try {
                    val targetContext = try {
                        createPackageContext(sbn.packageName ?: MAPS_PACKAGE, Context.CONTEXT_RESTRICTED)
                    } catch (_: Exception) {
                        this
                    }
                    val root = rv.apply(targetContext, FrameLayout(targetContext))
                    fun walk(v: View) {
                        val cd = v.contentDescription?.toString()?.replace('\u00A0', ' ')?.replace('\u202F', ' ')?.trim()
                        if (!cd.isNullOrBlank() && cd !in texts) {
                            texts.add(cd)
                        }
                        if (v is TextView) {
                            val s = v.text?.toString()?.replace('\u00A0', ' ')?.replace('\u202F', ' ')?.trim()
                            if (!s.isNullOrBlank() && s !in texts) texts.add(s)
                        } else if (v is ViewGroup) {
                            for (i in 0 until v.childCount) walk(v.getChildAt(i))
                        }
                    }
                    walk(root)
                } catch (e: Throwable) {
                    LogStore.logEvent("Nav remote view inspect notice: ${e.message}")
                }
            }

            if (rv != null && texts.isEmpty()) {
                extractFromRemoteViews()
            }

            if (texts.isEmpty()) {
                LogStore.logEvent("Maps notif empty: no text fields")
                return
            }

            // 3. Parse countdown distance
            val titleText = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                ?.replace('\u00A0', ' ')?.replace('\u202F', ' ')?.trim() ?: ""
            var extractedDist = 0

            // Step 3a: Check title first (e.g., "500 m" or "In 500 m, turn right")
            if (titleText.isNotBlank()) {
                val parsed = NavNotificationParser.parseDistance(titleText)
                if (parsed.first > 0) {
                    extractedDist = parsed.first
                }
            }

            // Step 3b: If not found in title, scan other texts excluding ETA/summary lines
            if (extractedDist <= 0) {
                for (str in texts) {
                    val lower = str.lowercase(Locale.ROOT)
                    if (lower.contains("min") || lower.contains("hr") || lower.contains("eta") ||
                        (lower.contains(":") && (lower.contains("am") || lower.contains("pm")))) {
                        continue
                    }
                    val parsed = NavNotificationParser.parseDistance(str)
                    if (parsed.first > 0) {
                        extractedDist = parsed.first
                        break
                    }
                }
            }

            // 4. Parse maneuver instruction & turn ID (0..55)
            val instruction = if (titleText.isNotBlank()) titleText else texts.firstOrNull() ?: ""
            var parsedTurn = NavNotificationParser.parseManeuver(instruction)

            // If title text gave no turn, check other texts
            if (parsedTurn == 0) {
                for (t in texts) {
                    val pt = NavNotificationParser.parseManeuver(t)
                    if (pt != 0) {
                        parsedTurn = pt
                        break
                    }
                }
            }

            // Fallback: If turn is still unknown (e.g. icon was not described in text), inspect RemoteViews icon contentDescription
            if (parsedTurn == 0 && rv != null) {
                val beforeCount = texts.size
                extractFromRemoteViews()
                if (texts.size > beforeCount) {
                    for (t in texts) {
                        val pt = NavNotificationParser.parseManeuver(t)
                        if (pt != 0) {
                            parsedTurn = pt
                            break
                        }
                    }
                }
            }

            var icon = parsedTurn

            // Motorcycle TFT cluster has no LCD segment for Departure (42). Map Departure to Straight (0).
            if (icon == 42) {
                icon = 0
            }

            val hasExplicitArrivalText = instruction.lowercase(Locale.ROOT).let {
                it.contains("you have arrived") || it.contains("you've arrived") ||
                it.contains("arrived at") || it.contains("destination reached") ||
                it.contains("at your destination") || it.contains("has arrived")
            }
            val isDestinationEvent = (icon == 43) || hasExplicitArrivalText ||
                instruction.lowercase(Locale.ROOT).contains("destination")

            // Destination arrival (0m) occurs strictly when Google Maps reports true arrival
            val isTrueArrival = hasExplicitArrivalText || (isDestinationEvent && extractedDist <= 0 && lastValidDist <= 0)

            val isExplicitStraight = instruction.lowercase(Locale.ROOT).let {
                it.contains("straight") || it.contains("continue") || it.contains("keep straight")
            }
            if (icon == 0 && !isExplicitStraight && !isDestinationEvent && lastValidIcon > 0) {
                // Retain active maneuver if intermediate notification has no turn keyword and is not explicitly straight
                icon = lastValidIcon
            } else if (icon > 0) {
                lastValidIcon = icon
            }

            // 5. Retain previous distance if intermediate notification lacks distance string
            val finalMeters = when {
                isTrueArrival -> {
                    lastValidDist = 0
                    0
                }
                extractedDist > 0 -> {
                    lastValidDist = extractedDist
                    extractedDist
                }
                lastValidDist > 0 -> {
                    LogStore.logEvent("Maps distance missing in text - retaining last known distance: ${lastValidDist}m")
                    lastValidDist
                }
                else -> 0
            }

            val gatt = BikeGattManager.instance
            val userPrefs = AppPreferences.getInstance(this).userPreferences.value
            val bikeMac = userPrefs.lastBikeMac
            if (gatt != null && !gatt.isConnected && bikeMac.isNotBlank()) {
                LogStore.logEvent("Maps Nav Active: Bike not connected, initiating direct connect to $bikeMac")
                gatt.connect(bikeMac, isDirect = true)
            }

            val maneuverIcon = if (isTrueArrival) 43 else icon

            // 6. Deduplicate identical updates to prevent flooding the BLE queue
            val joinedTexts = texts.joinToString(" | ")
            val dedupeKey = "$joinedTexts#$finalMeters#$maneuverIcon"
            if (dedupeKey == lastNavKey && gatt?.isConnected == true) {
                return
            }
            if (gatt?.isConnected == true) {
                lastNavKey = dedupeKey
            }

            // 7. Unit conversion (Metric vs Imperial)
            val (finalDist, unit) = if (userPrefs.speedUnit == SpeedUnit.MPH) {
                val feet = Math.round(finalMeters / 0.3048).toInt()
                Pair(feet.coerceAtLeast(0), 3) // 3 = ft
            } else {
                Pair(finalMeters.coerceAtLeast(0), 1) // 1 = m
            }
            lastValidUnit = unit

            // Mode 0: navigating on cluster (Z900 TFT uses mode 0 with icon 43 for arrived destination)
            val mode = 0
            val distToSend = if (isTrueArrival) 0 else finalDist
            LogStore.logEvent("TFT Nav Dispatch: mode=$mode, icon=$maneuverIcon, dist=$distToSend (unit=$unit), isTrueArrival=$isTrueArrival, text='$instruction'")

            val newCachedNav = CachedNav(mode, maneuverIcon, distToSend, unit)
            cachedNav = newCachedNav
            persistCachedNavToDisk(this, newCachedNav)
            TelemetryEngine.getInstance(this).updateNavigationState(
                isActive = true,
                instruction = if (isTrueArrival && instruction.isBlank()) "Destination Arrived" else instruction,
                distanceMeters = if (isTrueArrival) 0 else finalMeters,
                iconId = maneuverIcon
            )

            if (gatt == null) {
                LogStore.logEvent("Nav Update cached for connect: BikeGattManager is null (bike not connected yet)")
            } else if (gatt.isPhoneCallOngoing()) {
                // Do not overwrite the TFT call screen. The cached turn is resent when the call ends.
                LogStore.logEvent("Nav Update cached during an active call: will resend after the call")
            } else {
                gatt.sendNavigationData(mode, maneuverIcon, distToSend, unit, instruction = instruction)
            }
        } catch (e: Throwable) {
            LogStore.logError("NotifListener", "handleMapsNotification error: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val sbnNotNull = sbn ?: return
        val pkg = sbnNotNull.packageName ?: return
        val notifKey = sbnNotNull.key ?: "${pkg}|${sbnNotNull.id}"

        for (cat in listOf(TYPE_CALL, TYPE_MAIL)) {
            val set = activeKeys[cat]
            if (set != null && set.remove(notifKey)) {
                if (set.isEmpty()) {
                    if (cat == TYPE_CALL && (BikeGattManager.instance?.isSystemCallOngoing() == true || isCallInProgress(this))) {
                        LogStore.logEvent("Call notification removed ($pkg) while call still ongoing in OS; retaining TFT call state")
                        continue
                    }
                    val label = if (cat == TYPE_CALL) "Call" else "Message/SMS"
                    LogStore.logEvent("TFT $label alert cleared ($pkg)")
                    BikeGattManager.instance?.sendNotification(cat, STATUS_REMOVED)

                    // If a phone call just dropped/ended, BikeGattManager automatically restores navigation.
                    // For external maps, also trigger a rescan of active notifications to get the latest turn packet.
                    if (cat == TYPE_CALL && !com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
                        try {
                            activeNotifications?.firstOrNull { isMapsPackage(it.packageName) && isNavigationNotification(it) }?.let {
                                handleMapsNotification(it)
                            }
                        } catch (e: Exception) {
                            LogStore.logError("NotifListener", "Post-call activeNotifications rescan failed: ${e.message}", e)
                        }
                    }
                }
            }
        }

        if (isMapsPackage(pkg)) {
            checkNavAppConflict()
            val isCallActive = activeKeys[TYPE_CALL]?.isNotEmpty() == true || isCallInProgress(this)
            if (isCallActive) {
                LogStore.logEvent("Maps notification removed while phone call is active - retaining cluster navigation")
                return
            }
            if (com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
                LogStore.logEvent("Maps notification removed while Ola navigation is active - retaining cluster navigation")
                return
            }

            val hasOtherNav = try {
                activeNotifications?.any {
                    isMapsPackage(it.packageName) && isNavigationNotification(it) && it.id != sbnNotNull.id
                } == true
            } catch (e: Exception) {
                false
            }
            if (hasOtherNav) {
                LogStore.logEvent("Maps notification removed but another navigation notification exists - retaining")
                return
            }

            scheduleDelayedClearNavigation(this, "Navigation notification (id=${sbnNotNull.id}) removed")
        }
    }
}
