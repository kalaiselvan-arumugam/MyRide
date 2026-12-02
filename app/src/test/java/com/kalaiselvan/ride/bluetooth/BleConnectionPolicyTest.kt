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
        // Connecting while already on a call: must show TFT call icon
        assertEquals(
            CallTransitionAction.SHOW_CALL,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = false,
                isOngoingNow = true,
                callNotificationsEnabled = true
            )
        )
        // Call still ongoing and TFT already showing icon: no redundant 0x12 spam
        assertEquals(
            CallTransitionAction.NONE,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = true,
                isOngoingNow = true,
                callNotificationsEnabled = true
            )
        )
        // Call ended: must clear TFT call icon and restore navigation
        assertEquals(
            CallTransitionAction.CLEAR_CALL,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = true,
                isOngoingNow = false,
                callNotificationsEnabled = true
            )
        )
        // Call notifications disabled in settings: never show call icon, still clear if previously shown
        assertEquals(
            CallTransitionAction.NONE,
            BleConnectionPolicy.computeCallTransition(
                wasTftCallShown = false,
                isOngoingNow = true,
                callNotificationsEnabled = false
            )
        )
    }
}
