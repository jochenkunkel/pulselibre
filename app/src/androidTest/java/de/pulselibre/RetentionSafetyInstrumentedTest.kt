package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.datenaggregation.AggregationPolicy
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.RetentionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** P0 #1441/#1440: late historical imports, bounded backfill and fail-closed raw/aggregate cleanup. */
@RunWith(AndroidJUnit4::class)
class RetentionSafetyInstrumentedTest {
    private val zone = ZoneId.systemDefault()
    private val nowMs = System.currentTimeMillis()

    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val stores = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "$prefix$name"
            synchronized(stores) { stores += isolated }
            return base.getSharedPreferences(isolated, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: android.database.DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPreferences() {
            synchronized(stores) {
                stores.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
                stores.clear()
            }
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "retention-safety-").toFile()
        return IsolatedContext(base, root, "retention-${UUID.randomUUID()}-")
    }

    private fun settings(rawDays: Int, fineDays: Int = 10, fifteenDays: Int = 15) =
        AggregationPreferences.Settings(rawDays, AggregationPolicy.defaults().toMutableMap().apply {
            put(Resolution.FIVE_MINUTES, de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(fineDays.toLong())))
            put(Resolution.FIFTEEN_MINUTES, de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(fifteenDays.toLong())))
        })

    private fun SQLiteDatabase.count(sql: String): Long =
        rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

    private fun dayStart(daysAgo: Long): Long =
        LocalDate.now(zone).minusDays(daysAgo).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun commitFitDays(context: IsolatedContext, sha: String, daysAgo: List<Long>, samplesPerDay: Int = 1) {
        val observations = ArrayList<FitHistoricalObservations.Observation>()
        var ordinal = 1
        for (day in daysAgo) {
            val start = dayStart(day) + 12L * 3_600_000L
            repeat(samplesPerDay) { i ->
                observations += FitHistoricalObservations.Observation(
                    metric = FitHistoricalObservations.Metric.HEART_RATE,
                    timestampEpochMillis = start + i * 5L * 60_000L,
                    value = 60.0 + (ordinal % 20),
                    unit = "bpm",
                    sourceFileSha256 = sha,
                    recordOrdinal = ordinal,
                    globalMessageNumber = 55,
                    fieldNumber = 27,
                    quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = "$sha-$ordinal",
                    duplicateFingerprint = "$sha-fp-$ordinal",
                )
                ordinal++
            }
        }
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val written = db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 4096,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = nowMs,
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = observations,
                deviceMetadata = emptyList(),
                reviewCandidates = emptyList(),
                decodedFields = listOf(FitHistoricalObservations.DecodedField(
                    sourceFileSha256 = sha,
                    recordOrdinal = 1,
                    globalMessageNumber = 0,
                    fieldNumber = 0,
                    fieldKind = "STANDARD",
                    baseTypeCode = 0,
                    fieldSize = 1,
                    developerDataIndex = null,
                    bigEndian = false,
                    rawBytes = byteArrayOf(32),
                    timestampEpochMillis = null,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN,
                )),
            )
            assertTrue("synthetic FIT source must commit observations", written > 0)
        }
    }

    @Test
    fun fourDayLateImportWithOneDayRawRetentionBuildsAllTiersBeforeDeletingRawRows() {
        val context = isolated()
        try {
            val settings = settings(rawDays = 1)
            AggregationPreferences.save(context, settings)
            val sha = "1".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)

            // A single isolated import/maintenance pass must build every retained tier before cleanup.
            val outcome = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("late four-day import must complete backfill in this bounded pass", outcome.pendingBackfill)
            assertFalse(outcome.failed)

            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                val oldDays = listOf(4L, 3L, 2L)
                // The three complete days before the 1-day boundary were proven, compacted and ledgered.
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals((oldDays.size * 12).toLong(), w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                // Yesterday is still inside the configured retention and remains raw.
                assertEquals(12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms >= ${dayStart(1)}"))
                // All four imported days have 5m/15m fine and hourly/3h/day coarse aggregates available.
                for (day in listOf(4L, 3L, 2L, 1L)) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("fine 5m missing for day -$day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("fine 15m missing for day -$day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("coarse day missing for day -$day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=$start") > 0)
                    assertTrue("coarse hour missing for day -$day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                }
                // No orphaned or duplicate aggregate remains for the compacted days.
                assertEquals(0L, w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} f WHERE f.bucket_start_ms < ${dayStart(1)} AND NOT EXISTS (SELECT 1 FROM fit_retention_ledger l WHERE l.metric=f.metric AND l.day_start_ms<=f.bucket_start_ms AND l.day_end_ms>=f.bucket_end_ms)"))
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun boundedBackfillBlocksUncoveredLaterDaysUntilFollowUpCompletes() {
        val context = isolated()
        try {
            AggregationPreferences.save(context, settings(rawDays = 1, fineDays = 365, fifteenDays = 365))
            val sha = "2".repeat(64)
            val days = (20L downTo 1L).toList()
            commitFitDays(context, sha, days, samplesPerDay = 1)

            val first = AggregationMaintenance.runPostSyncMaintenance(context)
            assertTrue("20-day backlog exceeds one 16-day pass", first.pendingBackfill)
            assertFalse(first.failed)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                // Days reached by the first bounded pass are protected by complete tiers and compacted.
                assertTrue(w.count("SELECT COUNT(*) FROM fit_retention_ledger") > 0)
                // Newer expired days still waiting for backfill remain raw and unledgered.
                // Day -2 is already covered by refreshRecent's two-day window; day -4 and -3 are not.
                val waitingStart = dayStart(4)
                val waitingEnd = dayStart(2)
                assertTrue("uncovered expired days must remain raw",
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms >= $waitingStart AND measured_at_ms < $waitingEnd") > 0)
                assertEquals(0L, w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND bucket_start_ms >= $waitingStart AND bucket_start_ms < $waitingEnd"))
            }
            val second = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("follow-up must finish the bounded backfill/cleanup", second.pendingBackfill)
            CirqaDatabase(context).use { db ->
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals(19L, db.readableDatabase.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun failedAggregationLeavesSourceRowsAndNoRetentionLedger() {
        val context = isolated()
        try {
            AggregationPreferences.save(context, settings(rawDays = 1))
            val sha = "3".repeat(64)
            commitFitDays(context, sha, listOf(4), samplesPerDay = 12)
            CirqaDatabase(context).use { db ->
                FineObservationRollups.ensureSchema(db.writableDatabase)
                db.writableDatabase.execSQL("""CREATE TRIGGER fail_fine_insert BEFORE INSERT ON ${FineObservationRollups.TABLE}
                    BEGIN SELECT RAISE(ABORT, 'synthetic aggregation failure'); END""")
            }
            val outcome = AggregationMaintenance.runPostSyncMaintenance(context)
            assertTrue("failed backfill must be reported", outcome.failed)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals(12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun liveFineCoverageMissingBlocksRawDeletionUntilFineAggregatesExist() {
        val context = isolated()
        try {
            val settings = settings(rawDays = 1)
            AggregationPreferences.save(context, settings)
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val day = dayStart(4) + 12L * 3_600_000L
                val reading = { ms: Long ->
                    """{"schema":1,"type":"reading","received_at_utc":"${Instant.ofEpochMilli(ms)}","service":6,"bpm":70}"""
                }
                repeat(12) { i -> assertTrue(db.insertLine(reading(day + i * 5L * 60_000L))) }
                val w = db.writableDatabase
                UnifiedMeasurements(w).refresh()
                LiveRollups.update(w, ZoneId.systemDefault(), nowMs, settings.enabledCoarseHours(), settings.coarseKeepMs())

                val blocked = AggregationMaintenance.applyLiveRetentionWithReport(
                    context, w, ZoneId.systemDefault(), nowMs, settings
                )
                assertEquals("raw live events must not be deleted without required fine tiers", 0, blocked.deletedEvents)
                assertEquals("fine-rollup-coverage", blocked.blocker)
                assertEquals(12L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))

                FineObservationRollups.recompute(
                    w, ZoneId.systemDefault(), dayStart(4), dayStart(3), dayStart(3),
                    setOf(Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES), live = true
                )
                val allowed = AggregationMaintenance.applyLiveRetentionWithReport(
                    context, w, ZoneId.systemDefault(), nowMs, settings
                )
                assertEquals(12, allowed.deletedEvents)
                assertEquals(null, allowed.blocker)
                assertEquals(0L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertTrue(w.count("SELECT COUNT(*) FROM ${FineObservationRollups.LIVE_TABLE}") > 0)
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun rolling24HoursAndLocalCalendarDayBoundaryAreExplicitlyDistinct() {
        val berlin = ZoneId.of("Europe/Berlin")
        val now = LocalDate.of(2026, 3, 30).atTime(12, 0).atZone(berlin).toInstant().toEpochMilli()
        val calendar = RetentionPolicy.calendarCutoffMs(now, 1, berlin)
        assertNotEquals("24h and local calendar day must not be conflated across DST", now - 86_400_000L, calendar)
        assertEquals(LocalDate.of(2026, 3, 29).atStartOfDay(berlin).toInstant().toEpochMilli(), calendar)
    }
}
