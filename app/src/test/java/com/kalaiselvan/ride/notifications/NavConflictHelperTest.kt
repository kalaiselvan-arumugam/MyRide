package com.kalaiselvan.ride.notifications

import org.junit.Assert.assertEquals
import org.junit.Test

class NavConflictHelperTest {

    @Test
    fun `navAppDisplayName maps known navigation packages and falls back to package name`() {
        assertEquals("Google Maps", BikeNotificationListenerService.navAppDisplayName("com.google.android.apps.maps"))
        assertEquals("Google Maps Go", BikeNotificationListenerService.navAppDisplayName("com.google.android.apps.mapslite"))
        assertEquals("Waze", BikeNotificationListenerService.navAppDisplayName("com.waze"))
        assertEquals("HERE WeGo", BikeNotificationListenerService.navAppDisplayName("com.here.app.maps"))
        assertEquals("com.example.nav", BikeNotificationListenerService.navAppDisplayName("com.example.nav"))
    }

    @Test
    fun `formatConflictAppNames sorts display names deterministically`() {
        val summary = BikeNotificationListenerService.formatConflictAppNames(
            setOf("com.waze", "com.google.android.apps.maps")
        )
        assertEquals("Google Maps & Waze", summary)
    }
}
