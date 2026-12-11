package com.kalaiselvan.ride.bluetooth

/**
 * Pure "is a phone call on right now" logic.
 *
 * It has no Android code, so a plain unit test can cover the call cases that
 * only a real ride used to find: a call that ends, a stale call flag, a
 * finished-call notice, and a fresh link after the bike was switched off.
 */
object CallStateResolver {

    /**
     * The four call-state flags kept in one place, instead of four separate fields.
     * All updates go through [reconcile] or the BikeGattManager update function.
     */
    data class CallState(
        /** The app thinks a TFT call screen is up. */
        val appFlag: Boolean = false,
        /** A call notification turned the app flag on. */
        val notifFlag: Boolean = false,
        /** The phone reported a non-idle call state. */
        val telephonyFlag: Boolean = false,
        /** The TFT call indicator is shown right now. */
        val tftShown: Boolean = false
    )

    const val CALL_STATE_IDLE = 0
    const val MODE_RINGTONE = 1
    const val MODE_IN_CALL = 2
    const val MODE_IN_COMMUNICATION = 3

    data class Inputs(
        /** The app thinks a TFT call screen is up. */
        val appFlag: Boolean,
        /** A call notification turned the app flag on. */
        val notifFlag: Boolean,
        /** A call notification is still in the shade right now. */
        val notifKeys: Boolean,
        /** The phone reported a non-idle call state since the link came up. */
        val telephonyFlag: Boolean,
        val audioMode: Int,
        /** TelephonyManager.callState, or -1 when it cannot be read. */
        val tmCallState: Int
    ) {
        /** The phone itself says a call is live. This is the strongest source. */
        val osCall: Boolean
            get() = telephonyFlag ||
                audioMode == MODE_IN_CALL ||
                audioMode == MODE_IN_COMMUNICATION ||
                audioMode == MODE_RINGTONE ||
                (tmCallState >= 0 && tmCallState != CALL_STATE_IDLE)

        /** Any input still says a call is up. */
        val isCallOngoing: Boolean
            get() = appFlag || notifFlag || notifKeys || osCall
    }

    /** Same decision as [Inputs.isCallOngoing], for callers that only hold the inputs. */
    fun isCallOngoing(inputs: Inputs): Boolean = inputs.isCallOngoing

    /**
     * A finished-call notice ("Call ended") is not a call. Android gives it the
     * CALL category too, and counting it kept the TFT on the call screen forever.
     * A live call is ongoing, shows a full screen (ringing), or the audio is in call mode.
     */
    fun isLiveCallNotice(ongoing: Boolean, fullScreen: Boolean, audioInCall: Boolean): Boolean =
        ongoing || fullScreen || audioInCall

    /**
     * Some phones post the "Call ended" notice while the audio mode has not flipped back yet,
     * so the audio check above can still say "live". The notice text settles it: a finished call
     * says so in its own words. Returns true when the text clearly describes a finished call.
     */
    fun isFinishedCallNoticeText(text: String?): Boolean {
        val t = text?.lowercase() ?: return false
        return t.contains("call ended") ||
            t.contains("ended call") ||
            t.contains("call finished") ||
            t.contains("call declined") ||
            t.contains("declined call") ||
            t.contains("missed call") ||
            t.contains("call rejected")
    }

    /**
     * A new link (for example after the bike is switched off and on) must not
     * trust the old flags. Returns true when the app should drop them before it
     * sends anything to the TFT.
     */
    fun shouldClearStaleCallState(inputs: Inputs): Boolean =
        !inputs.osCall && !inputs.notifKeys && (inputs.appFlag || inputs.notifFlag)

    /**
     * Pure reconcile step: recompute the stored flags from the live sources.
     * Returns the new state. The TFT transition (show/clear) is decided by
     * BleConnectionPolicy.computeCallTransition using tftShown and ongoing.
     */
    fun reconcile(state: CallState, notifKeys: Boolean, osCall: Boolean): CallState {
        val ongoingNow = notifKeys || osCall
        return state.copy(
            appFlag = ongoingNow,
            // Drop the stored notification flag when nothing is live, even off-link.
            notifFlag = if (ongoingNow) state.notifFlag else false
        )
    }

    /** True when the consolidated state says a call is on. */
    fun isCallOngoing(state: CallState, notifKeys: Boolean, osCall: Boolean, telephonyFlag: Boolean? = null): Boolean {
        val tf = telephonyFlag ?: state.telephonyFlag
        return state.appFlag || state.notifFlag || notifKeys || tf || osCall
    }
}
