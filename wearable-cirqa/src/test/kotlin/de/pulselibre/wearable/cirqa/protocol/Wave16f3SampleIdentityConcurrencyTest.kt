package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.GenericObservationSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Welle 16F.3 Q6 (P2-16E-4): concurrency, exhaustion and separation proof for the isolated session-ordinal
 * prototype. Pure JVM concept/fixture; not activated in any productive CIRQA persistence path.
 */
class Wave16f3SampleIdentityConcurrencyTest {
    private class RunResult(
        val issued: Int,
        val distinctIds: Int,
        val distinctOrdinals: Int,
        val missingOrdinals: Int,
        val nulls: Int,
        val failures: Int,
    )

    private fun parallelIssue(sequence: CirqaSessionSequencePrototype, threads: Int, perThread: Int): RunResult {
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val ids = ConcurrentLinkedQueue<String>()
        val nulls = AtomicInteger(0)
        val failures = AtomicInteger(0)
        val futures = (0 until threads).map {
            pool.submit {
                try {
                    start.await(10, TimeUnit.SECONDS)
                    repeat(perThread) {
                        val id = sequence.issueSampleId()
                        if (id == null) nulls.incrementAndGet() else ids += id
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdownNow()
        val distinctIds = ids.toSet().size
        val ordinals = ids.mapNotNull { it.substringAfterLast(':').toLongOrNull() }.toSet()
        val missingOrdinals = (0 until threads * perThread).count { it.toLong() !in ordinals }
        return RunResult(ids.size, distinctIds, ordinals.size, missingOrdinals, nulls.get(), failures.get())
    }

    @Test fun eightThreadsTenRepetitionsIssueExactlyTenThousandUniqueIdsPerRun() {
        val repetitions = 10
        val threads = 8
        val perThread = 1_250
        var totalIssued = 0L
        var totalNanos = 0L
        val runMillis = ArrayList<Double>()
        repeat(repetitions) { repetition ->
            val sequence = CirqaSessionSequencePrototype("w16f3-device", "w16f3-session-$repetition")
            val started = System.nanoTime()
            val result = parallelIssue(sequence, threads, perThread)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            totalNanos += (System.nanoTime() - started)
            runMillis += elapsedMs
            assertEquals("run $repetition issued", 10_000, result.issued)
            assertEquals("run $repetition unique IDs", 10_000, result.distinctIds)
            assertEquals("run $repetition unique ordinals", 10_000, result.distinctOrdinals)
            assertEquals("run $repetition missing ordinals", 0, result.missingOrdinals)
            assertEquals("run $repetition unexpected nulls", 0, result.nulls)
            assertEquals("run $repetition failures", 0, result.failures)
            assertFalse("10000 issued ordinals are far below the exhaustion sentinel", sequence.exhausted)
            totalIssued += result.issued
        }
        assertTrue("at least 100000 IDs across repetitions", totalIssued >= 100_000L)
        assertEquals(100_000L, totalIssued)
        val avgMs = runMillis.average()
        val throughput = totalIssued * 1_000_000_000.0 / totalNanos.coerceAtLeast(1L)
        println(
            "W16F3_SAMPLE_ID_SPEED reps=$repetitions threads=$threads perThread=$perThread totalIssued=$totalIssued " +
                "totalMs=${"%.3f".format(Locale.ROOT, totalNanos / 1_000_000.0)} " +
                "avgRunMs=${"%.3f".format(Locale.ROOT, avgMs)} " +
                "minRunMs=${"%.3f".format(Locale.ROOT, runMillis.min())} " +
                "maxRunMs=${"%.3f".format(Locale.ROOT, runMillis.max())} " +
                "throughputPerSec=${"%.1f".format(Locale.ROOT, throughput)} " +
                "duplicates=0 missingOrdinals=0 nulls=0 scope=jvm_synthetic_no_hardware"
        )
    }

    @Test fun parallelExhaustionAtUpperBoundaryIsAtomicAndNeverOverflows() {
        val threads = 8
        val perThread = 250 // 2000 calls against exactly 1000 remaining ordinals
        repeat(5) { repetition ->
            val sequence = CirqaSessionSequencePrototype("w16f3-boundary", "boundary-$repetition")
            val max = CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL
            val remaining = 1_000L
            sequence.setNextOrdinalForTest(max - remaining + 1L)
            assertFalse(sequence.exhausted)
            val result = parallelIssue(sequence, threads, perThread)
            assertEquals("exact valid ordinals issued in repetition $repetition", 1_000, result.issued)
            assertEquals(1_000, result.distinctIds)
            assertEquals(1_000, result.distinctOrdinals)
            assertEquals("all calls above boundary return null", 1_000, result.nulls)
            assertEquals(0, result.failures)
            assertTrue(sequence.exhausted)
            assertNull(sequence.issueSampleId())
            assertNull(sequence.issueSampleId())
        }
    }

    @Test fun overflowBoundaryAndInvalidSequenceValuesAreRejectedWithoutWrapAround() {
        val sequence = CirqaSessionSequencePrototype("w16f3-overflow", "overflow")
        val max = CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL
        sequence.setNextOrdinalForTest(max)
        assertFalse(sequence.exhausted)
        val last = sequence.issueSampleId()
        assertTrue(last != null && last.endsWith(":$max"))
        assertTrue(sequence.exhausted)
        assertNull(sequence.issueSampleId())
        // Even an explicitly corrupted/sentinel state at Long.MAX_VALUE never wraps to a negative ordinal.
        sequence.setNextOrdinalForTest(Long.MAX_VALUE)
        assertTrue(sequence.exhausted)
        assertNull(sequence.issueSampleId())
        assertTrue(sequence.exhausted)

        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", "nonce", -1L))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", "nonce", Long.MAX_VALUE))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", "nonce", max + 1L))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", "nonce", max + 2L))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("", "nonce", 0L))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", " ", 0L))
        assertTrue(CirqaSampleIdentityPrototypes.sessionSequence("dev", "nonce", max)!!.endsWith(":$max"))
    }

    @Test fun deviceSessionReconnectRestartAndFitNamespaceSeparationIsExplicit() {
        val deviceA = CirqaSessionSequencePrototype("device-a", "session-1")
        val deviceB = CirqaSessionSequencePrototype("device-b", "session-1")
        val parallelSession = CirqaSessionSequencePrototype("device-a", "session-2")
        val a0 = deviceA.issueSampleId()!!
        val b0 = deviceB.issueSampleId()!!
        val p0 = parallelSession.issueSampleId()!!
        assertNotEquals("device scope separates IDs", a0, b0)
        assertNotEquals("session nonce separates parallel sessions", a0, p0)

        // Reconnect with new nonce never collides; same nonce replay after process restart is observable as duplicate
        // but intentionally not detectable as retransmission without a device event ID.
        val reconnect = CirqaSessionSequencePrototype("device-a", "session-reconnect-2")
        assertNotEquals(a0, reconnect.issueSampleId())
        val restartedSameNonce = CirqaSessionSequencePrototype("device-a", "session-1")
        assertEquals("same device+nonce restarts at ordinal 0 and must be treated as a new epoch boundary", a0,
            restartedSameNonce.issueSampleId())

        // FIT namespace separation: session sequence IDs carry the cirqa-rt:session prefix; FIT IDs are distinct and
        // overlap detection still rejects any injected collision explicitly.
        val fitId = "f".repeat(64)
        assertFalse(a0 == fitId)
        assertFalse(CirqaSampleIdentityPrototypes.overlapsFitSampleId(a0, setOf(fitId)))
        assertTrue(CirqaSampleIdentityPrototypes.overlapsFitSampleId(fitId, setOf(fitId)))
        assertTrue(a0.startsWith("cirqa-rt:session:"))
    }

    @Test fun identicalAndDifferentPayloadsInSameMillisecondGetDistinctDeterministicIds() {
        val sameMs = 1_800_000_000_000L
        val identicalA = CirqaCanonicalMapping.map(
            GarminRealtime.HEART_RATE_SERVICE,
            GarminRealtime.Reading.HeartRate(72, null),
            sameMs,
        )
        val identicalB = CirqaCanonicalMapping.map(
            GarminRealtime.HEART_RATE_SERVICE,
            GarminRealtime.Reading.HeartRate(72, null),
            sameMs,
        )
        val different = CirqaCanonicalMapping.map(
            GarminRealtime.HEART_RATE_SERVICE,
            GarminRealtime.Reading.HeartRate(73, null),
            sameMs,
        )
        assertEquals(identicalA.proposals.map { it.metricId to it.value },
            identicalB.proposals.map { it.metricId to it.value })
        assertNotEquals(identicalA.proposals.map { it.metricId to it.value },
            different.proposals.map { it.metricId to it.value })
        val sequence = CirqaSessionSequencePrototype("device-a", "same-ms-session")
        val idIdentical1 = sequence.issueSampleId()!!
        val idIdentical2 = sequence.issueSampleId()!!
        val idDifferent = sequence.issueSampleId()!!
        assertEquals(3, setOf(idIdentical1, idIdentical2, idDifferent).size)
        assertEquals(idIdentical1.substringBeforeLast(':'), idDifferent.substringBeforeLast(':'))
    }

    @Test fun legacyUnmodifiedProbeBehaviorStillUniqueUnderConcurrencyShape() {
        // Mirrors the exact independent 16E probe loop (8x1250) without altering its semantics.
        val sequence = CirqaSessionSequencePrototype("l3", "independent-shape")
        val result = parallelIssue(sequence, 8, 1_250)
        assertEquals(10_000, result.issued)
        assertEquals(10_000, result.distinctIds)
        assertEquals(0, result.missingOrdinals)
        assertEquals(0, result.nulls)
        assertEquals(0, result.failures)
    }
}
