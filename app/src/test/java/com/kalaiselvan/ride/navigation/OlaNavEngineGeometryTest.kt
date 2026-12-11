package com.kalaiselvan.ride.navigation

import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OlaNavEngineGeometryTest {

    @Test
    fun `formatVoiceDistance formats metric and imperial cues accurately`() {
        assertEquals("about 200 meters", OlaNavEngine.formatVoiceDistance(200, SpeedUnit.KMH, approx = true))
        assertEquals("50 meters", OlaNavEngine.formatVoiceDistance(50, SpeedUnit.KMH, approx = false))
        assertEquals("about 650 feet", OlaNavEngine.formatVoiceDistance(200, SpeedUnit.MPH, approx = true))
        assertEquals("150 feet", OlaNavEngine.formatVoiceDistance(50, SpeedUnit.MPH, approx = false))
        assertEquals("about 0.5 miles", OlaNavEngine.formatVoiceDistance(805, SpeedUnit.MPH, approx = true))
    }

    @Test
    fun `calculateRemainingDistanceMeters includes target step and starts near full route distance`() {
        val origin = OlaLatLng(13.0000, 80.2000)
        val turnPoint = OlaLatLng(13.0020, 80.2000) // ~222m north
        val destPoint = OlaLatLng(13.0020, 80.2080) // ~870m east
        val polyline = listOf(origin, turnPoint, destPoint)

        val steps = listOf(
            OlaManeuver("depart", null, null, origin, "Head north", 222, 20, 1),
            OlaManeuver("turn", "right", null, turnPoint, "Turn right", 870, 80, 3),
            OlaManeuver("arrive", null, null, destPoint, "Arrive", 0, 0, 43)
        )
        val route = OlaRoute(
            destinationName = "Test Dest",
            destinationLatLng = destPoint,
            totalDistanceMeters = 1092,
            totalDurationSeconds = 100,
            polyline = polyline,
            steps = steps,
            summary = "Test"
        )

        val cum = OlaNavEngine.computeCumulativeDistances(polyline)
        val projAtStart = OlaNavEngine.projectOntoPolyline(origin.latitude, origin.longitude, polyline, cum)
        val remainingFromPoly = OlaNavEngine.calculateRemainingDistanceMeters(
            route = route,
            targetIndex = 1,
            distToTarget = 222,
            projection = projAtStart
        )
        assertEquals(1092, remainingFromPoly)

        // Fallback branch (no polyline): MUST still include steps[1] (870m), not skip it!
        val noPolyRoute = route.copy(polyline = emptyList())
        val noPolyProj = OlaNavEngine.projectOntoPolyline(origin.latitude, origin.longitude, emptyList(), DoubleArray(0))
        val remainingFallback = OlaNavEngine.calculateRemainingDistanceMeters(
            route = noPolyRoute,
            targetIndex = 1,
            distToTarget = 222,
            projection = noPolyProj
        )
        assertEquals(1092, remainingFallback)
    }

    @Test
    fun `projectOntoPolyline snaps laterally onto correct route leg and identifies bearing`() {
        val p0 = OlaLatLng(13.0000, 80.2000)
        val p1 = OlaLatLng(13.0040, 80.2000) // straight north
        val p2 = OlaLatLng(13.0040, 80.2040) // east after right turn
        val polyline = listOf(p0, p1, p2)
        val cum = OlaNavEngine.computeCumulativeDistances(polyline)

        // Point 10m east of the northbound segment midpoint
        val projNorth = OlaNavEngine.projectOntoPolyline(13.0020, 80.20009, polyline, cum)
        assertEquals(0, projNorth.segmentIndex)
        assertTrue(projNorth.perpDistMeters < 12.0)
        assertEquals(0f, projNorth.segmentBearing, 2.0f)

        // Point 10m south of the eastbound segment (rider completed turn past p1)
        val projEast = OlaNavEngine.projectOntoPolyline(13.00391, 80.2015, polyline, cum)
        assertEquals(1, projEast.segmentIndex)
        assertTrue(projEast.perpDistMeters < 12.0)
        assertEquals(90f, projEast.segmentBearing, 2.0f)

        // Off-route point 120m west of route
        val projOff = OlaNavEngine.projectOntoPolyline(13.0020, 80.1988, polyline, cum)
        assertTrue(projOff.perpDistMeters > 100.0)
    }

    @Test
    fun `computeStepPolylineIndices maps turns monotonically along polyline`() {
        val p0 = OlaLatLng(13.0000, 80.2000)
        val p1 = OlaLatLng(13.0010, 80.2000)
        val p2 = OlaLatLng(13.0020, 80.2000)
        val p3 = OlaLatLng(13.0020, 80.1990) // left turn west
        val polyline = listOf(p0, p1, p2, p3)
        val steps = listOf(
            OlaManeuver("depart", null, null, p0, "Head north", 222, 20, 1),
            OlaManeuver("turn", "left", null, p2, "Turn left", 108, 15, 2),
            OlaManeuver("arrive", null, null, p3, "Arrive", 0, 0, 43)
        )
        val indices = OlaNavEngine.computeStepPolylineIndices(steps, polyline)
        assertEquals(0, indices[0])
        assertEquals(2, indices[1])
        assertEquals(3, indices[2])
    }

    @Test
    fun `angularDifferenceDegrees detects opposite direction across 0-360 wraparound`() {
        assertEquals(180f, OlaNavEngine.angularDifferenceDegrees(10f, 190f), 0.1f)
        assertEquals(20f, OlaNavEngine.angularDifferenceDegrees(350f, 10f), 0.1f)
        assertTrue(OlaNavEngine.angularDifferenceDegrees(5f, 175f) > 110f)
    }
}
