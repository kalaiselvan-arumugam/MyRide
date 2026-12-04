package com.kalaiselvan.ride.utils

import com.kalaiselvan.ride.preferences.SpeedUnit
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Single source of truth for Ride History speed colour bands, legend labels,
 * and WebView JS thresholds. Pure Kotlin so it is JVM-testable.
 */
object SpeedColorScale {

    data class SpeedBand(val upperKmh: Float?, val argb: Long)

    data class DisplayBand(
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
            get() = String.format(Locale.US, "#%06X", argb and 0xFFFFFF)
    }

    private val BANDS = listOf(
        SpeedBand(40f, 0xFF00E676L),
        SpeedBand(75f, 0xFFFFEA00L),
        SpeedBand(105f, 0xFFFF9100L),
        SpeedBand(null, 0xFFFF1744L)
    )

    fun perKmh(unit: SpeedUnit): Double = when (unit) {
        SpeedUnit.KMH -> 1.0
        SpeedUnit.MPH -> UnitConversions.KM_TO_MILES
    }

    fun unitSuffix(unit: SpeedUnit): String = when (unit) {
        SpeedUnit.KMH -> "km/h"
        SpeedUnit.MPH -> "mph"
    }

    fun bands(unit: SpeedUnit): List<DisplayBand> {
        val factor = perKmh(unit)
        var prevLower = 0
        return BANDS.map { band ->
            val upper = band.upperKmh?.let { (it * factor).roundToInt() }
            val displayBand = DisplayBand(lower = prevLower, upper = upper, argb = band.argb)
            if (upper != null) {
                prevLower = upper
            }
            displayBand
        }
    }

    fun colorFor(displaySpeed: Float, unit: SpeedUnit): Long {
        val activeBands = bands(unit)
        for (band in activeBands) {
            if (band.upper == null || displaySpeed < band.upper) {
                return band.argb
            }
        }
        return activeBands.last().argb
    }

    fun toJsArray(unit: SpeedUnit): String {
        return bands(unit).joinToString(prefix = "[", postfix = "]", separator = ",") { band ->
            val upperLiteral = band.upper?.toString() ?: "null"
            """[$upperLiteral,"${band.hexColor}"]"""
        }
    }
}
