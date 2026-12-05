package com.kalaiselvan.ride.sensors

import com.kalaiselvan.ride.preferences.CrashSensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashDetectorThresholdTest {

    @Test
    fun `sensitivity thresholds decrease from LOW to HIGH`() {
        assertEquals(7.0f, CrashDetector.accelThresholdFor(CrashSensitivity.LOW), 0.001f)
        assertEquals(5.5f, CrashDetector.accelThresholdFor(CrashSensitivity.MEDIUM), 0.001f)
        assertEquals(4.0f, CrashDetector.accelThresholdFor(CrashSensitivity.HIGH), 0.001f)

        assertEquals(7.0f, CrashDetector.gyroThresholdFor(CrashSensitivity.LOW), 0.001f)
        assertEquals(5.5f, CrashDetector.gyroThresholdFor(CrashSensitivity.MEDIUM), 0.001f)
        assertEquals(4.0f, CrashDetector.gyroThresholdFor(CrashSensitivity.HIGH), 0.001f)
    }

    @Test
    fun `isHighImpact requires both accel and gyro to meet threshold`() {
        assertTrue(CrashDetector.isHighImpact(5.5f, 5.5f, CrashSensitivity.MEDIUM))
        assertFalse(CrashDetector.isHighImpact(5.4f, 6.0f, CrashSensitivity.MEDIUM))
        assertFalse(CrashDetector.isHighImpact(6.0f, 5.4f, CrashSensitivity.MEDIUM))

        assertTrue(CrashDetector.isHighImpact(4.0f, 4.0f, CrashSensitivity.HIGH))
        assertFalse(CrashDetector.isHighImpact(4.0f, 4.0f, CrashSensitivity.LOW))
    }
}
