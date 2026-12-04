package com.kalaiselvan.ride.utils

import com.kalaiselvan.ride.preferences.SpeedUnit

/**
 * Standardized unit conversion constants and helpers across MyRide.
 */
object UnitConversions {
    const val KM_TO_MILES = 0.621371
    const val KM_TO_MILES_FLOAT = 0.621371f
    const val KM_PER_L_TO_MPG = 2.35215
    const val KM_PER_L_TO_MPG_FLOAT = 2.35215f
    const val METERS_TO_FEET = 3.280839895013123
    private const val IMPERIAL_FEET_THRESHOLD_METERS = 161 // < 0.1 MI

    fun kmToMiles(km: Double): Double = km * KM_TO_MILES
    fun kmToMiles(km: Float): Float = km * KM_TO_MILES_FLOAT
    fun milesToKm(miles: Double): Double = miles / KM_TO_MILES
    fun milesToKm(miles: Float): Float = miles / KM_TO_MILES_FLOAT

    fun kmhToMph(kmh: Float): Float = kmh * KM_TO_MILES_FLOAT
    fun kmhToMph(kmh: Double): Double = kmh * KM_TO_MILES

    fun kmPerLitreToMpg(kmPerLitre: Float): Float = kmPerLitre * KM_PER_L_TO_MPG_FLOAT
    fun kmPerLitreToMpg(kmPerLitre: Double): Double = kmPerLitre * KM_PER_L_TO_MPG

    fun formatDistanceMeters(distanceMeters: Int, speedUnit: SpeedUnit = SpeedUnit.KMH): String {
        val (value, unit) = formatDistanceValueAndUnit(distanceMeters, speedUnit)
        return "$value $unit"
    }

    fun formatDistanceValueAndUnit(
        distanceMeters: Int,
        speedUnit: SpeedUnit = SpeedUnit.KMH
    ): Pair<String, String> {
        val safeMeters = distanceMeters.coerceAtLeast(0)
        if (speedUnit == SpeedUnit.MPH) {
            return if (safeMeters >= IMPERIAL_FEET_THRESHOLD_METERS) {
                val miles = kmToMiles(safeMeters / 1000.0)
                Pair(String.format(java.util.Locale.US, "%.1f", miles), "MI")
            } else {
                val feet = Math.round(safeMeters * METERS_TO_FEET).toInt()
                val roundedFeet = if (feet >= 10) (feet / 10) * 10 else feet
                Pair("$roundedFeet", "FT")
            }
        }
        val value = when {
            safeMeters >= 1000 -> String.format(java.util.Locale.US, "%.1f", safeMeters / 1000.0)
            safeMeters >= 10 -> "${(safeMeters / 10) * 10}"
            else -> "$safeMeters"
        }
        val unit = if (safeMeters >= 1000) "KM" else "M"
        return Pair(value, unit)
    }
}
