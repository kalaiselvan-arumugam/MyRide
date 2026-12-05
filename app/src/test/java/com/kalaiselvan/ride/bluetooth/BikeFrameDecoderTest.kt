package com.kalaiselvan.ride.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BikeFrameDecoderTest {

    @Test
    fun `getInfoConfigMode returns -1 when config is null or index out of bounds`() {
        assertEquals(-1, BikeFrameDecoder.getInfoConfigMode(null, 0, 0x01))
        assertEquals(-1, BikeFrameDecoder.getInfoConfigMode(byteArrayOf(0x01), 5, 0x01))
    }

    @Test
    fun `getInfoConfigMode extracts masked bit correctly`() {
        val cfg = byteArrayOf(0x00, 0b0010_0100.toByte())
        assertEquals(1, BikeFrameDecoder.getInfoConfigMode(cfg, 1, 0x04))
        assertEquals(0, BikeFrameDecoder.getInfoConfigMode(cfg, 1, 0x02))
        assertEquals(1, BikeFrameDecoder.getInfoConfigMode(cfg, 1, 0x20))
    }

    @Test
    fun `readImuAxis returns null for out of bounds, sentinel, or zero`() {
        assertNull(BikeFrameDecoder.readImuAxis(byteArrayOf(0x01, 0x02), 0, 1, 2, 3))
        assertNull(BikeFrameDecoder.readImuAxis(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x10, 0x00), 0, 1, 2, 3))
        assertNull(BikeFrameDecoder.readImuAxis(byteArrayOf(0x00, 0x00, 0x00, 0x00), 0, 1, 2, 3))
    }

    @Test
    fun `readImuAxis decodes midpoint near zero g`() {
        // 0x8000 = 32768 -> (32768 * 4.1768 / 32768) - 4.1768 = 0.0f
        val frame = byteArrayOf(0x00, 0x00, 0x80.toByte(), 0x00)
        val result = BikeFrameDecoder.readImuAxis(frame, 0, 1, 2, 3)!!
        assertEquals(0.0f, result, 0.0001f)
    }

    @Test
    fun `decodeShiftLampRpm maps valid levels and rejects out of range`() {
        assertNull(BikeFrameDecoder.decodeShiftLampRpm(0x00)) // level 0
        assertEquals(3000, BikeFrameDecoder.decodeShiftLampRpm(0x01)) // level 1
        assertEquals(9000, BikeFrameDecoder.decodeShiftLampRpm(0x19)) // level 25
        assertNull(BikeFrameDecoder.decodeShiftLampRpm(0x3E)) // level 62
    }
}
