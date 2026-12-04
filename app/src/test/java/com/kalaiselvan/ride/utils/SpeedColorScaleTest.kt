package com.kalaiselvan.ride.utils

import com.kalaiselvan.ride.preferences.SpeedUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SpeedColorScaleTest {

    @Test
    fun testKmhBoundaries() {
        assertEquals(0xFF00E676L, SpeedColorScale.colorForDisplaySpeed(0f, SpeedUnit.KMH))
        assertEquals(0xFF00E676L, SpeedColorScale.colorForDisplaySpeed(39.9f, SpeedUnit.KMH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorForDisplaySpeed(40f, SpeedUnit.KMH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorForDisplaySpeed(74.9f, SpeedUnit.KMH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorForDisplaySpeed(75f, SpeedUnit.KMH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorForDisplaySpeed(104.9f, SpeedUnit.KMH))
        assertEquals(0xFFFF1744L, SpeedColorScale.colorForDisplaySpeed(105f, SpeedUnit.KMH))
    }

    @Test
    fun testMphBoundaries() {
        assertEquals(0xFF00E676L, SpeedColorScale.colorForDisplaySpeed(0f, SpeedUnit.MPH))
        assertEquals(0xFF00E676L, SpeedColorScale.colorForDisplaySpeed(24.9f, SpeedUnit.MPH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorForDisplaySpeed(25f, SpeedUnit.MPH))
        assertEquals(0xFFFFEA00L, SpeedColorScale.colorForDisplaySpeed(46.9f, SpeedUnit.MPH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorForDisplaySpeed(47f, SpeedUnit.MPH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorForDisplaySpeed(64.9f, SpeedUnit.MPH))
        assertEquals(0xFFFF1744L, SpeedColorScale.colorForDisplaySpeed(65f, SpeedUnit.MPH))
    }

    @Test
    fun testDisplaySpeedContractRequiresPreConvertedInput() {
        // 100 in MPH mode is 100 mph (>= 65 mph -> red), whereas 62 mph is orange (47..<65)
        assertEquals(0xFFFF1744L, SpeedColorScale.colorForDisplaySpeed(100f, SpeedUnit.MPH))
        assertEquals(0xFFFF9100L, SpeedColorScale.colorForDisplaySpeed(62f, SpeedUnit.MPH))
    }

    @Test
    fun testNegativeAndNaNSpeeds() {
        assertEquals(0xFF00E676L, SpeedColorScale.colorForDisplaySpeed(-5f, SpeedUnit.KMH))
        assertEquals(0xFFFF1744L, SpeedColorScale.colorForDisplaySpeed(Float.NaN, SpeedUnit.KMH))
    }

    @Test
    fun testLabelClassifierAgreement() {
        for (unit in SpeedUnit.entries) {
            val bands = SpeedColorScale.bands(unit)
            for (i in bands.indices) {
                val band = bands[i]
                val nums = Regex("""\d+""").findAll(band.label).map { it.value.toFloat() }.toList()
                when {
                    band.label.startsWith("<") -> {
                        assertEquals(1, nums.size)
                        val upper = nums[0]
                        assertEquals(band.argb, SpeedColorScale.colorForDisplaySpeed(0f, unit))
                        assertEquals(band.argb, SpeedColorScale.colorForDisplaySpeed(upper - 0.1f, unit))
                        assertEquals(bands[i + 1].argb, SpeedColorScale.colorForDisplaySpeed(upper, unit))
                    }
                    band.label.startsWith("≥") -> {
                        assertEquals(1, nums.size)
                        val lower = nums[0]
                        assertEquals(band.argb, SpeedColorScale.colorForDisplaySpeed(lower, unit))
                        assertEquals(band.argb, SpeedColorScale.colorForDisplaySpeed(lower + 50f, unit))
                    }
                    else -> {
                        assertEquals(2, nums.size)
                        val lower = nums[0]
                        val upper = nums[1]
                        assertEquals(band.argb, SpeedColorScale.colorForDisplaySpeed(lower, unit))
                        assertEquals(band.argb, SpeedColorScale.colorForDisplaySpeed(upper - 0.1f, unit))
                        assertEquals(bands[i + 1].argb, SpeedColorScale.colorForDisplaySpeed(upper, unit))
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
    fun testUnitSuffixAndConversionFactor() {
        assertEquals("KM/H", SpeedColorScale.unitSuffix(SpeedUnit.KMH))
        assertEquals("MPH", SpeedColorScale.unitSuffix(SpeedUnit.MPH))
        assertEquals(1.0, SpeedColorScale.kmhToUnitFactor(SpeedUnit.KMH), 0.0)
        assertEquals(UnitConversions.KM_TO_MILES, SpeedColorScale.kmhToUnitFactor(SpeedUnit.MPH), 0.0)
    }

    @Test
    fun testHexColorMasksHighAlphaByte() {
        val band = SpeedColorScale.DisplayBand(lower = 0, upper = 40, argb = 0x80112233L)
        assertEquals("#112233", band.hexColor)
    }

    @Test
    fun testToJsArrayFormatAndKotlinSync() {
        assertEquals(
            """[[40,"#00E676"],[75,"#FFEA00"],[105,"#FF9100"],[null,"#FF1744"]]""",
            SpeedColorScale.toJsArray(SpeedUnit.KMH)
        )
        assertEquals(
            """[[25,"#00E676"],[47,"#FFEA00"],[65,"#FF9100"],[null,"#FF1744"]]""",
            SpeedColorScale.toJsArray(SpeedUnit.MPH)
        )

        val pairRegex = Regex("""\[(null|\d+),"(#[0-9A-F]{6})"\]""")
        val sampleKmhSpeeds = listOf(0f, 39f, 40f, 50f, 75f, 104f, 105f, 130f)

        for (unit in SpeedUnit.entries) {
            val jsPairs = pairRegex.findAll(SpeedColorScale.toJsArray(unit)).map {
                val upper = it.groupValues[1].let { v -> if (v == "null") null else v.toInt() }
                upper to it.groupValues[2]
            }.toList()
            val factor = SpeedColorScale.kmhToUnitFactor(unit).toFloat()

            for (kmh in sampleKmhSpeeds) {
                val converted = kmh * factor
                val kotlinArgb = SpeedColorScale.colorForDisplaySpeed(converted, unit)
                val kotlinHex = String.format("#%06X", kotlinArgb and 0x00FFFFFFL)
                val jsHex = jsPairs.first { (upper, _) -> upper == null || converted < upper }.second
                assertEquals("Mismatch at $kmh km/h in $unit", kotlinHex, jsHex)
            }
        }
    }

    @Test
    fun testRideMapViewJsHasNoHardcodedSpeedScale() {
        val candidates = listOf(
            File("app/src/main/java/com/kalaiselvan/ride/ui/components/RideMapView.kt"),
            File("src/main/java/com/kalaiselvan/ride/ui/components/RideMapView.kt")
        )
        val rideMapView = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate RideMapView.kt from ${File(".").absolutePath}")
        val source = rideMapView.readText()
        val getColorStart = source.indexOf("function getColor(")
        val drawRouteStart = source.indexOf("function drawRoute(")
        assertTrue(getColorStart in 0 until drawRouteStart)

        val getColorBody = source.substring(getColorStart, drawRouteStart)
        assertFalse(getColorBody.contains("s < 40"))
        assertFalse(getColorBody.contains("s < 75"))
        assertFalse(getColorBody.contains("s < 105"))
        assertFalse(getColorBody.contains("#00E676"))
        assertFalse(getColorBody.contains("#FFEA00"))
        assertFalse(getColorBody.contains("#FF9100"))
    }
}
