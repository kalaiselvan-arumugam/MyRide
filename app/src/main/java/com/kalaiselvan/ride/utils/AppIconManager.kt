package com.kalaiselvan.ride.utils

import android.content.Context

/**
 * AppIconManager.
 * Runtime activity-alias toggling via PackageManager causes OEM launchers (HyperOS/OneUI)
 * to drop home-screen shortcuts or recreate the active Activity during BLE transitions.
 * Kept as a safe no-op to preserve shortcut stability and BLE connectivity.
 */
object AppIconManager {
    fun updateIcon(context: Context, isConnected: Boolean) {
        // Intentional no-op: keep launcher icon alias stable.
    }
}
