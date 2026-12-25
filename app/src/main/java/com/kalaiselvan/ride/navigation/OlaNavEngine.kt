package com.kalaiselvan.ride.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import com.kalaiselvan.ride.audio.AudioAlertManager
import com.kalaiselvan.ride.bluetooth.BikeForegroundService
import com.kalaiselvan.ride.bluetooth.BikeGattManager
import com.kalaiselvan.ride.logs.LogStore
import com.kalaiselvan.ride.preferences.AppPreferences
import com.kalaiselvan.ride.preferences.SpeedUnit
import com.kalaiselvan.ride.telemetry.TelemetryEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Native Turn-by-Turn Navigation Engine for Ola Maps.
 * Executes 1 Hz local GPS polyline snapping, distance countdowns, off-route detection,
 * and direct streaming to bike TFT via Frame 0x14 without repeated cloud API calls.
 */
object OlaNavEngine {

    private val engineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var rerouteJob: Job? = null

    // State Flows for UI and Telemetry synchronization
    private val _isNavigating = MutableStateFlow(false)
    val isNavigating: StateFlow<Boolean> = _isNavigating.asStateFlow()

    private val _isWrongRoute = MutableStateFlow(false)
    val isWrongRoute: StateFlow<Boolean> = _isWrongRoute.asStateFlow()

    private val _currentRoute = MutableStateFlow<OlaRoute?>(null)
    val currentRoute: StateFlow<OlaRoute?> = _currentRoute.asStateFlow()

    // Preview & Search State preserved across tab navigation
    private val _previewRoute = MutableStateFlow<OlaRoute?>(null)
    val previewRoute: StateFlow<OlaRoute?> = _previewRoute.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _predictions = MutableStateFlow<List<OlaPrediction>>(emptyList())
    val predictions: StateFlow<List<OlaPrediction>> = _predictions.asStateFlow()

    private val _isCalculatingRoute = MutableStateFlow(false)
    val isCalculatingRoute: StateFlow<Boolean> = _isCalculatingRoute.asStateFlow()

    // Pending shared destination to plan/navigate to
    private val _pendingSharedLocation = MutableStateFlow<ResolvedLocation?>(null)
    val pendingSharedLocation: StateFlow<ResolvedLocation?> = _pendingSharedLocation.asStateFlow()

    // Request UI navigation to MAP tab
    private val _navigateToMapTabTrigger = MutableStateFlow<Long>(0L)
    val navigateToMapTabTrigger: StateFlow<Long> = _navigateToMapTabTrigger.asStateFlow()

    fun triggerNavigateToMap() {
        _navigateToMapTabTrigger.value = System.currentTimeMillis()
    }

    internal fun setDebugCurveAlert(alert: ActiveCurveAlert?) {
        _activeCurveAlert.value = alert
        if (alert != null) {
            engineScope.launch {
                delay(2000L)
                if (_activeCurveAlert.value == alert) {
                    _activeCurveAlert.value = null
                }
            }
        }
    }

    fun setPendingSharedLocation(loc: ResolvedLocation?) {
        _pendingSharedLocation.value = loc
        if (loc != null) {
            triggerNavigateToMap()
        }
    }

    // Full-Screen Map Mode
    private val _isFullScreenMap = MutableStateFlow(false)
    val isFullScreenMap: StateFlow<Boolean> = _isFullScreenMap.asStateFlow()

    // Road Speed Limit & Live GPS Speed (cached per route, 0 extra calls while riding)
    private val _currentSpeedLimitKmh = MutableStateFlow<Int?>(null)
    val currentSpeedLimitKmh: StateFlow<Int?> = _currentSpeedLimitKmh.asStateFlow()

    private val _currentGpsSpeedKmh = MutableStateFlow(0f)
    val currentGpsSpeedKmh: StateFlow<Float> = _currentGpsSpeedKmh.asStateFlow()

    @Volatile
    private var cachedRouteSpeedLimits: List<Pair<Double, Int>> = emptyList()

    @Volatile
    private var cachedSpeedLimitWindowEndMeters: Double = -1.0

    @Volatile
    private var isFetchingSpeedLimits: Boolean = false

    fun setFullScreenMap(fullScreen: Boolean) {
        _isFullScreenMap.value = fullScreen
    }

    // Candidate Routes (when alternatives are available)
    private val _candidateRoutes = MutableStateFlow<List<OlaRoute>>(emptyList())
    val candidateRoutes: StateFlow<List<OlaRoute>> = _candidateRoutes.asStateFlow()

    private val _selectedRouteIndex = MutableStateFlow(0)
    val selectedRouteIndex: StateFlow<Int> = _selectedRouteIndex.asStateFlow()

    fun setCandidateRoutes(routes: List<OlaRoute>, selectedIndex: Int = 0) {
        _candidateRoutes.value = routes
        val validIndex = selectedIndex.coerceIn(0, maxOf(0, routes.size - 1))
        _selectedRouteIndex.value = validIndex
        _previewRoute.value = routes.getOrNull(validIndex)
    }

    fun selectRouteIndex(index: Int) {
        if (index in _candidateRoutes.value.indices) {
            _selectedRouteIndex.value = index
            _previewRoute.value = _candidateRoutes.value[index]
        }
    }

