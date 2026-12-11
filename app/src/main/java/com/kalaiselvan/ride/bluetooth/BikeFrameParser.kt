package com.kalaiselvan.ride.bluetooth

import kotlin.math.abs

/**
 * Pure decoder for inbound bike BLE frames.
 *
 * It keeps only the small amount of state the protocol needs: the cached `0x40` InfoConfig
 * scaling bytes and the one-shot dashboard clock-sync flag. It never touches Android, files or
 * the network, so every frame can be decoded and unit-tested on the JVM.
 *
 * It returns [RawTelemetryPacket]s plus requests for side effects (logging, preference writes,
 * clock sync, reply frames) that only [BikeGattManager] can perform.
 */
internal class BikeFrameParser {

    /** Shift-up lamp state read from a `0x1B` General Settings response. */
    data class ShiftLamp(val status: Int, val level: Int, val rpm: Int?)

    /**
     * Output of one inbound frame.
     * [packets] must be delivered to the telemetry sink in order.
     */
    data class Result(
        val packets: List<RawTelemetryPacket> = emptyList(),
        val logs: List<String> = emptyList(),
        val phoneStatusEcho: Boolean = false,
        val shiftLamp: ShiftLamp? = null,
        val requestClockSync: Boolean = false,
        val crashImuTriggered: Boolean = false
    )

    companion object {
        /** Offset-binary base for coolant temperature (°C). */
        const val WATER_TEMP_OFFSET_C = 40

        /** Offset-binary base for intake air temperature (°C). */
        const val AIR_TEMP_OFFSET_C = 40

        /** Sensor-present raw range for coolant temperature. */
        val WATER_TEMP_RAW_RANGE: IntRange = 41..190

        /** Sensor-present raw range for intake air temperature. */
        val AIR_TEMP_RAW_RANGE: IntRange = 41..120

        /**
         * Single temperature conversion used by every frame that carries a temperature.
         * Returns null for the "sensor absent" markers `0x00` and `0xFF`, and for values
         * outside [validRaw] when a range is supplied.
         */
        fun decodeTemperatureC(rawByte: Int, offsetC: Int, validRaw: IntRange? = null): Int? {
            if (rawByte == 0xFF || rawByte == 0x00) return null
            if (validRaw != null && rawByte !in validRaw) return null
            return rawByte - offsetC
        }
    }

    private var infoConfig: ByteArray? = null
    private var clockSynced: Boolean = false

    /** Clears per-connection decode state. Call on every new GATT link. */
    fun reset() {
        infoConfig = null
        clockSynced = false
    }

    private fun infoConfigMode(index: Int, mask: Int): Int =
        BikeFrameDecoder.getInfoConfigMode(infoConfig, index, mask)

    private fun readImuAxis(v: ByteArray, a: Int, b: Int, hi: Int, lo: Int): Float? =
        BikeFrameDecoder.readImuAxis(v, a, b, hi, lo)

    @Suppress("LongMethod")
    fun parse(data: ByteArray): Result {
        val packets = mutableListOf<RawTelemetryPacket>()
        val logs = mutableListOf<String>()
        var phoneStatusEcho = false
        var shiftLamp: ShiftLamp? = null
        var requestClockSync = false
        var crashImuTriggered = false

        fun finish() = Result(
            packets = packets.toList(),
            logs = logs.toList(),
            phoneStatusEcho = phoneStatusEcho,
            shiftLamp = shiftLamp,
            requestClockSync = requestClockSync,
            crashImuTriggered = crashImuTriggered
        )

        if (data.isEmpty()) return finish()
        val frameId = data[0].toInt() and 0xFF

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
            logs += "RX ACK 0x20 for $reqName -> $statusStr"
            return finish()
        }

        // ── Frame 0x40: InfoConfig (Vehicle Capabilities & Scaling Config) ──
        if (frameId == 0x40 && data.size >= 15) {
            infoConfig = data.copyOf()
            logs += "RX 0x40 InfoConfig cached (${data.size} bytes)"
        }

