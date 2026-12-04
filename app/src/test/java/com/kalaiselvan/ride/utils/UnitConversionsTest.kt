package com.kalaiselvan.ride.utils

import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class UnitConversionsTest {

    @Test
    fun testKmhToMph() {
        assertEquals(62.1371, UnitConversions.kmhToMph(100.0), 0.001)
        assertEquals(62.1371f, UnitConversions.kmhToMph(100f), 0.01f)
    }

    @Test
    fun testKmPerLitreToMpg() {
        assertEquals(41.1626f, UnitConversions.kmPerLitreToMpg(17.5f), 0.01f)
        assertEquals(41.1626, UnitConversions.kmPerLitreToMpg(17.5), 0.001)
    }

    @Test
    fun testMilesToKmRoundTrip() {
        val miles = UnitConversions.kmToMiles(100.0)
        assertEquals(100.0, UnitConversions.milesToKm(miles), 0.001)
    }

    @Test
    fun testFormatDistanceMetersMetric() {
        assertEquals("0 M", UnitConversions.formatDistanceMeters(0, SpeedUnit.KMH))
        assertEquals("5 M", UnitConversions.formatDistanceMeters(5, SpeedUnit.KMH))
        assertEquals("10 M", UnitConversions.formatDistanceMeters(10, SpeedUnit.KMH))
        assertEquals("990 M", UnitConversions.formatDistanceMeters(999, SpeedUnit.KMH))
        assertEquals("1.0 KM", UnitConversions.formatDistanceMeters(1000, SpeedUnit.KMH))
        assertEquals("12.3 KM", UnitConversions.formatDistanceMeters(12300, SpeedUnit.KMH))
    }

    @Test
    fun testFormatDistanceMetersImperial() {
        assertEquals("0 FT", UnitConversions.formatDistanceMeters(0, SpeedUnit.MPH))
        assertEquals("160 FT", UnitConversions.formatDistanceMeters(50, SpeedUnit.MPH))
        assertEquals("520 FT", UnitConversions.formatDistanceMeters(160, SpeedUnit.MPH))
        assertEquals("0.1 MI", UnitConversions.formatDistanceMeters(161, SpeedUnit.MPH))
        assertEquals("0.6 MI", UnitConversions.formatDistanceMeters(1000, SpeedUnit.MPH))
        assertEquals("7.6 MI", UnitConversions.formatDistanceMeters(12300, SpeedUnit.MPH))
    }
}