    fun setPreviewRoute(route: OlaRoute?) {
        _previewRoute.value = route
        _candidateRoutes.value = if (route != null) listOf(route) else emptyList()
        _selectedRouteIndex.value = 0
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setPredictions(list: List<OlaPrediction>) {
        _predictions.value = list
    }

    fun setCalculatingRoute(calculating: Boolean) {
        _isCalculatingRoute.value = calculating
    }

    fun clearSearchAndPreview() {
        _candidateRoutes.value = emptyList()
        _selectedRouteIndex.value = 0
        _previewRoute.value = null
        _searchQuery.value = ""
        _predictions.value = emptyList()
        _isCalculatingRoute.value = false
    }

    private val _currentStepIndex = MutableStateFlow(0)
    val currentStepIndex: StateFlow<Int> = _currentStepIndex.asStateFlow()

    private val _distanceToNextTurn = MutableStateFlow(0)
    val distanceToNextTurn: StateFlow<Int> = _distanceToNextTurn.asStateFlow()

    private val _currentInstruction = MutableStateFlow("")
    val currentInstruction: StateFlow<String> = _currentInstruction.asStateFlow()

    private val _currentBikeIcon = MutableStateFlow(0)
    val currentBikeIcon: StateFlow<Int> = _currentBikeIcon.asStateFlow()

    private val _totalRemainingDistanceMeters = MutableStateFlow(0)
    val totalRemainingDistanceMeters: StateFlow<Int> = _totalRemainingDistanceMeters.asStateFlow()

    private val _isRerouting = MutableStateFlow(false)
    val isRerouting: StateFlow<Boolean> = _isRerouting.asStateFlow()

    private val _lastLocation = MutableStateFlow<Location?>(null)
    val lastLocation: StateFlow<Location?> = _lastLocation.asStateFlow()

    // Display-optimized rider location (map-matched to active lane while on route corridor)
    private val _displayLocation = MutableStateFlow<Location?>(null)
    val displayLocation: StateFlow<Location?> = _displayLocation.asStateFlow()

    private val _hasStartedMoving = MutableStateFlow(false)
    val hasStartedMoving: StateFlow<Boolean> = _hasStartedMoving.asStateFlow()

    private val _stepTotalDistanceMeters = MutableStateFlow(0)
    val stepTotalDistanceMeters: StateFlow<Int> = _stepTotalDistanceMeters.asStateFlow()

    private val _activeCurveAlert = MutableStateFlow<ActiveCurveAlert?>(null)
    val activeCurveAlert: StateFlow<ActiveCurveAlert?> = _activeCurveAlert.asStateFlow()

    private var storedAppContext: Context? = null
    private var locationManager: LocationManager? = null
    private var navWakeLock: android.os.PowerManager.WakeLock? = null
    private var lastNavWakeLockRenewMs: Long = 0L
    private var activeApiKey: String = ""
    private var offRouteCount = 0
    private var oppositeDirectionCount = 0
    private var lastSmoothedDist = -1
    private var lastProcessedStepIndex = -1
    private var lastTftSendTime = 0L
    private var lastSentIcon = -1
    private var lastSentDist = -1
    private var navStartLocation: OlaLatLng? = null
    private var prevDisplacementLocation: Location? = null
    private var lastTravelBearing: Float? = null
    private var lastTravelBearingTimeMs: Long = 0L
    private var routeCumDistances: DoubleArray = DoubleArray(0)
    private var stepPolyIndices: IntArray = IntArray(0)
    private var routeCurves: List<CurveSegment> = emptyList()
    private val curveStates = HashMap<Int, CurveAlertState>()
    private var lastRiderDistMeters: Double = 0.0
    private var lastRiderDistTimeMs: Long = 0L
    private var lastAnnouncedStepIndex: Int = -1
    private var announcedFarCue: Boolean = false
    private var announcedNearCue: Boolean = false
    private var announcedArrival: Boolean = false

    data class TftNavSnapshot(
        val mode: Int,
        val icon: Int,
        val distanceMeters: Int,
        val unit: Int,
        val instruction: String
    )
    @Volatile
    private var latestTftSnapshot: TftNavSnapshot? = null

    private var celebrationJob: Job? = null
    private val _isRouteCelebrationActive = MutableStateFlow(false)
    val isRouteCelebrationActive: StateFlow<Boolean> = _isRouteCelebrationActive.asStateFlow()
    private val _isRouteCelebrationFlashing = MutableStateFlow(false)
    val isRouteCelebrationFlashing: StateFlow<Boolean> = _isRouteCelebrationFlashing.asStateFlow()

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            // Discard coarse / low-accuracy fixes (> 40m) to prevent lane jumping
            if (location.hasAccuracy() && location.accuracy > 40.0f) {
                return
            }
            val nowMs = System.currentTimeMillis()
            val prev = prevDisplacementLocation
            if (prev != null) {
                val movedMeters = prev.distanceTo(location)
                if (movedMeters >= 5.0f) {
                    val dispBearing = (prev.bearingTo(location) + 360f) % 360f
                    lastTravelBearing = if (location.hasBearing() && (!location.hasSpeed() || location.speed >= 1.2f)) {
                        location.bearing
                    } else {
                        dispBearing
                    }
                    lastTravelBearingTimeMs = nowMs
                    prevDisplacementLocation = Location(location)
                }
            } else {
                prevDisplacementLocation = Location(location)
            }
            if (location.hasBearing() && (!location.hasSpeed() || location.speed >= 1.5f)) {
                lastTravelBearing = location.bearing
                lastTravelBearingTimeMs = nowMs
            }

            _lastLocation.value = location
            if (!_isNavigating.value) {
                _displayLocation.value = location
            }
            storedAppContext?.let { ctx ->
                TelemetryEngine.getInstance(ctx).processRideLocation(location)
            }
            if (_isNavigating.value) {
                processLocationUpdate(location)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {
            LogStore.logEvent("Location provider enabled: $provider")
        }
        override fun onProviderDisabled(provider: String) {
            LogStore.logEvent("Location provider disabled: $provider")
        }
    }

    /**
     * Checks if device GPS location service is enabled.
     */
    fun isLocationServiceEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        val hasFused = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            lm.allProviders.contains(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
        } else {
            false
        }
        return hasFused ||
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    /**
     * Obtains a fresh, high-accuracy GPS origin fix for route planning.
     * Rejects stale cached fixes (e.g. from hours ago at Point A) and rejects
     * coarse cell-tower fixes to ensure routes originate from the exact service road
     * or lane rather than parallel highways.
     */
    @SuppressLint("MissingPermission")
    suspend fun getAccurateOriginLocation(context: Context): Location? {
        val appContext = context.applicationContext
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        if (!hasLocationPermission(appContext) || !isLocationServiceEnabled(appContext)) return null

        // 1. Check if our active last fix is fresh (< 20s) and high accuracy (<= 35m)
        val candidate = _lastLocation.value ?: try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        } catch (_: Exception) { null }

        val now = System.currentTimeMillis()
        if (candidate != null &&
            (now - candidate.time < 20_000L) &&
            candidate.hasAccuracy() && candidate.accuracy <= 35.0f
        ) {
            return candidate
        }

        // 2. If no fresh high-accuracy fix exists (e.g. user just traveled to Point B),
        // actively wait up to 4.0 seconds for an accurate GPS fix.
        return withTimeoutOrNull(4000L) {
            suspendCancellableCoroutine { continuation ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(loc: Location) {
                        if (loc.hasAccuracy() && loc.accuracy <= 35.0f) {
                            _lastLocation.value = loc
                            try { lm.removeUpdates(this) } catch (_: Exception) {}
                            if (continuation.isActive) {
                                continuation.resume(loc)
                            }
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }

                try {
                    if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                        lm.requestLocationUpdates(
                            LocationManager.GPS_PROVIDER,
                            500L,
                            0f,
                            listener,
                            Looper.getMainLooper()
                        )
                    } else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                        lm.requestLocationUpdates(
                            LocationManager.NETWORK_PROVIDER,
                            1000L,
                            0f,
                            listener,
                            Looper.getMainLooper()
                        )
                    } else {
                        if (continuation.isActive) continuation.resume(null)
                        return@suspendCancellableCoroutine
                    }
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resume(null)
                    return@suspendCancellableCoroutine
                }

                continuation.invokeOnCancellation {
                    try { lm.removeUpdates(listener) } catch (_: Exception) {}
                }
            }
        } ?: _lastLocation.value ?: try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        } catch (_: Exception) { null }
    }

    @SuppressLint("MissingPermission")
    private fun registerSingleBestProvider(
        lm: LocationManager,
        appContext: Context,
        allowNetworkFallback: Boolean
    ): Boolean {
        try { lm.removeUpdates(locationListener) } catch (_: Exception) {}

        // Stick to pure satellite GNSS (GPS_PROVIDER) first so cellular/Wi-Fi fusion never pulls
        // turn-by-turn navigation onto parallel roads; fall back to FUSED_PROVIDER only if GPS is unavailable.
        if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                1000L,
                0.0f,
                locationListener,
                Looper.getMainLooper()
            )
            return true
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            lm.allProviders.contains(LocationManager.FUSED_PROVIDER) &&
            lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
        ) {
            try {
                val req = android.location.LocationRequest.Builder(1000L)
                    .setQuality(android.location.LocationRequest.QUALITY_HIGH_ACCURACY)
                    .setMinUpdateIntervalMillis(500L)
                    .setMinUpdateDistanceMeters(0.0f)
                    .build()
                lm.requestLocationUpdates(
                    LocationManager.FUSED_PROVIDER,
                    req,
                    appContext.mainExecutor,
                    locationListener
                )
                return true
            } catch (_: Exception) {}
        }
        if (allowNetworkFallback && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            lm.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER,
                2000L,
                2.0f,
                locationListener,
                Looper.getMainLooper()
            )
            return true
        }
        return false
    }

    /**
     * Starts listening for device GPS location updates so the map has live rider coordinates
     * even before navigation is started. Uses a single best provider (FUSED_PROVIDER on API 31+
     * else GPS_PROVIDER, fallback NETWORK_PROVIDER) to eliminate dual-provider lane jumping.
     */
    @SuppressLint("MissingPermission")
    fun startLocationUpdates(context: Context) {
        if (!hasLocationPermission(context)) return
        val appContext = context.applicationContext
        storedAppContext = appContext
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm

        try {
            val existing = _lastLocation.value
            val bestLast = getBestRecentLastKnownLocation(lm)
            if (bestLast != null && (existing == null || bestLast.time > existing.time)) {
                _lastLocation.value = bestLast
                if (!_isNavigating.value) {
                    _displayLocation.value = bestLast
                }
            }

            registerSingleBestProvider(lm, appContext, allowNetworkFallback = true)
        } catch (e: Exception) {
            LogStore.logEvent("Failed to start preview location updates: ${e.message}")
        }
    }

    private fun getBestRecentLastKnownLocation(lm: LocationManager): Location? {
        val candidates = mutableListOf<Location>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            lm.allProviders.contains(LocationManager.FUSED_PROVIDER)
        ) {
            try { lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER)?.let { candidates.add(it) } } catch (_: Exception) {}
        }
        try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { candidates.add(it) } } catch (_: Exception) {}
        if (candidates.isEmpty()) {
            try { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)?.let { candidates.add(it) } } catch (_: Exception) {}
        }
        return candidates
            .filter { !it.hasAccuracy() || it.accuracy <= 65.0f }
            .maxByOrNull { it.time }
    }

    /**
     * Stops location updates if not actively navigating.
     */
    fun stopLocationUpdatesIfNotNavigating() {
        if (!_isNavigating.value) {
            try {
                locationManager?.removeUpdates(locationListener)
            } catch (_: Exception) {}
        }
    }

    /**
     * Manually updates last known location only if newer than our current active fix.
     */
    fun updateLocationManually(location: Location) {
        val current = _lastLocation.value
        if (current == null || location.time >= current.time) {
            _lastLocation.value = location
            if (!_isNavigating.value) {
                _displayLocation.value = location
            }
        }
    }

    /**
     * Starts native turn-by-turn navigation session with the given OlaRoute.
     */
    @SuppressLint("MissingPermission")
    fun startNavigation(
        context: Context,
        route: OlaRoute,
        apiKey: String
    ): Boolean {
        if (!hasLocationPermission(context)) {
            LogStore.logEvent("Cannot start Ola Navigation: Location permission not granted")
            return false
        }

        activeApiKey = apiKey
        storedAppContext = context.applicationContext
        val startPrefs = AppPreferences.getInstance(context).userPreferences.value
        if (startPrefs.navigationVoiceEnabled || startPrefs.curveAlertUseTts) {
            AudioAlertManager.warmUpIfIdle()
        }
        _currentRoute.value = route
        prepareRouteGeometry(route)
        _currentStepIndex.value = 0
        _isNavigating.value = true
        AudioAlertManager.warmUpTts(context)
        cachedRouteSpeedLimits = emptyList()
        cachedSpeedLimitWindowEndMeters = -1.0
        _currentSpeedLimitKmh.value = null
        refreshSpeedLimitsWindow(route, 0.0)
        _hasStartedMoving.value = false
        hasArrivedLatched = false
        _isRerouting.value = false
        _isWrongRoute.value = false
        offRouteCount = 0
        oppositeDirectionCount = 0
        lastSmoothedDist = -1
        lastProcessedStepIndex = -1
        lastTftSendTime = 0L
        lastSentIcon = -1
        lastSentDist = -1
        navStartLocation = null
        prevDisplacementLocation = null
        lastTravelBearing = null
        lastTravelBearingTimeMs = 0L

        val firstTarget = if (route.steps.size > 1) route.steps[1] else route.steps.firstOrNull()
        val initialStepDist = if (route.steps.size > 1) route.steps[0].distanceMeters else (firstTarget?.distanceMeters ?: 0)
        if (firstTarget != null) {
            _currentInstruction.value = firstTarget.instruction
            _currentBikeIcon.value = firstTarget.bikeIcon
            _distanceToNextTurn.value = initialStepDist
            _stepTotalDistanceMeters.value = initialStepDist.coerceAtLeast(1)
        } else {
            _stepTotalDistanceMeters.value = 1
        }
        _totalRemainingDistanceMeters.value = route.totalDistanceMeters

        TelemetryEngine.getInstance(context).updateNavigationState(
            isActive = true,
            instruction = _currentInstruction.value,
            distanceMeters = _distanceToNextTurn.value,
            iconId = _currentBikeIcon.value
        )

        // Ensure foreground service is running and promoted to LOCATION FGS type before screen locks
        BikeForegroundService.start(context)
        BikeForegroundService.promoteLocationTypeIfEligible(context)

        // Immediately push initial navigation frame to the bike TFT so display activates without waiting for GPS fix
        if (firstTarget != null) {
            val (initTftDist, initTftUnit) = toTftDistanceAndUnit(_distanceToNextTurn.value)
            latestTftSnapshot = TftNavSnapshot(
                mode = 0,
                icon = _currentBikeIcon.value,
                distanceMeters = initTftDist,
                unit = initTftUnit,
                instruction = _currentInstruction.value
            )
            dispatchTftFrame(
                mode = 0,
                icon = _currentBikeIcon.value,
                distanceMeters = _distanceToNextTurn.value,
                instruction = _currentInstruction.value
            )
        } else {
            latestTftSnapshot = null
        }

        val appContext = context.applicationContext

        // Acquire dedicated navigation WakeLock so CPU does not sleep when phone is locked
        renewNavWakeLock(appContext)

        // Register GPS listener on ApplicationContext cleanly (remove preview listener first so NETWORK_PROVIDER never leaks in)
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        locationManager = lm

        try {
            if (lm != null) {
                registerSingleBestProvider(lm, appContext, allowNetworkFallback = false)
            }

            // Initialize location only if recent (<= 20s) and accurate; never feed stale cached fixes into nav logic
            val recentKnown = lm?.let { getBestRecentLastKnownLocation(it) }
                ?: _lastLocation.value
            val nowMs = System.currentTimeMillis()
            if (recentKnown != null && (nowMs - recentKnown.time <= 20_000L) && (!recentKnown.hasAccuracy() || recentKnown.accuracy <= 40.0f)) {
                _lastLocation.value = recentKnown
                _displayLocation.value = recentKnown
                navStartLocation = OlaLatLng(recentKnown.latitude, recentKnown.longitude)
                processLocationUpdate(recentKnown)
            }
        } catch (e: Exception) {
            LogStore.logEvent("Failed to register location updates: ${e.message}")
        }

        LogStore.logEvent("Ola Navigation Started to: ${route.destinationName} (${route.totalDistanceMeters / 1000f} km)")
        return true
    }

    fun renewNavWakeLock(context: Context? = storedAppContext) {
        if (!_isNavigating.value) return
        val appContext = context?.applicationContext ?: return
        try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            if (navWakeLock == null) {
                navWakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "MyRide:OlaNavWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (navWakeLock?.isHeld != true || (nowElapsed - lastNavWakeLockRenewMs) >= 10 * 60 * 1000L) {
                navWakeLock?.acquire(30 * 60 * 1000L) // Refresh 30-minute safety timeout continuously on long rides
                lastNavWakeLockRenewMs = nowElapsed
            }
        } catch (e: Exception) {
            LogStore.logEvent("OlaNav: WakeLock acquire failed: ${e.message}")
        }
    }

    /**
     * Re-binds the active navigation location listener (e.g. after BikeForegroundService
     * promotes to FOREGROUND_SERVICE_TYPE_LOCATION).
     */
    @SuppressLint("MissingPermission")
    fun refreshLocationUpdates(context: Context) {
        if (!_isNavigating.value || !hasLocationPermission(context)) return
        val appContext = context.applicationContext
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        try {
            registerSingleBestProvider(lm, appContext, allowNetworkFallback = false)
        } catch (e: Exception) {
            LogStore.logEvent("OlaNav: Failed to refresh location updates: ${e.message}")
        }
    }

    /**
     * Stops active navigation, clears bike TFT screen, and unregisters GPS listener.
     */
    fun stopNavigation(context: Context) {
        _isNavigating.value = false
        _hasStartedMoving.value = false
        hasArrivedLatched = false
        _isRerouting.value = false
        _isWrongRoute.value = false
        cachedRouteSpeedLimits = emptyList()
        cachedSpeedLimitWindowEndMeters = -1.0
        _currentSpeedLimitKmh.value = null
        _currentGpsSpeedKmh.value = 0f
        latestTftSnapshot = null
        lastNavWakeLockRenewMs = 0L
        navStartLocation = null
        routeCumDistances = DoubleArray(0)
        stepPolyIndices = IntArray(0)
        routeCurves = emptyList()
        curveStates.clear()
        lastRiderDistMeters = 0.0
        lastRiderDistTimeMs = 0L
        lastAnnouncedStepIndex = -1
        announcedFarCue = false
        announcedNearCue = false
        announcedArrival = false
        _activeCurveAlert.value = null
        _displayLocation.value = _lastLocation.value
        celebrationJob?.cancel()
        celebrationJob = null
        _isRouteCelebrationActive.value = false
        _isRouteCelebrationFlashing.value = false
        rerouteJob?.cancel()
        rerouteJob = null

        try {
            if (navWakeLock?.isHeld == true) {
                navWakeLock?.release()
            }
        } catch (_: Exception) {}

        try {
            if (!isMapScreenVisible) {
                locationManager?.removeUpdates(locationListener)
            }
        } catch (_: Exception) {}

        hasArrivedLatched = false
        _currentRoute.value = null
        _previewRoute.value = null
        AudioAlertManager.shutdownTts()

        // Send Frame 0x14 Mode 3 (Nav Clear) to bike TFT
        BikeGattManager.instance?.sendNavigationData(3, 0xFF, 0, 0x0F)
        val engine = TelemetryEngine.getInstance(context)
        engine.updateNavigationState(
            isActive = false,
            instruction = "",
            distanceMeters = 0,
            iconId = 0
        )

        if (!engine.state.value.isBtConnected && !engine.isActivelyReconnecting() && !engine.isSlowRecoveryArmed()) {
            BikeForegroundService.stop(context)
        } else if (engine.state.value.isBtConnected) {
            BikeForegroundService.updateNotification(context, "Connected to Bike")
        }

        LogStore.logEvent("Ola Navigation Stopped & Bike TFT cleared")
    }

    /**
     * Core 1 Hz location processing loop:
     * - Direction/bearing awareness: detects reverse travel and triggers reroute.
     * - Jitter filtering: suppresses erratic dual-provider distance jumps.
     * - Latency dead-reckoning & heading-based early advance: eliminates the 30m turn apex lag.
     */
    private fun processLocationUpdate(location: Location) {
        val route = _currentRoute.value ?: return
        val steps = route.steps
        if (steps.isEmpty()) return

        _currentGpsSpeedKmh.value = if (location.hasSpeed()) (location.speed * 3.6f).coerceAtLeast(0f) else 0f

        // Periodic WakeLock renewal while navigating actively
        renewNavWakeLock()

        // If rider steers onto any alternative candidate route already loaded, seamlessly switch active guidance!
        val candidates = _candidateRoutes.value
        if (candidates.size > 1 && !_isRerouting.value && celebrationJob?.isActive != true) {
            val currentIdx = _selectedRouteIndex.value
            for (idx in candidates.indices) {
                if (idx == currentIdx) continue
                val altRoute = candidates[idx]
                val distToAlt = computeDistanceToPolyline(location, altRoute.polyline)
                if (distToAlt <= 25.0) {
                    val currentDist = computeDistanceToPolyline(location, route.polyline)
                    if (currentDist > 30.0 || (currentDist - distToAlt) >= 15.0) {
                        val (closestStep, stepIdx) = findClosestForwardStep(location, altRoute)
                        if (closestStep != null) {
                            LogStore.logEvent("OlaNav: Rider took Alternative $idx ('${altRoute.summary}') -> Auto-switching active route!")
                            _currentRoute.value = altRoute
                            prepareRouteGeometry(altRoute)
                            refreshSpeedLimitsWindow(altRoute, 0.0)
                            _selectedRouteIndex.value = idx
                            _currentStepIndex.value = stepIdx
                            val tgtIdx = if (altRoute.steps.size > 1) (stepIdx + 1).coerceAtMost(altRoute.steps.size - 1) else 0
                            _stepTotalDistanceMeters.value = altRoute.steps[stepIdx].distanceMeters.coerceAtLeast(1)
                            lastSmoothedDist = -1
                            offRouteCount = 0
                            oppositeDirectionCount = 0
                            _isWrongRoute.value = false

                            triggerRoutePickedCelebration(
                                icon = altRoute.steps[tgtIdx].bikeIcon,
                                distance = closestStep.distanceMeters,
                                instruction = altRoute.steps[tgtIdx].instruction
                            )
                            return
                        }
                    }
                }
            }
        }

        if (routeCumDistances.size != route.polyline.size) {
            prepareRouteGeometry(route)
        }

        // Capture origin and track genuine rider departure (prevents false turn-imminent / progress jumps while stationary)
        if (navStartLocation == null) {
            navStartLocation = OlaLatLng(location.latitude, location.longitude)
        }
        val movedFromOrigin = navStartLocation?.let { startPt ->
            haversineMeters(startPt.latitude, startPt.longitude, location.latitude, location.longitude)
        } ?: 0.0
        val speedMps = if (location.hasSpeed()) location.speed else 0.0f
        if (!_hasStartedMoving.value && (speedMps >= 1.2f || movedFromOrigin >= 12.0 || _currentStepIndex.value > 0)) {
            _hasStartedMoving.value = true
        }
        val journeyStarted = _hasStartedMoving.value

        // Project onto route polyline for lane snapping, matched bearing, and accurate remaining distance
        val projection = projectOntoPolyline(
            lat = location.latitude,
            lng = location.longitude,
            polyline = route.polyline,
            cumDistances = routeCumDistances
        )

        var stepIndex = _currentStepIndex.value
        var targetIndex = if (steps.size > 1) (stepIndex + 1).coerceAtMost(steps.size - 1) else 0
        var targetStep = steps[targetIndex]
        var effectiveSegmentIndex = stepIndex

        // 1. Calculate distance from current rider position to the target maneuver point
        val distResults = FloatArray(1)
        Location.distanceBetween(
            location.latitude,
            location.longitude,
            targetStep.location.latitude,
            targetStep.location.longitude,
            distResults
        )
        var rawDistMeters = distResults[0].toInt()

        // 2. Travel Heading / Opposite-Direction Detection against matched route tangent (not just target vertex)
        val activeTravelBearing: Float? = when {
            location.hasBearing() && (!location.hasSpeed() || location.speed >= 1.4f) -> location.bearing
            lastTravelBearing != null && (System.currentTimeMillis() - lastTravelBearingTimeMs) <= 8000L && speedMps >= 1.2f -> lastTravelBearing
            else -> null
        }

        var isTravellingOpposite = false
        if (activeTravelBearing != null && (speedMps >= 1.4f || movedFromOrigin >= 15.0)) {
            val referenceBearing = if (route.polyline.size >= 2 && projection.perpDistMeters <= 50.0) {
                projection.segmentBearing
            } else {
                bearingDegrees(location.latitude, location.longitude, targetStep.location.latitude, targetStep.location.longitude)
            }
            val bearingDiff = angularDifferenceDegrees(activeTravelBearing, referenceBearing)
            if (bearingDiff > 110f) {
                isTravellingOpposite = true
                oppositeDirectionCount++
                if (oppositeDirectionCount >= 3 && !_isRerouting.value) {
                    LogStore.logEvent("OlaNav: Opposite direction detected (${bearingDiff.toInt()}° vs route) for 3 fixes -> Auto-rerouting...")
                    triggerReroute(location, route.destinationLatLng, route.destinationName)
                }
            } else {
                oppositeDirectionCount = 0
            }
        } else if (speedMps < 0.8f) {
            // Do not decay or false-trigger opposite count while stationary
            isTravellingOpposite = false
        }

        // 3. GPS 1 Hz Latency Dead-Reckoning Compensation
        val latencyOffset = (speedMps * 0.9f).toInt()
        val compensatedDist = (rawDistMeters - latencyOffset).coerceAtLeast(0)

        // 4. Destination Arrival Detection (checked directly against final destination & route end)
        val distToDestMeters = haversineMeters(
            location.latitude,
            location.longitude,
            route.destinationLatLng.latitude,
            route.destinationLatLng.longitude
        )
        val isFinalSegment = effectiveSegmentIndex >= steps.size - 2
        val arrivedNow = journeyStarted && (
            distToDestMeters <= 28.0 ||
            ((targetStep.bikeIcon == 43 && isFinalSegment || isFinalSegment) && rawDistMeters <= 24)
        )
        if (arrivedNow) {
            hasArrivedLatched = true
        }
        val isDestinationArrived = hasArrivedLatched || arrivedNow

        // 5. Maneuver Step Advancement (distance/heading OR crossing turn vertex along route polyline)
        if (!isDestinationArrived && journeyStarted && !isTravellingOpposite) {
            val canAdvanceByDistance = compensatedDist <= 18 || rawDistMeters <= 22
            var canAdvanceByHeading = false
            var advancedToSegment: Int? = null

            // Heading-based early advance: within 38m of turn and already heading along next leg
            if (rawDistMeters <= 38 && (targetIndex + 1) < steps.size && activeTravelBearing != null) {
                val bearingToNext = bearingDegrees(
                    targetStep.location.latitude,
                    targetStep.location.longitude,
                    steps[targetIndex + 1].location.latitude,
                    steps[targetIndex + 1].location.longitude
                )
                if (angularDifferenceDegrees(activeTravelBearing, bearingToNext) < 48f) {
                    canAdvanceByHeading = true
                }
            }

            // Polyline pass-through advance: if rider crossed past the target step's polyline vertex along the route
            if (route.polyline.size >= 2 && projection.perpDistMeters <= 35.0 && stepPolyIndices.size == steps.size) {
                val targetPolyIdx = stepPolyIndices[targetIndex]
                if (projection.segmentIndex > targetPolyIdx) {
                    var matchedStepIdx = effectiveSegmentIndex
                    for (s in targetIndex until steps.size - 1) {
                        if (projection.segmentIndex >= stepPolyIndices[s]) {
                            matchedStepIdx = s
                        } else {
                            break
                        }
                    }
                    if (matchedStepIdx > effectiveSegmentIndex) {
                        advancedToSegment = matchedStepIdx
                    }
                }
            }

            val nextSegment = advancedToSegment ?: if (canAdvanceByDistance || canAdvanceByHeading) {
                (effectiveSegmentIndex + 1).coerceAtMost(steps.size - 1)
            } else {
                effectiveSegmentIndex
            }

            if (nextSegment > effectiveSegmentIndex && nextSegment < steps.size) {
                _currentStepIndex.value = nextSegment
                effectiveSegmentIndex = nextSegment
                targetIndex = (effectiveSegmentIndex + 1).coerceAtMost(steps.size - 1)
                targetStep = steps[targetIndex]
                lastSmoothedDist = -1

                Location.distanceBetween(
                    location.latitude,
                    location.longitude,
                    targetStep.location.latitude,
                    targetStep.location.longitude,
                    distResults
                )
                rawDistMeters = distResults[0].toInt()
                val stepLen = steps[effectiveSegmentIndex].distanceMeters
                _stepTotalDistanceMeters.value = maxOf(stepLen, rawDistMeters, 1)
                LogStore.logEvent("OlaNav: Step advanced to segment $effectiveSegmentIndex (Next maneuver: ${targetStep.instruction})")
            }
        }

        // Keep step denominator at least as large as initial step distance so progress moves monotonically from 0%
        if (effectiveSegmentIndex == 0 && _stepTotalDistanceMeters.value <= 1) {
            _stepTotalDistanceMeters.value = maxOf(steps[0].distanceMeters, rawDistMeters, 1)
        }

        // 6. Monotonic Distance Jitter Smoothing
        val currentCompensated = (rawDistMeters - latencyOffset).coerceAtLeast(0)
        var displayDist = when {
            isDestinationArrived -> 0
            !journeyStarted && effectiveSegmentIndex == 0 -> maxOf(rawDistMeters, steps[0].distanceMeters.takeIf { it > 0 && abs(rawDistMeters - it) <= 15 } ?: rawDistMeters)
            else -> currentCompensated
        }

        if (!isDestinationArrived && journeyStarted) {
            if (effectiveSegmentIndex == lastProcessedStepIndex && lastSmoothedDist > 0 && !isTravellingOpposite) {
                if (displayDist > lastSmoothedDist + 15) {
                    // Suppress erratic upward jump caused by GPS noise
                    displayDist = (lastSmoothedDist * 0.65f + displayDist * 0.35f).toInt()
                }
            }
            if (displayDist <= 8) {
                displayDist = 0 // Clean snap at turn apex once moving
            }
            lastSmoothedDist = displayDist
        }
        lastProcessedStepIndex = effectiveSegmentIndex

        val displayIcon = if (isDestinationArrived) 43 else if (isTravellingOpposite) 7 else targetStep.bikeIcon
        val displayInstruction = if (isDestinationArrived) "Destination Arrived" else if (isTravellingOpposite) "Make a U-Turn" else targetStep.instruction

        _distanceToNextTurn.value = displayDist
        _currentBikeIcon.value = displayIcon
        _currentInstruction.value = displayInstruction

        // 7. Live Total Remaining Distance calculation (starts at 0% progress when stationary at origin)
        val remainingMeters = if (isDestinationArrived) {
            0
        } else if (!journeyStarted && effectiveSegmentIndex == 0) {
            route.totalDistanceMeters
        } else {
            calculateRemainingDistanceMeters(
                route = route,
                targetIndex = targetIndex,
                distToTarget = displayDist,
                projection = projection
            )
        }
        _totalRemainingDistanceMeters.value = remainingMeters

        // 8. Off-Route Detection (> 30m perpendicular distance from polyline for 2 consecutive moving updates)
        val minPolylineDist = projection.perpDistMeters
        if (journeyStarted && minPolylineDist > 30.0) {
            offRouteCount++
            if (offRouteCount >= 2 && !_isRerouting.value && !isDestinationArrived) {
                triggerReroute(location, route.destinationLatLng, route.destinationName)
            }
        } else {
            offRouteCount = 0
        }

        // Rider is on wrong route if traveling opposite direction or rerouting
        _isWrongRoute.value = isTravellingOpposite || offRouteCount >= 2 || _isRerouting.value

        // 8b. Speed-aware Curve Ahead Detection (zero extra API calls; uses overview=full polyline)
        val prefs = storedAppContext?.let { AppPreferences.getInstance(it).userPreferences.value }
        val curveAlertEnabled = prefs?.curveAheadAlert ?: true
        // Update road speed limit from cached rolling window (refresh when approaching end)
        val currentRouteProgressDist = (projection.totalPolylineMeters - projection.remainingPolylineMeters).coerceAtLeast(0.0)
        updateSpeedLimitForProgress(route, currentRouteProgressDist)

        if (curveAlertEnabled && journeyStarted && !isDestinationArrived && minPolylineDist <= 40.0 && routeCurves.isNotEmpty()) {
            val rawRiderDist = (projection.totalPolylineMeters - projection.remainingPolylineMeters).coerceAtLeast(0.0)
            val nowMs = System.currentTimeMillis()
            val dtSec = if (lastRiderDistTimeMs > 0L) ((nowMs - lastRiderDistTimeMs) / 1000.0).coerceIn(0.5, 10.0) else 2.0
            val maxPlausibleAdvance = (speedMps.coerceAtLeast(5.0f) * dtSec) + 45.0
            val monotonicDist = if (lastRiderDistTimeMs == 0L) {
                rawRiderDist
            } else if (rawRiderDist >= lastRiderDistMeters && (rawRiderDist - lastRiderDistMeters) <= maxPlausibleAdvance) {
                rawRiderDist
            } else {
                lastRiderDistMeters
            }
            lastRiderDistMeters = monotonicDist
            lastRiderDistTimeMs = nowMs

            val activeStepDist = stepPolyIndices.getOrNull(targetIndex)?.let { idx ->
                routeCumDistances.getOrNull(idx)
            }
            val (hudCurveAlert, triggerEvent) = CurveAheadDetector.evaluateCurves(
                riderDistMeters = monotonicDist,
                speedMps = speedMps,
                curves = routeCurves,
                states = curveStates,
                activeStepDistMeters = activeStepDist,
                sensitivity = prefs?.curveSensitivity ?: 2
            )
            _activeCurveAlert.value = hudCurveAlert
            if (triggerEvent != null) {
                val alert = triggerEvent.alert
                LogStore.logEvent(
                    "CurveAhead: id=${alert.curveId} ${alert.severity} ${alert.direction} " +
                        "dist=${alert.distanceMeters}m R=${"%.1f".format(alert.minRadiusMeters)}m " +
                        "ay=${"%.2f".format(alert.lateralAccelMps2)} v=${"%.1f".format(speedMps)}m/s " +
                        "level=${alert.alertLevel}"
                )
                storedAppContext?.let { ctx ->
                    AudioAlertManager.dispatchCurveAheadAlert(
                        context = ctx,
                        alert = alert,
                        useTts = prefs?.curveAlertUseTts ?: true
                    )
                }
            }
        } else {
            _activeCurveAlert.value = null
        }

        // 8c. Turn-by-Turn Voice Announcements (headset-only, distance-bucketed to prevent spam)
        if (journeyStarted && (prefs?.navigationVoiceEnabled ?: true)) {
            storedAppContext?.let { ctx ->
                if (isDestinationArrived) {
                    if (!announcedArrival) {
                        announcedArrival = true
                        val shortDest = route.destinationName
                            .substringBefore(',')
                            .trim()
                            .take(40)
                        val arrivalText = if (shortDest.isNotBlank()) {
                            "You have arrived at $shortDest"
                        } else {
                            "You have arrived at your destination"
                        }
                        val useTts = AppPreferences.getInstance(ctx).userPreferences.value.curveAlertUseTts
                        AudioAlertManager.speakNavigationInstruction(ctx, arrivalText, useTts = useTts)
                    }
                } else if (!isTravellingOpposite && !_isRerouting.value && offRouteCount < 2 && targetStep.instruction.isNotBlank()) {
                    if (targetIndex != lastAnnouncedStepIndex) {
                        lastAnnouncedStepIndex = targetIndex
                        announcedFarCue = false
                        announcedNearCue = false
                    }
                    if (!announcedFarCue && displayDist in 200..350) {
                        announcedFarCue = true
                        val rounded = ((displayDist + 25) / 50) * 50
                        val currentPrefs = AppPreferences.getInstance(ctx).userPreferences.value
                        val distPhrase = formatVoiceDistance(rounded, currentPrefs.speedUnit, approx = true)
                        AudioAlertManager.speakNavigationInstruction(ctx, "${targetStep.instruction} in $distPhrase", useTts = currentPrefs.curveAlertUseTts)
                    } else if (!announcedNearCue && displayDist in 25..100) {
                        announcedNearCue = true
                        val rounded = ((displayDist + 5) / 10) * 10
                        val currentPrefs = AppPreferences.getInstance(ctx).userPreferences.value
                        val distPhrase = formatVoiceDistance(rounded, currentPrefs.speedUnit, approx = false)
                        AudioAlertManager.speakNavigationInstruction(ctx, "${targetStep.instruction} in $distPhrase", useTts = currentPrefs.curveAlertUseTts)
                    }
                }
            }
        }

        // 9. Update map-matched rider display coordinate & lane heading (only snap accurate fixes)
        val displayLoc = Location(location)
        val isAccurateForSnap = !location.hasAccuracy() || location.accuracy <= 25.0f
        if (route.polyline.size >= 2 && minPolylineDist <= 25.0 && isAccurateForSnap) {
            displayLoc.latitude = projection.snappedPoint.latitude
            displayLoc.longitude = projection.snappedPoint.longitude
            displayLoc.bearing = if (isTravellingOpposite && activeTravelBearing != null) {
                activeTravelBearing
            } else {
                projection.segmentBearing
            }
        } else if (activeTravelBearing != null) {
            displayLoc.bearing = activeTravelBearing
        }
        _displayLocation.value = displayLoc

        // 10. Stream Frame 0x14 to bike TFT Meter (do not disturb if celebration is active)
        if (celebrationJob?.isActive != true) {
            dispatchTftFrame(
                mode = if (isDestinationArrived) 2 else 0,
                icon = displayIcon,
                distanceMeters = displayDist,
                instruction = displayInstruction
            )
        }
    }

    /**
     * Thread-safe snapshot of the current navigation state for the 1 Hz BLE TFT heartbeat.
     * Returns null when not navigating or while a route-adopted celebration flash is running.
     */
    fun getCurrentTftSnapshot(): TftNavSnapshot? {
        if (!_isNavigating.value || celebrationJob?.isActive == true) return null
        return latestTftSnapshot ?: run {
            val (tftDist, tftUnit) = toTftDistanceAndUnit(_distanceToNextTurn.value)
            TftNavSnapshot(
                mode = 0,
                icon = _currentBikeIcon.value,
                distanceMeters = tftDist,
                unit = tftUnit,
                instruction = _currentInstruction.value
            )
        }
    }

    /**
     * Forces an immediate re-send of Frame 0x14 to the bike TFT display using the latest snapshot
     * (safe to call from any thread without re-running GPS geometry / off-route state machine).
     */
    fun forceRefreshTft() {
        val snap = getCurrentTftSnapshot() ?: return
        if (BikeGattManager.instance?.isPhoneCallOngoing() == true) return
        lastSentIcon = snap.icon
        lastSentDist = snap.distanceMeters
        lastTftSendTime = System.currentTimeMillis()
        BikeGattManager.instance?.sendNavigationData(
            mode = snap.mode,
            icon = snap.icon,
            distance = snap.distanceMeters,
            unit = snap.unit,
            instruction = snap.instruction
        )
    }

    /**
     * Sends Frame 0x14 to the motorcycle TFT display.
     * Rate-limited to 1 Hz unless icon changes, near turn apex (<=25m), or distance drops >= 15m.
     */
    private fun dispatchTftFrame(mode: Int, icon: Int, distanceMeters: Int, instruction: String) {
        val (tftDist, tftUnit) = toTftDistanceAndUnit(distanceMeters)
        latestTftSnapshot = TftNavSnapshot(
            mode = mode,
            icon = icon,
            distanceMeters = tftDist,
            unit = tftUnit,
            instruction = instruction
        )

        // Pause sending 0x14 during an active call (eSCO coexistence) or route-pick celebration.
        // latestTftSnapshot is still updated above so navigation resumes instantly after hang-up.
        if (BikeGattManager.instance?.isPhoneCallOngoing() == true || celebrationJob?.isActive == true) {
            return
        }

        val now = System.currentTimeMillis()
        val iconChanged = icon != lastSentIcon
        val distSignificant = Math.abs(distanceMeters - lastSentDist) >= 15
        val nearApex = distanceMeters <= 25 && distanceMeters != lastSentDist
        val timeElapsed = (now - lastTftSendTime) >= 1000L

        if (iconChanged || (timeElapsed && (distSignificant || nearApex)) || mode != 0) {
            lastTftSendTime = now
            lastSentIcon = icon
            lastSentDist = distanceMeters

            BikeGattManager.instance?.sendNavigationData(
                mode = mode,
                icon = icon,
                distance = tftDist,
                unit = tftUnit,
                instruction = instruction
            )
        }
    }

    /**
     * Silent, automatic re-routing when the rider deviates off-course.
     * Projects a forward waypoint along rider's travel bearing to prevent reverse U-turn traps.
     */
    private fun triggerReroute(
        currentLocation: Location,
        destination: OlaLatLng,
        destinationName: String
    ) {
        _isRerouting.value = true
        LogStore.logEvent("OlaNav: Off-route detected (>30m) -> Requesting auto-reroute...")

        // Notice: We NO LONGER send Frame 0x14 with distance = 0 / mode 1 here!
        // This completely eliminates the wrong-route alert flashing 0 and actual value on the TFT.

        rerouteJob?.cancel()
        rerouteJob = engineScope.launch {
            val origin = OlaLatLng(currentLocation.latitude, currentLocation.longitude)

            // Forward-projected waypoint (100m ahead) forces Ola Maps to route forward along the rider's direction of travel
            val rerouteBearing: Float? = when {
                currentLocation.hasBearing() && (!currentLocation.hasSpeed() || currentLocation.speed >= 1.2f) -> currentLocation.bearing
                lastTravelBearing != null && (System.currentTimeMillis() - lastTravelBearingTimeMs) <= 10_000L -> lastTravelBearing
                else -> null
            }
            val forwardWp = if (rerouteBearing != null) {
                val bearingRad = Math.toRadians(rerouteBearing.toDouble())
                val distKm = 0.100
                val earthRadius = 6371.0
                val lat1 = Math.toRadians(currentLocation.latitude)
                val lon1 = Math.toRadians(currentLocation.longitude)
                val lat2 = Math.asin(
                    Math.sin(lat1) * Math.cos(distKm / earthRadius) +
                    Math.cos(lat1) * Math.sin(distKm / earthRadius) * Math.cos(bearingRad)
                )
                val lon2 = lon1 + Math.atan2(
                    Math.sin(bearingRad) * Math.sin(distKm / earthRadius) * Math.cos(lat1),
                    Math.cos(distKm / earthRadius) - Math.sin(lat1) * Math.sin(lat2)
                )
                OlaLatLng(Math.toDegrees(lat2), Math.toDegrees(lon2))
            } else null

            val result = OlaMapsClient.getDirections(origin, destination, activeApiKey, destinationName, forwardWaypoint = forwardWp)
            result.onSuccess { newRoute ->
                LogStore.logEvent("OlaNav: Reroute successful! New route: ${newRoute.totalDistanceMeters}m")
                _currentRoute.value = newRoute
                prepareRouteGeometry(newRoute)
                refreshSpeedLimitsWindow(newRoute, 0.0)
                _isRerouting.value = false
                lastSmoothedDist = -1
                offRouteCount = 0
                oppositeDirectionCount = 0
                _isWrongRoute.value = false

                val (closestStep, stepIdx) = findClosestForwardStep(currentLocation, newRoute)
                if (closestStep != null) {
                    _currentStepIndex.value = stepIdx
                    val tgtIdx = if (newRoute.steps.size > 1) (stepIdx + 1).coerceAtMost(newRoute.steps.size - 1) else 0
                    _stepTotalDistanceMeters.value = newRoute.steps[stepIdx].distanceMeters.coerceAtLeast(1)
                    triggerRoutePickedCelebration(
                        icon = newRoute.steps[tgtIdx].bikeIcon,
                        distance = closestStep.distanceMeters,
                        instruction = newRoute.steps[tgtIdx].instruction
                    )
                } else {
                    _currentStepIndex.value = 0
                    processLocationUpdate(currentLocation)
                }
            }.onFailure { err ->
                LogStore.logEvent("OlaNav: Reroute failed (${err.message}) - will retry next GPS fix")
                _isRerouting.value = false
            }
        }
    }

    /**
     * Celebratory confirmation when Ola Maps adopts the rider's chosen route:
     * Flashes the turn symbol 10 times on both the motorcycle TFT and the phone HUD.
     */
    private fun triggerRoutePickedCelebration(icon: Int, distance: Int, instruction: String) {
        celebrationJob?.cancel()
        celebrationJob = engineScope.launch {
            LogStore.logEvent("OlaNav: Desired route adopted! Flashing turn symbol 10 times...")
            _isRouteCelebrationActive.value = true
            val (tftDist, tftUnit) = toTftDistanceAndUnit(distance)
            repeat(10) {
                // Phase 1: Turn symbol ON
                _isRouteCelebrationFlashing.value = true
                BikeGattManager.instance?.let { gatt ->
                    if (!gatt.isPhoneCallOngoing()) {
                        gatt.sendNavigationData(
                            mode = 0,
                            icon = icon,
                            distance = tftDist,
                            unit = tftUnit,
                            instruction = instruction
                        )
                    }
                }
                delay(250)

                // Phase 2: Turn symbol OFF (blank maneuver icon)
                _isRouteCelebrationFlashing.value = false
                BikeGattManager.instance?.let { gatt ->
                    if (!gatt.isPhoneCallOngoing()) {
                        gatt.sendNavigationData(
                            mode = 0,
                            icon = 0xFF,
                            distance = tftDist,
                            unit = tftUnit,
                            instruction = instruction
                        )
                    }
                }
                delay(250)
            }

            // Ensure turn symbol ends ON and restore normal navigation dispatch
            _isRouteCelebrationFlashing.value = false
            _isRouteCelebrationActive.value = false
            BikeGattManager.instance?.sendNavigationData(
                mode = 0,
                icon = icon,
                distance = tftDist,
                unit = tftUnit,
                instruction = instruction
            )
            lastSentIcon = icon
            lastSentDist = distance
            lastTftSendTime = System.currentTimeMillis()

            // Resume regular continuous location processing
            _lastLocation.value?.let { loc -> processLocationUpdate(loc) }
        }
    }

    /**
     * Identifies the closest forward maneuver step along a route relative to current position.
     */
    private fun findClosestForwardStep(location: Location, route: OlaRoute): Pair<OlaManeuver?, Int> {
        val steps = route.steps
        if (steps.isEmpty()) return Pair(null, 0)
        var closestIdx = 0
        var minDistance = Float.MAX_VALUE
        val res = FloatArray(1)

        for (i in steps.indices) {
            val step = steps[i]
            Location.distanceBetween(
                location.latitude,
                location.longitude,
                step.location.latitude,
                step.location.longitude,
                res
            )
            if (res[0] < minDistance) {
                minDistance = res[0]
                closestIdx = i
            }
        }
        return Pair(steps[closestIdx], closestIdx)
    }

    /**
     * Exact perpendicular distance from rider location to the nearest segment of the polyline.
     */
    private fun computeDistanceToPolyline(location: Location, polyline: List<OlaLatLng>): Double {
        if (polyline.isEmpty()) return 0.0
        val cum = computeCumulativeDistances(polyline)
        return projectOntoPolyline(location.latitude, location.longitude, polyline, cum).perpDistMeters
    }

    internal data class PolylineProjection(
        val snappedPoint: OlaLatLng,
        val segmentIndex: Int,
        val perpDistMeters: Double,
        val segmentBearing: Float,
        val remainingPolylineMeters: Double,
        val totalPolylineMeters: Double
    )

    private fun prepareRouteGeometry(route: OlaRoute) {
        routeCumDistances = computeCumulativeDistances(route.polyline)
        stepPolyIndices = computeStepPolylineIndices(route.steps, route.polyline)
        routeCurves = CurveAheadDetector.extractCurves(route.polyline, routeCumDistances)
        curveStates.clear()
        lastRiderDistMeters = 0.0
        lastRiderDistTimeMs = 0L
        lastAnnouncedStepIndex = -1
        announcedFarCue = false
        announcedNearCue = false
        announcedArrival = false
        _activeCurveAlert.value = null
    }

    internal fun computeCumulativeDistances(polyline: List<OlaLatLng>): DoubleArray =
        GeoMath.computeCumulativeDistances(polyline)

    internal fun computeStepPolylineIndices(steps: List<OlaManeuver>, polyline: List<OlaLatLng>): IntArray {
        if (steps.isEmpty()) return IntArray(0)
        if (polyline.size < 2) return IntArray(steps.size) { 0 }
        val result = IntArray(steps.size)
        var searchStart = 0
        for (s in steps.indices) {
            val stepLoc = steps[s].location
            var bestIdx = searchStart
            var bestDist = Double.MAX_VALUE
            for (i in searchStart until polyline.size) {
                val d = haversineMeters(stepLoc.latitude, stepLoc.longitude, polyline[i].latitude, polyline[i].longitude)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            result[s] = bestIdx
            searchStart = bestIdx
        }
        return result
    }

    internal fun projectOntoPolyline(
        lat: Double,
        lng: Double,
        polyline: List<OlaLatLng>,
        cumDistances: DoubleArray = computeCumulativeDistances(polyline)
    ): PolylineProjection {
        if (polyline.isEmpty()) {
            return PolylineProjection(OlaLatLng(lat, lng), 0, 0.0, 0f, 0.0, 0.0)
        }
        if (polyline.size == 1) {
            val pt = polyline[0]
            val d = haversineMeters(lat, lng, pt.latitude, pt.longitude)
            return PolylineProjection(pt, 0, d, 0f, 0.0, 0.0)
        }

        val totalPoly = cumDistances.lastOrNull() ?: 0.0
        val latScale = 111_320.0
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.01)
        val lngScale = 111_320.0 * cosLat

        var bestSegIdx = 0
        var bestT = 0.0
        var bestDistSq = Double.MAX_VALUE
        var bestSnappedLat = polyline[0].latitude
        var bestSnappedLng = polyline[0].longitude

        for (i in 0 until polyline.size - 1) {
            val a = polyline[i]
            val b = polyline[i + 1]
            val ax = (a.longitude - lng) * lngScale
            val ay = (a.latitude - lat) * latScale
            val bx = (b.longitude - lng) * lngScale
            val by = (b.latitude - lat) * latScale

            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq > 1e-9) {
                ((-(ax * dx + ay * dy)) / lenSq).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val px = ax + t * dx
            val py = ay + t * dy
            val distSq = px * px + py * py
            if (distSq < bestDistSq) {
                bestDistSq = distSq
                bestSegIdx = i
                bestT = t
                bestSnappedLat = a.latitude + t * (b.latitude - a.latitude)
                bestSnappedLng = a.longitude + t * (b.longitude - a.longitude)
            }
        }

        val aBest = polyline[bestSegIdx]
        val bBest = polyline[bestSegIdx + 1]
        val segLen = haversineMeters(aBest.latitude, aBest.longitude, bBest.latitude, bBest.longitude)
        val traveled = (if (bestSegIdx < cumDistances.size) cumDistances[bestSegIdx] else 0.0) + bestT * segLen
        val remainingPoly = (totalPoly - traveled).coerceAtLeast(0.0)
        val segBearing = bearingDegrees(aBest.latitude, aBest.longitude, bBest.latitude, bBest.longitude)
        val perpDist = sqrt(bestDistSq)

        return PolylineProjection(
            snappedPoint = OlaLatLng(bestSnappedLat, bestSnappedLng),
            segmentIndex = bestSegIdx,
            perpDistMeters = perpDist,
            segmentBearing = segBearing,
            remainingPolylineMeters = remainingPoly,
            totalPolylineMeters = totalPoly
        )
    }

    internal fun calculateRemainingDistanceMeters(
        route: OlaRoute,
        targetIndex: Int,
        distToTarget: Int,
        projection: PolylineProjection
    ): Int {
        if (route.totalDistanceMeters <= 0) return 0
        if (route.polyline.size >= 2 && projection.totalPolylineMeters > 1.0 && projection.perpDistMeters <= 60.0) {
            val scaled = (projection.remainingPolylineMeters / projection.totalPolylineMeters) * route.totalDistanceMeters
            return scaled.roundToInt().coerceIn(0, route.totalDistanceMeters)
        }
        // Fallback when off-route or polyline unavailable: include targetIndex itself (fixes skipped leg bug)
        var remaining = distToTarget
        for (i in targetIndex until route.steps.size) {
            remaining += route.steps[i].distanceMeters
        }
        return remaining.coerceIn(0, route.totalDistanceMeters)
    }

    internal fun angularDifferenceDegrees(a: Float, b: Float): Float =
        GeoMath.angularDifferenceDegrees(a, b)

    internal fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        GeoMath.haversineMeters(lat1, lon1, lat2, lon2)

    internal fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float =
        GeoMath.bearingDegrees(lat1, lon1, lat2, lon2)

    internal fun formatVoiceDistance(meters: Int, unit: SpeedUnit, approx: Boolean): String {
        val prefix = if (approx) "about " else ""
        return if (unit == SpeedUnit.MPH) {
            val feet = ((meters * 3.28084).toInt() + 25) / 50 * 50
            if (meters >= 400) {
                val miles = String.format(java.util.Locale.US, "%.1f", meters / 1609.344)
                "$prefix$miles miles"
            } else {
                "$prefix$feet feet"
            }
        } else {
            "$prefix$meters meters"
        }
    }

    private fun refreshSpeedLimitsWindow(route: OlaRoute, startDistMeters: Double) {
        val apiKey = activeApiKey
        if (apiKey.isBlank() || isFetchingSpeedLimits) return
        val cum = routeCumDistances
        if (cum.size != route.polyline.size || cum.isEmpty()) return
        isFetchingSpeedLimits = true
        val windowMeters = 20_000.0
        engineScope.launch {
            try {
                val limits = OlaMapsClient.getSpeedLimitsForWindow(
                    points = route.polyline,
                    cumDistances = cum,
                    startDistMeters = startDistMeters,
                    windowMeters = windowMeters,
                    apiKey = apiKey
                )
                if (limits.isNotEmpty()) {
                    cachedRouteSpeedLimits = limits
                    cachedSpeedLimitWindowEndMeters = startDistMeters + windowMeters
                } else if (cachedSpeedLimitWindowEndMeters < 0.0) {
                    cachedSpeedLimitWindowEndMeters = startDistMeters + windowMeters
                }
            } finally {
                isFetchingSpeedLimits = false
            }
        }
    }

    private fun updateSpeedLimitForProgress(route: OlaRoute, riderDistMeters: Double) {
        val windowEnd = cachedSpeedLimitWindowEndMeters
        if (windowEnd > 0.0 && riderDistMeters >= windowEnd - 3_000.0 && riderDistMeters < (routeCumDistances.lastOrNull() ?: 0.0) - 500.0) {
            refreshSpeedLimitsWindow(route, riderDistMeters)
        }
        val limits = cachedRouteSpeedLimits
        if (limits.isEmpty()) {
            _currentSpeedLimitKmh.value = null
            return
        }
        var bestLimit: Int? = null
        var bestDist = Double.MAX_VALUE
        for ((d, lim) in limits) {
            val diff = kotlin.math.abs(d - riderDistMeters)
            if (diff < bestDist) {
                bestDist = diff
                bestLimit = lim
            }
        }
        _currentSpeedLimitKmh.value = if (bestDist <= 1_000.0) bestLimit else null
    }

    private var hasArrivedLatched: Boolean = false
    @Volatile
    private var isMapScreenVisible: Boolean = false

    fun setMapScreenVisible(visible: Boolean) {
        isMapScreenVisible = visible
    }

    private fun toTftDistanceAndUnit(distanceMeters: Int): Pair<Int, Int> {
        val unit = storedAppContext?.let { AppPreferences.getInstance(it).userPreferences.value.speedUnit }
        return if (unit == SpeedUnit.MPH) {
            Math.round(distanceMeters / 0.3048).toInt().coerceAtLeast(0) to 3
        } else {
            distanceMeters.coerceAtLeast(0) to 1
        }
    }

    private fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED
    }
}
