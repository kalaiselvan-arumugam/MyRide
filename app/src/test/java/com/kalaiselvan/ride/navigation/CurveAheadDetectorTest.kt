package com.kalaiselvan.ride.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class CurveAheadDetectorTest {

    @Test
    fun `straight road extracts no curves`() {
        val polyline = (0..10).map { i ->
            OlaLatLng(13.0000 + i * 0.0005, 80.2000)
        }
        val cum = GeoMath.computeCumulativeDistances(polyline)
        val curves = CurveAheadDetector.extractCurves(polyline, cum)
        assertTrue(curves.isEmpty())
    }

    @Test
    fun `gentle arc with R greater than 350m extracts no curves`() {
        // Circle of radius 500m, sweeping 35 degrees
        val centerLat = 13.0000
        val centerLng = 80.2000
        val radiusMeters = 500.0
        val metersPerDegLat = 111_320.0
        val metersPerDegLng = 111_320.0 * cos(Math.toRadians(centerLat))

        val polyline = (0..14).map { i ->
            val theta = Math.toRadians(i * 2.5) // 35 deg total
            val dLat = (radiusMeters * sin(theta)) / metersPerDegLat
            val dLng = (radiusMeters * cos(theta)) / metersPerDegLng
            OlaLatLng(centerLat + dLat, centerLng + dLng)
        }
        val cum = GeoMath.computeCumulativeDistances(polyline)
        val curves = CurveAheadDetector.extractCurves(polyline, cum)
        assertTrue("Expected no curves for R=500m gentle arc, got $curves", curves.isEmpty())
    }

    @Test
    fun `sharp right turn is detected with RIGHT direction`() {
        val polyline = listOf(
            OlaLatLng(13.0000, 80.2000),
            OlaLatLng(13.0007, 80.2000),
            OlaLatLng(13.0014, 80.2000),
            OlaLatLng(13.0014, 80.2007),
            OlaLatLng(13.0014, 80.2014)
        )
        val cum = GeoMath.computeCumulativeDistances(polyline)
        val curves = CurveAheadDetector.extractCurves(polyline, cum)

        assertEquals(1, curves.size)
        assertEquals(CurveDirection.RIGHT, curves[0].direction)
        assertTrue(curves[0].severity == CurveSeverity.SHARP || curves[0].severity == CurveSeverity.HAIRPIN)
    }

    @Test
    fun `hairpin left bend is classified as HAIRPIN LEFT`() {
        val polyline = listOf(
            OlaLatLng(13.0000, 80.2000),
            OlaLatLng(13.0008, 80.2000),
            OlaLatLng(13.0010, 80.19985),
            OlaLatLng(13.0008, 80.1997),
            OlaLatLng(13.0000, 80.1997)
        )
        val cum = GeoMath.computeCumulativeDistances(polyline)
        val curves = CurveAheadDetector.extractCurves(polyline, cum)

        assertEquals(1, curves.size)
        assertEquals(CurveDirection.LEFT, curves[0].direction)
        assertEquals(CurveSeverity.HAIRPIN, curves[0].severity)
    }

    @Test
    fun `opposite-direction curves 30m apart stay separate`() {
        // North 80m -> Right 45deg for 80m -> Left 45deg back north for 80m
        val polyline = listOf(
            OlaLatLng(13.0000, 80.2000),
            OlaLatLng(13.00072, 80.2000),   // ~80m N
            OlaLatLng(13.00123, 80.20052),  // ~80m NE
            OlaLatLng(13.00195, 80.20052)   // ~80m N
        )
        val cum = GeoMath.computeCumulativeDistances(polyline)
        val curves = CurveAheadDetector.extractCurves(polyline, cum)

        assertEquals(2, curves.size)
        assertEquals(CurveDirection.RIGHT, curves[0].direction)
        assertEquals(CurveDirection.LEFT, curves[1].direction)
    }

    @Test
    fun `zero-speed hairpin does not fire`() {
        val curve = CurveSegment(
            id = 0,
            startDistMeters = 100.0,
            endDistMeters = 140.0,
            minRadiusMeters = 18.0,
            totalAngleDeg = 140.0,
            direction = CurveDirection.LEFT,
            severity = CurveSeverity.HAIRPIN
        )
        val states = HashMap<Int, CurveAlertState>()
        val (hud, trig) = CurveAheadDetector.evaluateCurves(
            riderDistMeters = 60.0,
            speedMps = 0.0f,
            curves = listOf(curve),
            states = states
        )
        assertNull(hud)
        assertNull(trig)
        assertEquals(null, states[0])
    }

    @Test
    fun `speed-aware evaluation fires once per curve and never spams across ticks`() {
        val curve = CurveSegment(
            id = 0,
            startDistMeters = 200.0,
            endDistMeters = 260.0,
            minRadiusMeters = 80.0,
            totalAngleDeg = 45.0,
            direction = CurveDirection.RIGHT,
            severity = CurveSeverity.SHARP
        )
        val curves = listOf(curve)
        val states = HashMap<Int, CurveAlertState>()

        // Slow approach (30 km/h = 8.33 m/s -> ay = 0.87 < 2.0): no alert
        val (hudSlow, trigSlow) = CurveAheadDetector.evaluateCurves(150.0, 8.33f, curves, states)
        assertNull(hudSlow)
        assertNull(trigSlow)

        // Fast approach (55 km/h = 15.28 m/s -> ay = 2.92 >= 2.0): fires ONCE
        val (hud1, trig1) = CurveAheadDetector.evaluateCurves(130.0, 15.28f, curves, states)
        assertNotNull(hud1)
        assertNotNull(trig1)
        assertEquals(CurveAlertLevel.STANDARD, trig1!!.alert.alertLevel)
        assertEquals(CurveAlertState.WARNED, states[0])
        assertEquals(CurveAlertLevel.STANDARD, hud1!!.alertLevel)

        // Next GPS ticks at same speed: HUD stays active, trigger MUST be null (no spam!)
        val (hud2, trig2) = CurveAheadDetector.evaluateCurves(145.0, 15.28f, curves, states)
        assertNotNull(hud2)
        assertNull(trig2)

        // Rider accelerates dangerously close to entry (68 km/h = 18.89 m/s -> ay = 4.46 >= 3.5): single escalation
        val (hud4, trig4) = CurveAheadDetector.evaluateCurves(170.0, 18.89f, curves, states)
        assertNotNull(hud4)
        assertNotNull(trig4)
        assertEquals(CurveAlertLevel.URGENT, trig4!!.alert.alertLevel)
        assertEquals(CurveAlertLevel.URGENT, hud4!!.alertLevel)
        assertEquals(CurveAlertState.ESCALATED, states[0])

        // Next tick still fast: no second urgent trigger
        val (_, trig5) = CurveAheadDetector.evaluateCurves(185.0, 18.89f, curves, states)
        assertNull(trig5)

        // Past curve + 25m hysteresis: cleared & marked PASSED
        val (hudAfter, trigAfter) = CurveAheadDetector.evaluateCurves(290.0, 15.0f, curves, states)
        assertNull(hudAfter)
        assertNull(trigAfter)
        assertEquals(CurveAlertState.PASSED, states[0])
    }

    @Test
    fun `overlapping TBT maneuver node suppresses duplicate curve trigger`() {
        val curve = CurveSegment(
            id = 0,
            startDistMeters = 200.0,
            endDistMeters = 240.0,
            minRadiusMeters = 35.0,
            totalAngleDeg = 85.0,
            direction = CurveDirection.LEFT,
            severity = CurveSeverity.SHARP
        )
        val states = HashMap<Int, CurveAlertState>()
        // Rider at 120m, curve at 200..240m, TBT maneuver node at 210m
        val (hud, trig) = CurveAheadDetector.evaluateCurves(
            riderDistMeters = 120.0,
            speedMps = 15.0f,
            curves = listOf(curve),
            states = states,
            activeStepDistMeters = 210.0
        )
        assertNotNull(hud)
        assertNull(trig)
    }

    @Test
    fun `sensitivity multiplier adjusts ay threshold`() {
        val curve = CurveSegment(
            id = 0,
            startDistMeters = 200.0,
            endDistMeters = 240.0,
            minRadiusMeters = 100.0,
            totalAngleDeg = 40.0,
            direction = CurveDirection.RIGHT,
            severity = CurveSeverity.MODERATE
        )
        // Speed 13.5 m/s -> ay = 1.8225 m/s^2
        // Standard (2.0): does NOT fire; Sporty (2.0 * 0.8 = 1.6): DOES fire
        val (_, trigStd) = CurveAheadDetector.evaluateCurves(140.0, 13.5f, listOf(curve), HashMap(), sensitivity = 2)
        assertNull(trigStd)

        val (_, trigSporty) = CurveAheadDetector.evaluateCurves(140.0, 13.5f, listOf(curve), HashMap(), sensitivity = 3)
        assertNotNull(trigSporty)
    }
}
