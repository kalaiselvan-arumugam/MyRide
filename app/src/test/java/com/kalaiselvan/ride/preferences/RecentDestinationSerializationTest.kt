package com.kalaiselvan.ride.preferences

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class RecentDestinationSerializationTest {

    @Test
    fun testRoundTripPreservesRouteDistanceMeters() {
        val original = RecentDestination(
            placeId = "place_1",
            mainText = "Nandi Hills",
            secondaryText = "Karnataka, India",
            lat = 13.3702,
            lng = 77.6835,
            timestamp = 1_700_000_000_000L,
            routeSummary = "NH 44",
            routeDistance = "62.5 KM",
            routeDistanceMeters = 62500
        )

        val json = AppPreferences.recentDestinationToJson(original)
        val restored = AppPreferences.recentDestinationFromJson(json)

        assertEquals(62500, restored.routeDistanceMeters)
        assertEquals("62.5 KM", restored.routeDistance)
        assertEquals("NH 44", restored.routeSummary)
    }

    @Test
    fun testLegacyJsonWithoutRouteDistanceMetersDefaultsToZeroAndKeepsString() {
        val legacyJson = JSONObject().apply {
            put("placeId", "legacy_1")
            put("mainText", "Mysuru")
            put("secondaryText", "Karnataka")
            put("lat", 12.2958)
            put("lng", 76.6394)
            put("timestamp", 1_700_000_000_000L)
            put("routeSummary", "NH 275")
            put("routeDistance", "145.0 km")
        }

        val restored = AppPreferences.recentDestinationFromJson(legacyJson)
        assertEquals(0, restored.routeDistanceMeters)
        assertEquals("145.0 km", restored.routeDistance)
    }
}
