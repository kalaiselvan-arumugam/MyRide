package com.kalaiselvan.ride.bluetooth

internal enum class CallTransitionAction {
    NONE,
    SHOW_CALL,
    CLEAR_CALL
}

internal enum class LinkVitalityAction {
    /** Link looks healthy; do nothing. */
    NONE,
    /** Link may be alive but silent during a call: send 0x13 and wait for the bike echo. */
    REFRESH_PHONE_STATUS,
    /** Queue one RSSI read to test the link. */
    PROBE_RSSI,
    /** Close the link and build a fresh one. */
    REBUILD
}

/**
 * Pure, testable policy rules for BLE reconnection backoff, 0x13 echo rate-limiting,
 * call-state TFT indicator reconciliation, watchdog health checks, link staleness,
 * write timeouts and queue stall recovery.
 */
internal object BleConnectionPolicy {

    const val MAX_ACTIVE_RECONNECT_ATTEMPTS = 5

    /** A call can keep the radio busy for minutes, so allow more attempts, but never without limit. */
    const val MAX_CALL_RECONNECT_ATTEMPTS = 30

    const val PHONE_STATUS_ECHO_MIN_INTERVAL_MS = 1500L

    /** Normal riding: this much telemetry silence means "test the link". */
    const val NORMAL_IDLE_PROBE_MS = 45_000L

    /** During a call the bike stops telemetry, so the 0x13 echo is the health signal. */
    const val CALL_ECHO_IDLE_MS = 30_000L

    /** A link with no traffic and no echo for this long during a call is treated as stale. */
    const val CALL_ECHO_REBUILD_MS = 120_000L

    /** A queued RSSI probe that gets no callback for this long proves a zombie link. */
    const val RSSI_PROBE_TIMEOUT_MS = 10_000L

    /** The radio answers but telemetry stays stuck this many times: rebuild the link. */
    const val MAX_PROBES_WITHOUT_DATA = 2

    /** One queued GATT operation may not block all traffic for longer than this. */
    const val QUEUE_STALL_TIMEOUT_MS = 10_000L

    /** No frame from the bike at all for this long outside a call: the link is stale. */
    const val NORMAL_STALE_LINK_MS = 60_000L

    /** A GATT link that never reaches the handshake is useless after this long. */
    const val PRE_HANDSHAKE_TIMEOUT_MS = 20_000L

    /** Slow retry cadence after every fast reconnect attempt failed. */
    const val SLOW_RETRY_INTERVAL_MS = 60_000L
    const val SLOW_RETRY_MAX_ATTEMPTS = 20

    /** Writes are slower while a call owns the radio. */
    const val WRITE_TIMEOUT_MS = 3000L
    const val CALL_WRITE_TIMEOUT_MS = 6000L

    fun shouldContinueActiveReconnect(
        attempt: Int,
        manualDisconnect: Boolean,
        callOngoing: Boolean,
        maxAttempts: Int = MAX_ACTIVE_RECONNECT_ATTEMPTS,
        maxCallAttempts: Int = MAX_CALL_RECONNECT_ATTEMPTS
    ): Boolean {
        if (manualDisconnect) return false
        if (callOngoing) return attempt <= maxCallAttempts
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

    /**
     * Picks the watchdog action for the current link state.
     *
     * During a call, telemetry silence is normal: the TFT shows the call screen and the bike stops
     * sending speed and RPM. A call-time link is therefore NEVER closed here. The 0x13 echo is used
     * only to check that the link still answers; a dead link is rebuilt after the call ends.
     *
     * Outside a call, a dead link must still be rebuilt, but only after real proof:
     * a probe with no answer, or a radio that answers while telemetry stays stuck.
     */
    fun computeLinkVitalityAction(
        callOngoing: Boolean,
        telemetryIdleMs: Long,
        echoIdleMs: Long,
        probePendingMs: Long,
        probesWithoutData: Int,
        normalIdleProbeMs: Long = NORMAL_IDLE_PROBE_MS,
        callEchoIdleMs: Long = CALL_ECHO_IDLE_MS,
        probeTimeoutMs: Long = RSSI_PROBE_TIMEOUT_MS,
        maxProbesWithoutData: Int = MAX_PROBES_WITHOUT_DATA
    ): LinkVitalityAction {
        if (callOngoing) {
            return if (echoIdleMs >= callEchoIdleMs) {
                LinkVitalityAction.REFRESH_PHONE_STATUS
            } else {
                LinkVitalityAction.NONE
            }
        }
        return when {
            probePendingMs > 0L -> if (probePendingMs >= probeTimeoutMs) {
                LinkVitalityAction.REBUILD
            } else {
                LinkVitalityAction.NONE
            }
            probesWithoutData >= maxProbesWithoutData -> LinkVitalityAction.REBUILD
            telemetryIdleMs >= normalIdleProbeMs -> LinkVitalityAction.PROBE_RSSI
            else -> LinkVitalityAction.NONE
        }
    }

    /** True when a link looks connected but has moved no frame for too long. */
    fun shouldRebuildStaleLink(
        linkUp: Boolean,
        silentMs: Long,
        staleAfterMs: Long = NORMAL_STALE_LINK_MS
    ): Boolean {
        return linkUp && silentMs >= staleAfterMs
    }

    /** True when one queued GATT operation has blocked the queue for too long. */
    fun shouldForceQueueUnstall(
        busy: Boolean,
        opElapsedMs: Long,
        timeoutMs: Long = QUEUE_STALL_TIMEOUT_MS
    ): Boolean {
        return busy && opElapsedMs >= timeoutMs
    }

    /** Writes are slower while a call holds the radio. */
    fun computeWriteTimeoutMs(callOngoing: Boolean): Long {
        return if (callOngoing) CALL_WRITE_TIMEOUT_MS else WRITE_TIMEOUT_MS
    }

    /** Only urgent frames are resent, and only once. */
    fun shouldResendTimedOutFrame(urgent: Boolean, alreadyRetried: Boolean): Boolean {
        return urgent && !alreadyRetried
    }

    /** Slow retries continue until the cap or a manual disconnect. */
    fun shouldKeepSlowRecovery(
        manualDisconnect: Boolean,
        attempts: Int,
        maxAttempts: Int = SLOW_RETRY_MAX_ATTEMPTS
    ): Boolean {
        if (manualDisconnect) return false
        return attempts < maxAttempts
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
