package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #329 (owner 26.11.2026): band sleep stages are shown as events only; unknown codes are never turned into a stage. */
class SleepStagesTest {
    @Test fun stageReadUsesTheTypedInclusiveWindowAndExistingProfileMapping() {
        val now = 123_456_789L
        var observed: SleepStageReadRequest? = null
        val port = SleepStageReadPort { request ->
            observed = request
            listOf(
                SleepStagePoint(now - 2_000L, 1.0, "profile_code"),
                SleepStagePoint(now - 1_000L, 3.0, "profile_code"),
                SleepStagePoint(now, 5.0, "profile_code")
            )
        }

        val night = SleepStages.read(port, now)

        assertEquals(SleepStageReadRequest(now - SleepStages.WINDOW_MS, now + 1), observed)
        assertEquals(listOf(1, 3), night.events.map { it.code })
    }

    @Test fun keepsProfileStagesInTimeOrderAndCountsThem() {
        val night = SleepStages.of(listOf(
            SleepStagePoint(3_000L, 2.0, "profile_code"), SleepStagePoint(1_000L, 1.0, "profile_code"), SleepStagePoint(2_000L, 3.0, "profile_code"),
            SleepStagePoint(4_000L, 4.0, "profile_code"), SleepStagePoint(5_000L, 0.0, "profile_code")))
        assertEquals(listOf(1, 3, 2, 4, 0), night.events.map { it.code })
        assertEquals(mapOf(1 to 1, 3 to 1, 2 to 1, 4 to 1, 0 to 1), night.counts)
        assertEquals(1_000L, night.firstMs); assertEquals(5_000L, night.lastMs)
    }

    @Test fun unknownCodesFractionsAndOtherUnitsAreDropped() {
        val night = SleepStages.of(listOf(
            SleepStagePoint(1L, 5.0, "profile_code"), SleepStagePoint(2L, 2.5, "profile_code"), SleepStagePoint(3L, 2.0, "percent"),
            SleepStagePoint(4L, Double.NaN, "profile_code")))
        assertEquals(0, night.events.size); assertNull(night.firstMs)
    }

    @Test fun importingSleepStagesClearsOverviewCacheButDailyMetricsDoNot() {
        val staleNight = SleepStages.Night(listOf(SleepStages.Event(1L, SleepStages.LIGHT)))
        SleepCardCache.invalidate()
        val initialVersion = SleepCardCache.snapshot().version
        assertEquals(true, SleepCardCache.publish(initialVersion,
            listOf(staleNight) to System.currentTimeMillis(), emptyList(), emptyMap()))

        SleepStages.invalidateIfChanged(listOf("active_calories", "steps"))
        assertEquals(1, SleepCardCache.snapshot().nights?.first?.size)

        val staleRefreshVersion = SleepCardCache.snapshot().version
        SleepStages.invalidateIfChanged(listOf("heart_rate"))
        assertNull(SleepCardCache.snapshot().nights)
        assertEquals(emptyMap<Long, NightStats.Stats>(), SleepCardCache.snapshot().nightStats)

        // A refresh that started before the import must not republish its old snapshot afterwards.
        assertNull(SleepCardCache.publish(staleRefreshVersion,
            listOf(staleNight) to System.currentTimeMillis(), emptyList(), emptyMap()))
        assertNull(SleepCardCache.snapshot().nights)

        val currentVersion = SleepCardCache.snapshot().version
        assertEquals(true, SleepCardCache.publish(currentVersion,
            listOf(staleNight) to System.currentTimeMillis(), emptyList(), emptyMap()))
        SleepStages.invalidateIfChanged(emptyList(), listOf(BandSleepAssessment.MSG_ASSESSMENT))
        assertNull(SleepCardCache.snapshot().nights)

        val sleepLevelVersion = SleepCardCache.snapshot().version
        assertEquals(true, SleepCardCache.publish(sleepLevelVersion,
            listOf(staleNight) to System.currentTimeMillis(), emptyList(), emptyMap()))
        SleepStages.invalidateIfChanged(listOf("sleep_level"))
        assertNull(SleepCardCache.snapshot().nights)
    }
}
