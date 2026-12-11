package com.kalaiselvan.ride.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BikeFrameParserTest {

    private val parser = BikeFrameParser()

    private fun padded(size: Int): ByteArray = ByteArray(size) { 0xFF.toByte() }

    /** TLV `0x17` frames only carry temperatures; `0x47` keeps the frame free of other blocks. */
    private fun frameTlvTemperatures(waterRaw: Int, airRaw: Int): ByteArray {
        val f = padded(20)
        f[0] = 0x47
        f[5] = 0x05
        f[6] = 0x17
        f[7] = waterRaw.toByte()
        f[10] = airRaw.toByte()
        return f
    }

    /** Minimal `0x4A` fast telemetry frame: speed 60 km/h, 4000 RPM, 3rd gear, full throttle. */
    private fun frame0x4A(): ByteArray {
        val f = padded(15)
        f[0] = 0x4A
        f[9] = 0x13
        f[10] = 0x33
        f[11] = 0x0F
        f[12] = 0xA0.toByte()
        f[13] = 0x03
        f[14] = 0x80.toByte()
        return f
    }

    // ── Temperature conversion (0x45 vs TLV 0x17) ──

    @Test
    fun `0x45 and TLV 0x17 use the same temperature conversion`() {
        val f45 = padded(21)
        f45[0] = 0x45
        f45[17] = 130.toByte()
        f45[20] = 70.toByte()
        val fromPrimary = parser.parse(f45).packets.single()

        assertEquals(90, fromPrimary.waterTemp)
        assertEquals(30, fromPrimary.inletAirTemp)

        val fromTlv = parser.parse(frameTlvTemperatures(130, 70)).packets.single()

        assertEquals(fromPrimary.waterTemp, fromTlv.waterTemp)
        assertEquals(fromPrimary.inletAirTemp, fromTlv.inletAirTemp)
    }

    @Test
    fun `absent temperature sensors decode to null on both paths`() {
        val f45 = padded(21)
        f45[0] = 0x45
        f45[17] = 0xFF.toByte()
        f45[20] = 0x00
        // The 0x45 block only emits when at least one field decodes, so an all-absent frame emits nothing
        assertTrue(parser.parse(f45).packets.isEmpty())

        val fromTlv = parser.parse(frameTlvTemperatures(0xFF, 0x00)).packets.single()

        assertNull(fromTlv.waterTemp)
        assertNull(fromTlv.inletAirTemp)
    }

    @Test
    fun `decodeTemperatureC applies the offset and rejects raw values outside the sensor range`() {
        assertEquals(
            1,
            BikeFrameParser.decodeTemperatureC(41, BikeFrameParser.WATER_TEMP_OFFSET_C, BikeFrameParser.WATER_TEMP_RAW_RANGE)
        )
        assertEquals(
            150,
            BikeFrameParser.decodeTemperatureC(190, BikeFrameParser.WATER_TEMP_OFFSET_C, BikeFrameParser.WATER_TEMP_RAW_RANGE)
        )
        assertNull(
            BikeFrameParser.decodeTemperatureC(191, BikeFrameParser.WATER_TEMP_OFFSET_C, BikeFrameParser.WATER_TEMP_RAW_RANGE)
        )
        assertNull(
            BikeFrameParser.decodeTemperatureC(0x00, BikeFrameParser.AIR_TEMP_OFFSET_C, BikeFrameParser.AIR_TEMP_RAW_RANGE)
        )
    }

    // ── Frame behaviour ──

    @Test
    fun `0x4A decodes speed, rpm, gear and throttle without InfoConfig`() {
        val p = parser.parse(frame0x4A()).packets.single()

        assertEquals(60.0f, p.speed!!, 0.01f)
        assertEquals(4000.0f, p.rpm!!, 0.01f)
        assertEquals(3, p.gear!!)
        assertEquals(100.0f, p.throttle!!, 0.01f)
        assertEquals(0.0f, p.leanAngle!!, 0.01f)
        assertEquals("CENTER", p.leanDirection)
    }

    @Test
    fun `0x40 InfoConfig switches speed scaling to the raw low-bit mode`() {
        val cfg = padded(15)
        cfg[0] = 0x40
        cfg[9] = 0x04

        parser.parse(cfg) // caches InfoConfig; the next 0x4A must use the raw low-bit speed mode

        val p = parser.parse(frame0x4A()).packets.single()
        assertEquals(307.0f, p.speed!!, 0.01f)
    }

    @Test
    fun `0x20 ACK logs the request result and emits no telemetry packet`() {
        val f = padded(5)
        f[0] = 0x20
        f[3] = 0x14
        f[4] = 0x00

        val result = parser.parse(f)

        assertTrue(result.packets.isEmpty())
        assertEquals("RX ACK 0x20 for 0x14 Turn-by-Turn Nav -> SUCCESS (Accepted by bike)", result.logs.single())
    }

    @Test
    fun `0x1B shift lamp decodes rpm and requests clock sync only once per link`() {
        val f = padded(15)
        f[0] = 0x1B
        f[5] = 0x05
        f[6] = 0x0A
        f[8] = 0x99.toByte() // mode 2, level 25

        val first = parser.parse(f)
        val lamp = requireNotNull(first.shiftLamp)

        assertEquals(9000, lamp.rpm)
        assertEquals(2, lamp.status)
        assertEquals(25, lamp.level)
        assertEquals(9000, first.packets.single().shiftLampRpm)
        assertTrue(first.requestClockSync)

        assertFalse(parser.parse(f).requestClockSync)

        parser.reset()
        assertTrue(parser.parse(f).requestClockSync)
    }

    @Test
    fun `0x48 decodes riding mode, KTRC, power mode and KQS`() {
        val f = padded(20)
        f[0] = 0x48
        f[18] = 0x0A // ROAD, KTRC 1
        f[19] = 0x22 // MIDDLE power, KQS off

        val p = parser.parse(f).packets.single()

        assertEquals("ROAD", p.ridingMode)
        assertEquals("1", p.ktrcLevel)
        assertEquals("MIDDLE", p.powerMode)
        assertEquals("OFF", p.kqsStatus)
    }

    @Test
    fun `0x03 decodes the model chunk into a rider-friendly model name`() {
        val f = padded(25)
        f[0] = 0x03
        f[5] = 0x02
        f[6] = 0x71
        "ZR900S".forEachIndexed { index, c -> f[7 + index] = c.code.toByte() }
        f[15] = 0x02
        f[16] = 0x72
        "ZRDS1".forEachIndexed { index, c -> f[17 + index] = c.code.toByte() }

        val p = parser.parse(f).packets.single()

        assertEquals("Z900", p.bikeModel)
        assertEquals("ZR900SZRDS1", p.vin)
    }

    @Test
    fun `0x4B hard braking asks for a crash check`() {
        val f = padded(52)
        f[0] = 0x4B
        // X and Y axes pushed to opposite ends so longitudinal G drops below -2.5 G
        f[22] = 0xFF.toByte()
        f[21] = 0xFF.toByte()
        f[32] = 0x00
        f[31] = 0x01
        // clear sentinels so both axes decode
        f[15] = 0x00
        f[16] = 0x00
        f[25] = 0x00
        f[26] = 0x00

        val result = parser.parse(f)

        assertTrue(result.crashImuTriggered)
    }
}