        // ── Frame 0x13: Phone Status / Meter Indication Echo ──
        if (frameId == 0x13 && data.size >= 5) {
            phoneStatusEcho = true
        }

        // ── Frame 0x1B: General Settings / Meter Clock Response (Bidirectional Clock Sync & Shift Lamp) ──
        if (frameId == 0x1B && data.size >= 15) {
            val isGeneralSettings = (data[5].toInt() and 0xFF) == 0x05 &&
                    ((data[6].toInt() and 0xFF) == 0x0A || (data[6].toInt() and 0xFF) == 0x4A)
            if (isGeneralSettings) {
                val shiftLampByte = data[8].toInt() and 0xFF
                val status = (shiftLampByte shr 6) and 0x03
                val level = shiftLampByte and 0x3F
                val shiftRpm = BikeFrameDecoder.decodeShiftLampRpm(shiftLampByte)
                shiftLamp = ShiftLamp(status = status, level = level, rpm = shiftRpm)
                if (shiftRpm != null) {
                    logs += "🏍️ Dash Shift-Up Lamp read from bike: $shiftRpm RPM (Level: $level, Mode: $status)"
                    packets += RawTelemetryPacket(shiftLampRpm = shiftRpm)
                }

                if (!clockSynced) {
                    clockSynced = true
                    requestClockSync = true
                }
            }
        }

