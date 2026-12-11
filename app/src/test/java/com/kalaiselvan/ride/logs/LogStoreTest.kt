package com.kalaiselvan.ride.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogStoreTest {

    @Test
    fun `sanitize redacts MAC addresses and API keys or tokens`() {
        val raw = "Connected to AA:BB:CC:DD:EE:FF with api_key=secret123 and token=tok-999"
        val sanitized = LogStore.sanitize(raw)
        assertFalse(sanitized.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(sanitized.contains("secret123"))
        assertFalse(sanitized.contains("tok-999"))
        assertTrue(sanitized.contains("[REDACTED_MAC]"))
        assertTrue(sanitized.contains("api_key=[REDACTED]"))
        assertTrue(sanitized.contains("token=[REDACTED]"))
    }

    @Test
    fun `logEvent prepends timestamped sanitized entry`() {
        LogStore.clearSystemLogs()
        LogStore.logEvent("Bike MAC 11:22:33:44:55:66 ready")
        val logs = LogStore.systemLogs.value
        assertEquals(1, logs.size)
        assertTrue(logs.first().contains("[REDACTED_MAC]"))
    }

    @Test
    fun `logFrame records only when hex inspection is enabled`() {
        LogStore.clearHexFrames()
        LogStore.isHexInspectionEnabled = false
        LogStore.logFrame("RX", 0x4A, "AABB")
        assertTrue(LogStore.hexFrames.value.isEmpty())

        LogStore.isHexInspectionEnabled = true
        LogStore.logFrame("RX", 0x4A, "AABB")
        assertEquals(1, LogStore.hexFrames.value.size)
        assertEquals("4A", LogStore.hexFrames.value.first().frameId)
        LogStore.isHexInspectionEnabled = false
    }

    @Test
    fun `logError sanitizes API keys inside exception stack trace`() {
        LogStore.clearSystemLogs()
        val ex = IllegalStateException("Request failed for https://api.olamaps.io/route?api_key=secretXYZ99")
        LogStore.logError("OlaMaps", "Route request failed", ex)
        val rendered = LogStore.systemLogs.value.first()
        assertFalse(rendered.contains("secretXYZ99"))
        assertTrue(rendered.contains("api_key=[REDACTED]"))
    }
}
