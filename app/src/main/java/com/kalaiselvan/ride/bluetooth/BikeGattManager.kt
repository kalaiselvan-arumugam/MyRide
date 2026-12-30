package com.kalaiselvan.ride.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import com.kalaiselvan.ride.logs.LogStore
import com.kalaiselvan.ride.preferences.AppPreferences
import com.kalaiselvan.ride.telemetry.TelemetryEngine
import kotlinx.coroutines.*
import java.util.Calendar
import java.util.UUID
import com.kalaiselvan.ride.bluetooth.BleUuids

enum class ConnectionStatus {
    DISCONNECTED, CONNECTING, CONNECTED, FAILED
}

/**
 * Represents raw hardware telemetry parsed from bike BLE notification packets.
 * Note: Fields such as [wheelieFlag], [frontBrakePressure], [avgSpeed], [instantFuelConsumption],
 * and [ecuErrorCodes] represent reverse-engineered protocol packet fields preserved for hardware
 * telemetry fidelity and future gauge displays.
 */
@Suppress("unused")
data class RawTelemetryPacket(
    val speed: Float? = null,
    val rpm: Float? = null,
    val gear: Int? = null,
    val throttle: Float? = null,
    val leanAngle: Float? = null,
    val leanDirection: String? = null,
    val maxLeanLeft: Float? = null,
    val maxLeanRight: Float? = null,
    val wheelieAngle: Float? = null,
    val wheelieFlag: Int? = null,
    val accelG: Float? = null,
    val frontBrakePressure: Float? = null,
    val cruiseState: String? = null,
    val cruiseSetSpeed: Int? = null,
    val ecuBattery: Float? = null,
    val fuelGaugeBars: Int? = null,
    val waterTemp: Int? = null,
    val inletAirTemp: Int? = null,
    val ridingMode: String? = null,
    val powerMode: String? = null,
    val kqsStatus: String? = null,
    val ktrcLevel: String? = null,
    val odometer: Int? = null,
    val tripA: Float? = null,
    val tripB: Float? = null,
    val avgSpeed: Int? = null,
    val avgFuelMileage: Float? = null,
    val instantFuelConsumption: Float? = null,
    val ecuErrorCodes: List<String>? = null,
    val bikeModel: String? = null,
    val vin: String? = null,
    val ktrcActive: Boolean? = null,
    val shiftLampRpm: Int? = null
)

