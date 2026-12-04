package com.kalaiselvan.ride.telemetry

import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class TelemetryStateTest {

    @Test
    fun testMetricDisplayValues() {
        val state = TelemetryState(
            speed = 100f,
            tripA = 120.5f,
            tripB = 45.2f,
            currentOdo = 15000.0,
            rangeKm = 200,
            avgMil = 17.5f,
            speedUnit = SpeedUnit.KMH
        )

        assertEquals(100, state.displaySpeed)
        assertEquals("KM/H", state.speedUnitLabel)
        assertEquals(120.5f, state.displayTripA, 0.01f)
        assertEquals(45.2f, state.displayTripB, 0.01f)
        assertEquals(15000, state.displayOdo)
        assertEquals(200, state.displayRange)
        assertEquals(17.5f, state.displayAvgMil, 0.01f)
    }

    @Test
    fun testImperialDisplayValues() {
        val state = TelemetryState(
            speed = 100f,
            tripA = 100f,
            tripB = 50f,
            currentOdo = 10000.0,
            rangeKm = 100,
            avgMil = 17.5f,
            speedUnit = SpeedUnit.MPH
        )

        assertEquals(62, state.displaySpeed)
        assertEquals("MPH", state.speedUnitLabel)
        assertEquals(62.1371f, state.displayTripA, 0.01f)
        assertEquals(31.0685f, state.displayTripB, 0.01f)
        assertEquals(6213, state.displayOdo)
        assertEquals(62, state.displayRange)
        assertEquals(41.1626f, state.displayAvgMil, 0.01f)
    }
}
