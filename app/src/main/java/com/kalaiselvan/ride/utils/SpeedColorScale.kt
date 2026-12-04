package com.kalaiselvan.ride.utils

import com.kalaiselvan.ride.preferences.SpeedUnit
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Single source of truth for Ride History speed colour bands, legend labels,
 * and WebView JS thresholds.
 *
 * Kotlin (no Android framework imports), JVM-testable.
 */
object SpeedColorScale {

    private data class SpeedBand(val upperKmh: Float?, val argb: Long)

    internal data class DisplayBand(
        val lower: Int,
        val upper: Int?,
        val argb: Long
    ) {
        val label: String
            get() = when {
                lower == 0 && upper != null -> "<$upper"
                upper != null -> "$lower–<$upper"
                else -> "≥$lower"
            }

        val hexColor: String
            get() = String.format(Locale.US, "#%06X", argb and 0x00FFFFFFL)
    }

    private val BANDS = listOf(
        SpeedBand(40f, 0xFF00E676L),
        SpeedBand(75f, 0xFFFFEA00L),
        SpeedBand(105f, 0xFFFF9100L),
        SpeedBand(null, 0xFFFF1744L)
    )

    /**
     * Returns the multiplicative factor to convert a speed in km/h to [unit].
     */
    fun kmhToUnitFactor(unit: SpeedUnit): Double = when (unit) {
        SpeedUnit.KMH -> 1.0
        SpeedUnit.MPH -> UnitConversions.KM_TO_MILES
    }

    /**
     * Returns the uppercase display unit suffix ("KM/H" or "MPH").
     */
    fun unitSuffix(unit: SpeedUnit): String = when (unit) {
        SpeedUnit.KMH -> "KM/H"
        SpeedUnit.MPH -> "MPH"
    }

    /**
     * Returns the ordered list of speed bands with thresholds rounded in [unit].
     */
    internal fun bands(unit: SpeedUnit): List<DisplayBand> {
        val factor = kmhToUnitFactor(unit)
        var prevLower = 0
        return buildList(BANDS.size) {
            for (band in BANDS) {
                val upper = band.upperKmh?.let { (it * factor).roundToInt() }
                add(DisplayBand(lower = prevLower, upper = upper, argb = band.argb))
                if (upper != null) {
                    prevLower = upper
                }
            }
        }
    }

    /**
     * Classifies [displaySpeed] (which MUST already be converted into [unit]) into its band ARGB colour.
     * Note: [Float.NaN] falls through to the highest band because `NaN < upper` is false.
     */
    fun colorForDisplaySpeed(displaySpeed: Float, unit: SpeedUnit): Long {
        val activeBands = bands(unit)
        return activeBands.first { it.upper == null || displaySpeed < it.upper }.argb
    }

    /**
     * Serializes the converted [unit] thresholds and hex colours as a JSON array for the RideMapView WebView.
     */
    fun toJsArray(unit: SpeedUnit): String {
        return bands(unit).joinToString(prefix = "[", postfix = "]", separator = ",") { band ->
            val upperLiteral = band.upper?.toString() ?: "null"
            """[$upperLiteral,"${band.hexColor}"]"""
        }
    }
}
