package de.pulselibre

import java.io.File
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AP07.04/AP07.04-Welle-9: automated cache invalidation boundary matrix.
 * TrendCache is one slot keyed by cached data's `today` plus `storedAt`; there is no global cache invalidation.
 * Retention/rollup/aggregation do not directly invalidate TrendCache; the stale window is bounded by age/day.
 */
class CacheInvalidationExpansionTest {
    private val day = LocalDate.of(2026, 11, 22)

    private fun data(today: LocalDate, step: Double = 500.0): TrendCardView.Data {
        val empty = emptyMap<LocalDate, Double>()
        val rest = TrendAnalysis.analyze(empty, today, 7, 1.0)
        val steps = TrendAnalysis.analyze(empty, today, 7, step)
        return TrendCardView.Data(
            FitnessOverview.assess(steps, rest), listOf(rest), listOf(steps),
            PairedCorrelation.analyze(empty, empty, 1), emptyList(), today = today
        )
    }

    @After fun clean() = TrendCache.invalidate()

    @Test
    fun staleTrendDataIsBoundedByTenMinutesUnlessInvalidatedOrDayChanges() {
        val cached = data(day)
        val storedAt = System.currentTimeMillis()
        TrendCache.store(cached, now = storedAt)
        assertSame("fresh cache returns the stored slot", cached, TrendCache.fresh(storedAt, day))
        assertSame("still fresh just before the age bound", cached,
            TrendCache.fresh(storedAt + TrendCache.MAX_AGE_MS - 1, day))
        assertNull("age bound expires the stale entry", TrendCache.fresh(storedAt + TrendCache.MAX_AGE_MS, day))
        assertSame("same-day stale minus one ms stays available", cached,
            TrendCache.fresh(storedAt + TrendCache.MAX_AGE_MS - 1, day))
        assertNull("calendar-day boundary expires the stale entry even within 10 minutes",
            TrendCache.fresh(storedAt, day.plusDays(1)))
        assertEquals("age bound is the documented 10 minutes", 600_000L, TrendCache.MAX_AGE_MS)
    }

    @Test
    fun singleCacheSlotIsOverwrittenAsAWholeAndInvalidationDropsEveryTrendKey() {
        val first = data(day, step = 500.0)
        val second = data(day, step = 900.0)
        TrendCache.store(first)
        assertSame(first, TrendCache.fresh(System.currentTimeMillis(), day))
        TrendCache.store(second)
        assertSame("store replaces the one snapshot (fitness/rest/steps/correlation), no partial keys",
            second, TrendCache.fresh(System.currentTimeMillis(), day))
        TrendCache.invalidate()
        assertNull("invalidate drops all cached trend keys at once", TrendCache.fresh(System.currentTimeMillis(), day))
    }

    @Test
    fun retentionStyleDeletionWithoutInvalidationCanShowStaleValuesOnlyUntilBoundedExpiry() {
        // Simulates a retention/rollup/aggregation pass that removed rows without touching TrendCache.
        val stale = data(day)
        TrendCache.store(stale)
        val afterDeletion = System.currentTimeMillis()
        assertSame("stale cached result can still be displayed after deletion", stale,
            TrendCache.fresh(afterDeletion, day))
        assertNull("it cannot be displayed after 10 minutes without a refresh", TrendCache.fresh(
            afterDeletion + TrendCache.MAX_AGE_MS + 1, day))
        TrendCache.invalidate()
        assertNull("targeted invalidation removes it immediately", TrendCache.fresh(afterDeletion, day))
    }

    @Test
    fun targetedInvalidationCallSitesMatchDocumentedMatrixWithoutGlobalInvalidation() {
        val app = File("src/main/java/de/pulselibre")
        val committer = File(app, "FitObservationCommitter.kt").readText()
        assertTrue("FIT commit invalidates TrendCache only after successful commit",
            committer.contains("TrendCache.invalidateAfterSuccessfulCommit()"))
        assertTrue("FIT commit selectively invalidates sleep metrics/messages",
            committer.contains("SleepStageInvalidation.invalidateIfChanged(changedMetrics"))
        val backup = File(app, "DatabaseBackup.kt").readText()
        val combinedInvalidations = Regex(
            "finally \\{ TrendCache\\.invalidate\\(\\); SleepStageInvalidation\\.invalidate\\(\\) \\}"
        ).findAll(backup).count()
        assertTrue("restore and recovery finally paths invalidate both UI caches", combinedInvalidations >= 2)
        assertTrue("backup/reset paths also invalidate TrendCache in reset finally",
            Regex("TrendCache\\.invalidate\\(\\)").findAll(backup).count() >= 3)
        assertTrue("backup/reset paths also invalidate sleep cache in reset finally",
            Regex("SleepStageInvalidation\\.invalidate\\(\\)").findAll(backup).count() >= 3)
        val fitCommit = File(app, "CirqaDatabase.kt").readText()
        assertTrue("SQLite FIT commit completion invalidates both caches but not a global cache",
            fitCommit.contains("TrendCache.invalidate()") && fitCommit.contains("SleepStageInvalidation.invalidate()"))
        val aggregation = File(app, "AggregationMaintenance.kt").readText()
        assertTrue("retention invalidates sleep cache when sleep rows were removed",
            aggregation.contains("if (sleepRowsRemoved > 0) SleepStageInvalidation.invalidate()"))
        assertTrue("successful aggregation/backfill commits trigger targeted TrendCache invalidation",
            Regex("TrendCache\\.invalidateAfterSuccessfulCommit\\(\\)").findAll(aggregation).count() >= 2)
        val fine = File(app, "FineObservationRollups.kt").readText()
        assertTrue("fine rollup commits invalidate only after successful transaction",
            fine.contains("TrendCache.invalidateAfterSuccessfulCommit()") && fine.contains("!db.inTransaction()"))
        val obs = File(app, "ObservationRollups.kt").readText()
        assertTrue("coarse rollup update/prune invalidates only after committed changes",
            obs.contains("TrendCache.invalidateAfterSuccessfulCommit()") && obs.contains("!db.inTransaction()"))
        val live = File(app, "LiveRollups.kt").readText()
        assertTrue("live rollup update/thin invalidates only after committed changes",
            live.contains("TrendCache.invalidateAfterSuccessfulCommit()") && live.contains("!db.inTransaction()"))
        val localLog = File(app, "CirqaLocalLog.kt").readText()
        assertFalse("live import path does not call global cache invalidation", localLog.contains("invalidate"))
        app.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            assertFalse("no global cache invalidation object/helper in ${file.name}",
                text.contains("GlobalCacheInvalidation") || text.contains("invalidateAllCaches"))
        }
    }

    @Test
    fun sportLearnerCacheInvalidatesOnEveryReferenceMutation() {
        val core = File("../sportanalysis/src/main/java/de/pulselibre/activities/recognition/SportRecognition.java")
        assertTrue("sportanalysis core is present at expected path", core.isFile)
        val source = core.readText()
        val learner = source.substringAfter("public static final class Learner")
        assertTrue("confirm/remove/clear/restore invalidate prepared learner caches",
            learner.contains("invalidate();") && learner.contains("public synchronized void restore("))
        assertTrue("learner prepared cache is cleared by invalidate",
            learner.contains("prepared.clear()"))
        assertFalse("learner invalidation stays local to the learner, not global app caches",
            learner.contains("TrendCache") || learner.contains("SleepCardCache"))
    }
}
