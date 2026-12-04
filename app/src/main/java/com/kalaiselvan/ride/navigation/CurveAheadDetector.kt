package com.kalaiselvan.ride.navigation

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

enum class CurveDirection {
    LEFT,
    RIGHT
}

enum class CurveSeverity {
    MODERATE,
    SHARP,
    HAIRPIN
}

enum class CurveAlertState {
    NONE,
    WARNED,
    ESCALATED,
    PASSED
}

enum class CurveAlertLevel {
    STANDARD,
    URGENT
}

data class CurveSegment(
    val id: Int,
    val startDistMeters: Double,
    val endDistMeters: Double,
    val minRadiusMeters: Double,
    val totalAngleDeg: Double,
    val direction: CurveDirection,
    val severity: CurveSeverity
)

data class ActiveCurveAlert(
    val curveId: Int,
    val direction: CurveDirection,
    val severity: CurveSeverity,
    val distanceMeters: Int,
    val minRadiusMeters: Double,
    val lateralAccelMps2: Double,
    val alertLevel: CurveAlertLevel
)

data class CurveTriggerEvent(
    val alert: ActiveCurveAlert
)

/**
 * Pure-geometry, speed-aware curve-ahead detector operating on Ola Maps route polylines.
 * Zero extra API calls: derives curvature from the already-fetched overview=full polyline.
 */
object CurveAheadDetector {

    private const val SAMPLE_STEP_METERS = 10.0
    private const val MAX_CURVE_RADIUS_METERS = 350.0
    private const val MIN_SAMPLE_ANGLE_DEG = 5.0
    private const val SAME_DIR_MERGE_GAP_METERS = 45.0

    // Speed-aware lateral acceleration thresholds (ay = v^2 / R)
    private const val STANDARD_AY_THRESHOLD = 2.0   // ~0.20g (~11 deg lean)
    private const val URGENT_AY_THRESHOLD = 3.5     // ~0.36g (~20 deg lean)

    // Speed floors so stationary/crawling riders are not alerted
    private const val MIN_SPEED_STANDARD_MPS = 8.0f // ~29 km/h
    private const val MIN_SPEED_HAIRPIN_MPS = 4.0f  // ~14 km/h

    private const val MIN_LOOKAHEAD_METERS = 60.0
    private const val MAX_LOOKAHEAD_METERS = 250.0
    private const val LOOKAHEAD_SECONDS = 6.0
    private const val ESCALATION_SECONDS = 2.5
    private const val PASSED_HYSTERESIS_METERS = 25.0

    // Note: startDistMeters is back-dated by SAMPLE_STEP_METERS * 0.5 (~5 m),
    // which is well within this ±35 m TBT step-node suppression window.
    private const val TBT_STEP_SUPPRESS_MARGIN_METERS = 35.0

    private data class ResampledPoint(
        val lat: Double,
        val lng: Double,
        val distMeters: Double
    )

    private data class CurvedSample(
        val distMeters: Double,
        val radiusMeters: Double,
        val signedAngleDeg: Double,
        val direction: CurveDirection
    )

    fun extractCurves(polyline: List<OlaLatLng>, cumDistances: DoubleArray): List<CurveSegment> {
        if (polyline.size < 3 || cumDistances.size != polyline.size) return emptyList()
        val totalDist = cumDistances.last()
        if (totalDist < SAMPLE_STEP_METERS * 3) return emptyList()

        val samples = resamplePolyline(polyline, cumDistances, SAMPLE_STEP_METERS)
        if (samples.size < 3) return emptyList()

        val curvedSamples = ArrayList<CurvedSample>()
        for (i in 1 until samples.size - 1) {
            val a = samples[i - 1]
            val b = samples[i]
            val c = samples[i + 1]

            val radius = circumradiusMeters(a, b, c)
            val b1 = GeoMath.bearingDegrees(a.lat, a.lng, b.lat, b.lng).toDouble()
            val b2 = GeoMath.bearingDegrees(b.lat, b.lng, c.lat, c.lng).toDouble()
            val signedDelta = (((b2 - b1) + 540.0) % 360.0) - 180.0

            if (radius <= MAX_CURVE_RADIUS_METERS && abs(signedDelta) >= MIN_SAMPLE_ANGLE_DEG) {
                curvedSamples.add(
                    CurvedSample(
                        distMeters = b.distMeters,
                        radiusMeters = radius,
                        signedAngleDeg = signedDelta,
                        direction = if (signedDelta >= 0.0) CurveDirection.RIGHT else CurveDirection.LEFT
                    )
                )
            }
        }

        if (curvedSamples.isEmpty()) return emptyList()

        val segments = ArrayList<CurveSegment>()
        var groupStart = curvedSamples[0].distMeters
        var groupEnd = curvedSamples[0].distMeters
        var groupMinRadius = curvedSamples[0].radiusMeters
        var groupAngleSum = abs(curvedSamples[0].signedAngleDeg)
        var groupDir = curvedSamples[0].direction
        var nextId = 0

        fun flushGroup() {
            val isSignificant = groupAngleSum >= 28.0 || (groupMinRadius <= 65.0 && groupAngleSum >= 20.0)
            if (isSignificant) {
                val severity = when {
                    groupMinRadius < 28.0 || groupAngleSum >= 95.0 -> CurveSeverity.HAIRPIN
                    groupMinRadius < 55.0 || groupAngleSum >= 55.0 -> CurveSeverity.SHARP
                    else -> CurveSeverity.MODERATE
                }
                segments.add(
                    CurveSegment(
                        id = nextId++,
                        startDistMeters = (groupStart - SAMPLE_STEP_METERS * 0.5).coerceAtLeast(0.0),
                        endDistMeters = (groupEnd + SAMPLE_STEP_METERS * 0.5).coerceAtMost(totalDist),
                        minRadiusMeters = groupMinRadius,
                        totalAngleDeg = groupAngleSum,
                        direction = groupDir,
                        severity = severity
                    )
                )
            }
        }

        for (i in 1 until curvedSamples.size) {
            val s = curvedSamples[i]
            val gap = s.distMeters - groupEnd
            if (s.direction == groupDir && gap <= SAME_DIR_MERGE_GAP_METERS) {
                groupEnd = s.distMeters
                if (s.radiusMeters < groupMinRadius) groupMinRadius = s.radiusMeters
                groupAngleSum += abs(s.signedAngleDeg)
            } else {
                flushGroup()
                groupStart = s.distMeters
                groupEnd = s.distMeters
                groupMinRadius = s.radiusMeters
                groupAngleSum = abs(s.signedAngleDeg)
                groupDir = s.direction
            }
        }
        flushGroup()

        return segments
    }