@SuppressLint("MissingPermission")
class BikeGattManager(
    private val context: Context,
    private val onConnectionChanged: (ConnectionStatus) -> Unit,
    private val onTelemetryReceived: (RawTelemetryPacket) -> Unit
) {
    private var bluetoothGatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile
    var lastMac: String? = null
        private set
    val connectedDevice: BluetoothDevice? get() = bluetoothGatt?.device
    val connectedDeviceName: String?
        get() = try {
            bluetoothGatt?.device?.name
        } catch (_: SecurityException) {
            null
        }
    private val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
    private val adapter get() = bluetoothManager?.adapter

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    val isConnected: Boolean
        get() = writeChar != null

    @Volatile
    var isDirectConnectInProgress: Boolean = false
        private set

    /** True while the slow retry loop is running after every fast reconnect failed. */
    @Volatile
    var isSlowRecoveryArmed: Boolean = false
        private set

    @Volatile
    var isActivelyReconnecting: Boolean = false
        private set

    @Volatile
    var isGattConnectedOrHandshaking: Boolean = false
        private set

    fun isConnectingOrConnected(): Boolean =
        isConnected || isGattConnectedOrHandshaking || isDirectConnectInProgress

    var onReconnectStandbyEntered: (() -> Unit)? = null
    var onSlowRecoveryFinished: (() -> Unit)? = null

    private val seqCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private var heartbeatJob: Job? = null
    private var watchdogJob: Job? = null
    private var reconnectJob: Job? = null
    private var preHandshakeTimeoutJob: Job? = null
    private var slowRetryJob: Job? = null
    private var callWatchJob: Job? = null
    private var slowRetryAttempts = 0
    private val callStateLock = Any()
    @Volatile private var wasCallOngoing = false
    private var lastCallRecoveryAtMs = 0L

    data class NavState(val mode: Int, val icon: Int, val distance: Int, val unit: Int)
    @Volatile private var activeNavState: NavState? = null

    // Monotonic clock only: a wall-clock jump must never look like link silence.
    @Volatile
    private var lastDataTimestamp: Long = android.os.SystemClock.elapsedRealtime()
    @Volatile
    private var lastLinkAliveAt: Long = android.os.SystemClock.elapsedRealtime()
    @Volatile
    private var lastEchoTimestamp: Long = 0L
    @Volatile
    private var currentOpStartedAt: Long = 0L
    @Volatile
    private var rssiProbePendingSince: Long = 0L
    @Volatile
    private var probesWithoutData: Int = 0
    @Volatile
    private var mtuUpgradeRetried: Boolean = false
    @Volatile
    private var lastNoLinkLogAt: Long = 0L

    // ── Serialized Two-Lane Queue State ──
    private data class QueuedFrame(val data: ByteArray, val label: String, val retried: Boolean = false)

    private sealed class GattOp {
        data class WriteFrame(val frame: QueuedFrame, val urgent: Boolean) : GattOp()
        data class WriteDesc(val desc: BluetoothGattDescriptor, val value: ByteArray, val label: String) : GattOp()
        data class Action(val name: String, val block: () -> Unit) : GattOp()
    }

    private val queueLock = Any()
    private val urgentQueue = ArrayDeque<QueuedFrame>()
    private val normalQueue = ArrayDeque<GattOp>()
    @Volatile private var busy: Boolean = false
    @Volatile private var waiting: Int = WAIT_NONE
    @Volatile private var currentOpToken: Long = 0L
    private var busyRetries: Int = 0
    private var opTimeoutJob: Job? = null
    private var directConnectTimeoutJob: Job? = null
    private var mtuFallbackJob: Job? = null

    @Volatile private var manualDisconnect: Boolean = false
    @Volatile private var disconnectedForBtCall: Boolean = false
    val isPausedForBtCall: Boolean
        get() = disconnectedForBtCall
    @Volatile private var servicesDiscoveryStarted: Boolean = false
    @Volatile private var handshakeStarted: Boolean = false
    @Volatile private var lastConnectionPriorityApplied: Int = -1
    @Volatile private var lastPhoneStatusSentMs: Long = 0L

    @Volatile private var lastConnectTime: Long = 0L
    @Volatile private var consecutiveRapidDisconnects: Int = 0
    @Volatile private var consecutiveFailedConnects: Int = 0
    @Volatile private var consecutiveWriteFailures: Int = 0
    @Volatile private var negotiatedMtu: Int = 23

    @Volatile private var lastShiftLampStatus: Int = 0
    @Volatile private var lastShiftLampLevel: Int = 0

    init {
        instance = this
    }

    companion object {
        const val TAG = "BikeGatt"

        val SERVICE_UUID: UUID = BleUuids.SERVICE_UUID
        val CONTROL_UUID: UUID = BleUuids.CONTROL_UUID

        val NOTIFY_UUIDS = BleUuids.NOTIFY_UUIDS

        private const val WAIT_NONE = 0
        private const val WAIT_WRITE = 1
        private const val WAIT_DESCRIPTOR = 2
        private const val WRITE_BUSY = 201 // BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY
        private const val OP_TIMEOUT_MS = 3000L
        private const val DIRECT_CONNECT_TIMEOUT_MS = 10000L

        var instance: BikeGattManager? = null
            private set
    }

    private fun desiredConnectionPriority(): Int {
        return if (isPhoneCallOngoing()) {
            BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
        } else {
            BluetoothGatt.CONNECTION_PRIORITY_HIGH
        }
    }

    private fun applyConnectionPriorityIfNeeded(gatt: BluetoothGatt?) {
        if (gatt == null || gatt !== bluetoothGatt || !isConnected) return
        val desired = desiredConnectionPriority()
        if (lastConnectionPriorityApplied == desired) return
        // A GATT request may not run while a write is in flight, so send it through the queue.
        lastConnectionPriorityApplied = desired
        val label = if (desired == BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER) "LOW_POWER (call active)" else "HIGH"
        enqueueAction("ConnPriority $label") {
            if (gatt !== bluetoothGatt || !isConnected) return@enqueueAction
            try {
                gatt.requestConnectionPriority(desired)
                LogStore.logEvent("Requested BLE CONNECTION_PRIORITY_$label")
            } catch (e: Exception) {
                LogStore.logEvent("requestConnectionPriority failed: ${e.message}")
            }
        }
    }

    private fun startServiceDiscoveryOnce(gatt: BluetoothGatt) {
        if (gatt !== bluetoothGatt || servicesDiscoveryStarted) return
        servicesDiscoveryStarted = true
        mtuFallbackJob?.cancel()
        mtuFallbackJob = null
        val ok = try {
            gatt.discoverServices()
        } catch (_: Exception) {
            false
        }
        if (!ok) {
            LogStore.logEvent("discoverServices() returned false; closing GATT to avoid zombie link.")
            handleGattLinkDrop(gatt, BluetoothGatt.GATT_FAILURE, wasError = true)
        }
    }

    private fun closeGattSafely(gatt: BluetoothGatt?, callDisconnect: Boolean) {
        if (gatt == null) return
        try {
            if (callDisconnect) {
                gatt.disconnect()
            }
        } catch (_: Exception) {}
        try {
            gatt.close()
        } catch (_: Exception) {}
    }

    private fun handleGattLinkDrop(gatt: BluetoothGatt, status: Int, wasError: Boolean) {
        val duration = if (lastConnectTime > 0L) {
            android.os.SystemClock.elapsedRealtime() - lastConnectTime
        } else {
            0L
        }
        if (lastConnectTime > 0L && duration < 5000L) {
            consecutiveRapidDisconnects++
        } else {
            consecutiveRapidDisconnects = 0
        }
        if (wasError) {
            LogStore.logEvent("GATT Status Error: $status (rapidBounces=$consecutiveRapidDisconnects)")
        } else {
            LogStore.logEvent("GATT Disconnected (connected for ${duration / 1000}s, rapidBounces=$consecutiveRapidDisconnects).")
        }

        cleanUpConnection()
        closeGattSafely(gatt, callDisconnect = wasError)
        bluetoothGatt = null

        val mac = lastMac ?: AppPreferences.getInstance(context).userPreferences.value.lastBikeMac
        val hasValidMac = mac.isNotBlank() && BluetoothAdapter.checkBluetoothAddress(mac)
        val callOngoing = isPhoneCallOngoing()
        LogStore.logDebug(
            "BleGatt",
            "Link drop detail: status=$status wasError=$wasError upForMs=$duration " +
                "rapidBounces=$consecutiveRapidDisconnects failedConnects=$consecutiveFailedConnects " +
                "call=$callOngoing manualDisconnect=$manualDisconnect hasValidMac=$hasValidMac"
        )

        if (disconnectedForBtCall && !manualDisconnect) {
            isActivelyReconnecting = false
            onConnectionChanged(ConnectionStatus.DISCONNECTED)
            LogStore.logEvent("BLE link paused for BT SCO call; waiting for call end to auto-reconnect.")
            return
        }

        if (!manualDisconnect && hasValidMac) {
            consecutiveFailedConnects++
            if (BleConnectionPolicy.shouldContinueActiveReconnect(
                    attempt = consecutiveFailedConnects,
                    manualDisconnect = manualDisconnect,
                    callOngoing = callOngoing
                )
            ) {
                isActivelyReconnecting = true
                onConnectionChanged(if (wasError) ConnectionStatus.FAILED else ConnectionStatus.DISCONNECTED)
                val delayMs = BleConnectionPolicy.computeReconnectDelayMs(
                    attempt = consecutiveFailedConnects,
                    rapidBounces = consecutiveRapidDisconnects,
                    lastStatus = status,
                    callOngoing = callOngoing
                )
                LogStore.logEvent("Auto-Reconnect: scheduling direct attempt $consecutiveFailedConnects (call=$callOngoing) in ${delayMs}ms for $mac...")
                BackgroundBleScanner.arm(context)
                reconnectJob?.cancel()
                reconnectJob = scope.launch {
                    delay(delayMs)
                    if (!manualDisconnect) {
                        connect(mac, isAutoConnect = false, isDirect = true)
                    }
                }
                return
            } else {
                LogStore.logEvent("Auto-Reconnect capped after $consecutiveFailedConnects attempts. Entering zero-battery BLE standby.")
            }
        }

        isActivelyReconnecting = false
        // Never give up completely: the bike may still think the app is connected, so an
        // advertisement may never arrive. A slow retry is the last way back without a restart.
        armSlowRecovery(if (wasError) "fast retries failed" else "link dropped")
        onConnectionChanged(if (wasError) ConnectionStatus.FAILED else ConnectionStatus.DISCONNECTED)
        BackgroundBleScanner.arm(context)
        onReconnectStandbyEntered?.invoke()
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== bluetoothGatt) {
                LogStore.logEvent("Ignoring stale onConnectionStateChange(status=$status, state=$newState) for closed/replaced GATT.")
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    closeGattSafely(gatt, callDisconnect = false)
                }
                return
            }

            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    isGattConnectedOrHandshaking = true
                    isDirectConnectInProgress = false
                    isActivelyReconnecting = false
                    servicesDiscoveryStarted = false
                    handshakeStarted = false
                    lastConnectionPriorityApplied = -1
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    lastConnectTime = nowMs
                    lastDataTimestamp = nowMs
                    lastLinkAliveAt = nowMs
                    lastEchoTimestamp = nowMs
                    probesWithoutData = 0
                    mtuUpgradeRetried = false
                    consecutiveRapidDisconnects = 0
                    consecutiveFailedConnects = 0
                    directConnectTimeoutJob?.cancel()
                    directConnectTimeoutJob = null
                    reconnectJob?.cancel()
                    reconnectJob = null

                    // A link that connects but never reaches the handshake must not hang forever.
                    preHandshakeTimeoutJob?.cancel()
                    preHandshakeTimeoutJob = scope.launch {
                        delay(BleConnectionPolicy.PRE_HANDSHAKE_TIMEOUT_MS)
                        withContext(Dispatchers.Main) {
                            if (gatt === bluetoothGatt && !handshakeStarted) {
                                LogStore.logEvent("Handshake did not start in ${BleConnectionPolicy.PRE_HANDSHAKE_TIMEOUT_MS / 1000}s. Rebuilding link...")
                                handleGattLinkDrop(gatt, BluetoothGatt.GATT_FAILURE, wasError = true)
                            }
                        }
                    }

                    applyConnectionPriorityIfNeeded(gatt)
                    LogStore.logEvent("GATT Connected! Negotiating MTU 247...")
                    onConnectionChanged(ConnectionStatus.CONNECTING)

                    // MTU fallback guard: If motorcycle TFT doesn't respond to MTU negotiation within 1.2s,
                    // proceed to discover services directly so connection never stalls.
                    mtuFallbackJob?.cancel()
                    mtuFallbackJob = scope.launch {
                        delay(1200)
                        if (gatt === bluetoothGatt && writeChar == null && !servicesDiscoveryStarted) {
                            LogStore.logEvent("MTU negotiation timeout or unsupported by dash. Discovering services directly...")
                            startServiceDiscoveryOnce(gatt)
                        }
                    }

                    val mtuRequested = try { gatt.requestMtu(247) } catch (_: Exception) { false }
                    if (!mtuRequested) {
                        LogStore.logEvent("requestMtu(247) returned false, discovering services immediately...")
                        startServiceDiscoveryOnce(gatt)
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    handleGattLinkDrop(gatt, status, wasError = false)
                }
            } else {
                handleGattLinkDrop(gatt, status, wasError = true)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                negotiatedMtu = mtu
            }
            LogStore.logEvent("MTU set to $mtu (status=$status, active=$negotiatedMtu). Discovering bike services...")
            startServiceDiscoveryOnce(gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== bluetoothGatt) return
            if (handshakeStarted) return

            if (status != BluetoothGatt.GATT_SUCCESS) {
                LogStore.logEvent("Service discovery failed (status=$status). Tearing down half-open GATT link.")
                handleGattLinkDrop(gatt, status, wasError = true)
                return
            }

            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                LogStore.logEvent("Bike Service UUID not found on device. Tearing down link.")
                handleGattLinkDrop(gatt, BluetoothGatt.GATT_FAILURE, wasError = true)
                return
            }

            val controlChar = service.getCharacteristic(CONTROL_UUID)
            if (controlChar == null) {
                LogStore.logEvent("Bike Control Characteristic not found on device. Tearing down link.")
                handleGattLinkDrop(gatt, BluetoothGatt.GATT_FAILURE, wasError = true)
                return
            }

            handshakeStarted = true
            writeChar = controlChar
            LogStore.logEvent("Bike Service located. Subscribing to telemetry notifications via queue...")

            NOTIFY_UUIDS.forEach { uuid ->
                val char = service.getCharacteristic(uuid)
                if (char != null) {
                    gatt.setCharacteristicNotification(char, true)
                    val desc = char.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
                    if (desc != null) {
                        enqueueDesc(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE, "CCCD ${uuid.toString().substring(0, 8)}")
                    }
                }
            }

            // Any additional notify characteristics
            service.characteristics.filter {
                it.uuid !in NOTIFY_UUIDS && (it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
            }.forEach { char ->
                gatt.setCharacteristicNotification(char, true)
                val desc = char.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
                if (desc != null) {
                    enqueueDesc(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE, "CCCD extra ${char.uuid.toString().substring(0, 8)}")
                }
            }

            // Enqueue Handshake execution once all descriptors have been successfully written!
            enqueueAction("StartHandshake") {
                if (gatt !== bluetoothGatt) return@enqueueAction
                preHandshakeTimeoutJob?.cancel()
                preHandshakeTimeoutJob = null
                if (negotiatedMtu < 40 && !mtuUpgradeRetried) {
                    mtuUpgradeRetried = true
                    try { gatt.requestMtu(247) } catch (_: Exception) {}
                    LogStore.logEvent("Link MTU is $negotiatedMtu; one more MTU 247 request before the handshake")
                }
                LogStore.logEvent("Subscribed to all telemetry streams. Executing bike handshake...")
                applyConnectionPriorityIfNeeded(gatt)
                onConnectionChanged(ConnectionStatus.CONNECTED)
                runHandshake(gatt)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val token: Long
            synchronized(queueLock) {
                if (gatt !== bluetoothGatt || waiting != WAIT_DESCRIPTOR) return
                token = currentOpToken
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                LogStore.logEvent("Descriptor write failed, status $status")
            }
            opDone(token)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val token: Long
            synchronized(queueLock) {
                if (gatt !== bluetoothGatt || waiting != WAIT_WRITE) return
                token = currentOpToken
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                val failures = ++consecutiveWriteFailures
                LogStore.logEvent("Characteristic write failed, status $status (streak=$failures)")
                if (failures >= 3) {
                    consecutiveWriteFailures = 0
                    opDone(token)
                    rebuildLink(gatt, "3 consecutive write failures (last status=$status)")
                    return
                }
            } else {
                consecutiveWriteFailures = 0
            }
            opDone(token)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (gatt !== bluetoothGatt) return
            markLinkAlive()
            val data = characteristic.value
            if (data != null && data.isNotEmpty()) {
                parseFrame(data)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== bluetoothGatt) return
            markLinkAlive()
            if (value.isNotEmpty()) {
                parseFrame(value)
            }
        }

        /** One frame from the bike proves telemetry and the link are both alive. */
        private fun markLinkAlive() {
            val now = android.os.SystemClock.elapsedRealtime()
            lastDataTimestamp = now
            lastLinkAliveAt = now
            rssiProbePendingSince = 0L
            probesWithoutData = 0
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                // A radio answer proves the GATT link only. It is NOT telemetry.
                // Do not refresh lastDataTimestamp, or a silent bike looks healthy forever.
                rssiProbePendingSince = 0L
                probesWithoutData++
            }
        }
    }

    // ── Queue Management ──

    private fun enqueueWrite(data: ByteArray, label: String, urgent: Boolean) {
        // Frames from a dead link must not be kept: they would be sent at the start of the next link.
        if (bluetoothGatt == null) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastNoLinkLogAt > 10_000L) {
                lastNoLinkLogAt = now
                LogStore.logEvent("Write dropped, no link: $label")
            }
            return
        }
        synchronized(queueLock) {
            if (urgent) {
                val type = data[0].toInt() and 0xFF
                // Deduplicate: a newer frame of the same type replaces one still waiting in urgent lane
                val it = urgentQueue.iterator()
                while (it.hasNext()) {
                    val existing = it.next().data
                    val existingType = existing[0].toInt() and 0xFF
                    if (existingType == type) {
                        if (type == 0x12) {
                            // Frame 0x12 category is at byte 9 (1=Call, 6=Mail): only replace matching category
                            val existingCat = if (existing.size > 9) existing[9].toInt() and 0xFF else 0
                            val newCat = if (data.size > 9) data[9].toInt() and 0xFF else 0
                            if (existingCat == newCat) {
                                it.remove()
                            }
                        } else {
                            it.remove()
                        }
                    }
                }
                urgentQueue.add(QueuedFrame(data, label))
            } else {
                normalQueue.add(GattOp.WriteFrame(QueuedFrame(data, label), urgent = false))
            }
            if (!busy) next()
        }
    }

    private fun enqueueDesc(desc: BluetoothGattDescriptor, value: ByteArray, label: String) {
        if (bluetoothGatt == null) return
        synchronized(queueLock) {
            normalQueue.add(GattOp.WriteDesc(desc, value, label))
            if (!busy) next()
        }
    }

    private fun enqueueAction(name: String, block: () -> Unit) {
        if (bluetoothGatt == null) return
        synchronized(queueLock) {
            normalQueue.add(GattOp.Action(name, block))
            if (!busy) next()
        }
    }

    private fun next() {
        synchronized(queueLock) {
            val gatt = bluetoothGatt
            if (gatt == null) {
                busy = false
                waiting = WAIT_NONE
                return
            }

            // Serve urgent lane first (dash arrows, status, notifications)
            val urgentFrame = urgentQueue.removeFirstOrNull()
            if (urgentFrame != null) {
                busy = true
                currentOpStartedAt = android.os.SystemClock.elapsedRealtime()
                executeWrite(urgentFrame, urgent = true)
                return
            }

            val normalOp = normalQueue.removeFirstOrNull()
            if (normalOp != null) {
                busy = true
                currentOpStartedAt = android.os.SystemClock.elapsedRealtime()
                when (normalOp) {
                    is GattOp.WriteFrame -> executeWrite(normalOp.frame, urgent = false)
                    is GattOp.WriteDesc -> executeWriteDesc(normalOp)
                    is GattOp.Action -> {
                        val token = ++currentOpToken
                        // A failing action must never leave the queue busy forever.
                        try {
                            normalOp.block()
                        } catch (e: Exception) {
                            LogStore.logEvent("Queue action '${normalOp.name}' failed: ${e.message}")
                        }
                        opDone(token)
                    }
                }
                return
            }

            busy = false
            waiting = WAIT_NONE
        }
    }

    private fun executeWrite(frame: QueuedFrame, urgent: Boolean) {
        val gatt = bluetoothGatt
        val control = writeChar ?: gatt?.getService(SERVICE_UUID)?.getCharacteristic(CONTROL_UUID)
        val token = ++currentOpToken
        if (gatt == null || control == null) {
            LogStore.logEvent("Write dropped, not connected: ${frame.label}")
            opDone(token)
            return
        }
        val maxPayload = (negotiatedMtu - 3).coerceAtLeast(20)
        if (frame.data.size > maxPayload) {
            if (!mtuUpgradeRetried) {
                mtuUpgradeRetried = true
                try { gatt.requestMtu(247) } catch (_: Exception) {}
                LogStore.logEvent(
                    "MTU is $negotiatedMtu: ${frame.label} (${frame.data.size}B) exceeds $maxPayload B; requested MTU 247 while attempting queued write"
                )
            } else {
                LogStore.logDebug(
                    "BleGatt",
                    "MTU is $negotiatedMtu: sending ${frame.label} (${frame.data.size}B) via WRITE_TYPE_DEFAULT"
                )
            }
        }

        waiting = WAIT_WRITE
        val timeoutMs = BleConnectionPolicy.computeWriteTimeoutMs(isPhoneCallOngoing())
        opTimeoutJob?.cancel()
        opTimeoutJob = scope.launch {
            delay(timeoutMs)
            val shouldAdvance = synchronized(queueLock) {
                currentOpToken == token && waiting == WAIT_WRITE
            }
            if (shouldAdvance) {
                LogStore.logWarn("BleGatt", "GATT write timed out (${frame.label}) after ${timeoutMs}ms")
                // Enqueue at most one retry at the front ONLY if no newer frame of the same opcode/category was queued.
                if (BleConnectionPolicy.shouldResendTimedOutFrame(urgent, frame.retried) &&
                    !frame.label.contains("NavKeepAlive") &&
                    bluetoothGatt != null
                ) {
                    val resend = QueuedFrame(frame.data, "${frame.label} [resend]", retried = true)
                    synchronized(queueLock) {
                        if (urgent) {
                            val type = frame.data[0].toInt() and 0xFF
                            val cat = if (type == 0x12 && frame.data.size > 9) frame.data[9].toInt() and 0xFF else -1
                            val superseded = urgentQueue.any { queued ->
                                val qType = queued.data[0].toInt() and 0xFF
                                qType == type && (type != 0x12 || (queued.data.size > 9 && (queued.data[9].toInt() and 0xFF) == cat))
                            }
                            if (!superseded) {
                                urgentQueue.addFirst(resend)
                                LogStore.logEvent("Requeued timed-out frame once: ${frame.label}")
                            }
                        } else {
                            normalQueue.add(GattOp.WriteFrame(resend, false))
                            LogStore.logEvent("Requeued timed-out frame once: ${frame.label}")
                        }
                    }
                }
                opDone(token)
            }
        }

        val rc = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(control, frame.data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                control.value = frame.data
                @Suppress("DEPRECATION")
                if (gatt.writeCharacteristic(control)) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE
            }
        } catch (e: Exception) {
            LogStore.logEvent("TX ${frame.label} exception: ${e.message}")
            BluetoothGatt.GATT_FAILURE
        }

        if (rc == WRITE_BUSY) {
            // Android still busy with an earlier write or motorcycle radio is servicing SCO call audio
            waiting = WAIT_NONE
            opTimeoutJob?.cancel()
            opTimeoutJob = null

            val callOngoing = isPhoneCallOngoing()
            // Retry backing off
            if (++busyRetries < 20) {
                if (urgent) {
                    urgentQueue.addFirst(frame)
                } else {
                    normalQueue.addFirst(GattOp.WriteFrame(frame, false))
                }
                scope.launch {
                    val delayMs = if (callOngoing) 220L else 100L
                    delay(delayMs)
                    synchronized(queueLock) {
                        if (currentOpToken == token && bluetoothGatt != null) {
                            busy = false
                            next()
                        }
                    }
                }
            } else {
                busyRetries = 0
                val frameId = frame.data[0].toInt() and 0xFF
                if (frameId == 0x12 || frameId == 0x14) {
                    LogStore.logEvent("Bluetooth write busy limit reached for critical frame ${frame.label}: rebuilding link")
                    opDone(token)
                    rebuildLink(gatt, "write busy limit reached for ${frame.label}")
                } else {
                    LogStore.logEvent("Bluetooth write busy limit reached for ${frame.label}: discarding frame to preserve connection")
                    opDone(token)
                }
            }
            return
        }

        busyRetries = 0
        if (rc != BluetoothGatt.GATT_SUCCESS) {
            LogStore.logWarn("BleGatt", "TX ${frame.label} failed with rc=$rc")
            opDone(token)
        } else {
            // Local TX acceptance only proves the OS stack accepted the write, not that the bike is alive.
            if ((frame.data[0].toInt() and 0xFF) == 0x13) {
                lastPhoneStatusSentMs = android.os.SystemClock.elapsedRealtime()
            }
            LogStore.logFrame("TX", frame.data[0].toInt() and 0xFF, frame.data.joinToString("") { "%02X".format(it) })
        }
    }

    private fun executeWriteDesc(op: GattOp.WriteDesc) {
        val gatt = bluetoothGatt
        val token = ++currentOpToken
        if (gatt == null) {
            opDone(token)
            return
        }
        waiting = WAIT_DESCRIPTOR
        opTimeoutJob?.cancel()
        opTimeoutJob = scope.launch {
            delay(OP_TIMEOUT_MS)
            val shouldAdvance = synchronized(queueLock) {
                currentOpToken == token && waiting == WAIT_DESCRIPTOR
            }
            if (shouldAdvance) {
                LogStore.logEvent("Descriptor write timed out (${op.label}), continuing...")
                opDone(token)
            }
        }

        val rc = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(op.desc, op.value)
            } else {
                @Suppress("DEPRECATION")
                op.desc.value = op.value
                @Suppress("DEPRECATION")
                if (gatt.writeDescriptor(op.desc)) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE
            }
        } catch (e: Exception) {
            LogStore.logEvent("Write descriptor exception (${op.label}): ${e.message}")
            BluetoothGatt.GATT_FAILURE
        }

        if (rc != BluetoothGatt.GATT_SUCCESS) {
            LogStore.logEvent("Write descriptor failed (${op.label}): rc=$rc")
            opDone(token)
        }
    }

    private fun opDone(expectedToken: Long) {
        synchronized(queueLock) {
            if (expectedToken != currentOpToken) return
            currentOpToken++
            opTimeoutJob?.cancel()
            opTimeoutJob = null
            waiting = WAIT_NONE
            currentOpStartedAt = 0L
        }
        scope.launch {
            // Give eSCO voice audio breathing room during calls so the shared 2.4 GHz radio doesn't hit LSTO
            val pacingMs = if (isPhoneCallOngoing()) 300L else 50L
            delay(pacingMs)
            synchronized(queueLock) {
                if (bluetoothGatt != null) {
                    busy = false
                    next()
                } else {
                    busy = false
                    waiting = WAIT_NONE
                }
            }
        }
    }

    private fun cleanUpConnection() {
        directConnectTimeoutJob?.cancel()
        directConnectTimeoutJob = null
        mtuFallbackJob?.cancel()
        mtuFallbackJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        preHandshakeTimeoutJob?.cancel()
        preHandshakeTimeoutJob = null
        synchronized(queueLock) {
            currentOpToken++
            opTimeoutJob?.cancel()
            opTimeoutJob = null
            urgentQueue.clear()
            normalQueue.clear()
            busy = false
            waiting = WAIT_NONE
            busyRetries = 0
        }
        isGattConnectedOrHandshaking = false
        isDirectConnectInProgress = false
        servicesDiscoveryStarted = false
        handshakeStarted = false
        lastConnectionPriorityApplied = -1
        rssiProbePendingSince = 0L
        currentOpStartedAt = 0L
        probesWithoutData = 0
        consecutiveWriteFailures = 0
        mtuUpgradeRetried = false
        // isTftCallIndicatorShown is NOT reset here: it describes what the TFT shows, which survives a link drop.
        // The handshake sends a call clear when no call is active, so the TFT can never stay on the call screen.
        writeChar = null
        frameParser.reset()
        negotiatedMtu = 23
    }

    private fun runHandshake(gatt: BluetoothGatt) {
        fun sendSimpleFrame(frameId: Byte, len: Byte, label: String) {
            val frame = ByteArray(15) { 0xFF.toByte() }
            frame[0] = frameId
            frame[1] = len
            frame[2] = (seqCounter.getAndIncrement() and 0xFF).toByte()
            enqueueWrite(frame, label, urgent = false)
        }

        LogStore.logDebug(
            "BleGatt",
            "Handshake start: mtu=$negotiatedMtu call=${isPhoneCallOngoing()} " +
                "pendingExtNav=${com.kalaiselvan.ride.notifications.BikeNotificationListenerService.hasActiveExternalNav()}"
        )

        sendSimpleFrame(0x03.toByte(), 0x0C.toByte(), "0x03 DTCs")
        sendSimpleFrame(0x40.toByte(), 0x0C.toByte(), "0x40 InfoConfig")
        sendSimpleFrame(0x1A.toByte(), 0x0C.toByte(), "0x1A FuelUnits")
        sendSimpleFrame(0x1D.toByte(), 0x0C.toByte(), "0x1D ModelYear")
        sendSimpleFrame(0x47.toByte(), 0x0C.toByte(), "0x47 MainUnit")

        // Send Device Info frame (0x0B, Phone Model Name 35 bytes)
        val phoneName = android.os.Build.MODEL ?: "Android"
        enqueueWrite(buildPhoneNameFrame(phoneName), "0x0B PhoneName($phoneName)", urgent = false)

        sendSimpleFrame(0x41.toByte(), 0x0C.toByte(), "0x41 Battery/Fuel")

        sendInitial1B()
        sendInitial48()
        sendInitial1E()

        // Start Live Ride Log stream
        startRideLog()

        sendInitial08()
        sendSimpleFrame(0x45.toByte(), 0x0C.toByte(), "0x45 TripSummary")

        // Send 0x42
        val f42 = ByteArray(15) { 0xFF.toByte() }
        f42[0] = 0x42.toByte()
        f42[1] = 0x0C.toByte()
        f42[2] = (seqCounter.getAndIncrement() and 0xFF).toByte()
        f42[3] = 0x01.toByte()
        enqueueWrite(f42, "0x42 LiveStreamAck", urgent = false)

        LogStore.logEvent("Handshake sequence queued! Live telemetry unlocked.")

        // Immediately send phone status so cluster battery icon illuminates promptly on connect
        sendPhoneStatus()

        // Sync any already-ongoing phone call or active notifications onto TFT right away.
        // A new link (for example after the bike is turned off and on) must not trust the old
        // call flags: read the real call sources again first, or the TFT stays on the call icon.
        startTelephonyMonitoring()
        com.kalaiselvan.ride.notifications.BikeNotificationListenerService.resyncCallKeysFromSystem()
        if (CallStateResolver.shouldClearStaleCallState(callInputs())) {
            LogStore.logEvent("Handshake: clearing stale call state before nav restore ${callStateBreakdown()}")
            updateCallState { it.copy(appFlag = false, notifFlag = false, tftShown = false) }
        }
        reconcileCallState()
        com.kalaiselvan.ride.notifications.BikeNotificationListenerService.syncActiveNotificationsToBike()

        // Always clear the call screen when no call is active, so a call that ended while the link was
        // down can never leave the TFT stuck on the call screen.
        if (!isPhoneCallOngoing()) {
            forceClearCallIndicator()
        }

        // Immediate check: if there is an active navigation turn already waiting (and not in a call), send it right away;
        // otherwise clear any residual arrow on the TFT cluster.
        if (!isPhoneCallOngoing()) {
            val hasOla = com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value
            val hasExt = com.kalaiselvan.ride.notifications.BikeNotificationListenerService.hasActiveExternalNav()
            if (hasOla || hasExt || activeNavState != null) {
                restoreCachedNavigation("0x14 InitialNav")
            } else {
                sendNavigationClear()
            }
        }

        startHeartbeat()
        startWatchdog()
    }

    fun restoreCachedNavigation(tag: String = "0x14 NavRestore") {
        val olaSnap = com.kalaiselvan.ride.navigation.OlaNavEngine.getCurrentTftSnapshot()
        if (olaSnap != null) {
            val state = NavState(olaSnap.mode, olaSnap.icon, olaSnap.distanceMeters, olaSnap.unit)
            activeNavState = state
            val frame = buildNavigationPacket(state.mode, state.icon, state.distance, state.unit)
            enqueueWrite(frame, tag, urgent = true)
            return
        }
        val prefs = AppPreferences.getInstance(context).userPreferences.value
        val externalActive = prefs.turnByTurnNav &&
            prefs.navSource == com.kalaiselvan.ride.preferences.NavSource.DEFAULT_MAP &&
            com.kalaiselvan.ride.notifications.BikeNotificationListenerService.hasActiveExternalNav()
        val nav = if (externalActive) {
            activeNavState ?: com.kalaiselvan.ride.notifications.BikeNotificationListenerService.cachedNav?.let {
                NavState(it.mode, it.icon, it.distance, it.unit).also { s -> activeNavState = s }
            }
        } else {
            activeNavState = null
            null
        }
        if (nav != null && nav.mode != 3) {
            val frame = buildNavigationPacket(nav.mode, nav.icon, nav.distance, nav.unit)
            enqueueWrite(frame, tag, urgent = true)
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            var tick = 0
            while (isActive) {
                delay(1000)
                tick++

                reconcileCallState()
                val callOngoing = isPhoneCallOngoing()

                // Continuous 1-second navigation refresh (1 Hz) outside calls.
                // During a call (eSCO audio active), pause 0x14/0x48/0x1B to avoid starving the 2.4 GHz radio.
                if (!callOngoing) {
                    restoreCachedNavigation("0x14 NavKeepAlive")
                }

                // Phone Status (battery % / charging) pulse to motorcycle TFT:
                // Every 3s normally, relaxed to every 6s during a call to give eSCO voice audio headroom.
                val statusInterval = if (callOngoing) 6 else 3
                if (tick % statusInterval == 0) {
                    sendPhoneStatus()
                    if (!callOngoing) {
                        sendInitial48()
                        sendInitial1B()
                    }
                }
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(5000)
                val gatt = bluetoothGatt ?: continue
                val callOngoing = isPhoneCallOngoing()
                val now = android.os.SystemClock.elapsedRealtime()
                val telemetryIdle = now - lastDataTimestamp
                val echoIdle = if (lastEchoTimestamp > 0L) now - lastEchoTimestamp else Long.MAX_VALUE
                val pendingSince = rssiProbePendingSince
                val probePending = if (pendingSince > 0L) now - pendingSince else 0L

                // One DEBUG snapshot per minute proves the watchdog runs and shows the idle timers.
                LogStore.logDebugThrottled(
                    "watchdog_tick",
                    "BleGatt",
                    "Watchdog tick: telemetryIdle=${telemetryIdle / 1000}s " +
                        "echoIdle=${if (echoIdle == Long.MAX_VALUE) "none" else "${echoIdle / 1000}s"} " +
                        "probePending=${probePending / 1000}s probesWithoutData=$probesWithoutData " +
                        "call=$callOngoing qBusy=$busy ${callStateBreakdown()}",
                    minIntervalMs = 60_000L
                )

                // Guard: one stuck queued operation must never block all traffic forever.
                forceQueueIfStalled(now)

                when (BleConnectionPolicy.computeLinkVitalityAction(
                    callOngoing = callOngoing,
                    telemetryIdleMs = telemetryIdle,
                    echoIdleMs = echoIdle,
                    probePendingMs = probePending,
                    probesWithoutData = probesWithoutData
                )) {
                    LinkVitalityAction.NONE -> {}
                    LinkVitalityAction.REFRESH_PHONE_STATUS -> {
                        // A call stops telemetry, so the 0x13 echo is the health signal. Ask for one.
                        LogStore.logEvent("Watchdog: call active and no 0x13 echo for ${echoIdle / 1000}s. Asking the bike for an echo...")
                        sendPhoneStatus(healthProbe = true)
                    }
                    LinkVitalityAction.PROBE_RSSI -> {
                        rssiProbePendingSince = now
                        LogStore.logEvent("Watchdog: telemetry idle for ${telemetryIdle / 1000}s. Queueing RSSI probe...")
                        probeRssiThroughQueue(gatt)
                    }
                    LinkVitalityAction.REBUILD -> {
                        rssiProbePendingSince = 0L
                        val reason = when {
                            callOngoing -> "no telemetry or 0x13 echo for ${echoIdle / 1000}s in a call"
                            probesWithoutData >= BleConnectionPolicy.MAX_PROBES_WITHOUT_DATA -> "radio answers but telemetry is stuck"
                            else -> "no answer to the RSSI probe for ${probePending / 1000}s"
                        }
                        rebuildLink(gatt, reason)
                    }
                }
            }
        }
    }

    /**
     * Reads RSSI through the serialized queue. Android rejects a new GATT request while one is running,
     * so a false result proves nothing about the link. Never close the link for it.
     */
    private fun probeRssiThroughQueue(gatt: BluetoothGatt) {
        enqueueAction("RssiProbe") {
            if (gatt !== bluetoothGatt) return@enqueueAction
            val ok = try {
                gatt.readRemoteRssi()
            } catch (e: Exception) {
                LogStore.logEvent("Watchdog RSSI probe error: ${e.message}")
                false
            }
            if (!ok) {
                LogStore.logEvent("Watchdog: readRemoteRssi() returned false. Keeping link open, retrying later.")
                rssiProbePendingSince = 0L
                probesWithoutData++
            }
        }
    }

    /** Frees the queue slot when one operation blocks every other frame. */
    private fun forceQueueIfStalled(now: Long) {
        val startedAt = currentOpStartedAt
        val stalled = BleConnectionPolicy.shouldForceQueueUnstall(
            busy = busy,
            opElapsedMs = if (startedAt > 0L) now - startedAt else 0L
        )
        if (!stalled) return

        LogStore.logEvent("Watchdog: write queue stalled for ${(now - startedAt) / 1000}s. Resetting queue slot.")
        synchronized(queueLock) {
            currentOpToken++
            opTimeoutJob?.cancel()
            opTimeoutJob = null
            waiting = WAIT_NONE
            busy = false
            busyRetries = 0
            currentOpStartedAt = 0L
        }
        scope.launch {
            delay(50)
            synchronized(queueLock) {
                if (bluetoothGatt != null) next() else busy = false
            }
        }
    }

    /** Closes a stuck link and starts a fresh one. */
    private fun rebuildLink(gatt: BluetoothGatt, reason: String) {
        if (gatt !== bluetoothGatt) return
        LogStore.logEvent("Watchdog: rebuilding link ($reason)")
        probesWithoutData = 0
        scope.launch(Dispatchers.Main) {
            if (gatt === bluetoothGatt) {
                handleGattLinkDrop(gatt, BluetoothGatt.GATT_FAILURE, wasError = true)
            }
        }
    }

    /**
     * When every fast retry failed, keep trying slowly. The bike may still think the app is
     * connected and never advertise, so an advertisement cannot be the only way back.
     */
    private fun armSlowRecovery(reason: String) {
        if (manualDisconnect || slowRetryJob?.isActive == true) return
        val mac = lastMac ?: AppPreferences.getInstance(context).userPreferences.value.lastBikeMac
        if (mac.isBlank() || !BluetoothAdapter.checkBluetoothAddress(mac)) return

        slowRetryAttempts = 0
        isSlowRecoveryArmed = true
        LogStore.logEvent("Slow recovery armed ($reason). Retrying every ${BleConnectionPolicy.SLOW_RETRY_INTERVAL_MS / 1000}s.")
        slowRetryJob = scope.launch {
            while (isActive && BleConnectionPolicy.shouldKeepSlowRecovery(manualDisconnect, slowRetryAttempts)) {
                delay(BleConnectionPolicy.SLOW_RETRY_INTERVAL_MS)
                if (isConnected || isGattConnectedOrHandshaking) break
                slowRetryAttempts++
                LogStore.logEvent("Slow recovery attempt $slowRetryAttempts to $mac")
                withContext(Dispatchers.Main) {
                    if (!manualDisconnect && !isConnected && !isGattConnectedOrHandshaking) {
                        val stalePending = bluetoothGatt
                        if (stalePending != null) {
                            bluetoothGatt = null
                            cleanUpConnection()
                            closeGattSafely(stalePending, callDisconnect = true)
                        }
                        connect(mac, isAutoConnect = true, isDirect = false)
                    }
                }
                delay(5000)
                if (isConnected || isGattConnectedOrHandshaking) break
            }
            val connectedNow = isConnected || isGattConnectedOrHandshaking
            if (!connectedNow) {
                withContext(Dispatchers.Main) {
                    val dangling = bluetoothGatt
                    if (dangling != null && !isConnected && !isGattConnectedOrHandshaking) {
                        bluetoothGatt = null
                        cleanUpConnection()
                        closeGattSafely(dangling, callDisconnect = true)
                        onConnectionChanged(ConnectionStatus.DISCONNECTED)
                    }
                }
            }
            isSlowRecoveryArmed = false
            LogStore.logEvent("Slow recovery stopped after $slowRetryAttempts attempts (connected=$connectedNow).")
            onSlowRecoveryFinished?.invoke()
        }
    }

    /** True when a Bluetooth SCO / LE Audio headset (TWS or helmet intercom) is active or connecting. */
    private fun isBluetoothScoActive(): Boolean {
        if (scoAudioState == android.media.AudioManager.SCO_AUDIO_STATE_CONNECTED ||
            scoAudioState == android.media.AudioManager.SCO_AUDIO_STATE_CONNECTING
        ) {
            return true
        }
        val am = try {
            context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        } catch (_: Exception) {
            null
        } ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devType = am.communicationDevice?.type
                devType == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    devType == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    @Suppress("DEPRECATION") am.isBluetoothScoOn
            } else {
                @Suppress("DEPRECATION") am.isBluetoothScoOn
            }
        } catch (_: Exception) {
            false
        }
    }

    /** True when either cellular telephony or VoIP (WhatsApp, Telegram, etc.) audio is in a call. */
    private fun isAnyCallOrVoipActive(): Boolean {
        if (isPhoneCallOngoing()) return true
        val am = try {
            context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        } catch (_: Exception) {
            null
        } ?: return false
        val mode = am.mode
        return mode == android.media.AudioManager.MODE_IN_CALL ||
            mode == android.media.AudioManager.MODE_IN_COMMUNICATION ||
            mode == android.media.AudioManager.MODE_RINGTONE
    }

    /** Cleanly disconnects BLE before eSCO causes Error 8 (LSTO) so the bike TFT does not freeze. */
    private fun disconnectForBtScoCallIfNeeded(gatt: BluetoothGatt?) {
        val targetToClose: BluetoothGatt
        synchronized(callStateLock) {
            if (gatt == null || gatt !== bluetoothGatt || !isConnected || disconnectedForBtCall || manualDisconnect) return
            val enabled = AppPreferences.getInstance(context).userPreferences.value.autoReconnectAfterOutgoingCall
            if (!enabled) return
            if (!isAnyCallOrVoipActive() || !isBluetoothScoActive()) return

            LogStore.logEvent("BT SCO call/VoIP active (Auto-Reconnect enabled): cleanly disconnecting BLE to prevent TFT freeze.")
            disconnectedForBtCall = true
            targetToClose = gatt
            bluetoothGatt = null
        }
        isActivelyReconnecting = false
        reconnectJob?.cancel()
        reconnectJob = null
        slowRetryJob?.cancel()
        slowRetryJob = null
        isSlowRecoveryArmed = false
        cleanUpConnection()
        // Send disconnect() first and let onConnectionStateChange (or a 500ms fallback) call close(),
        // so the controller actually transmits LL_TERMINATE_IND to the bike before closing the GATT client.
        try {
            targetToClose.disconnect()
        } catch (_: Exception) {}
        scope.launch {
            delay(500)
            try { targetToClose.close() } catch (_: Exception) {}
        }
        onConnectionChanged(ConnectionStatus.DISCONNECTED)
    }

    /** Watches the call state even while the link is down, so a call end still recovers the bike. */
    private fun startCallWatch() {
        if (callWatchJob?.isActive == true) return
        callWatchJob = scope.launch {
            while (isActive) {
                delay(1000)
                if (manualDisconnect) continue
                disconnectForBtScoCallIfNeeded(bluetoothGatt)
                if (disconnectedForBtCall && !isAnyCallOrVoipActive() && !isBluetoothScoActive()) {
                    onCallEnded()
                    continue
                }
                if (markCallEndedIfNeeded()) onCallEnded()
            }
        }
    }

    /** Returns true exactly once per call end, from whichever source sees it first. */
    private fun markCallEndedIfNeeded(): Boolean {
        synchronized(callStateLock) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (isPhoneCallOngoing()) {
                wasCallOngoing = true
                return false
            }
            if (!wasCallOngoing) return false
            if (now - lastCallRecoveryAtMs < 3000L) return false
            wasCallOngoing = false
            lastCallRecoveryAtMs = now
            return true
        }
    }

    private fun cancelConnectionJobs() {
        preHandshakeTimeoutJob?.cancel()
        preHandshakeTimeoutJob = null
        slowRetryJob?.cancel()
        slowRetryJob = null
        isSlowRecoveryArmed = false
        callWatchJob?.cancel()
        callWatchJob = null
        slowRetryAttempts = 0
    }

    private fun reconnect() {
        val mac = lastMac
        disconnect()
        if (mac != null) {
            scope.launch {
                delay(2000)
                connect(mac)
            }
        }
    }

    fun requestShiftLampRead() {
        if (bluetoothGatt != null && writeChar != null) {
            sendInitial1B()
            LogStore.logEvent("Manual request: reading Shift-Up Lamp from dash")
        }
    }

    /** Pure decoder that turns one inbound notification into telemetry packets and side-effect requests. */
    private val frameParser = BikeFrameParser()

    /** Counters for the periodic RX progress line in the exported log. */
    private var rxFrameCount = 0
    private var rxBytesTotal = 0

    private fun parseFrame(data: ByteArray) {
        val frameId = data[0].toInt() and 0xFF
        val hex = data.joinToString("") { "%02X".format(it) }
        LogStore.logFrame("RX", frameId, hex)

        // One DEBUG line per 50 frames shows that traffic still flows, without flooding the buffer.
        rxFrameCount++
        rxBytesTotal += data.size
        if (rxFrameCount % 50 == 0) {
            LogStore.logDebug(
                "BleGatt",
                ("RX progress: $rxFrameCount frames / $rxBytesTotal bytes " +
                    "(last 0x%02X, ${data.size}B, mtu=$negotiatedMtu, nav=${activeNavState != null}, " +
                    "call=${isPhoneCallOngoing()})").format(frameId)
            )
        }

        val result = frameParser.parse(data)
        result.logs.forEach { LogStore.logEvent(it) }

        result.shiftLamp?.let { lamp ->
            lastShiftLampStatus = lamp.status
            lastShiftLampLevel = lamp.level
            if (lamp.rpm != null) {
                AppPreferences.getInstance(context).setShiftLampRpm(lamp.rpm)
            }
        }

        if (result.requestClockSync) {
            val allowClockSync = AppPreferences.getInstance(context).userPreferences.value.dashClockSync
            if (allowClockSync) {
                syncDashClock(lastShiftLampStatus, lastShiftLampLevel)
            } else {
                LogStore.logEvent("Dash clock sync skipped (disabled in Settings)")
            }
        }

        if (result.phoneStatusEcho) {
            lastEchoTimestamp = android.os.SystemClock.elapsedRealtime()
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (BleConnectionPolicy.shouldReplyToPhoneStatusEcho(nowElapsed, lastPhoneStatusSentMs)) {
                sendPhoneStatus() // Rate-limited reply to keep TFT alive without echo storm
            }
        }

        if (result.crashImuTriggered) {
            com.kalaiselvan.ride.crash.CrashAlertManager.triggerFromBikeImu()
        }

        result.packets.forEach { onTelemetryReceived(it) }
    }

    private fun sendInitial1B() {
        val frame = ByteArray(15) { 0xFF.toByte() }
        frame[0] = 0x1B.toByte()
        frame[1] = 0x0C.toByte()
        frame[2] = 0x00.toByte() // Byte 2 is always 0x00 for 1B General Settings read
        frame[5] = 0x05.toByte()
        frame[6] = 0x0A.toByte()
        frame[7] = 0x00.toByte()
        enqueueWrite(frame, "0x1B GeneralSettingsRead", urgent = false)
    }

    private fun sendInitial48() {
        val frame = ByteArray(45) { 0xFF.toByte() }
        frame[0] = 0x48.toByte()
        frame[1] = 0x2A.toByte()
        frame[2] = 0x00.toByte() // Byte 2 is ALWAYS 0x00 for 0x48 Vehicle Settings read per bike protocol
        frame[5] = 0x05.toByte()
        frame[6] = 0x09.toByte()
        frame[7] = 0x00.toByte()
        enqueueWrite(frame, "0x48 VehicleSettingsRead", urgent = false)
    }

    private fun sendInitial1E() {
        val frame = ByteArray(45) { 0xFF.toByte() }
        frame[0] = 0x1E.toByte()
        frame[1] = 0x2A.toByte()
        frame[2] = 0x01.toByte() // Byte 2 is 0x01 for 0x1E Service Indicator read per bike protocol
        frame[5] = 0x05.toByte()
        frame[6] = 0x0C.toByte()
        frame[7] = 0x00.toByte()
        frame[15] = 0x05.toByte()
        frame[16] = 0x0D.toByte()
        frame[17] = 0x00.toByte()
        frame[25] = 0x05.toByte()
        frame[26] = 0x0E.toByte()
        frame[27] = 0x00.toByte()
        enqueueWrite(frame, "0x1E MaintenanceRead", urgent = false)
    }

    private fun sendInitial08() {
        // 0x08 meter indication init per bike protocol
        val frame = byteArrayOf(
            0x08.toByte(), 0x0C.toByte(), 0x00.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0x0A.toByte(), 0x08.toByte(), 0x01.toByte(), 0x78.toByte(), 0x03.toByte(),
            0xE8.toByte(), 0x00.toByte(), 0xC8.toByte(), 0x00.toByte(), 0x64.toByte()
        )
        enqueueWrite(frame, "0x08 MeterIndicationInit", urgent = false)
    }

    private fun buildPhoneNameFrame(name: String): ByteArray {
        val utf8 = name.toByteArray(Charsets.UTF_8).let { if (it.size > 24) it.copyOf(24) else it }
        val b = ByteArray(35)
        b[0] = 0x0B.toByte() // 11
        b[1] = 0x20.toByte() // 32
        b[2] = 0x00.toByte()
        b[3] = 0xFF.toByte()
        b[4] = 0xFF.toByte()
        for (part in 0 until 3) {
            val offset = part * 8
            if (offset < utf8.size) {
                b[5 + part * 10] = 0x05.toByte()
                b[6 + part * 10] = (part + 1).toByte()
                val len = Math.min(8, utf8.size - offset)
                System.arraycopy(utf8, offset, b, 7 + part * 10, len)
            }
        }
        return b
    }

    fun startRideLog() {
        val calendar = Calendar.getInstance()
        val day = calendar.get(Calendar.DAY_OF_MONTH).toByte()
        val month = (calendar.get(Calendar.MONTH) + 1).toByte()
        val year = (calendar.get(Calendar.YEAR) % 100).toByte()
        val hour = calendar.get(Calendar.HOUR_OF_DAY).toByte()
        val minute = calendar.get(Calendar.MINUTE).toByte()
        val second = calendar.get(Calendar.SECOND).toByte()

        val frame = ByteArray(15)
        frame[0] = 0x1B.toByte()
        frame[1] = 0x0C.toByte()
        frame[2] = (seqCounter.getAndIncrement() and 0xFF).toByte()
        frame[3] = 0xFF.toByte()
        frame[4] = 0xFF.toByte()
        frame[5] = 0x05.toByte()
        frame[6] = 0x4A.toByte()
        frame[7] = 0x01.toByte() // Start Live Stream
        frame[8] = 0x45.toByte()
        frame[9] = day
        frame[10] = month
        frame[11] = year
        frame[12] = hour
        frame[13] = minute
        frame[14] = second

        enqueueWrite(frame, "0x1B StartRideLog", urgent = false)
        LogStore.logEvent("TFT Start Ride Log Queued: %02d/%02d/%02d %02d:%02d:%02d".format(day, month, year, hour, minute, second))
    }

    fun stopRideLog() {
        val calendar = Calendar.getInstance()
        val day = calendar.get(Calendar.DAY_OF_MONTH).toByte()
        val month = (calendar.get(Calendar.MONTH) + 1).toByte()
        val year = (calendar.get(Calendar.YEAR) % 100).toByte()
        val hour = calendar.get(Calendar.HOUR_OF_DAY).toByte()
        val minute = calendar.get(Calendar.MINUTE).toByte()
        val second = calendar.get(Calendar.SECOND).toByte()

        val frame = ByteArray(15)
        frame[0] = 0x1B.toByte()
        frame[1] = 0x0C.toByte()
        frame[2] = (seqCounter.getAndIncrement() and 0xFF).toByte()
        frame[3] = 0xFF.toByte()
        frame[4] = 0xFF.toByte()
        frame[5] = 0x05.toByte()
        frame[6] = 0x4A.toByte()
        frame[7] = 0x00.toByte() // Stop
        frame[8] = 0x45.toByte()
        frame[9] = day
        frame[10] = month
        frame[11] = year
        frame[12] = hour
        frame[13] = minute
        frame[14] = second

        enqueueWrite(frame, "0x1B StopRideLog", urgent = false)
        LogStore.logEvent("TFT Stop Ride Log Queued")
    }

    /**
     * Bidirectional Dash Clock Sync (Frame 0x1B)
     */
    fun syncDashClock(
        shiftLampStatus: Int = lastShiftLampStatus,
        shiftLampLevel: Int = lastShiftLampLevel,
        force: Boolean = false
    ) {
        val allowSync = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).userPreferences.value.dashClockSync
        if (!force && !allowSync) {
            LogStore.logEvent("Dash Clock Sync skipped (disabled in Settings)")
            return
        }

        val c = Calendar.getInstance()
        val day = c.get(Calendar.DAY_OF_MONTH)
        val month = c.get(Calendar.MONTH) + 1
        val year = c.get(Calendar.YEAR)
        val hour = c.get(Calendar.HOUR_OF_DAY)
        val minute = c.get(Calendar.MINUTE)
        val second = c.get(Calendar.SECOND)

        val frame = ByteArray(15) { 0xFF.toByte() }
        frame[0] = 0x1B.toByte()
        frame[1] = 0x0C.toByte()
        frame[2] = 0x00.toByte()
        frame[5] = 0x05.toByte()
        frame[6] = 0x4A.toByte()
        frame[7] = 0x01.toByte()
        frame[8] = (((shiftLampStatus and 3) shl 6) or (shiftLampLevel and 0x3F)).toByte()
        frame[9] = (day and 0x3F).toByte()
        frame[10] = (month and 0x0F).toByte()
        frame[11] = ((year - 2000) and 0xFF).toByte()
        frame[12] = (hour and 0x1F).toByte()
        frame[13] = (minute and 0x3F).toByte()
        frame[14] = (second and 0x3F).toByte()

        enqueueWrite(frame, "0x1B DashClockSync", urgent = false)
        LogStore.logEvent("Dash Clock Sync sent: %02d/%02d/%04d %02d:%02d:%02d".format(day, month, year, hour, minute, second))
    }

    fun sendPhoneStatus(
        forcedBatteryPct: Int? = null,
        forcedCharging: Boolean? = null,
        healthProbe: Boolean = false
    ) {
        val prefs = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).userPreferences.value
        // A health probe still sends 0x13 when battery mirroring is off: the bike echo is the only
        // way to tell that a silent call-time link is alive.
        if (!prefs.phoneBatteryMirroring && forcedBatteryPct == null && !healthProbe) {
            return
        }
        val batteryStatus: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level: Int = forcedBatteryPct ?: batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 100
        val scale: Int = if (forcedBatteryPct != null) 100 else (batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: 100)
        val batteryPct = if (level != -1 && scale != -1) (level * 100 / scale.toFloat()).toInt() else 100
        val isCharging = forcedCharging ?: (batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING)

        var batteryLevel = when {
            batteryPct <= 10 -> 0
            batteryPct <= 30 -> 1
            batteryPct <= 70 -> 2
            else -> 3
        }
        if (isCharging) batteryLevel = 7 + batteryLevel // Charging states 7..10 per BLE cluster protocol

        // Frame 0x13: Phone Status / Meter Indication (15 bytes, block 0)
        val frame = ByteArray(15) { 0xFF.toByte() }
        frame[0] = 0x13.toByte()
        frame[1] = 0x0C.toByte()
        frame[2] = 0x00.toByte() // Byte 2 is ALWAYS 0x00 for Frame 0x13 per bike protocol
        frame[5] = 0x05.toByte()
        frame[6] = 0x00.toByte()
        frame[7] = ((batteryLevel and 0x0F) shl 4).toByte()
        frame[8] = 0x00.toByte()

        enqueueWrite(frame, "0x13 PhoneStatus(batt=$batteryPct%)", urgent = true)
    }

    /**
     * Send Call or SMS notification mirror packet (Frame 0x12)
     * @param type 1 for Call, 6 for SMS / Mail
     * @param status 0 for Added/Active, 2 for Removed/Clear
     */
    @Volatile
    var callState: CallStateResolver.CallState = CallStateResolver.CallState()
        private set

    // Backward-compatible views onto the consolidated state.
    var isCallActive: Boolean
        get() = callState.appFlag
        private set(value) { callState = callState.copy(appFlag = value) }
    var isTftCallIndicatorShown: Boolean
        get() = callState.tftShown
        private set(value) { callState = callState.copy(tftShown = value) }
    private var notifCallActive: Boolean
        get() = callState.notifFlag
        private set(value) { callState = callState.copy(notifFlag = value) }
    private var telephonyCallActive: Boolean
        get() = callState.telephonyFlag
        private set(value) { callState = callState.copy(telephonyFlag = value) }

    @Volatile
    private var lastCallBreakdown: String? = null

    /** Single mutation point for the consolidated call state. */
    private fun updateCallState(transform: (CallStateResolver.CallState) -> CallStateResolver.CallState): CallStateResolver.CallState {
        val next = transform(callState)
        callState = next
        return next
    }
    @Volatile private var telephonyCallbackRef: Any? = null
    @Volatile private var telephonyRegistered: Boolean = false
    @Volatile private var scoAudioState: Int = android.media.AudioManager.SCO_AUDIO_STATE_DISCONNECTED
    private var scoReceiver: android.content.BroadcastReceiver? = null
    private var audioModeListenerRef: Any? = null
    private var audioCommListenerRef: Any? = null
    private var audioListenersRegistered: Boolean = false

    private fun startAudioAndScoMonitoring() {
        if (audioListenersRegistered) return
        audioListenersRegistered = true
        try {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != android.media.AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                    val state = intent.getIntExtra(
                        android.media.AudioManager.EXTRA_SCO_AUDIO_STATE,
                        android.media.AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    )
                    scoAudioState = state
                    LogStore.logDebug("BleGatt", "SCO audio state updated: $state")
                    if (state == android.media.AudioManager.SCO_AUDIO_STATE_CONNECTING ||
                        state == android.media.AudioManager.SCO_AUDIO_STATE_CONNECTED
                    ) {
                        disconnectForBtScoCallIfNeeded(bluetoothGatt)
                    } else if (state == android.media.AudioManager.SCO_AUDIO_STATE_DISCONNECTED &&
                        disconnectedForBtCall && !isAnyCallOrVoipActive()
                    ) {
                        onCallEnded()
                    }
                }
            }
            val filter = IntentFilter(android.media.AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            scoReceiver = receiver
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
            try {
                val modeListener = android.media.AudioManager.OnModeChangedListener { mode ->
                    if (mode == android.media.AudioManager.MODE_IN_CALL ||
                        mode == android.media.AudioManager.MODE_IN_COMMUNICATION ||
                        mode == android.media.AudioManager.MODE_RINGTONE
                    ) {
                        disconnectForBtScoCallIfNeeded(bluetoothGatt)
                    } else if (mode == android.media.AudioManager.MODE_NORMAL &&
                        disconnectedForBtCall && !isAnyCallOrVoipActive() && !isBluetoothScoActive()
                    ) {
                        onCallEnded()
                    }
                }
                am.addOnModeChangedListener(context.mainExecutor, modeListener)
                audioModeListenerRef = modeListener
            } catch (_: Exception) {}
            try {
                val commListener = android.media.AudioManager.OnCommunicationDeviceChangedListener { device ->
                    val type = device?.type
                    if (type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                    ) {
                        disconnectForBtScoCallIfNeeded(bluetoothGatt)
                    } else if (disconnectedForBtCall && !isAnyCallOrVoipActive() && !isBluetoothScoActive()) {
                        onCallEnded()
                    }
                }
                am.addOnCommunicationDeviceChangedListener(context.mainExecutor, commListener)
                audioCommListenerRef = commListener
            } catch (_: Exception) {}
        }
    }

    private fun stopAudioAndScoMonitoring() {
        if (!audioListenersRegistered) return
        audioListenersRegistered = false
        scoAudioState = android.media.AudioManager.SCO_AUDIO_STATE_DISCONNECTED
        scoReceiver?.let {
            try { context.unregisterReceiver(it) } catch (_: Exception) {}
        }
        scoReceiver = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            (audioModeListenerRef as? android.media.AudioManager.OnModeChangedListener)?.let {
                try { am?.removeOnModeChangedListener(it) } catch (_: Exception) {}
            }
            (audioCommListenerRef as? android.media.AudioManager.OnCommunicationDeviceChangedListener)?.let {
                try { am?.removeOnCommunicationDeviceChangedListener(it) } catch (_: Exception) {}
            }
        }
        audioModeListenerRef = null
        audioCommListenerRef = null
    }

    private fun startTelephonyMonitoring() {
        startAudioAndScoMonitoring()
        if (telephonyRegistered) return
        val hasPhonePermission = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.READ_PHONE_STATE
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasPhonePermission) return

        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager ?: return
        try {
            @Suppress("DEPRECATION")
            updateCallState { it.copy(telephonyFlag = (tm.callState != android.telephony.TelephonyManager.CALL_STATE_IDLE)) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : android.telephony.TelephonyCallback(), android.telephony.TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        onTelephonyCallStateChanged(state)
                    }
                }
                tm.registerTelephonyCallback(context.mainExecutor, cb)
                telephonyCallbackRef = cb
                telephonyRegistered = true
            } else {
                scope.launch(Dispatchers.Main) {
                    if (telephonyRegistered) return@launch
                    @Suppress("DEPRECATION")
                    val listener = object : android.telephony.PhoneStateListener() {
                        @Deprecated("Deprecated in Java")
                        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                            onTelephonyCallStateChanged(state)
                        }
                    }
                    @Suppress("DEPRECATION")
                    tm.listen(listener, android.telephony.PhoneStateListener.LISTEN_CALL_STATE)
                    telephonyCallbackRef = listener
                    telephonyRegistered = true
                }
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {}
    }

    private fun stopTelephonyMonitoring() {
        stopAudioAndScoMonitoring()
        if (!telephonyRegistered) return
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val ref = telephonyCallbackRef
        telephonyRegistered = false
        telephonyCallbackRef = null
        updateCallState { it.copy(telephonyFlag = false) }
        if (tm != null && ref != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ref is android.telephony.TelephonyCallback) {
                    tm.unregisterTelephonyCallback(ref)
                } else if (ref is android.telephony.PhoneStateListener) {
                    @Suppress("DEPRECATION")
                    tm.listen(ref, android.telephony.PhoneStateListener.LISTEN_NONE)
                }
            } catch (_: Exception) {}
        }
    }

    private fun onTelephonyCallStateChanged(state: Int) {
        val wasActive = telephonyCallActive
        val active = (state != android.telephony.TelephonyManager.CALL_STATE_IDLE)
        updateCallState { it.copy(telephonyFlag = active) }
        if (wasActive && !active) {
            // Cellular call ended: clear any lingering dialer notification keys so TFT clears immediately
            updateCallState { it.copy(notifFlag = false) }
            com.kalaiselvan.ride.notifications.BikeNotificationListenerService.clearCallKeys()
        }
        LogStore.logEvent("Telephony call state changed: state=$state (active=$active)")
        reconcileCallState()
        if (!active && markCallEndedIfNeeded()) {
            onCallEnded()
        }
    }

    /**
     * Call-end recovery. A long call can leave the link down and the TFT on the call screen.
     * Always clear the call indicator, resend phone status and navigation, and reconnect if needed.
     */
    private fun onCallEnded() {
        val mac = lastMac ?: AppPreferences.getInstance(context).userPreferences.value.lastBikeMac
        val wasPausedForBtCall = synchronized(callStateLock) {
            if (isAnyCallOrVoipActive() || isBluetoothScoActive() || !disconnectedForBtCall) {
                false
            } else {
                disconnectedForBtCall = false
                true
            }
        }
        // GATT writes must not run on the main thread, so the whole resend happens off it.
        scope.launch {
            if (wasPausedForBtCall) {
                if (manualDisconnect || mac.isBlank() || !BluetoothAdapter.checkBluetoothAddress(mac)) return@launch
                LogStore.logEvent("BT SCO call/VoIP ended: waiting briefly for audio teardown, then auto-reconnecting to $mac.")
                delay(800)
                if (!manualDisconnect && !isAnyCallOrVoipActive() && !isBluetoothScoActive()) {
                    consecutiveFailedConnects = 0
                    consecutiveRapidDisconnects = 0
                    isActivelyReconnecting = true
                    connect(mac, isAutoConnect = false, isDirect = true)
                }
                return@launch
            }
            if (isPhoneCallOngoing()) return@launch
            val now = android.os.SystemClock.elapsedRealtime()
            val linkAlive = bluetoothGatt != null && writeChar != null &&
                (now - lastLinkAliveAt) < BleConnectionPolicy.NORMAL_STALE_LINK_MS

            if (linkAlive) {
                LogStore.logEvent("Call ended: link is up. Resending call clear, phone status and navigation.")
                forceClearCallIndicator()
                sendPhoneStatus()
                sendInitial48()
                sendInitial1B()
                delay(400)
                if (!isPhoneCallOngoing()) restoreCachedNavigation("0x14 CallEndedResend")
                return@launch
            }

            if (manualDisconnect || mac.isBlank() || !BluetoothAdapter.checkBluetoothAddress(mac)) return@launch
            LogStore.logEvent("Call ended: link is down or stale. Forcing a fresh connection to $mac.")
            consecutiveFailedConnects = 0
            consecutiveRapidDisconnects = 0
            isActivelyReconnecting = true
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(300)
                if (!manualDisconnect) connect(mac, isAutoConnect = false, isDirect = true)
            }
        }
    }

    /** Sends frame 0x12 status 2 even when our flag says the TFT never showed the call screen. */
    private fun forceClearCallIndicator() {
        if (isPhoneCallOngoing()) return
        updateCallState { it.copy(tftShown = false) }
        sendNotification(1, 2)
    }

    fun isSystemCallOngoing(): Boolean {
        if (telephonyCallActive) return true
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        if (am != null) {
            val mode = am.mode
            if (mode == android.media.AudioManager.MODE_IN_CALL ||
                mode == android.media.AudioManager.MODE_IN_COMMUNICATION ||
                mode == android.media.AudioManager.MODE_RINGTONE
            ) {
                return true
            }
        }
        val hasPhonePermission = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.READ_PHONE_STATE
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (hasPhonePermission) {
            try {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
                @Suppress("DEPRECATION")
                if (tm != null && tm.callState != android.telephony.TelephonyManager.CALL_STATE_IDLE) {
                    return true
                }
            } catch (_: SecurityException) {} catch (_: Exception) {}
        }
        return false
    }

    /** Reads every real call source once, so the decision is the same in all places. */
    private fun callInputs(): CallStateResolver.Inputs {
        val am = try {
            context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        } catch (_: Exception) {
            null
        }
        val tmCallState = try {
            val hasPhonePermission = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.READ_PHONE_STATE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!hasPhonePermission) {
                -1
            } else {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
                @Suppress("DEPRECATION")
                tm?.callState ?: -1
            }
        } catch (_: Exception) {
            -1
        }
        return CallStateResolver.Inputs(
            appFlag = isCallActive,
            notifFlag = notifCallActive,
            notifKeys = com.kalaiselvan.ride.notifications.BikeNotificationListenerService.hasActiveCallNotification(),
            telephonyFlag = telephonyCallActive,
            audioMode = am?.mode ?: -1,
            tmCallState = tmCallState
        )
    }

    fun isPhoneCallOngoing(): Boolean = CallStateResolver.isCallOngoing(callInputs())

    /**
     * Names every input of [isPhoneCallOngoing] with its current value, so a stuck
     * "call active" state shows which input keeps it on.
     */
    private fun callStateBreakdown(): String {
        val i = callInputs()
        return "callSrc[appFlag=${i.appFlag} notifFlag=${i.notifFlag} notifKeys=${i.notifKeys} " +
            "telephonyFlag=${i.telephonyFlag} tmCallState=${i.tmCallState} audioMode=${i.audioMode} " +
            "tftShown=$isTftCallIndicatorShown]"
    }

    private fun reconcileCallState() {
        val inputs = callInputs()
        // Only the live sources decide here. Stored flags are not inputs, or they could never clear.
        callState = CallStateResolver.reconcile(callState, inputs.notifKeys, inputs.osCall)
        val ongoingNow = inputs.notifKeys || inputs.osCall

        // One line per change proves what turned the call state on or off.
        val breakdown = callStateBreakdown()
        if (breakdown != lastCallBreakdown) {
            lastCallBreakdown = breakdown
            LogStore.logEvent("Call state: ongoing=$ongoingNow $breakdown")
        }

        val gatt = bluetoothGatt
        if (gatt != null && writeChar != null) {
            if (ongoingNow && isBluetoothScoActive() &&
                AppPreferences.getInstance(context).userPreferences.value.autoReconnectAfterOutgoingCall
            ) {
                disconnectForBtScoCallIfNeeded(gatt)
                return
            }
            applyConnectionPriorityIfNeeded(gatt)
            val callNotificationsEnabled = AppPreferences.getInstance(context).userPreferences.value.callNotifications
            when (BleConnectionPolicy.computeCallTransition(isTftCallIndicatorShown, ongoingNow, callNotificationsEnabled)) {
                CallTransitionAction.SHOW_CALL -> {
                    LogStore.logEvent("Call state reconciliation: active call detected -> showing TFT Call icon (0x12)")
                    sendNotification(1, 0)
                }
                CallTransitionAction.CLEAR_CALL -> {
                    LogStore.logEvent("Call state reconciliation: call ended -> clearing TFT Call icon (0x12) & restoring nav")
                    notifCallActive = false
                    sendNotification(1, 2)
                }
                CallTransitionAction.NONE -> {}
            }
        }
    }

    fun sendNotification(type: Int, status: Int) {
        if (type == 1) { // 1 = Call
            if (status == 0) {
                updateCallState { it.copy(notifFlag = true, appFlag = true) }
                applyConnectionPriorityIfNeeded(bluetoothGatt)
                if (isTftCallIndicatorShown) {
                    // Already illuminated on TFT for this call; avoid spamming 0x12 on Dialer chronometer updates
                    return
                }
                updateCallState { it.copy(tftShown = true) }
            } else {
                updateCallState { it.copy(notifFlag = false) }
                if (isSystemCallOngoing()) {
                    // Notification removed while call is still active (e.g. Ringing -> Answered notification swap)
                    updateCallState { it.copy(appFlag = true) }
                    return
                }
                updateCallState { it.copy(appFlag = false, tftShown = false) }
                applyConnectionPriorityIfNeeded(bluetoothGatt)
                scope.launch {
                    delay(300) // Brief delay to let cluster finish clearing call popup
                    if (!isPhoneCallOngoing()) {
                        restoreCachedNavigation("0x14 CallEndedNavRestore")
                    }
                }
            }
        }

        // Frame 0x12 (15 bytes), per BLE cluster notification protocol:
        // 12 08 00 FF FF 0A 12 <status: 0=add, 2=remove> FF <category: 1=call, 6=mail> <state: 1=on, 0=off> 00 00 00 00
        val frame = ByteArray(15)
        frame[0] = 0x12.toByte()
        frame[1] = 0x08.toByte()
        frame[2] = 0x00.toByte()
        frame[3] = 0xFF.toByte()
        frame[4] = 0xFF.toByte()
        frame[5] = 0x0A.toByte()
        frame[6] = 0x12.toByte()
        frame[7] = status.toByte()
        frame[8] = 0xFF.toByte()
        frame[9] = type.toByte()
        frame[10] = (if (status == 0) 1 else 0).toByte()

        if (type == 1 && status == 0) {
            // Delay the initial 0x12 Call icon briefly so it doesn't collide head-on with eSCO/AudioOn setup.
            scope.launch {
                delay(800)
                if (isPhoneCallOngoing() && bluetoothGatt != null) {
                    enqueueWrite(frame, "0x12 Notification(type=$type, status=$status)", urgent = true)
                    LogStore.logEvent("TFT Notification Queued (after eSCO settle): type=$type, status=$status")
                }
            }
            return
        }

        enqueueWrite(frame, "0x12 Notification(type=$type, status=$status)", urgent = true)
        LogStore.logEvent("TFT Notification Queued: type=$type, status=$status")
    }

    /**
     * Clears navigation turn-by-turn instruction on bike TFT cluster.
     */
    fun sendNavigationClear() {
        sendNavigationData(3, 0xFF, 0, 0x0F, instruction = "")
    }

    /**
     * Send Turn-by-Turn Navigation data to the TFT (Frame 0x14, 35 bytes)
     * @param mode 0: Under Navigation, 1: Under Routing, 2: Completed, 3: Clear / No Navigation
     * @param icon Icon ID from bike protocol (0-55)
     * @param distance Distance value in meters (or feet if imperial)
     * @param unit 0: km, 1: m, 2: mile, 3: ft, 4: yd, 15: none
     * @param instruction Optional turn-by-turn guidance instruction text
     */
    fun sendNavigationData(mode: Int, icon: Int, distance: Int, unit: Int = 1, instruction: String = "") {
        if (mode == 3) {
            activeNavState = null
            if (!com.kalaiselvan.ride.navigation.OlaNavEngine.isNavigating.value) {
                com.kalaiselvan.ride.notifications.BikeNotificationListenerService.clearExternalNavCache(context)
            }
            // Remove any pending 0x14 navigation frames so clear is immediate
            synchronized(queueLock) {
                val itUrgent = urgentQueue.iterator()
                while (itUrgent.hasNext()) {
                    if ((itUrgent.next().data[0].toInt() and 0xFF) == 0x14) {
                        itUrgent.remove()
                    }
                }
            }
            val clearFrame = buildNavigationPacket(3, 0xFF, 0, 0x0F)
            enqueueWrite(clearFrame, "0x14 NavClear", urgent = true)
            LogStore.logEvent("TFT Navigation Cleared (Frame 0x14 Mode 3)")
            TelemetryEngine.getInstance(context).updateNavigationState(isActive = false, instruction = "", distanceMeters = 0, iconId = 0)
            return
        }

        activeNavState = NavState(mode, icon, distance, unit)
        val frame = buildNavigationPacket(mode, icon, distance, unit)
        val unitLabel = if (unit == 3) "ft" else "m"
        val distanceInMeters = if (unit == 3) Math.round(distance * 0.3048).toInt() else distance
        enqueueWrite(frame, "0x14 Nav(mode=$mode, icon=$icon, dist=$distance, unit=$unit)", urgent = true)
        LogStore.logEvent("TFT Navigation Queued: mode=$mode, icon=$icon, dist=$distance$unitLabel (unit=$unit)")
        val effectiveInstruction = instruction.ifBlank {
            if (icon == 43) "Destination Arrived" else "Turn in $distance$unitLabel"
        }
        TelemetryEngine.getInstance(context).updateNavigationState(
            isActive = true,
            instruction = effectiveInstruction,
            distanceMeters = distanceInMeters,
            iconId = icon
        )
    }

    private fun buildNavigationPacket(mode: Int, icon: Int, distance: Int, unit: Int): ByteArray {
        val roundedDist = if (distance >= 10) (distance / 10) * 10 else distance
        val d = roundedDist.coerceIn(0, 0xFFFFFF)
        val frame = ByteArray(35) { 0xFF.toByte() }
        frame[0] = 0x14.toByte() // 20: NAVI_CONTROL_POINT
        frame[1] = 0x08.toByte()
        frame[2] = 0x00.toByte() // Byte 2 is ALWAYS 0x00 for Frame 0x14 per bike protocol
        frame[5] = 0x05.toByte()
        frame[6] = 0x70.toByte()
        frame[7] = ((mode and 0x0F) shl 4).toByte()
        frame[13] = ((unit and 0x0F) shl 4).toByte()
        frame[15] = 0x05.toByte()
        frame[16] = 0x71.toByte()
        frame[17] = (if (mode == 3) 0xFF else icon).toByte()
        frame[18] = ((d ushr 16) and 0xFF).toByte()
        frame[19] = ((d ushr 8) and 0xFF).toByte()
        frame[20] = (d and 0xFF).toByte()
        return frame
    }

    fun connect(macAddress: String, isAutoConnect: Boolean = true, isDirect: Boolean = false) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            scope.launch(Dispatchers.Main) {
                connect(macAddress, isAutoConnect, isDirect)
            }
            return
        }

        LogStore.logDebug(
            "BleGatt",
            "connect() called: mac=$macAddress autoConnect=$isAutoConnect direct=$isDirect " +
                "connected=$isConnected handshaking=$isGattConnectedOrHandshaking gatt=${bluetoothGatt != null} " +
                "call=${isPhoneCallOngoing()} activeReconnect=$isActivelyReconnecting"
        )

        manualDisconnect = false
        startTelephonyMonitoring()
        startCallWatch()

        // A link with no traffic at all is a zombie: close it so a fresh one can start.
        if (isConnected || isGattConnectedOrHandshaking) {
            val silentMs = android.os.SystemClock.elapsedRealtime() - lastLinkAliveAt
            val staleAfterMs = if (isPhoneCallOngoing()) {
                BleConnectionPolicy.CALL_ECHO_REBUILD_MS
            } else {
                BleConnectionPolicy.NORMAL_STALE_LINK_MS
            }
            if (BleConnectionPolicy.shouldRebuildStaleLink(true, silentMs, staleAfterMs)) {
                LogStore.logEvent("Existing link silent for ${silentMs / 1000}s. Closing it before connecting again.")
                val stale = bluetoothGatt
                bluetoothGatt = null
                cleanUpConnection()
                closeGattSafely(stale, callDisconnect = true)
            }
        }

        // 1. Guard: If already connected or mid-handshake to this device, never tear down the active link
        if ((isConnected || isGattConnectedOrHandshaking) && lastMac == macAddress) {
            LogStore.logEvent("Already connected/handshaking with $macAddress. Skipping redundant connect.")
            return
        }

        // 2. Guard: If a direct connect is already in flight for this MAC, don't thrash it
        if (isDirect && isDirectConnectInProgress && bluetoothGatt != null && lastMac == macAddress) {
            LogStore.logEvent("Direct connect to $macAddress already in progress. Skipping redundant connect.")
            return
        }

        // 3. Guard: If connection is already establishing to this device, don't interrupt it unless forced direct
        if (bluetoothGatt != null && lastMac == macAddress && !isDirect) {
            LogStore.logEvent("Connection to $macAddress already in progress. Skipping redundant connect.")
            return
        }

        if (lastMac != macAddress) {
            lastMac = macAddress
            consecutiveFailedConnects = 0
        }
        // Cancel any active slow recovery when a direct connect starts so it cannot tear down this attempt.
        if (isDirect) {
            slowRetryJob?.cancel()
            slowRetryJob = null
            isSlowRecoveryArmed = false
            slowRetryAttempts = 0
        } else if (slowRetryJob?.isActive != true) {
            slowRetryAttempts = 0
        }
        val device = adapter?.getRemoteDevice(macAddress)
        if (device == null) {
            LogStore.logEvent("Device not found for MAC: $macAddress")
            isActivelyReconnecting = false
            onConnectionChanged(ConnectionStatus.FAILED)
            return
        }

        reconnectJob?.cancel()
        reconnectJob = null
        directConnectTimeoutJob?.cancel()
        directConnectTimeoutJob = null
        mtuFallbackJob?.cancel()
        mtuFallbackJob = null
        val oldGatt = bluetoothGatt
        bluetoothGatt = null
        if (oldGatt != null) {
            cleanUpConnection()
            closeGattSafely(oldGatt, callDisconnect = true)
        }
        // A new link must not inherit frames queued while the old link was down.
        synchronized(queueLock) {
            urgentQueue.clear()
            normalQueue.clear()
            busy = false
            waiting = WAIT_NONE
            busyRetries = 0
            currentOpStartedAt = 0L
        }

        val effectiveAutoConnect = if (isDirect) false else isAutoConnect
        isDirectConnectInProgress = !effectiveAutoConnect
        LogStore.logEvent("Connecting GATT to $macAddress (autoConnect=$effectiveAutoConnect, isDirect=$isDirect)...")
        onConnectionChanged(ConnectionStatus.CONNECTING)
        val newGatt = try {
            device.connectGatt(context, effectiveAutoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            LogStore.logEvent("connectGatt exception: ${e.message}")
            null
        }
        bluetoothGatt = newGatt
        if (newGatt == null) {
            isDirectConnectInProgress = false
            isActivelyReconnecting = false
            onConnectionChanged(ConnectionStatus.FAILED)
            return
        }

        // If direct connect was requested, enforce a 10-second timeout window
        if (!effectiveAutoConnect) {
            directConnectTimeoutJob = scope.launch {
                delay(DIRECT_CONNECT_TIMEOUT_MS)
                withContext(Dispatchers.Main) {
                    if (bluetoothGatt === newGatt && !isConnected && !handshakeStarted) {
                        LogStore.logEvent("Direct connect timed out after ${DIRECT_CONNECT_TIMEOUT_MS / 1000}s.")
                        isDirectConnectInProgress = false
                        bluetoothGatt = null
                        cleanUpConnection()
                        closeGattSafely(newGatt, callDisconnect = true)

                        val callOngoing = isPhoneCallOngoing()
                        if (!manualDisconnect && isActivelyReconnecting) {
                            consecutiveFailedConnects++
                            if (BleConnectionPolicy.shouldContinueActiveReconnect(
                                    attempt = consecutiveFailedConnects,
                                    manualDisconnect = manualDisconnect,
                                    callOngoing = callOngoing
                                )
                            ) {
                                val delayMs = BleConnectionPolicy.computeReconnectDelayMs(
                                    attempt = consecutiveFailedConnects,
                                    rapidBounces = consecutiveRapidDisconnects,
                                    lastStatus = 0,
                                    callOngoing = callOngoing
                                )
                                LogStore.logEvent("Reconnect attempt $consecutiveFailedConnects scheduled in ${delayMs}ms...")
                                onConnectionChanged(ConnectionStatus.DISCONNECTED)
                                reconnectJob?.cancel()
                                reconnectJob = scope.launch {
                                    delay(delayMs)
                                    if (!manualDisconnect) {
                                        connect(macAddress, isAutoConnect = false, isDirect = true)
                                    }
                                }
                                return@withContext
                            }
                        }

                        isActivelyReconnecting = false
                        armSlowRecovery("direct connect timeout")
                        onConnectionChanged(ConnectionStatus.DISCONNECTED)
                        BackgroundBleScanner.arm(context)
                        onReconnectStandbyEntered?.invoke()
                    }
                }
            }
        }
    }

    fun onBluetoothDisabled() {
        LogStore.logEvent("BikeGattManager: Bluetooth disabled. Tearing down GATT link.")
        manualDisconnect = true
        disconnectedForBtCall = false
        isActivelyReconnecting = false
        reconnectJob?.cancel()
        reconnectJob = null
        stopTelephonyMonitoring()
        cancelConnectionJobs()
        wasCallOngoing = false
        cleanUpConnection()
        val gatt = bluetoothGatt
        bluetoothGatt = null
        closeGattSafely(gatt, callDisconnect = true)
        isCallActive = false
        notifCallActive = false
        onConnectionChanged(ConnectionStatus.DISCONNECTED)
    }

    fun testNavigationFrame(icon: Int = 2, distance: Int = 250) {
        val testInstruction = if (icon == 43) "Destination Arrived" else "In $distance m, turn right"
        LogStore.logEvent("🧪 Manual TFT Navigation Test: dispatching Frame 0x14 (icon=$icon, dist=${distance}m, text='$testInstruction')")
        sendNavigationData(mode = 0, icon = icon, distance = distance, unit = 1, instruction = testInstruction)
    }

    fun clearNavigationFrame() {
        LogStore.logEvent("🧪 Manual TFT Navigation Clear: dispatching Frame 0x14 Mode 3")
        sendNavigationData(mode = 3, icon = 0xFF, distance = 0, unit = 0x0F)
    }

    fun disconnect() {
        LogStore.logDebug("BleGatt", "disconnect() called: closing link and cancelling retry jobs")
        manualDisconnect = true
        disconnectedForBtCall = false
        isActivelyReconnecting = false
        reconnectJob?.cancel()
        reconnectJob = null
        stopTelephonyMonitoring()
        cancelConnectionJobs()
        wasCallOngoing = false
        consecutiveFailedConnects = 0
        consecutiveRapidDisconnects = 0
        activeNavState = null
        isCallActive = false
        notifCallActive = false
        cleanUpConnection()
        val gatt = bluetoothGatt
        bluetoothGatt = null
        closeGattSafely(gatt, callDisconnect = true)
        onConnectionChanged(ConnectionStatus.DISCONNECTED)
        LogStore.logEvent("Disconnected cleanly.")
    }
}
