package com.kalaiselvan.ride.utils

import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedColorScaleTest {

    @Test
    fun testKmhBoundaries() {
        assertEquals(0xFF00E676L, SpeedColorScale.colorFor(0f, SpeedUnit.KMH))
        assertEquals(0xFF00E676L, SpeedColorScale.colorFor(39.9f, SpeedUnit.KMH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorFor(40f, SpeedUnit.KMH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorFor(74.9f, SpeedUnit.KMH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorFor(75f, SpeedUnit.KMH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorFor(104.9f, SpeedUnit.KMH))
        assertEquals(0xFFFF1744L, SpeedColorScale.colorFor(105f, SpeedUnit.KMH))
    }

    @Test
    fun testMphBoundaries() {
        assertEquals(0xFF00E676L, SpeedColorScale.colorFor(0f, SpeedUnit.MPH))
        assertEquals(0xFF00E676L, SpeedColorScale.colorFor(24.9f, SpeedUnit.MPH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorFor(25f, SpeedUnit.MPH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorFor(46.9f, SpeedUnit.MPH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorFor(47f, SpeedUnit.MPH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorFor(64.9f, SpeedUnit.MPH))
        assertEquals(0xFFFF1744L, SpeedColorScale.colorFor(65f, SpeedUnit.MPH))
    }

    @Test
    fun testLabelClassifierAgreement() {
        for (unit in SpeedUnit.entries) {
            val bands = SpeedColorScale.bands(unit)
            for (band in bands) {
                val nums = Regex("""\d+""").findAll(band.label).map { it.value.toFloat() }.toList()
                when {
                    band.label.startsWith("<") -> {
                        assertEquals(1, nums.size)
                        val upper = nums[0]
                        assertEquals(band.argb, SpeedColorScale.colorFor(0f, unit))
                        assertEquals(band.argb, SpeedColorScale.colorFor(upper - 0.1f, unit))
                    }
                    band.label.startsWith("≥") -> {
                        assertEquals(1, nums.size)
                        val lower = nums[0]
                        assertEquals(band.argb, SpeedColorScale.colorFor(lower, unit))
                        assertEquals(band.argb, SpeedColorScale.colorFor(lower + 50f, unit))
                    }
                    else -> {
                        assertEquals(2, nums.size)
                        val lower = nums[0]
                        val upper = nums[1]
                        assertEquals(band.argb, SpeedColorScale.colorFor(lower, unit))
                        assertEquals(band.argb, SpeedColorScale.colorFor(upper - 0.1f, unit))
                    }
                }
            }
        }
    }

    @Test
    fun testLegendArityAndOrdering() {
        for (unit in SpeedUnit.entries) {
            val bands = SpeedColorScale.bands(unit)
            assertEquals(4, bands.size)
            assertEquals(0, bands.first().lower)
            assertNull(bands.last().upper)

            val uppers = bands.mapNotNull { it.upper }
            assertEquals(3, uppers.size)
            assertTrue(uppers[0] < uppers[1] && uppers[1] < uppers[2])
        }
    }

    @Test
    fun testToJsArrayFormat() {
        assertEquals(
            """[[40,"#00E676"],[75,"#FFEA00"],[105,"#FF9100"],[null,"#FF1744"]]""",
            SpeedColorScale.toJsArray(SpeedUnit.KMH)
        )
        assertEquals(
            """[[25,"#00E676"],[47,"#FFEA00"],[65,"#FF9100"],[null,"#FF1744"]]""",
            SpeedColorScale.toJsArray(SpeedUnit.MPH)
        )
    }
}
