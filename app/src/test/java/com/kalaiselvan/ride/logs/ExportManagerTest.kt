package com.kalaiselvan.ride.logs

import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportManagerTest {

    private val sampleSession = RideSession(
        id = "ride_export_1",
        title = "Morning Spin",
        startTime = 1_700_000_000_000L,
        endTime = 1_700_003_600_000L,
        durationSeconds = 3600L,
        distanceKm = 100.0,
        topSpeedKmh = 160f,
        avgSpeedKmh = 80f,
        maxLeanLeft = 32f,
        maxLeanRight = 34f,
        avgFuelMileage = 17.5f
    )

    @Test
    fun testSessionSummaryInMetricAndImperial() {
        val metric = ExportManager.formatSessionSummary(sampleSession, SpeedUnit.KMH)
        assertTrue(metric.contains("Distance: 100.0 KM"))
        assertTrue(metric.contains("Top Speed: 160 KM/H"))
        assertTrue(metric.contains("Avg Speed: 80 KM/H"))
        assertTrue(metric.contains("Avg Fuel: 17.5 KM/L"))

        val imperial = ExportManager.formatSessionSummary(sampleSession, SpeedUnit.MPH)
        assertTrue(imperial.contains("Distance: 62.1 MI"))
        assertTrue(imperial.contains("Top Speed: 99 MPH"))
        assertTrue(imperial.contains("Avg Speed: 49 MPH"))
        assertTrue(imperial.contains("Avg Fuel: 41.2 MPG"))
    }

    @Test
    fun testGpxShareTextInMetricAndImperial() {
        val metric = ExportManager.formatGpxShareText(sampleSession, SpeedUnit.KMH)
        assertTrue(metric.contains("100.0 KM"))

        val imperial = ExportManager.formatGpxShareText(sampleSession, SpeedUnit.MPH)
        assertTrue(imperial.contains("62.1 MI"))
    }

    @Test
    fun testEscapeXmlHandlesSpecialCharacters() {
        assertEquals(
            "Ride &amp; Run &lt;2026&gt; &quot;Hill&quot; &apos;Pass&apos;",
            ExportManager.escapeXml("Ride & Run <2026> \"Hill\" 'Pass'")
        )
    }
}
