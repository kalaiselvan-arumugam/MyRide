package com.kalaiselvan.ride.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoMathTest {

    @Test
    fun `haversineMeters returns zero for identical coordinates`() {
        assertEquals(0.0, GeoMath.haversineMeters(12.9716, 77.5946, 12.9716, 77.5946), 1e-6)
    }

    @Test
    fun `haversineMeters matches ~111km per degree of latitude`() {
        val dist = GeoMath.haversineMeters(0.0, 0.0, 1.0, 0.0)
        assertEquals(111_195.0, dist, 200.0)
    }

    @Test
    fun `bearingDegrees returns cardinal directions accurately`() {
        assertEquals(0f, GeoMath.bearingDegrees(0.0, 0.0, 1.0, 0.0), 0.5f)
        assertEquals(90f, GeoMath.bearingDegrees(0.0, 0.0, 0.0, 1.0), 0.5f)
        assertEquals(180f, GeoMath.bearingDegrees(1.0, 0.0, 0.0, 0.0), 0.5f)
        assertEquals(270f, GeoMath.bearingDegrees(0.0, 1.0, 0.0, 0.0), 0.5f)
    }

    @Test
    fun `angularDifferenceDegrees handles wrap-around across 360`() {
        assertEquals(20f, GeoMath.angularDifferenceDegrees(350f, 10f), 0.01f)
        assertEquals(20f, GeoMath.angularDifferenceDegrees(10f, 350f), 0.01f)
        assertEquals(180f, GeoMath.angularDifferenceDegrees(0f, 180f), 0.01f)
        assertEquals(0f, GeoMath.angularDifferenceDegrees(45f, 45f), 0.01f)
    }

    @Test
    fun `computeCumulativeDistances handles empty, single, and multi-point polylines`() {
        assertEquals(0, GeoMath.computeCumulativeDistances(emptyList()).size)

        val single = GeoMath.computeCumulativeDistances(listOf(OlaLatLng(12.97, 77.59)))
        assertEquals(1, single.size)
        assertEquals(0.0, single[0], 1e-6)

        val poly = listOf(
            OlaLatLng(0.0, 0.0),
            OlaLatLng(0.0, 0.01),
            OlaLatLng(0.0, 0.02)
        )
        val cum = GeoMath.computeCumulativeDistances(poly)
        assertEquals(3, cum.size)
        assertEquals(0.0, cum[0], 1e-6)
        assertTrue(cum[1] > 1000.0)
        assertEquals(cum[1] * 2, cum[2], 5.0)
    }
}
