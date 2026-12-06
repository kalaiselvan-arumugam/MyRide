package com.kalaiselvan.ride.bluetooth

import android.annotation.SuppressLint
import android.app.Activity
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.os.Build
import com.kalaiselvan.ride.logs.LogStore

/**
 * Facade for Android CompanionDeviceManager (API 31+).
 * Safe to reference on API 24-30 because it does not extend [android.companion.CompanionDeviceService].
 */
@SuppressLint("MissingPermission", "NewApi")
object BikePresenceService {
    const val REQ_COMPANION_ASSOCIATE = 1002

    fun cdm(context: Context): CompanionDeviceManager? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return context.getSystemService(CompanionDeviceManager::class.java)
    }

    fun getAssociation(context: Context): AssociationInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            cdm(context)?.myAssociations?.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    fun isAssociated(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return getAssociation(context) != null
    }

    fun associate(activity: Activity, onAssociated: ((AssociationInfo) -> Unit)? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val manager = cdm(activity) ?: return
        val bonded = BackgroundBleScanner.getBondedBikeDevice(activity)
        val savedMac = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(activity).userPreferences.value.lastBikeMac
        val targetMac = bonded?.address ?: savedMac.takeIf { it.isNotBlank() }

        val reqBuilder = AssociationRequest.Builder().setSingleDevice(false)
        if (!targetMac.isNullOrBlank() && android.bluetooth.BluetoothAdapter.checkBluetoothAddress(targetMac)) {
            reqBuilder.addDeviceFilter(
                BluetoothLeDeviceFilter.Builder()
                    .setScanFilter(android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(targetMac).build())
                    .build()
            )
        }
        reqBuilder.addDeviceFilter(
            BluetoothLeDeviceFilter.Builder()
                .setNamePattern(BackgroundBleScanner.BIKE_NAME_PATTERN)
                .build()
        )

        manager.associate(reqBuilder.build(), activity.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                try {
                    activity.startIntentSenderForResult(intentSender, REQ_COMPANION_ASSOCIATE, null, 0, 0, 0)
                } catch (e: Exception) {
                    LogStore.logEvent("Companion association pending error: ${e.message}")
                }
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                LogStore.logEvent("Companion association created: ${associationInfo.displayName} (${associationInfo.deviceMacAddress})")
                observe(activity, associationInfo)
                onAssociated?.invoke(associationInfo)
            }

            override fun onFailure(errorMessage: CharSequence?) {
                LogStore.logEvent("Companion association failed: $errorMessage")
            }
        })
    }

    fun observe(context: Context, info: AssociationInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val manager = cdm(context) ?: return
            val mac = info.deviceMacAddress?.toString()?.uppercase()
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    manager.startObservingDevicePresence(
                        ObservingDevicePresenceRequest.Builder()
                            .setAssociationId(info.id)
                            .build()
                    )
                } catch (_: Throwable) {
                    if (!mac.isNullOrBlank()) {
                        @Suppress("DEPRECATION")
                        manager.startObservingDevicePresence(mac)
                    }
                }
            } else if (!mac.isNullOrBlank()) {
                @Suppress("DEPRECATION")
                manager.startObservingDevicePresence(mac)
            }
            LogStore.logEvent("Companion presence observing started for $mac (id ${info.id})")
        } catch (e: Exception) {
            LogStore.logEvent("Failed to observe companion device: ${e.message}")
        }
    }

    fun disassociate(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val info = getAssociation(context) ?: return
        try {
            cdm(context)?.disassociate(info.id)
            LogStore.logEvent("Companion disassociated")
        } catch (e: Exception) {
            LogStore.logEvent("Failed to disassociate companion: ${e.message}")
        }
    }
}
