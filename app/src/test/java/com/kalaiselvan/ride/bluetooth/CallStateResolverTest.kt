package com.kalaiselvan.ride.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallStateResolverTest {

    private fun inputs(
        appFlag: Boolean = false,
        notifFlag: Boolean = false,
        notifKeys: Boolean = false,
        telephonyFlag: Boolean = false,
        audioMode: Int = -1,
        tmCallState: Int = CallStateResolver.CALL_STATE_IDLE
    ) = CallStateResolver.Inputs(appFlag, notifFlag, notifKeys, telephonyFlag, audioMode, tmCallState)

    // Case from the ride: call answered, call ended, bike switched off and on again.
    @Test
    fun `answered call keeps the call state on`() {
        val during = inputs(
            appFlag = true,
            notifFlag = true,
            notifKeys = true,
            telephonyFlag = true,
            audioMode = CallStateResolver.MODE_IN_CALL,
            tmCallState = 2
        )
        assertTrue(during.isCallOngoing)
    }

    @Test
    fun `call ended with no stale flag releases the call state`() {
        val after = inputs()
        assertFalse(after.isCallOngoing)
    }

    @Test
    fun `finished call notice is not a live call`() {
        assertFalse(CallStateResolver.isLiveCallNotice(ongoing = false, fullScreen = false, audioInCall = false))
    }

    @Test
    fun `finished call notice text is detected even when audio mode is still in call`() {
        assertTrue(CallStateResolver.isFinishedCallNoticeText("Call ended"))
        assertTrue(CallStateResolver.isFinishedCallNoticeText("Missed call from Alice"))
        assertFalse(CallStateResolver.isFinishedCallNoticeText("Incoming call from Alice"))
        assertFalse(CallStateResolver.isFinishedCallNoticeText(null))
    }

    @Test
    fun `ringing call notice is a live call`() {
        assertTrue(CallStateResolver.isLiveCallNotice(ongoing = false, fullScreen = true, audioInCall = false))
        assertTrue(CallStateResolver.isLiveCallNotice(ongoing = true, fullScreen = false, audioInCall = false))
        assertTrue(CallStateResolver.isLiveCallNotice(ongoing = false, fullScreen = false, audioInCall = true))
    }

    @Test
    fun `old flags are stale on a fresh link after the bike is switched on`() {
        val staleLink = inputs(appFlag = true, notifFlag = true, notifKeys = false, audioMode = 0)
        assertTrue(staleLink.isCallOngoing)
        assertTrue(CallStateResolver.shouldClearStaleCallState(staleLink))
    }

    @Test
    fun `real call is never cleared on a fresh link`() {
        val cellular = inputs(telephonyFlag = true, tmCallState = 1)
        val voip = inputs(audioMode = CallStateResolver.MODE_IN_COMMUNICATION)
        val ringingNotif = inputs(notifKeys = true, audioMode = 0)
        assertFalse(CallStateResolver.shouldClearStaleCallState(cellular))
        assertFalse(CallStateResolver.shouldClearStaleCallState(voip))
        assertFalse(CallStateResolver.shouldClearStaleCallState(ringingNotif))
    }

    @Test
    fun `telephony manager idle without audio mode is no call`() {
        assertFalse(inputs(audioMode = 0, tmCallState = CallStateResolver.CALL_STATE_IDLE).osCall)
    }

    @Test
    fun `reconcile turns app flag on when a notification key is live`() {
        val state = CallStateResolver.CallState(appFlag = false, notifFlag = false, telephonyFlag = false, tftShown = false)
        val next = CallStateResolver.reconcile(state, notifKeys = true, osCall = false)
        assertTrue(next.appFlag)
        assertFalse(next.notifFlag)
    }

    @Test
    fun `reconcile drops notif flag when nothing is live`() {
        val state = CallStateResolver.CallState(appFlag = true, notifFlag = true, telephonyFlag = false, tftShown = true)
        val next = CallStateResolver.reconcile(state, notifKeys = false, osCall = false)
        assertFalse(next.appFlag)
        assertFalse(next.notifFlag)
        assertTrue(next.tftShown) // reconcile does not touch the TFT flag
    }

    @Test
    fun `reconcile keeps notif flag when still live`() {
        val state = CallStateResolver.CallState(appFlag = true, notifFlag = true, telephonyFlag = false, tftShown = true)
        val next = CallStateResolver.reconcile(state, notifKeys = true, osCall = false)
        assertTrue(next.appFlag)
        assertTrue(next.notifFlag)
    }

    @Test
    fun `navigation is allowed again only after the stale flags are dropped`() {
        val stale = inputs(appFlag = true, notifFlag = true)
        val cleared = stale.copy(appFlag = false, notifFlag = false)
        assertTrue(stale.isCallOngoing)
        assertFalse(cleared.isCallOngoing)
    }
}