        // ── Frame 0x4A: High Frequency Telemetry (Speed, RPM, Gear, Throttle, Lean, G-force) ──
        if (frameId == 0x4A) {
            if (data.size < 15) return finish()
            val speedOffset = 9
            val rpmOffset = 11
            val gearOffset = 13
            val throttleOffset = 14
            val leanOffset = 19
            val wheelieOffset = 21
            val brakeOffset = 35

            // Wheel Speed with InfoConfig (0x40) scaling
            val speedMode = infoConfigMode(9, 0x0C)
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
            val rpmMode = infoConfigMode(9, 0x03)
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
            val thrMode = infoConfigMode(10, 0x0C)
            val throttleRaw = data[throttleOffset].toInt() and 0xFF
            val throttle = when {
                thrMode == 1 -> (throttleRaw * 0.3921568627f).coerceIn(0f, 100f)
                thrMode == 0 && throttleRaw <= 128 -> (throttleRaw * 0.78125f).coerceIn(0f, 100f)
                else -> (throttleRaw * 0.78740157f).coerceIn(0f, 100f)
            }

            // Lean Angle & Direction with InfoConfig (0x40) scaling
            val leanMode = infoConfigMode(11, 0xC0)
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
            val whMode = infoConfigMode(11, 0x0C)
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

            val absLean = abs(lean)
            val leanDir = if (lean < -1.0f) "LEFT" else if (lean > 1.0f) "RIGHT" else "CENTER"

            packets += RawTelemetryPacket(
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
            return finish()
        }

        // ── Frame 0x41: 12V ECU Battery & Fuel ──
        if (frameId == 0x41 && data.size > 14) {
            val battRaw = data[14].toInt() and 0xFF
            val ecuBattery = if (battRaw != 0xFF && battRaw > 0) (battRaw / 12.23f) else null
            val fuelGauge = if (data.size > 30) (data[30].toInt() and 0x0F) else null

            packets += RawTelemetryPacket(
                ecuBattery = ecuBattery,
                fuelGaugeBars = fuelGauge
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
                val maskedVin = vin?.takeLast(4)?.let { "***$it" } ?: "N/A"
                logs += "🏍️ Bike Model Identified: $model (Raw: ${rawCode ?: "N/A"}, VIN: $maskedVin)"
            }
            packets += RawTelemetryPacket(bikeModel = model, vin = vin)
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

            logs += "RX 0x48 VehicleSettings: mode=$modeStr, ktrc=$ktrcStr, power=$powerStr, kqs=$kqsStr (bModeKtrc=0x${bModeKtrc?.let { "%02X".format(it) } ?: "null"})"
            if (modeStr != null || ktrcStr != null || powerStr != null || kqsStr != null) {
                packets += RawTelemetryPacket(
                    ktrcLevel = ktrcStr,
                    ridingMode = modeStr,
                    kqsStatus = kqsStr,
                    powerMode = powerStr
                )
            }
        }

        // ── Frame 0x4B: Suspension & IMU (45° Physical Tilt Corrected) ──
        if (frameId == 0x4B && data.size >= 43) {
            val ayG = readImuAxis(data, 15, 16, 22, 21) // Y axis
            val axG = readImuAxis(data, 25, 26, 32, 31) // X axis

            var longitudinalG: Float? = null

            if (axG != null && ayG != null) {
                val sin45 = 0.70710678f
                // Bike 6-axis IMU is mounted at 45° about lateral axis
                val rawLongG = (axG - ayG) * sin45
                // Deadband to ensure stationary reading is strictly 0.00 G
                longitudinalG = if (abs(rawLongG) < 0.05f) 0.0f else rawLongG
            }

            // Wheel speed fallback from block 45
            var frontKmh: Float? = null
            if (data.size > 48) {
                val blockPresent = (data[45].toInt() and 0xFF) != 0xFF || (data[46].toInt() and 0xFF) != 0xFF
                if (blockPresent) {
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
                crashImuTriggered = true
            }

            if (longitudinalG != null || frontKmh != null || tcsActiveFromImu != null) {
                packets += RawTelemetryPacket(
                    speed = frontKmh,
                    accelG = longitudinalG, // 0.00 G stationary! Positive = accelerating, Negative = braking
                    ktrcActive = tcsActiveFromImu
                )
            }
        }

        // ── Frame 0x45: Riding Log Extension (Coolant Temp, Intake Air Temp, Instant Fuel) ──
        if (frameId == 0x45 && data.size >= 21) {
            val b17 = data[17].toInt() and 0xFF
            val b20 = data[20].toInt() and 0xFF
            // Temperatures per motorcycle cluster spec: raw offset 40, sensor absent = 0x00 / 0xFF
            val waterTemp = decodeTemperatureC(b17, WATER_TEMP_OFFSET_C, WATER_TEMP_RAW_RANGE)
            val airTemp = decodeTemperatureC(b20, AIR_TEMP_OFFSET_C, AIR_TEMP_RAW_RANGE)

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
                packets += RawTelemetryPacket(
                    waterTemp = waterTemp,
                    inletAirTemp = airTemp,
                    instantFuelConsumption = instFuel,
                    odometer = odoLong,
                    fuelGaugeBars = fuelBarsLong,
                    avgFuelMileage = avgMilLong,
                    ecuBattery = battLong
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

                                packets += RawTelemetryPacket(
                                    rpm = rpm,
                                    speed = speed,
                                    gear = gear,
                                    fuelGaugeBars = fuel
                                )
                            }
                            i += 6
                        }

                        0x17 -> { // Coolant Water Temp / Inlet Air Temp
                            if (tagPos + 5 < data.size) {
                                val wRaw = data[tagPos + 2].toInt() and 0xFF
                                val iRaw = data[tagPos + 5].toInt() and 0xFF
                                packets += RawTelemetryPacket(
                                    waterTemp = decodeTemperatureC(wRaw, WATER_TEMP_OFFSET_C),
                                    inletAirTemp = decodeTemperatureC(iRaw, AIR_TEMP_OFFSET_C)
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

                                packets += RawTelemetryPacket(
                                    maxLeanLeft = if (left > 0) left else null,
                                    maxLeanRight = if (right > 0) right else null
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

                                packets += RawTelemetryPacket(
                                    odometer = odo,
                                    avgFuelMileage = avgFuel,
                                    instantFuelConsumption = instFuel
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

                                packets += RawTelemetryPacket(
                                    tripA = tripA,
                                    tripB = tripB,
                                    avgSpeed = avgSpeed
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

        return finish()
    }
}
