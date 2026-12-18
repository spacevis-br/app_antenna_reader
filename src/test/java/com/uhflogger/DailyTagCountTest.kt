package com.uhflogger

import org.junit.Assert.assertEquals
import org.junit.Test

class DailyTagCountTest {
    @Test
    fun mesmoDia_mantem_diaNovo_zera() {
        assertEquals(42, DailyTagCount.countFor("2026-12-16", 42, "2026-12-16"))
        assertEquals(0, DailyTagCount.countFor("2026-12-15", 42, "2026-12-16"))
        assertEquals(0, DailyTagCount.countFor(null, 0, "2026-12-16"))
    }
}
