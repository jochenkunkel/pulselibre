package de.pulselibre

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure identity-contract matrix for #1418 B6/N14; synthetic data only. */
class DashboardIdentityContractUnitTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 12, 30)
    private val time = day.atTime(10, 0).atZone(berlin).toInstant()
    private val later = time.plusSeconds(600)

    private fun obs(
        source: DashboardObservationSource,
        at: Instant,
        value: Double,
        id: String?,
    ) = DashboardObservation(source, at, value, id)

    @Test
    fun distinctIdentitiesAtSameTimeAndValueStayDistinctAcrossSources() {
        val liveA = obs(DashboardObservationSource.LIVE, time, 70.0, "event-a")
        val liveB = obs(DashboardObservationSource.LIVE, time, 70.0, "event-b")
        val fitA = obs(DashboardObservationSource.FIT, time, 70.0, "sample-a")
        val fitB = obs(DashboardObservationSource.FIT, time, 70.0, "sample-b")
        val later = obs(DashboardObservationSource.LIVE, later, 80.0, "event-c")

        val merged = mergeDashboardObservations(listOf(liveA, liveB, later), listOf(fitA, fitB))
        assertEquals(5, merged.size)
        val summary = DashboardDailyValues.summarizeObservationsDetailed(merged, DashboardMeasurement.PULSE, berlin, day, day.plusDays(1))
        assertEquals(5, summary.sampleCounts[day])
        assertEquals((70.0 * 4 + 80.0) / 5.0, summary.values[day]!!, 1e-9)
    }

    @Test
    fun onlyIdenticalStableRecordIdentityRepeatedWithSameContentCollapses() {
        val first = obs(DashboardObservationSource.FIT, time, 70.0, "sample-a")
        val repeat = first.copy()
        val later = obs(DashboardObservationSource.FIT, later, 80.0, "sample-b")
        val merged = mergeDashboardObservations(listOf(first, repeat), listOf(later))
        assertEquals(listOf(70.0, 80.0), merged.map { it.value })
        val summary = DashboardDailyValues.summarizeObservationsDetailed(merged, DashboardMeasurement.PULSE, berlin, day, day.plusDays(1))
        assertEquals(2, summary.sampleCounts[day])
        assertEquals(75.0, summary.values[day]!!, 1e-9)
    }

    @Test
    fun missingIdentityIsNeverDeduplicatedByEqualTimeAndValue() {
        val a = obs(DashboardObservationSource.LIVE, time, 70.0, null)
        val b = obs(DashboardObservationSource.LIVE, time, 70.0, null)
        val c = obs(DashboardObservationSource.FIT, time, 70.0, null)
        val merged = mergeDashboardObservations(listOf(a, b), listOf(c))
        assertEquals(3, merged.size)
        val summary = DashboardDailyValues.summarizeObservationsDetailed(merged, DashboardMeasurement.PULSE, berlin, day, day.plusDays(1))
        assertEquals(3, summary.sampleCounts[day])
        assertEquals(70.0, summary.values[day]!!, 1e-9)
    }

    @Test
    fun sameIdentityWithConflictingCorrectedContentIsNotSilentlyDropped() {
        val original = obs(DashboardObservationSource.CANONICAL, time, 70.0, "canonical-a")
        val correction = obs(DashboardObservationSource.CANONICAL, time, 72.0, "canonical-a")
        val merged = mergeDashboardObservations(listOf(original), listOf(correction))
        // Preserve both occurrences for conflict handling rather than guessing which one is current; the daily
        // conflict rule keeps that timestamp unavailable instead of inventing an average.
        assertEquals(2, merged.size)
        val summary = DashboardDailyValues.summarizeObservationsDetailed(merged, DashboardMeasurement.PULSE, berlin, day, day.plusDays(1))
        assertTrue(summary.values.isEmpty())
    }

    @Test
    fun sameTimeDifferentValueWithDistinctIdentitiesRemainsAnExplicitConflict() {
        val a = obs(DashboardObservationSource.FIT, time, 70.0, "sample-a")
        val b = obs(DashboardObservationSource.FIT, time, 72.0, "sample-b")
        val merged = mergeDashboardObservations(listOf(a), listOf(b))
        assertEquals(2, merged.size)
        val summary = DashboardDailyValues.summarizeObservationsDetailed(merged, DashboardMeasurement.PULSE, berlin, day, day.plusDays(1))
        assertTrue("conflicting values at the exact same instant must not be averaged", summary.values.isEmpty())
    }

    @Test
    fun legacyPairAdapterKeepsEveryEntryWithoutIdentityProof() {
        val merged = DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, berlin,
            listOf(time to 70.0, later to 80.0),
            listOf(time to 70.0),
        )
        assertEquals(3, merged.size)
    }
}
