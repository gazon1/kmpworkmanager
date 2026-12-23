package dev.brewkits.kmpworkmanager.utils

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class TimeUtilsTest {

    @Test
    fun currentTimeMillis_usesInjectedClockForEpochConversion() {
        val fixedClock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(1234567890123L)
        }

        assertEquals(1234567890123L, currentTimeMillis(fixedClock))
    }
}
