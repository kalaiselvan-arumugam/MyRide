package com.kalaiselvan.ride.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleConnectionPolicyTest {

    @Test
    fun `shouldContinueActiveReconnect never reconnects after manual disconnect`() {
        assertFalse(
            BleConnectionPolicy.shouldContinueActiveReconnect(
                attempt = 1,
                manualDisconnect = true,
                callOngoing = false
            )
        )
        assertFalse(
            BleConnectionPolicy.shouldContinueActiveReconnect(
                attempt = 1,
                manualDisconnect = true,
                callOngoing = true
            )
        )
    }

    @Test
    fun `shouldContinueActiveReconnect keeps retrying during active call even past normal cap`() {
        assertTrue(
            BleConnectionPolicy.shouldContinueActiveReconnect(
                attempt = 10,
                manualDisconnect = false,
                callOngoing = true
            )
        )
        assertTrue(
            BleConnectionPolicy.shouldContinueActiveReconnect(
                attempt = BleConnectionPolicy.MAX_ACTIVE_RECONNECT_ATTEMPTS,
                manualDisconnect = false,
                callOngoing = false
            )
        )
        assertFalse(
            BleConnectionPolicy.shouldContinueActiveReconnect(
                attempt = BleConnectionPolicy.MAX_ACTIVE_RECONNECT_ATTEMPTS + 1,
                manualDisconnect = false,
                callOngoing = false
            )
        )
    }

    @Test
    fun `shouldContinueActiveReconnect bounds call-time retries`() {
        assertTrue(
            BleConnectionPolicy.shouldContinueActiveReconnect(
                attempt = BleConnectionPolicy.MAX_CALL_RECONNECT_ATTEMPTS,
                manualDisconnect = false,
                callOngoing = true
            )
        )
        assertFalse(
            BleConnectionPolicy.shouldContinueActiveReconnect(
                attempt = BleConnectionPolicy.MAX_CALL_RECONNECT_ATTEMPTS + 1,
                manualDisconnect = false,
                callOngoing = true
            )
        )
    }

    @Test
    fun `computeReconnectDelayMs applies progressive backoff and rapid-bounce protection`() {
        assertEquals(1200L, BleConnectionPolicy.computeReconnectDelayMs(attempt = 1, rapidBounces = 0, lastStatus = 0, callOngoing = false))
        assertEquals(2500L, BleConnectionPolicy.computeReconnectDelayMs(attempt = 2, rapidBounces = 0, lastStatus = 0, callOngoing = false))
        assertEquals(1800L, BleConnectionPolicy.computeReconnectDelayMs(attempt = 1, rapidBounces = 0, lastStatus = 0, callOngoing = true))
        assertEquals(3000L, BleConnectionPolicy.computeReconnectDelayMs(attempt = 1, rapidBounces = 0, lastStatus = 133, callOngoing = false))
        assertEquals(5000L, BleConnectionPolicy.computeReconnectDelayMs(attempt = 1, rapidBounces = 2, lastStatus = 0, callOngoing = false))
        assertEquals(8000L, BleConnectionPolicy.computeReconnectDelayMs(attempt = 1, rapidBounces = 3, lastStatus = 0, callOngoing = false))
    }

    @Test
    fun `shouldReplyToPhoneStatusEcho prevents 0x13 ping-pong loop within min interval`() {
        assertTrue(BleConnectionPolicy.shouldReplyToPhoneStatusEcho(nowElapsedMs = 5000L, lastSentElapsedMs = 0L))
        assertFalse(BleConnectionPolicy.shouldReplyToPhoneStatusEcho(nowElapsedMs = 5500L, lastSentElapsedMs = 5000L))
        assertFalse(BleConnectionPolicy.shouldReplyToPhoneStatusEcho(nowElapsedMs = 6499L, lastSentElapsedMs = 5000L))
        assertTrue(BleConnectionPolicy.shouldReplyToPhoneStatusEcho(nowElapsedMs = 6500L, lastSentElapsedMs = 5000L))
    }

    @Test
    fun `computeCallTransition handles connecting mid-call and call termination recovery`() {
        assertEquals(
            CallTransitionAction.SHOW_CALL,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = false,
                isOngoingNow = true,
                callNotificationsEnabled = true
            )
        )
        assertEquals(
            CallTransitionAction.NONE,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = true,
                isOngoingNow = true,
                callNotificationsEnabled = true
            )
        )
        assertEquals(
            CallTransitionAction.CLEAR_CALL,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = true,
                isOngoingNow = false,
                callNotificationsEnabled = true
            )
        )
        assertEquals(
            CallTransitionAction.NONE,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = false,
                isOngoingNow = true,
                callNotificationsEnabled = false
            )
        )
    }

    @Test
    fun `computeLinkVitalityAction ignores telemetry silence during a call`() {
        // Long call, no telemetry for 3 minutes, but the bike just echoed our 0x13: link is healthy.
        assertEquals(
            LinkVitalityAction.NONE,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = true,
                telemetryIdleMs = 180_000L,
                echoIdleMs = 2_000L,
                probePendingMs = 0L,
                probesWithoutData = 0
            )
        )
        // Probe with no answer must not close the link while a call runs.
        assertEquals(
            LinkVitalityAction.NONE,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = true,
                telemetryIdleMs = 180_000L,
                echoIdleMs = 5_000L,
                probePendingMs = 20_000L,
                probesWithoutData = 0
            )
        )
        // Two empty probes must not close the link while a call runs.
        assertEquals(
            LinkVitalityAction.NONE,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = true,
                telemetryIdleMs = 180_000L,
                echoIdleMs = 5_000L,
                probePendingMs = 0L,
                probesWithoutData = BleConnectionPolicy.MAX_PROBES_WITHOUT_DATA
            )
        )
    }

    @Test
    fun `computeLinkVitalityAction asks for an echo instead of tearing down a silent call`() {
        assertEquals(
            LinkVitalityAction.REFRESH_PHONE_STATUS,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = true,
                telemetryIdleMs = 180_000L,
                echoIdleMs = BleConnectionPolicy.CALL_ECHO_IDLE_MS,
                probePendingMs = 0L,
                probesWithoutData = 0
            )
        )
        // Even a very long echo silence never rebuilds the link during a call.
        assertEquals(
            LinkVitalityAction.REFRESH_PHONE_STATUS,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = true,
                telemetryIdleMs = 600_000L,
                echoIdleMs = 600_000L,
                probePendingMs = 60_000L,
                probesWithoutData = 5
            )
        )
    }

    @Test
    fun `computeLinkVitalityAction probes, then rebuilds a zombie link outside a call`() {
        assertEquals(
            LinkVitalityAction.NONE,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = false,
                telemetryIdleMs = 5_000L,
                echoIdleMs = 5_000L,
                probePendingMs = 0L,
                probesWithoutData = 0
            )
        )
        assertEquals(
            LinkVitalityAction.PROBE_RSSI,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = false,
                telemetryIdleMs = BleConnectionPolicy.NORMAL_IDLE_PROBE_MS,
                echoIdleMs = 5_000L,
                probePendingMs = 0L,
                probesWithoutData = 0
            )
        )
        // Probe just sent: give the bike time to answer, do not probe again.
        assertEquals(
            LinkVitalityAction.NONE,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = false,
                telemetryIdleMs = 60_000L,
                echoIdleMs = 60_000L,
                probePendingMs = 1_000L,
                probesWithoutData = 0
            )
        )
        assertEquals(
            LinkVitalityAction.REBUILD,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = false,
                telemetryIdleMs = 60_000L,
                echoIdleMs = 60_000L,
                probePendingMs = BleConnectionPolicy.RSSI_PROBE_TIMEOUT_MS,
                probesWithoutData = 0
            )
        )
        // Radio answers but telemetry is stuck: after two empty probes, rebuild.
        assertEquals(
            LinkVitalityAction.REBUILD,
            BleConnectionPolicy.computeLinkVitalityAction(
                callOngoing = false,
                telemetryIdleMs = 60_000L,
                echoIdleMs = 60_000L,
                probePendingMs = 0L,
                probesWithoutData = BleConnectionPolicy.MAX_PROBES_WITHOUT_DATA
            )
        )
    }

    @Test
    fun `shouldRebuildStaleLink only fires for a silent connected link`() {
        assertFalse(BleConnectionPolicy.shouldRebuildStaleLink(linkUp = false, silentMs = 500_000L))
        assertFalse(BleConnectionPolicy.shouldRebuildStaleLink(linkUp = true, silentMs = 10_000L))
        assertTrue(
            BleConnectionPolicy.shouldRebuildStaleLink(
                linkUp = true,
                silentMs = BleConnectionPolicy.NORMAL_STALE_LINK_MS
            )
        )
    }

    @Test
    fun `shouldForceQueueUnstall only fires on a long busy slot`() {
        assertFalse(BleConnectionPolicy.shouldForceQueueUnstall(busy = false, opElapsedMs = 60_000L))
        assertFalse(BleConnectionPolicy.shouldForceQueueUnstall(busy = true, opElapsedMs = 3_000L))
        assertTrue(
            BleConnectionPolicy.shouldForceQueueUnstall(
                busy = true,
                opElapsedMs = BleConnectionPolicy.QUEUE_STALL_TIMEOUT_MS
            )
        )
    }

    @Test
    fun `computeWriteTimeoutMs allows more time during a call`() {
        assertEquals(BleConnectionPolicy.WRITE_TIMEOUT_MS, BleConnectionPolicy.computeWriteTimeoutMs(callOngoing = false))
        assertEquals(BleConnectionPolicy.CALL_WRITE_TIMEOUT_MS, BleConnectionPolicy.computeWriteTimeoutMs(callOngoing = true))
        assertTrue(BleConnectionPolicy.CALL_WRITE_TIMEOUT_MS > BleConnectionPolicy.WRITE_TIMEOUT_MS)
    }

    @Test
    fun `shouldResendTimedOutFrame resends urgent frames once only`() {
        assertTrue(BleConnectionPolicy.shouldResendTimedOutFrame(urgent = true, alreadyRetried = false))
        assertFalse(BleConnectionPolicy.shouldResendTimedOutFrame(urgent = true, alreadyRetried = true))
        assertFalse(BleConnectionPolicy.shouldResendTimedOutFrame(urgent = false, alreadyRetried = false))
    }

    @Test
    fun `shouldKeepSlowRecovery stops on manual disconnect or attempt cap`() {
        assertTrue(BleConnectionPolicy.shouldKeepSlowRecovery(manualDisconnect = false, attempts = 0))
        assertTrue(
            BleConnectionPolicy.shouldKeepSlowRecovery(
                manualDisconnect = false,
                attempts = BleConnectionPolicy.SLOW_RETRY_MAX_ATTEMPTS - 1
            )
        )
        assertFalse(
            BleConnectionPolicy.shouldKeepSlowRecovery(
                manualDisconnect = false,
                attempts = BleConnectionPolicy.SLOW_RETRY_MAX_ATTEMPTS
            )
        )
        assertFalse(BleConnectionPolicy.shouldKeepSlowRecovery(manualDisconnect = true, attempts = 1))
    }
}
