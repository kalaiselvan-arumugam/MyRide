package com.kalaiselvan.ride.bluetooth

import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import androidx.annotation.RequiresApi
import com.kalaiselvan.ride.logs.LogStore
import com.kalaiselvan.ride.telemetry.TelemetryEngine

/**
 * API 31+ CompanionDeviceService for automatic zero-battery background connection.
 * Split from [BikePresenceService] so devices on API 24-30 never resolve [CompanionDeviceService].
 */
@RequiresApi(Build.VERSION_CODES.S)
@SuppressLint("MissingPermission", "NewApi")
class CompanionPresenceService : CompanionDeviceService() {

    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        val eventType = event.event
        LogStore.logEvent("CompanionDeviceService: Device presence event $eventType")
        if (eventType == DevicePresenceEvent.EVENT_BLE_APPEARED ||
            eventType == DevicePresenceEvent.EVENT_BT_CONNECTED
        ) {
            onBikeAppeared("presence event $eventType")
        } else if (eventType == DevicePresenceEvent.EVENT_BLE_DISAPPEARED ||
            eventType == DevicePresenceEvent.EVENT_BT_DISCONNECTED
        ) {
            onBikeDisappeared("presence event $eventType")
        }
    }

    @Deprecated("Deprecated in Java", ReplaceWith("onDevicePresenceEvent(event)"))
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        LogStore.logEvent("CompanionDeviceService: onDeviceAppeared (${associationInfo.deviceMacAddress})")
        onBikeAppeared("onDeviceAppeared")
    }

    @Deprecated("Deprecated in Java", ReplaceWith("onDevicePresenceEvent(event)"))
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        LogStore.logEvent("CompanionDeviceService: onDeviceDisappeared (${associationInfo.deviceMacAddress})")
        onBikeDisappeared("onDeviceDisappeared")
    }

    private fun onBikeAppeared(reason: String) {
        LogStore.logEvent("Autostart: Bike in range ($reason). Launching telemetry bridge...")
        val engine = TelemetryEngine.getInstance(this)
        if (!engine.state.value.isBtConnected && !engine.isGattBusyConnecting()) {
            engine.connect(isDirect = true)
            BikeForegroundService.start(this, allowConnecting = true)
        }
        if (!engine.isUiForeground && BikeGattManager.instance?.isPhoneCallOngoing() != true) {
            BackgroundBleScanner.launchApp(this)
        }
    }

    private fun onBikeDisappeared(reason: String) {
        LogStore.logEvent("Autostart: Bike out of range ($reason).")
    }
}
