package com.kalaiselvan.ride.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class UnitConversionsTest {

    @Test
    fun testKmhToMph() {
        assertEquals(62.1371, UnitConversions.kmhToMph(100.0), 0.001)
        assertEquals(62.1371f, UnitConversions.kmhToMph(100f), 0.01f)
    }

    @Test
    fun testKmPerLitreToMpg() {
        assertEquals(41.1626f, UnitConversions.kmPerLitreToMpg(17.5f), 0.01f)
        assertEquals(41.1626, UnitConversions.kmPerLitreToMpg(17.5), 0.001)
    }
}
