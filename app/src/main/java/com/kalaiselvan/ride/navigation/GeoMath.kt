package com.kalaiselvan.ride.navigation

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin geospatial math utilities shared by [OlaNavEngine], [CurveAheadDetector], and unit tests.
 */
object GeoMath {

    fun computeCumulativeDistances(polyline: List<OlaLatLng>): DoubleArray {
        if (polyline.isEmpty()) return DoubleArray(0)
        val cum = DoubleArray(polyline.size)
        for (i in 1 until polyline.size) {
            cum[i] = cum[i - 1] + haversineMeters(
                polyline[i - 1].latitude, polyline[i - 1].longitude,
                polyline[i].latitude, polyline[i].longitude
            )
        }
        return cum
    }

    fun angularDifferenceDegrees(a: Float, b: Float): Float {
        val diff = abs(a - b) % 360f
        return if (diff > 180f) 360f - diff else diff
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return r * c
    }

    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val deltaLambda = Math.toRadians(lon2 - lon1)
        val y = sin(deltaLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(deltaLambda)
        val theta = atan2(y, x)
        return ((Math.toDegrees(theta) + 360.0) % 360.0).toFloat()
    }
}
