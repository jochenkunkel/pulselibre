package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BandProjectionReadPortTest {
    private val request = BandProjectionReadRequest(
        startMs = 1_000L,
        endMs = 2_000L,
        metrics = setOf("spo2", "heart_rate")
    )

    @Test fun helperReturnsPortProjectionAndPassesRequest() {
        val expected = mapOf("spo2" to listOf(1_100L to 96.0), "heart_rate" to emptyList())
        val actual = readBandProjectionOrNull(BandProjectionReadPort { requested ->
            assertEquals(request, requested)
            expected
        }, request)
        assertEquals(expected, actual)
    }

    @Test fun helperReturnsNullWhenPortFails() {
        val actual = readBandProjectionOrNull(BandProjectionReadPort { error("busy") }, request)
        assertNull(actual)
    }
}
