package de.pulselibre.activities.recognition

import de.pulselibre.ProjectionPoint
import de.pulselibre.activities.SportRecognitionSignals
import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Regression for the productive ±60 s step query: pre-window counter snapshots have negative relative seconds.
 * They must not make the whole increment list fail; only intervals fully inside the activity window contribute.
 */
class SportSignalAnalyzerStepBoundaryTest {
    private val startMs = 1_800_000_000_000L
    private val endMs = startMs + 120_000L

    private fun point(atMs: Long, count: Double) = ProjectionPoint(atMs, count, "steps")

    private fun port(samples: List<ProjectionPoint>) = object : SportRecognitionSignalsReadPort {
        override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals {
            // Production queries [start - 60 s, end + 60 s); return the prepared list for this scenario.
            return SportRecognitionSignals(emptyList(), emptyList(), samples)
        }
    }

    private fun snapshot(vector: SportRecognition.Vector): Map<SportRecognition.Feature, Pair<Double?, Double>> =
        SportRecognition.Feature.values().associateWith { vector.get(it) to vector.reliability(it) }

    private val inWindow = listOf(
        point(startMs, 110.0),
        point(startMs + 10_000L, 115.0),
        point(startMs + 20_000L, 120.0),
        point(startMs + 30_000L, 125.0),
        point(startMs + 40_000L, 130.0),
        point(startMs + 50_000L, 135.0),
        point(startMs + 60_000L, 140.0),
        point(startMs + 70_000L, 145.0),
        point(startMs + 80_000L, 150.0),
        point(startMs + 90_000L, 5.0), // genuine counter reset -> new epoch, no fake negative increment
        point(startMs + 100_000L, 15.0),
        point(startMs + 110_000L, 25.0),
        point(endMs, 35.0),
    )

    @Test
    fun samplesBeforeActivityStartDoNotEraseValidStepIncrementsInsideAndAfterWindow() {
        val withPreStart = listOf(point(startMs - 10_000L, 100.0), point(startMs - 20_000L, 95.0)) + inWindow +
            point(endMs + 10_000L, 40.0)
        val withoutPreStart = inWindow + point(endMs + 10_000L, 40.0)

        val withPre = SportSignalAnalyzer.vector(startMs, endMs, emptyList(), port(withPreStart))
        val withoutPre = SportSignalAnalyzer.vector(startMs, endMs, emptyList(), port(withoutPreStart))

        assertNotNull("valid in-window steps must yield a vector", withPre)
        assertNotNull(withoutPre)
        assertEquals("pre-window samples must not change any feature or reliability",
            snapshot(withoutPre!!), snapshot(withPre!!))
        assertNotNull("step rate must survive the productive ±60 s query",
            withPre.get(SportRecognition.Feature.STEP_RATE_P10))
        assertEquals(20.0, withPre.get(SportRecognition.Feature.STEP_RATE_P10)!!, 1e-9)
        assertEquals(60.0, withPre.get(SportRecognition.Feature.STEP_RATE_P90)!!, 1e-9)
        assertEquals(1.0, withPre.reliability(SportRecognition.Feature.STEP_RATE_P10), 1e-9)
        assertTrue("increments after the reset remain represented",
            withPre.get(SportRecognition.Feature.STEP_RATE_P10)!! > 0.0)
    }

    @Test
    fun onlyPreStartSamplesProduceNoStepFeaturesInsteadOfFailingTheWholeList() {
        val preOnly = listOf(point(startMs - 10_000L, 100.0), point(startMs - 5_000L, 105.0))
        val vector = SportSignalAnalyzer.vector(startMs, endMs, emptyList(), port(preOnly))
        assertNotNull(vector)
        assertTrue("pre-start snapshots cannot contribute an in-window increment",
            with(vector!!) { get(SportRecognition.Feature.STEP_RATE_P10) == null })
    }

    @Test
    fun bandStepPatternsStillRejectsNegativeRelativeTimesAsContractRule() {
        try {
            BandStepPatterns.increments(listOf(
                BandStepPatterns.CounterSample(-1.0, 10L, 0L),
                BandStepPatterns.CounterSample(0.0, 11L, 0L),
            ))
            fail("negative relative seconds are intentionally invalid for the pure BandStepPatterns contract")
        } catch (_: IllegalArgumentException) {
            // Intended pure-contract rule: the analyzer filters the query extension instead of weakening it.
        }
    }
}
