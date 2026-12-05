package com.kalaiselvan.ride.bluetooth

/**
 * Pure, stateless protocol decoding helpers for TVS/BMW bike BLE frames.
 * Extracted from [BikeGattManager] for JVM unit testability.
 */
object BikeFrameDecoder {

    /**
     * Extracts a 1-bit configuration mode from a cached `0x40` InfoConfig payload.
     * Returns 0 or 1, or -1 if [infoConfig] is null, too short, or out of range.
     */
    fun getInfoConfigMode(infoConfig: ByteArray?, index: Int, mask: Int): Int {
        val cfg = infoConfig ?: return -1
        if (cfg.size <= index || index < 0) return -1
        val b = cfg[index].toInt() and 0xFF
        var m = mask
        var shift = 0
        while (m and 1 == 0 && shift < 8) {
            m = m shr 1
            shift++
        }
        val v = (b and mask) shr shift
        return if (v in 0..1) v else -1
    }

    /**
     * Decodes a 16-bit signed-offset IMU axis value from a telemetry frame.
     * Returns null if out of bounds, sentinel `0xFFFF`, or raw zero.
     */
    fun readImuAxis(v: ByteArray, a: Int, b: Int, hi: Int, lo: Int): Float? {
        if (v.size <= maxOf(hi, lo)) return null
        if ((v[a].toInt() and 0xFF) == 0xFF && (v[b].toInt() and 0xFF) == 0xFF) return null
        val x = ((v[hi].toInt() and 0xFF) shl 8) or (v[lo].toInt() and 0xFF)
        return if (x == 0) null else (x * 4.1768f / 32768.0f) - 4.1768f
    }

    /**
     * Decodes the shift-up lamp RPM from byte 8 of a `0x1B` General Settings frame.
     * Returns null if the level is outside the valid 1..61 range.
     */
    fun decodeShiftLampRpm(shiftLampByte: Int): Int? {
        val level = shiftLampByte and 0x3F
        return if (level in 1..61) (level - 1) * 250 + 3000 else null
    }
}
