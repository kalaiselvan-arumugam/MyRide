package com.kalaiselvan.ride.audio

import com.kalaiselvan.ride.navigation.ActiveCurveAlert
import com.kalaiselvan.ride.navigation.CurveAlertLevel
import com.kalaiselvan.ride.navigation.CurveDirection
import com.kalaiselvan.ride.navigation.CurveSeverity
import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioAlertManagerTest {

    private fun alert(
        severity: CurveSeverity,
        level: CurveAlertLevel,
        distanceMeters: Int,
        direction: CurveDirection = CurveDirection.LEFT
    ) = ActiveCurveAlert(
        curveId = 1,
        direction = direction,
        severity = severity,
        distanceMeters = distanceMeters,
        minRadiusMeters = 35.0,
        lateralAccelMps2 = 2.5,
        alertLevel = level
    )

    @Test
    fun `formatCurveTtsPhrase formats hairpin urgent`() {
        val phrase = AudioAlertManager.formatCurveTtsPhrase(
            alert(CurveSeverity.HAIRPIN, CurveAlertLevel.URGENT, 80, CurveDirection.LEFT)
        )
        assertEquals("Hairpin left in 80 meters, slow down", phrase)
    }

    @Test
    fun `formatCurveTtsPhrase formats sharp standard`() {
        val phrase = AudioAlertManager.formatCurveTtsPhrase(
            alert(CurveSeverity.SHARP, CurveAlertLevel.STANDARD, 120, CurveDirection.RIGHT)
        )
        assertEquals("Sharp right curve in 120 meters", phrase)
    }

    @Test
    fun `formatCurveTtsPhrase collapses 15m and below to ahead`() {
        assertEquals(
            "Curve left ahead",
            AudioAlertManager.formatCurveTtsPhrase(
                alert(CurveSeverity.MODERATE, CurveAlertLevel.STANDARD, 12, CurveDirection.LEFT)
            )
        )
        assertEquals(
            "Curve left ahead",
            AudioAlertManager.formatCurveTtsPhrase(
                alert(CurveSeverity.MODERATE, CurveAlertLevel.STANDARD, 14, CurveDirection.LEFT)
            )
        )
        assertEquals(
            "Curve left in 20 meters",
            AudioAlertManager.formatCurveTtsPhrase(
                alert(CurveSeverity.MODERATE, CurveAlertLevel.STANDARD, 16, CurveDirection.LEFT)
            )
        )
    }

    @Test
    fun `shouldSpeakCurve bounds queued curves to 2`() {
        assertTrue(AudioAlertManager.shouldSpeakCurve(queuedCurves = 0))
        assertTrue(AudioAlertManager.shouldSpeakCurve(queuedCurves = 1))
        assertFalse(AudioAlertManager.shouldSpeakCurve(queuedCurves = 2))
    }

    @Test
    fun `formatCurveTtsPhrase formats imperial feet and miles in MPH mode`() {
        val nearFeet = AudioAlertManager.formatCurveTtsPhrase(
            alert(CurveSeverity.SHARP, CurveAlertLevel.STANDARD, 120, CurveDirection.RIGHT),
            SpeedUnit.MPH
        )
        assertEquals("Sharp right curve in 400 feet", nearFeet)

        val farMiles = AudioAlertManager.formatCurveTtsPhrase(
            alert(CurveSeverity.MODERATE, CurveAlertLevel.URGENT, 805, CurveDirection.LEFT),
            SpeedUnit.MPH
        )
        assertEquals("Curve left in 0.5 miles, slow down", farMiles)
    }
}
