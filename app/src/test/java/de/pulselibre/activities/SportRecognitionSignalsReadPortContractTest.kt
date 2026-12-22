package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SportRecognitionSignalsReadPortContractTest {
    private val request = SportRecognitionSignalsRequest(1_000L, 31_000L)
    private val signals = SportRecognitionSignals(
        heartRate = listOf(Triple(1_000L, 120.0, "bpm")),
        speed = listOf(Triple(2_000L, 2.5, "m/s")),
        steps = listOf(Triple(1_000L, 100.0, "count"), Triple(20_000L, 120.0, "count"))
    )

    @Test fun helperReturnsPortSignalsAndPassesRequest() {
        val actual = readSportRecognitionSignalsOrNull(SportRecognitionSignalsReadPort { requested ->
            assertEquals(request, requested)
            signals
        }, request)
        assertSame(signals, actual)
    }

    @Test fun helperReturnsNullWhenPortFails() {
        assertNull(readSportRecognitionSignalsOrNull(SportRecognitionSignalsReadPort { error("busy") }, request))
    }

    @Test fun vectorDelegatesWindowToPortAndBuildsVectorFromSignals() {
        var captured: SportRecognitionSignalsRequest? = null
        val vector = SportRecognizer.vector(1_000L, 31_000L, emptyList(), SportRecognitionSignalsReadPort { requested ->
            captured = requested
            signals
        })
        assertEquals(request, captured)
        assertNotNull(vector)
    }

    @Test fun vectorSkipsPortForEmptyWindow() {
        var calls = 0
        val vector = SportRecognizer.vector(1_000L, 1_000L, emptyList(), SportRecognitionSignalsReadPort {
            calls++
            signals
        })
        assertNull(vector)
        assertEquals(0, calls)
    }
}
