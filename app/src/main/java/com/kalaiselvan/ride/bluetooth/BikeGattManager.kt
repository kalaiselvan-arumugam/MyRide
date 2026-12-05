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
    private var retryCount = 0
    private val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
    private val adapter get() = bluetoothManager?.adapter

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    val isConnected: Boolean
        get() = writeChar != null

    @Volatile
    var isDirectConnectInProgress: Boolean = false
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

    private val seqCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private var heartbeatJob: Job? = null
    private var watchdogJob: Job? = null
    private var reconnectJob: Job? = null

    data class NavState(val mode: Int, val icon: Int, val distance: Int, val unit: Int)
    @Volatile private var activeNavState: NavState? = null

    @Volatile
    private var lastDataTimestamp: Long = System.currentTimeMillis()
    @Volatile
    private var rssiProbePendingSince: Long = 0L

    // ── Serialized Two-Lane Queue State ──
    private data class QueuedFrame(val data: ByteArray, val label: String)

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
    @Volatile private var servicesDiscoveryStarted: Boolean = false
    @Volatile private var handshakeStarted: Boolean = false
    @Volatile private var lastConnectionPriorityApplied: Int = -1
    @Volatile private var lastPhoneStatusSentMs: Long = 0L

    @Volatile private var lastConnectTime: Long = 0L
    @Volatile private var consecutiveRapidDisconnects: Int = 0
    @Volatile private var consecutiveFailedConnects: Int = 0
    @Volatile private var negotiatedMtu: Int = 23

    @Volatile private var clockSynced: Boolean = false
    @Volatile private var lastShiftLampStatus: Int = 0
    @Volatile private var lastShiftLampLevel: Int = 0
    @Volatile private var cachedInfoConfig: ByteArray? = null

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
        private const val MAX_AUTO_RECONNECT_ATTEMPTS = BleConnectionPolicy.MAX_ACTIVE_RECONNECT_ATTEMPTS

        var instance: BikeGattManager? = null
            private set
    }

    private fun desiredConnectionPriority(): Int {
        return if (isPhoneCallOngoing()) {
            BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        } else {
            BluetoothGatt.CONNECTION_PRIORITY_HIGH
        }
    }

    private fun applyConnectionPriorityIfNeeded(gatt: BluetoothGatt?) {
        if (gatt == null || gatt !== bluetoothGatt) return
        val desired = desiredConnectionPriority()
        if (lastConnectionPriorityApplied != desired) {
            try {
                gatt.requestConnectionPriority(desired)
                lastConnectionPriorityApplied = desired
                val label = if (desired == BluetoothGatt.CONNECTION_PRIORITY_BALANCED) "BALANCED (call active)" else "HIGH"
                LogStore.logEvent("Requested BLE CONNECTION_PRIORITY_$label")
            } catch (_: Exception) {}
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
                    lastConnectTime = android.os.SystemClock.elapsedRealtime()
                    consecutiveRapidDisconnects = 0
                    consecutiveFailedConnects = 0
                    directConnectTimeoutJob?.cancel()
                    directConnectTimeoutJob = null
                    reconnectJob?.cancel()
                    reconnectJob = null

                    applyConnectionPriorityIfNeeded(gatt)
                    LogStore.logEvent("GATT Connected! Negotiating MTU 247...")
                    onConnectionChanged(ConnectionStatus.CONNECTING)
                    retryCount = 0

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
                LogStore.logEvent("Characteristic write failed, status $status")
            }
            opDone(token)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (gatt !== bluetoothGatt) return
            lastDataTimestamp = System.currentTimeMillis()
            rssiProbePendingSince = 0L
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
            lastDataTimestamp = System.currentTimeMillis()
            rssiProbePendingSince = 0L
            if (value.isNotEmpty()) {
                parseFrame(value)
            }
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastDataTimestamp = System.currentTimeMillis()
                rssiProbePendingSince = 0L
            }
        }
    }

    // ── Queue Management ──

    private fun enqueueWrite(data: ByteArray, label: String, urgent: Boolean) {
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
        synchronized(queueLock) {
            normalQueue.add(GattOp.WriteDesc(desc, value, label))
            if (!busy) next()
        }
    }

    private fun enqueueAction(name: String, block: () -> Unit) {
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
                executeWrite(urgentFrame, urgent = true)
                return
            }

            val normalOp = normalQueue.removeFirstOrNull()
            if (normalOp != null) {
                busy = true
                when (normalOp) {
                    is GattOp.WriteFrame -> executeWrite(normalOp.frame, urgent = false)
                    is GattOp.WriteDesc -> executeWriteDesc(normalOp)
                    is GattOp.Action -> {
                        val token = ++currentOpToken
                        normalOp.block()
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
            LogStore.logEvent("Warning: frame (${frame.data.size}B) exceeds negotiated MTU payload ($maxPayload B): ${frame.label}")
        }

        waiting = WAIT_WRITE
        opTimeoutJob?.cancel()
        opTimeoutJob = scope.launch {
            delay(OP_TIMEOUT_MS)
            val shouldAdvance = synchronized(queueLock) {
                currentOpToken == token && waiting == WAIT_WRITE
            }
            if (shouldAdvance) {
                LogStore.logEvent("GATT write timed out (${frame.label}), continuing...")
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
            if (callOngoing && frame.label.contains("NavKeepAlive")) {
                // Radio is busy with phone call audio: drop NavKeepAlive to prevent backlog during call screen.
                // Do NOT drop PhoneStatus so the motorcycle battery indicator remains permanently illuminated!
                LogStore.logEvent("GATT write busy during active call: dropping periodic ${frame.label}")
                opDone(token)
                return
            }

            if (urgent) {
                urgentQueue.addFirst(frame)
            } else {
                normalQueue.addFirst(GattOp.WriteFrame(frame, false))
            }

            // Retry backing off without ever killing the connection
            if (++busyRetries < 20) {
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
                LogStore.logEvent("Bluetooth write busy limit reached for ${frame.label}: discarding frame to preserve connection")
                busyRetries = 0
                opDone(token)
            }
            return
        }

        busyRetries = 0
        if (rc != BluetoothGatt.GATT_SUCCESS) {
            LogStore.logEvent("TX ${frame.label} failed with rc=$rc")
            opDone(token)
        } else {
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
        }
        scope.launch {
            delay(50) // 50 ms pacing delay between BLE GATT packets for meter MCU processing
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
        isTftCallIndicatorShown = false
        writeChar = null
        clockSynced = false
        cachedInfoConfig = null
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

        // Sync any already-ongoing phone call or active notifications onto TFT right away
        startTelephonyMonitoring()
        reconcileCallState()
        com.kalaiselvan.ride.notifications.BikeNotificationListenerService.syncActiveNotificationsToBike()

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

                // Continuous 1-second navigation refresh (1 Hz) required by motorcycle TFT to keep maneuver arrow on screen.
                // Pause keep-alive while an incoming or ongoing phone call is actively using the Bluetooth radio.
                if (!callOngoing) {
                    restoreCachedNavigation("0x14 NavKeepAlive")
                }

                // Phone Status (battery % / charging) pulse to motorcycle TFT:
                // Pulse every 3 seconds in both normal riding and active calls so the TFT battery icon NEVER disappears
                // and the ECU session never goes stale.
                if (tick % 3 == 0) {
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
                val now = System.currentTimeMillis()
                val elapsed = now - lastDataTimestamp

                // If an RSSI probe was sent and received neither telemetry nor RSSI callback within 10s,
                // the BLE link is zombie/stalled: tear down and trigger a clean reconnect.
                val pendingSince = rssiProbePendingSince
                if (pendingSince > 0L && (now - pendingSince) > 10000L) {
                    LogStore.logEvent("Watchdog: Link unresponsive for >10s after RSSI probe (call=$callOngoing). Recovering connection...")
                    rssiProbePendingSince = 0L
                    scope.launch(Dispatchers.Main) {
                        if (gatt === bluetoothGatt) {
                            handleGattLinkDrop(gatt, BluetoothGatt.GATT_FAILURE, wasError = true)
                        }
                    }
                    continue
                }

                // During calls, motorcycle stops sending RPM/speed telemetry because TFT shows the phone call screen.
                // Probe RSSI after 20s of silence during a call (or 45s normal) to verify link vitality.
                val timeoutThreshold = if (callOngoing) 20000L else 45000L
                if (elapsed > timeoutThreshold && pendingSince == 0L) {
                    try {
                        LogStore.logEvent("Watchdog: Telemetry idle for ${elapsed / 1000}s (call=$callOngoing). Probing link vitality via RSSI...")
                        rssiProbePendingSince = now
                        val ok = gatt.readRemoteRssi()
                        if (!ok) {
                            LogStore.logEvent("Watchdog: readRemoteRssi() returned false; recovering zombie link...")
                            rssiProbePendingSince = 0L
                            scope.launch(Dispatchers.Main) {
                                if (gatt === bluetoothGatt) {
                                    handleGattLinkDrop(gatt, BluetoothGatt.GATT_FAILURE, wasError = true)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        LogStore.logEvent("Watchdog RSSI probe error: ${e.message}")
                    }
                }
            }
        }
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

    private fun getInfoConfigMode(index: Int, mask: Int): Int =
        BikeFrameDecoder.getInfoConfigMode(cachedInfoConfig, index, mask)

    private fun readImuAxis(v: ByteArray, a: Int, b: Int, hi: Int, lo: Int): Float? =
        BikeFrameDecoder.readImuAxis(v, a, b, hi, lo)

    private fun parseFrame(data: ByteArray) {
        val frameId = data[0].toInt() and 0xFF
        val hex = data.joinToString("") { "%02X".format(it) }
        LogStore.logFrame("RX", frameId, hex)
        // ── Frame 0x20: ACK Response from Meter ──
        if (frameId == 0x20 && data.size >= 4) {
            val reqId = data[3].toInt() and 0xFF
            val resultCode = if (data.size >= 5) data[4].toInt() and 0xFF else 0
            val reqName = when (reqId) {
                0x14 -> "0x14 Turn-by-Turn Nav"
                0x13 -> "0x13 Meter Indication / Status"
                0x12 -> "0x12 Notification (Call/SMS)"
                0x42 -> "0x42 Live Stream Ack"
                0x08 -> "0x08 Meter Init"
                0x45 -> "0x45 Trip Summary"
                else -> "0x%02X".format(reqId)
            }
            val statusStr = if (resultCode == 0) "SUCCESS (Accepted by bike)" else "REJECTED (code 0x%02X)".format(resultCode)
            LogStore.logEvent("RX ACK 0x20 for $reqName -> $statusStr")
            return
        }

        // ── Frame 0x40: InfoConfig (Vehicle Capabilities & Scaling Config) ──
        if (frameId == 0x40 && data.size >= 15) {
            cachedInfoConfig = data.copyOf()
            LogStore.logEvent("RX 0x40 InfoConfig cached (${data.size} bytes)")
        }

        // ── Frame 0x13: Phone Status / Meter Indication Echo ──
        if (frameId == 0x13 && data.size >= 5) {
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (BleConnectionPolicy.shouldReplyToPhoneStatusEcho(nowElapsed, lastPhoneStatusSentMs)) {
                sendPhoneStatus() // Rate-limited reply to keep TFT alive without echo storm
            }
        }

        // ── Frame 0x1B: General Settings / Meter Clock Response (Bidirectional Clock Sync & Shift Lamp) ──
        if (frameId == 0x1B && data.size >= 15) {
            val isGeneralSettings = (data[5].toInt() and 0xFF) == 0x05 &&
                    ((data[6].toInt() and 0xFF) == 0x0A || (data[6].toInt() and 0xFF) == 0x4A)
            if (isGeneralSettings) {
                val shiftLampByte = data[8].toInt() and 0xFF
                lastShiftLampStatus = (shiftLampByte shr 6) and 0x03
                lastShiftLampLevel = shiftLampByte and 0x3F
                if (lastShiftLampLevel in 1..61) {
                    val shiftRpm = (lastShiftLampLevel - 1) * 250 + 3000
                    LogStore.logEvent("🏍️ Dash Shift-Up Lamp read from bike: $shiftRpm RPM (Level: $lastShiftLampLevel, Mode: $lastShiftLampStatus)")
                    com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).setShiftLampRpm(shiftRpm)
                    onTelemetryReceived(RawTelemetryPacket(shiftLampRpm = shiftRpm))
                }

                if (!clockSynced) {
                    clockSynced = true
                    val allowClockSync = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).userPreferences.value.dashClockSync
                    if (allowClockSync) {
                        syncDashClock(lastShiftLampStatus, lastShiftLampLevel)
                    } else {
                        LogStore.logEvent("Dash clock sync skipped (disabled in Settings)")
                    }
                }
            }
        }

        // ── Frame 0x4A: High Frequency Telemetry (Speed, RPM, Gear, Throttle, Lean, G-force) ──
        if (frameId == 0x4A) {
            var speedOffset = 9
            var rpmOffset = 11
            var gearOffset = 13
            var throttleOffset = 14
            var leanOffset = 19
            var accelOffset = 17
            var wheelieOffset = 21
            var brakeOffset = 35

            if (data.size >= 90 && data[1] == 0x5C.toByte()) {
                speedOffset = 9
                rpmOffset = 11
                gearOffset = 13
                throttleOffset = 14
                accelOffset = 17
                leanOffset = 19
            } else if (data.size < 15) {
                return
            }

            // Wheel Speed with InfoConfig (0x40) scaling
            val speedMode = getInfoConfigMode(9, 0x0C)
            val raw9 = (((data[speedOffset].toInt() and 0x01) shl 8) or (data[speedOffset + 1].toInt() and 0xFF)).toFloat()
            val speedRaw16 = (((data[speedOffset].toInt() and 0xFF) shl 8) or (data[speedOffset + 1].toInt() and 0xFF)).toFloat()
            val speedScaled = speedRaw16 * 0.01220703125f
            val speed = when {
                speedMode == 1 -> raw9
                speedMode == 0 -> speedScaled
                data.size >= 90 && data[1] == 0x5C.toByte() -> speedRaw16
                speedScaled in 0.1f..320f -> speedScaled
                raw9 in 0.1f..320f -> raw9
                else -> 0f
            }

            // RPM with InfoConfig (0x40) scaling
            val rpmMode = getInfoConfigMode(9, 0x03)
            val raw15 = (((data[rpmOffset].toInt() and 0x7F) shl 8) or (data[rpmOffset + 1].toInt() and 0xFF)).toFloat()
            val rpmScaledQuarter = ((((data[rpmOffset].toInt() and 0xFF) shl 8) or (data[rpmOffset + 1].toInt() and 0xFF)) / 4).toFloat()
            val rpm = when {
                rpmMode == 1 -> if (rpmScaledQuarter <= 16000f) rpmScaledQuarter else 0f
                rpmMode == 0 -> if (raw15 <= 16000f) raw15 else 0f
                raw15 > 20000 && rpmScaledQuarter <= 15000 -> rpmScaledQuarter
                raw15 == 0f && rpmScaledQuarter > 0 -> rpmScaledQuarter
                raw15 <= 16000 -> raw15
                else -> 0f
            }

            // Gear (0=N, 1..6)
            val gearNibble = data[gearOffset].toInt() and 0x0F
            val gear = if (gearNibble == 0x0F) 0 else gearNibble

            // Throttle (0..100%) with InfoConfig (0x40) scaling
            val thrMode = getInfoConfigMode(10, 0x0C)
            val throttleRaw = data[throttleOffset].toInt() and 0xFF
            val throttle = when {
                thrMode == 1 -> (throttleRaw * 0.3921568627f).coerceIn(0f, 100f)
                thrMode == 0 && throttleRaw <= 128 -> (throttleRaw * 0.78125f).coerceIn(0f, 100f)
                else -> (throttleRaw * 0.78740157f).coerceIn(0f, 100f)
            }

            // Lean Angle & Direction with InfoConfig (0x40) scaling
            val leanMode = getInfoConfigMode(11, 0xC0)
            var lean = 0.0f
            if (data.size > leanOffset + 1) {
                val b19 = data[leanOffset].toInt() and 0xFF
                val b20 = data[leanOffset + 1].toInt() and 0xFF
                if (b19 != 0xFF || b20 != 0xFF) {
                    lean = when (leanMode) {
                        1 -> (((b19 and 0x0F) shl 8) or b20) * 0.1f
                        0 -> (((b19 and 0x07) shl 8) or b20) * 0.1953125f - 100.0f
                        else -> {
                            val leanA = (((b19 and 0x07) shl 8) or b20) * 0.1953125f - 100.0f
                            val leanB = (((b19 and 0x0F) shl 8) or b20) * 0.1f
                            if (leanA in -90.0f..90.0f) leanA else leanB
                        }
                    }
                }
            }

            // Wheelie / Stoppie Angle with InfoConfig (0x40) scaling
            val whMode = getInfoConfigMode(11, 0x0C)
            var wheelieAngle = 0.0f
            var wheelieFlag = 0
            if (data.size > wheelieOffset + 2) {
                wheelieFlag = data[wheelieOffset].toInt() and 0x03
                val b22 = data[wheelieOffset + 1].toInt() and 0xFF
                val b23 = data[wheelieOffset + 2].toInt() and 0xFF
                if (b22 != 0xFF || b23 != 0xFF) {
                    wheelieAngle = when (whMode) {
                        1 -> (((b22 and 0x0F) shl 8) or b23) * 0.1f
                        0 -> (((b22 and 0x07) shl 8) or b23) * 0.09765625f
                        else -> {
                            val angA = (((b22 and 0x07) shl 8) or b23) * 0.09765625f
                            val angB = (((b22 and 0x0F) shl 8) or b23) * 0.1f
                            if (angA in 0.0f..60.0f) angA else if (angB in 0.0f..60.0f) angB else 0.0f
                        }
                    }
                }
            }

            // Front Brake Pressure
            var brakePressure = 0.0f
            if (data.size > brakeOffset + 4) {
                val b35 = data[brakeOffset].toInt() and 0xFF
                val b36 = data[brakeOffset + 1].toInt() and 0xFF
                val b39 = data[brakeOffset + 4].toInt() and 0xFF
                if (b35 != 0xFF && b36 != 0xFF && b39 != 0xFF) {
                    brakePressure = b39 * 0.1953125f
                }
            }

            // Cruise Control (Frame 0x4A Block 85, byte 87 bits 1 & 0)
            var cruiseState: String? = null
            var cruiseSetSpeed: Int? = null
            if (data.size > 87) {
                val b85 = data[85].toInt() and 0xFF
                val b86 = data[86].toInt() and 0xFF
                // Block 85 header present if markers are not 0xFF
                if (b85 != 0xFF && b86 != 0xFF) {
                    val cByte = data[87].toInt() and 0xFF
                    if (cByte != 0xFF) {
                        val cruiseWorking = (cByte and 0x02) != 0
                        val cruiseOn = (cByte and 0x01) != 0
                        cruiseState = when {
                            cruiseWorking -> "ACTIVE"
                            cruiseOn -> "READY"
                            else -> "OFF"
                        }
                        if (cruiseWorking) {
                            cruiseSetSpeed = if (speed > 0f) speed.toInt() else null
                        }
                    }
                }
            }

            val absLean = kotlin.math.abs(lean)
            val leanDir = if (lean < -1.0f) "LEFT" else if (lean > 1.0f) "RIGHT" else "CENTER"

            onTelemetryReceived(
                RawTelemetryPacket(
                    speed = speed,
                    rpm = rpm,
                    gear = gear,
                    throttle = throttle,
                    leanAngle = absLean,
                    leanDirection = leanDir,
                    maxLeanLeft = if (lean < -1.0f) absLean else null,
                    maxLeanRight = if (lean > 1.0f) lean else null,
                    wheelieAngle = wheelieAngle,
                    wheelieFlag = wheelieFlag,
                    frontBrakePressure = brakePressure,
                    cruiseState = cruiseState,
                    cruiseSetSpeed = cruiseSetSpeed
                )
            )
            return
        }

        // ── Frame 0x41: 12V ECU Battery & Fuel ──
        if (frameId == 0x41 && data.size > 14) {
            val battRaw = data[14].toInt() and 0xFF
            val ecuBattery = if (battRaw != 0xFF && battRaw > 0) (battRaw / 12.23f) else null
            val fuelGauge = if (data.size > 30) (data[30].toInt() and 0x0F) else null

            onTelemetryReceived(
                RawTelemetryPacket(
                    ecuBattery = ecuBattery,
                    fuelGaugeBars = fuelGauge
                )
            )
        }

        // ── Frame 0x03: Model & VIN Information (ASCII chunks 02 71 / 02 72 / 02 73) ──
        if (frameId == 0x03) {
            val parts = arrayOfNulls<String>(3)
            var i = 5
            while (i + 1 < data.size) {
                val marker = data[i].toInt() and 0xFF
                val tag = data[i + 1].toInt() and 0xFF
                if (marker == 0x02 && tag in 0x71..0x73) {
                    val sb = StringBuilder()
                    var k = i + 2
                    while (k < i + 10 && k < data.size) {
                        val c = data[k].toInt() and 0xFF
                        if (c == 0xFF || c == 0) break
                        if (c in 0x20..0x7E) sb.append(c.toChar())
                        k++
                    }
                    parts[tag - 0x71] = sb.toString().trim()
                }
                i += 10
            }
            val rawCode = if (!parts[0].isNullOrBlank()) parts[0] else null
            val vin = if (rawCode != null && !parts[1].isNullOrBlank()) {
                (parts[0] ?: "") + (parts[1] ?: "") + (parts[2] ?: "")
            } else null
            val model = if (!rawCode.isNullOrBlank() || !vin.isNullOrBlank()) {
                BikeModelDecoder.decode(rawCode, vin).ifBlank { rawCode }
            } else null

            if (model != null) {
                LogStore.logEvent("🏍️ Bike Model Identified: $model (Raw: ${rawCode ?: "N/A"}, VIN: ${vin ?: "N/A"})")
            }
            onTelemetryReceived(RawTelemetryPacket(bikeModel = model, vin = vin))
        }

        // ── Frame 0x48: Rider Settings (Riding Mode, KTRC, KQS, Power Mode) ──
        if (frameId == 0x48) {
            val bModeKtrc: Int? = when {
                data.size >= 20 && (data[18].toInt() and 0xFF) != 0xFF -> data[18].toInt() and 0xFF
                data.size in 10..19 && (data[8].toInt() and 0xFF) != 0xFF -> data[8].toInt() and 0xFF
                else -> null
            }
            val bKqsPower: Int? = when {
                data.size >= 20 && (data[19].toInt() and 0xFF) != 0xFF -> data[19].toInt() and 0xFF
                data.size in 10..19 && (data[9].toInt() and 0xFF) != 0xFF -> data[9].toInt() and 0xFF
                else -> null
            }

            var modeStr: String? = null
            var ktrcStr: String? = null
            var powerStr: String? = null
            var kqsStr: String? = null

            if (bModeKtrc != null) {
                val rawMode = bModeKtrc and 0x07
                modeStr = when (rawMode) {
                    1 -> "SPORT"
                    2 -> "ROAD"
                    3 -> "RAIN"
                    4 -> "RIDER"
                    5 -> "RIDER 2"
                    6 -> "RIDER 3"
                    7 -> "RIDER 4"
                    else -> null
                }

                val rawKtrc = (bModeKtrc and 0x78) shr 3
                ktrcStr = when (rawKtrc) {
                    0, 10 -> "OFF"
                    in 1..5 -> rawKtrc.toString()
                    else -> null
                }
            }

            if (bKqsPower != null) {
                val rawPower = bKqsPower and 0x03
                powerStr = when (rawPower) {
                    1 -> "FULL"
                    2 -> "MIDDLE"
                    3 -> "LOW"
                    else -> null
                }

                val rawKqs = (bKqsPower and 0x60) shr 5
                kqsStr = when (rawKqs) {
                    1 -> "OFF"
                    2 -> "ON"
                    else -> null
                }
            }

            LogStore.logEvent("RX 0x48 VehicleSettings: mode=$modeStr, ktrc=$ktrcStr, power=$powerStr, kqs=$kqsStr (bModeKtrc=0x${bModeKtrc?.let { "%02X".format(it) } ?: "null"})")
            if (modeStr != null || ktrcStr != null || powerStr != null || kqsStr != null) {
                onTelemetryReceived(
                    RawTelemetryPacket(
                        ktrcLevel = ktrcStr,
                        ridingMode = modeStr,
                        kqsStatus = kqsStr,
                        powerMode = powerStr
                    )
                )
            }
        }

        // ── Frame 0x4B: Suspension & IMU (45° Physical Tilt Corrected) ──
        if (frameId == 0x4B && data.size >= 43) {
            val ayG = readImuAxis(data, 15, 16, 22, 21) // Y axis
            val axG = readImuAxis(data, 25, 26, 32, 31) // X axis
            val azG = readImuAxis(data, 35, 36, 42, 41) // Z axis (lateral)

            var longitudinalG: Float? = null

            if (axG != null && ayG != null) {
                val sin45 = 0.70710678f
                // Bike 6-axis IMU is mounted at 45° about lateral axis
                val rawLongG = (axG - ayG) * sin45
                // Deadband to ensure stationary reading is strictly 0.00 G
                longitudinalG = if (kotlin.math.abs(rawLongG) < 0.05f) 0.0f else rawLongG
            }

            // Wheel speed fallback from block 45
            var frontKmh: Float? = null
            if (data.size > 48) {
                val blk5Ok = !(data[45].toInt() == -1 && data[46].toInt() == -1)
                if (blk5Ok) {
                    val frontRaw = ((data[47].toInt() and 0xFF) shl 8) or (data[48].toInt() and 0xFF)
                    if (frontRaw != 0xFFFF) {
                        val spd = (frontRaw * 400.0f) / 32768.0f
                        if (spd in 0.1f..320f) {
                            frontKmh = spd
                        }
                    }
                }
            }

            // Frame 0x4B byte 51 carries TCS intervention levels (tcs_level_hb & lb)
            var tcsActiveFromImu: Boolean? = null
            if (data.size >= 52) {
                val tcsByte = data[51].toInt() and 0xFF
                val tcsHb = (tcsByte shr 5) and 0x07
                val tcsLb = (tcsByte shr 2) and 0x07
                tcsActiveFromImu = (tcsHb > 0 || tcsLb > 0)
            }

            if (longitudinalG != null && longitudinalG < -2.5f) {
                com.kalaiselvan.ride.crash.CrashAlertManager.triggerFromBikeImu()
            }

            if (longitudinalG != null || frontKmh != null || tcsActiveFromImu != null) {
                onTelemetryReceived(
                    RawTelemetryPacket(
                        speed = frontKmh,
                        accelG = longitudinalG, // 0.00 G stationary! Positive = accelerating, Negative = braking
                        ktrcActive = tcsActiveFromImu
                    )
                )
            }
        }

        // ── Frame 0x45: Riding Log Extension (Coolant Temp, Intake Air Temp, Instant Fuel) ──
        if (frameId == 0x45 && data.size >= 21) {
            val b17 = data[17].toInt() and 0xFF
            val b20 = data[20].toInt() and 0xFF
            // Temperatures per motorcycle cluster spec: water b17 - 40, intake b20 - 40
            // 0xFF and 0x00 indicate disconnected / absent sensors (-40°C is bottom of scale)
            val waterTemp = if (b17 != 0xFF && b17 != 0x00 && b17 in 41..190) b17 - 40 else null
            val airTemp = if (b20 != 0xFF && b20 != 0x00 && b20 in 41..120) b20 - 40 else null

            var instFuel: Float? = null
            if (data.size >= 29) {
                val b27 = data[27].toInt() and 0xFF
                val b28 = data[28].toInt() and 0xFF
                if (b27 != 0xFF && b28 != 0xFF) {
                    val rawFuel = ((b27 and 0x03) shl 8) or b28
                    if (rawFuel in 1..999) {
                        instFuel = rawFuel * 0.1f
                    }
                }
            }

            var odoLong: Int? = null
            var fuelBarsLong: Int? = null
            var avgMilLong: Float? = null
            var battLong: Float? = null

            if (data.size > 59) {
                val b57 = data[57].toInt() and 0xFF
                val b58 = data[58].toInt() and 0xFF
                val b59 = data[59].toInt() and 0xFF
                if (b57 != 0xFF && b58 != 0xFF && b59 != 0xFF) {
                    odoLong = ((b57 and 0x0F) shl 16) or (b58 shl 8) or b59
                }
            }
            if (data.size > 60) {
                val b60 = data[60].toInt() and 0x0F
                if (b60 in 0..6) fuelBarsLong = b60
            }
            if (data.size > 63) {
                val b62 = data[62].toInt() and 0xFF
                val b63 = data[63].toInt() and 0xFF
                if (b62 != 0xFF && b63 != 0xFF) {
                    avgMilLong = (((b62 and 0x03) shl 8) or b63) * 0.1f
                }
            }
            if (data.size > 64) {
                val b64 = data[64].toInt() and 0xFF
                if (b64 != 0xFF && b64 > 0) battLong = b64 * 0.1f
            }

            if (waterTemp != null || airTemp != null || instFuel != null || odoLong != null || fuelBarsLong != null || avgMilLong != null || battLong != null) {
                onTelemetryReceived(
                    RawTelemetryPacket(
                        waterTemp = waterTemp,
                        inletAirTemp = airTemp,
                        instantFuelConsumption = instFuel,
                        odometer = odoLong,
                        fuelGaugeBars = fuelBarsLong,
                        avgFuelMileage = avgMilLong,
                        ecuBattery = battLong
                    )
                )
            }
        }

        // ── TLV Scanner (0x20, 0x40, 0x41, 0x45, 0x47) ──
        if (frameId == 0x20 || frameId == 0x40 || frameId == 0x41 || frameId == 0x45 || frameId == 0x47) {
            var i = 5
            while (i < data.size - 2) {
                if (data[i].toInt() == 0x05) {
                    val tag = data[i + 1].toInt() and 0xFF
                    val tagPos = i

                    when (tag) {
                        0x11 -> { // RPM, Speed, Gear, Fuel
                            if (tagPos + 5 < data.size) {
                                val b2 = data[tagPos + 2].toInt() and 0xFF
                                val b3 = data[tagPos + 3].toInt() and 0xFF
                                val b4 = data[tagPos + 4].toInt() and 0xFF
                                val b5 = data[tagPos + 5].toInt() and 0xFF

                                val rpmRaw = ((b2 shl 8) or b3) and 0x7FFF
                                val rpm = if (b2 < 0xF0 && rpmRaw > 0 && rpmRaw < 0x7FFF) rpmRaw.toFloat() else 0f
                                val speed = if (b4 !in setOf(0x00, 0xC4, 0xFE, 0xFF) && b4 <= 299) b4.toFloat() else 0f
                                val gearNibble = b5 and 0x0F
                                val gear = if (gearNibble == 0x0F) 0 else gearNibble
                                val fuelNibble = (b5 and 0xF0) shr 4
                                val fuel = if (fuelNibble > 6) 0 else fuelNibble

                                onTelemetryReceived(
                                    RawTelemetryPacket(
                                        rpm = rpm,
                                        speed = speed,
                                        gear = gear,
                                        fuelGaugeBars = fuel
                                    )
                                )
                            }
                            i += 6
                        }

                        0x17 -> { // Coolant Water Temp / Inlet Air Temp
                            if (tagPos + 5 < data.size) {
                                val wRaw = data[tagPos + 2].toInt() and 0xFF
                                val iRaw = data[tagPos + 5].toInt() and 0xFF
                                val wTemp = if (wRaw != 0xFF && wRaw != 0x00) wRaw - 39 else null
                                val iTemp = if (iRaw != 0xFF && iRaw != 0x00) iRaw - 50 else null

                                onTelemetryReceived(
                                    RawTelemetryPacket(
                                        waterTemp = wTemp,
                                        inletAirTemp = iTemp
                                    )
                                )
                            }
                            i += 6
                        }

                        0x32 -> { // Peak Lean Angles
                            if (tagPos + 3 < data.size) {
                                val leftRaw = data[tagPos + 2].toInt() and 0xFF
                                val rightRaw = data[tagPos + 3].toInt() and 0xFF
                                val left = if (leftRaw in setOf(0x3F, 0xFF, 0xD3)) 0f else leftRaw.toFloat()
                                val right = if (rightRaw in setOf(0x3F, 0xFF, 0xD3)) 0f else rightRaw.toFloat()

                                onTelemetryReceived(
                                    RawTelemetryPacket(
                                        maxLeanLeft = if (left > 0) left else null,
                                        maxLeanRight = if (right > 0) right else null
                                    )
                                )
                            }
                            i += 4
                        }

                        0x34 -> { // Odometer + Avg Fuel Mileage
                            if (tagPos + 9 < data.size) {
                                val o1 = data[tagPos + 3].toInt() and 0xFF
                                val o2 = data[tagPos + 4].toInt() and 0xFF
                                val odo = (o1 shl 8) or o2

                                val avgRaw = data[tagPos + 8].toInt() and 0xFF
                                val instRaw = data[tagPos + 9].toInt() and 0xFF
                                val avgFuel = if (avgRaw != 0xFF && avgRaw != 0) avgRaw * 0.1f else 0.0f
                                val instFuel = if (instRaw != 0xFF && instRaw != 0) instRaw * 0.1f else 0.0f

                                onTelemetryReceived(
                                    RawTelemetryPacket(
                                        odometer = odo,
                                        avgFuelMileage = avgFuel,
                                        instantFuelConsumption = instFuel
                                    )
                                )
                            }
                            i += 10
                        }

                        0x35 -> { // Trip A, Trip B, Avg Speed
                            if (tagPos + 9 < data.size) {
                                val ta1 = data[tagPos + 3].toInt() and 0xFF
                                val ta2 = data[tagPos + 4].toInt() and 0xFF
                                val tripA = ((ta1 shl 8) or ta2) * 0.1f

                                val tb1 = data[tagPos + 6].toInt() and 0xFF
                                val tb2 = data[tagPos + 7].toInt() and 0xFF
                                val tripB = ((tb1 shl 8) or tb2) * 0.1f

                                val avgSpeedRaw = data[tagPos + 8].toInt() and 0xFF
                                val avgSpeed = if (avgSpeedRaw != 0xFF) avgSpeedRaw else 0

                                onTelemetryReceived(
                                    RawTelemetryPacket(
                                        tripA = tripA,
                                        tripB = tripB,
                                        avgSpeed = avgSpeed
                                    )
                                )
                            }
                            i += 10
                        }

                        else -> i += 2
                    }
                } else {
                    i++
                }
            }
        }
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

    fun sendPhoneStatus(forcedBatteryPct: Int? = null, forcedCharging: Boolean? = null) {
        val prefs = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).userPreferences.value
        if (!prefs.phoneBatteryMirroring && forcedBatteryPct == null) {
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
    var isCallActive: Boolean = false
        private set

    @Volatile
    var isTftCallIndicatorShown: Boolean = false
        private set

    @Volatile
    private var notifCallActive: Boolean = false
    @Volatile
    private var telephonyCallActive: Boolean = false
    private var telephonyCallbackRef: Any? = null
    private var telephonyRegistered: Boolean = false

    private fun startTelephonyMonitoring() {
        if (telephonyRegistered) return
        val hasPhonePermission = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.READ_PHONE_STATE
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasPhonePermission) return

        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager ?: return
        try {
            @Suppress("DEPRECATION")
            telephonyCallActive = (tm.callState != android.telephony.TelephonyManager.CALL_STATE_IDLE)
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
        if (!telephonyRegistered) return
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val ref = telephonyCallbackRef
        telephonyRegistered = false
        telephonyCallbackRef = null
        telephonyCallActive = false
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
        telephonyCallActive = active
        if (wasActive && !active) {
            // Cellular call ended: clear any lingering dialer notification keys so TFT clears immediately
            notifCallActive = false
            com.kalaiselvan.ride.notifications.BikeNotificationListenerService.clearCallKeys()
        }
        LogStore.logEvent("Telephony call state changed: state=$state (active=$active)")
        reconcileCallState()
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

    fun isPhoneCallOngoing(): Boolean {
        return isCallActive ||
            notifCallActive ||
            com.kalaiselvan.ride.notifications.BikeNotificationListenerService.hasActiveCallNotification() ||
            isSystemCallOngoing()
    }

    private fun reconcileCallState() {
        val hasNotif = com.kalaiselvan.ride.notifications.BikeNotificationListenerService.hasActiveCallNotification()
        val ongoingNow = hasNotif || isSystemCallOngoing()
        isCallActive = ongoingNow

        val gatt = bluetoothGatt
        if (gatt != null && writeChar != null) {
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
                notifCallActive = true
                isCallActive = true
                applyConnectionPriorityIfNeeded(bluetoothGatt)
                if (isTftCallIndicatorShown) {
                    // Already illuminated on TFT for this call; avoid spamming 0x12 on Dialer chronometer updates
                    return
                }
                isTftCallIndicatorShown = true
            } else {
                notifCallActive = false
                if (isSystemCallOngoing()) {
                    // Notification removed while call is still active (e.g. Ringing -> Answered notification swap)
                    isCallActive = true
                    return
                }
                isCallActive = false
                isTftCallIndicatorShown = false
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
        enqueueWrite(frame, "0x14 Nav(mode=$mode, icon=$icon, dist=$distance, unit=$unit)", urgent = true)
        LogStore.logEvent("TFT Navigation Queued: mode=$mode, icon=$icon, dist=$distance, unit=$unit")
        val effectiveInstruction = instruction.ifBlank {
            if (icon == 43) "Destination Arrived" else "Turn in ${distance}m"
        }
        TelemetryEngine.getInstance(context).updateNavigationState(
            isActive = true,
            instruction = effectiveInstruction,
            distanceMeters = distance,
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

        manualDisconnect = false
        startTelephonyMonitoring()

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
            retryCount = 0
            lastMac = macAddress
            consecutiveFailedConnects = 0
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
                    if (bluetoothGatt === newGatt && !isConnected && !isGattConnectedOrHandshaking) {
                        LogStore.logEvent("Direct connect timed out after ${DIRECT_CONNECT_TIMEOUT_MS / 1000}s.")
                        isDirectConnectInProgress = false
                        bluetoothGatt = null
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
        isActivelyReconnecting = false
        reconnectJob?.cancel()
        reconnectJob = null
        stopTelephonyMonitoring()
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
        manualDisconnect = true
        isActivelyReconnecting = false
        reconnectJob?.cancel()
        reconnectJob = null
        stopTelephonyMonitoring()
        retryCount = 0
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