    /**
     * Evaluates the rider's current position & speed against pre-segmented curves.
     * Per-curve state is stored externally in [states] (keyed by [CurveSegment.id]).
     *
     * @param activeStepDistMeters Cumulative route distance of the upcoming TBT maneuver node
     *        (from `routeCumDistances[stepPolyIndices[targetIndex]]`), used to suppress duplicate alerts.
     * @param sensitivity 1 = Relaxed (1.25x), 2 = Standard (1.0x), 3 = Sporty (0.8x) multiplier on ay thresholds.
     */
    fun evaluateCurves(
        riderDistMeters: Double,
        speedMps: Float,
        curves: List<CurveSegment>,
        states: MutableMap<Int, CurveAlertState>,
        activeStepDistMeters: Double? = null,
        sensitivity: Int = 2
    ): Pair<ActiveCurveAlert?, CurveTriggerEvent?> {
        if (curves.isEmpty()) return null to null

        val lookAhead = (speedMps * LOOKAHEAD_SECONDS).coerceIn(MIN_LOOKAHEAD_METERS, MAX_LOOKAHEAD_METERS)
        val sensMultiplier = when (sensitivity) {
            1 -> 1.25
            3 -> 0.80
            else -> 1.0
        }
        val standardAy = STANDARD_AY_THRESHOLD * sensMultiplier
        val urgentAy = URGENT_AY_THRESHOLD * sensMultiplier

        // 1. Mark curves already passed
        for (curve in curves) {
            val curState = states[curve.id] ?: CurveAlertState.NONE
            if (curState != CurveAlertState.PASSED && riderDistMeters > curve.endDistMeters + PASSED_HYSTERESIS_METERS) {
                states[curve.id] = CurveAlertState.PASSED
            }
        }

        // 2. Find the nearest non-passed curve within look-ahead (or currently being traversed)
        val candidate = curves.firstOrNull { curve ->
            val curState = states[curve.id] ?: CurveAlertState.NONE
            if (curState == CurveAlertState.PASSED) return@firstOrNull false
            val distToStart = curve.startDistMeters - riderDistMeters
            val inLookAhead = distToStart in 0.0..lookAhead
            val insideCurve = riderDistMeters in curve.startDistMeters..(curve.endDistMeters + PASSED_HYSTERESIS_METERS)
            inLookAhead || (insideCurve && (curState == CurveAlertState.WARNED || curState == CurveAlertState.ESCALATED))
        } ?: return null to null

        val curState = states[candidate.id] ?: CurveAlertState.NONE
        val distToCurve = (candidate.startDistMeters - riderDistMeters).coerceAtLeast(0.0)
        val effectiveRadius = candidate.minRadiusMeters.coerceAtLeast(5.0)
        val ay = (speedMps * speedMps) / effectiveRadius
        val isHairpin = candidate.severity == CurveSeverity.HAIRPIN

        val meetsSpeedFloor = if (isHairpin) {
            speedMps >= MIN_SPEED_HAIRPIN_MPS
        } else {
            speedMps >= MIN_SPEED_STANDARD_MPS
        }

        // Suppress audio/haptic trigger if a TBT maneuver node is at the exact same route distance
        val overlapsTbtManeuver = activeStepDistMeters != null &&
            activeStepDistMeters in (candidate.startDistMeters - TBT_STEP_SUPPRESS_MARGIN_METERS)..(candidate.endDistMeters + TBT_STEP_SUPPRESS_MARGIN_METERS)

        var triggerEvent: CurveTriggerEvent? = null
        var newState = curState

        if (curState == CurveAlertState.NONE && meetsSpeedFloor && (ay >= standardAy || isHairpin)) {
            val initialLevel = if (ay >= urgentAy) CurveAlertLevel.URGENT else CurveAlertLevel.STANDARD
            newState = if (initialLevel == CurveAlertLevel.URGENT) CurveAlertState.ESCALATED else CurveAlertState.WARNED
            states[candidate.id] = newState
            if (!overlapsTbtManeuver) {
                triggerEvent = CurveTriggerEvent(
                    ActiveCurveAlert(
                        curveId = candidate.id,
                        direction = candidate.direction,
                        severity = candidate.severity,
                        distanceMeters = distToCurve.toInt(),
                        minRadiusMeters = candidate.minRadiusMeters,
                        lateralAccelMps2 = ay,
                        alertLevel = initialLevel
                    )
                )
            }
        } else if (
            curState == CurveAlertState.WARNED &&
            meetsSpeedFloor &&
            distToCurve > 0.0 &&
            distToCurve <= speedMps * ESCALATION_SECONDS &&
            ay >= urgentAy
        ) {
            newState = CurveAlertState.ESCALATED
            states[candidate.id] = newState
            if (!overlapsTbtManeuver) {
                triggerEvent = CurveTriggerEvent(
                    ActiveCurveAlert(
                        curveId = candidate.id,
                        direction = candidate.direction,
                        severity = candidate.severity,
                        distanceMeters = distToCurve.toInt(),
                        minRadiusMeters = candidate.minRadiusMeters,
                        lateralAccelMps2 = ay,
                        alertLevel = CurveAlertLevel.URGENT
                    )
                )
            }
        }

        val showHud = newState == CurveAlertState.WARNED || newState == CurveAlertState.ESCALATED
        val hudAlert = if (showHud) {
            ActiveCurveAlert(
                curveId = candidate.id,
                direction = candidate.direction,
                severity = candidate.severity,
                distanceMeters = distToCurve.toInt(),
                minRadiusMeters = candidate.minRadiusMeters,
                lateralAccelMps2 = ay,
                alertLevel = if (newState == CurveAlertState.ESCALATED) CurveAlertLevel.URGENT else CurveAlertLevel.STANDARD
            )
        } else {
            null
        }

        return hudAlert to triggerEvent
    }

