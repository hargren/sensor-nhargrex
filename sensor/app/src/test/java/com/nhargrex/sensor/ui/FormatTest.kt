package com.nhargrex.sensor.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pressure comes from the Pi in hPa and is shown in inches of mercury. */
class FormatTest {
    @Test
    fun pressureInInchesOfMercury() {
        assertEquals("26.37 inHg", formatReading("pressure_hpa", 893.1))
        assertEquals("29.91", formatCompact("pressure_hpa", 1013.0))
    }

    @Test
    fun otherReadingsUnchanged() {
        assertEquals("69.7°F", formatReading("temp_f", 69.7))
        assertEquals("34%", formatReading("humidity", 34.2))
    }

    @Test
    fun trendChangeConverted() {
        assertEquals("Falling: −0.06 inHg in 3 hours", pressureTrendText(PressureTrend("↘", "falling", -2.0)))
        assertEquals("Steady: +0.01 inHg in 3 hours", pressureTrendText(PressureTrend("→", "steady", 0.3)))
    }
}
