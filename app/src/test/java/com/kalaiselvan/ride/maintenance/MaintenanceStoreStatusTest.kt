package com.kalaiselvan.ride.maintenance

import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaintenanceStoreStatusTest {

    private val nowMs = 1_700_000_000_000L
    private val thirtyDaysLaterMs = nowMs + 30L * 24 * 60 * 60 * 1000

    @Test
    fun testNoActiveReminder() {
        val status = MaintenanceStore.computeStatus(null, 5000.0, SpeedUnit.MPH, nowMs)
        assertFalse(status.hasActiveReminder)
        assertEquals("No upcoming service scheduled", status.statusText)
    }

    @Test
    fun testUpcomingServiceInKmAndMi() {
        val record = ServiceRecord(
            odoKm = 1000.0,
            serviceDateMs = nowMs - 10_000L,
            nextServiceOdoKm = 7000.0,
            nextServiceDateMs = thirtyDaysLaterMs
        )

        val kmStatus = MaintenanceStore.computeStatus(record, 5000.0, SpeedUnit.KMH, nowMs)
        assertFalse(kmStatus.isWarning)
        assertFalse(kmStatus.isOverdue)
        assertEquals("Next Service in 2000 KM or 30 Days", kmStatus.statusText)

        val miStatus = MaintenanceStore.computeStatus(record, 5000.0, SpeedUnit.MPH, nowMs)
        assertFalse(miStatus.isWarning)
        assertFalse(miStatus.isOverdue)
        assertEquals("Next Service in 1243 MI or 30 Days", miStatus.statusText)
    }

    @Test
    fun testWarningThresholdAndOverdueInMi() {
        val record = ServiceRecord(
            odoKm = 1000.0,
            serviceDateMs = nowMs - 10_000L,
            nextServiceOdoKm = 7000.0,
            nextServiceDateMs = thirtyDaysLaterMs
        )

        // 400 km remaining <= 500 km warning threshold (~249 MI)
        val warnMi = MaintenanceStore.computeStatus(record, 6600.0, SpeedUnit.MPH, nowMs)
        assertTrue(warnMi.isWarning)
        assertFalse(warnMi.isOverdue)
        assertEquals("Due Soon in 249 MI", warnMi.statusText)

        // 200 km overdue (~124 MI)
        val overdueMi = MaintenanceStore.computeStatus(record, 7200.0, SpeedUnit.MPH, nowMs)
        assertTrue(overdueMi.isOverdue)
        assertEquals("Service Overdue by 124 MI", overdueMi.statusText)
    }
}