    private fun resamplePolyline(
        polyline: List<OlaLatLng>,
        cumDistances: DoubleArray,
        stepMeters: Double
    ): List<ResampledPoint> {
        val total = cumDistances.last()
        val out = ArrayList<ResampledPoint>((total / stepMeters).toInt() + 2)
        out.add(ResampledPoint(polyline[0].latitude, polyline[0].longitude, 0.0))

        var segIdx = 0
        var targetDist = stepMeters
        while (targetDist < total) {
            while (segIdx < cumDistances.size - 2 && cumDistances[segIdx + 1] < targetDist) {
                segIdx++
            }
            val segStart = cumDistances[segIdx]
            val segEnd = cumDistances[segIdx + 1]
            val segLen = (segEnd - segStart).coerceAtLeast(1e-6)
            val t = ((targetDist - segStart) / segLen).coerceIn(0.0, 1.0)
            val p0 = polyline[segIdx]
            val p1 = polyline[segIdx + 1]
            out.add(
                ResampledPoint(
                    lat = p0.latitude + (p1.latitude - p0.latitude) * t,
                    lng = p0.longitude + (p1.longitude - p0.longitude) * t,
                    distMeters = targetDist
                )
            )
            targetDist += stepMeters
        }
        val last = polyline.last()
        if (total - out.last().distMeters >= stepMeters * 0.4) {
            out.add(ResampledPoint(last.latitude, last.longitude, total))
        }
        return out
    }

    private fun circumradiusMeters(a: ResampledPoint, b: ResampledPoint, c: ResampledPoint): Double {
        val metersPerDegLat = 111_320.0
        val metersPerDegLng = (111_320.0 * cos(Math.toRadians(b.lat))).coerceAtLeast(1.0)

        val ax = (a.lng - b.lng) * metersPerDegLng
        val ay = (a.lat - b.lat) * metersPerDegLat
        val cx = (c.lng - b.lng) * metersPerDegLng
        val cy = (c.lat - b.lat) * metersPerDegLat

        val ab = hypot(ax, ay)
        val bc = hypot(cx, cy)
        val ac = hypot(cx - ax, cy - ay)

        val twiceArea = abs(ax * cy - ay * cx)
        if (twiceArea < 1e-3) return 10_000.0
        return (ab * bc * ac) / (2.0 * twiceArea)
    }
}
