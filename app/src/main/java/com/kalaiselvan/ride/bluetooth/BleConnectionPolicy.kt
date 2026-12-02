package com.kalaiselvan.ride.bluetooth

internal enum class CallTransitionAction {
    NONE,
    SHOW_CALL,
    CLEAR_CALL
}

/**
 * Pure, testable policy rules for BLE reconnection backoff, 0x13 echo rate-limiting,
 * and call-state TFT indicator reconciliation.
 */
internal object BleConnectionPolicy {

    const val MAX_ACTIVE_RECONNECT_ATTEMPTS = 5
    const val PHONE_STATUS_ECHO_MIN_INTERVAL_MS = 1500L

    fun shouldContinueActiveReconnect(
        attempt: Int,
        manualDisconnect: Boolean,
        callOngoing: Boolean,
        maxAttempts: Int = MAX_ACTIVE_RECONNECT_ATTEMPTS
    ): Boolean {
        if (manualDisconnect) return false
        if (callOngoing) return true
        return attempt <= maxAttempts
    }

    fun computeReconnectDelayMs(
        attempt: Int,
        rapidBounces: Int,
        lastStatus: Int,
        callOngoing: Boolean
    ): Long {
        if (rapidBounces >= 3) return 8000L
        if (rapidBounces >= 2) return 5000L
        if (lastStatus == 133) return 3000L
        if (callOngoing) {
            return if (attempt <= 1) 1800L else 4000L
        }
        return when {
            attempt <= 1 -> 1200L
            attempt == 2 -> 2500L
            attempt == 3 -> 4000L
            else -> 6000L
        }
    }

    fun shouldReplyToPhoneStatusEcho(
        nowElapsedMs: Long,
        lastSentElapsedMs: Long,
        minIntervalMs: Long = PHONE_STATUS_ECHO_MIN_INTERVAL_MS
    ): Boolean {
        if (lastSentElapsedMs <= 0L) return true
        return (nowElapsedMs - lastSentElapsedMs) >= minIntervalMs
    }

    fun computeCallTransition(
        wasTftCallShown: Boolean,
        isOngoingNow: Boolean,
        callNotificationsEnabled: Boolean
    ): CallTransitionAction {
        return when {
            isOngoingNow && callNotificationsEnabled && !wasTftCallShown -> CallTransitionAction.SHOW_CALL
            !isOngoingNow && wasTftCallShown -> CallTransitionAction.CLEAR_CALL
            else -> CallTransitionAction.NONE
        }
    }
}
