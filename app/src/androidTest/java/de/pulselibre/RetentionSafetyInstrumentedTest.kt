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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
        fun restarted(): IsolatedContext = IsolatedContext(base, root, prefix)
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

    private fun commitFitDays(context: IsolatedContext, sha: String, daysAgo: List<Long>, samplesPerDay: Int = 1,
                             requireWritten: Boolean = true) {
        val timestamps = ArrayList<Long>()
        for (day in daysAgo) {
            val start = dayStart(day) + 12L * 3_600_000L
            repeat(samplesPerDay) { i -> timestamps += start + i * 5L * 60_000L }
        }
        commitFitTimestamps(context, sha, timestamps, requireWritten)
    }

    private fun commitFitTimestamps(context: IsolatedContext, sha: String, timestamps: List<Long>,
                                    requireWritten: Boolean = true) {
        val observations = ArrayList<FitHistoricalObservations.Observation>()
        var ordinal = 1
        for (timestamp in timestamps) {
            observations += FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE,
                timestampEpochMillis = timestamp,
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
            if (requireWritten) assertTrue("synthetic FIT source must commit observations", written > 0)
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
    fun disabledAndExpiredTiersDoNotBlockProvenRetentionAndAreNotInvented() {
        val context = isolated()
        try {
            val tiers = AggregationPolicy.defaults().toMutableMap().apply {
                put(Resolution.FIVE_MINUTES, de.pulselibre.datenaggregation.Retention(false, java.time.Duration.ofDays(10)))
                put(Resolution.FIFTEEN_MINUTES, de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(15)))
                put(Resolution.HOUR, de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(1)))
                put(Resolution.THREE_HOURS, de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(365)))
                put(Resolution.DAY, de.pulselibre.datenaggregation.Retention(true, null))
            }
            AggregationPreferences.save(context, AggregationPreferences.Settings(1, tiers))
            val sha = "4".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)
            val outcome = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("maintenance failed", outcome.failed)
            assertFalse("late four-day import must complete bounded backfill", outcome.pendingBackfill)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("old days must be compacted with disabled 5m and expired 1h tiers",
                    0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals("only the three compacted days are ledgered", 36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("disabled 5m tier must not be generated",
                    0L, w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5"))
                for (day in listOf(4L, 3L, 2L)) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("required 15m tier missing for day -$day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertEquals("expired 1h tier must not be required or remain stale for day -$day",
                        0L, w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=$start AND bucket_start_ms<$end"))
                }
                for (day in listOf(4L, 3L, 2L, 1L)) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("retained 3h tier missing for day -$day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=3 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("permanent day tier missing for day -$day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                }
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun failedAggregationSurvivesRestartWithRawRowsIntactAndRetriesCleanly() {
        val context = isolated()
        val restarted = context.restarted()
        try {
            AggregationPreferences.save(context, settings(rawDays = 1))
            val sha = "6".repeat(64)
            commitFitDays(context, sha, listOf(4), samplesPerDay = 12)
            CirqaDatabase(context).use { db ->
                FineObservationRollups.ensureSchema(db.writableDatabase)
                db.writableDatabase.execSQL("""CREATE TRIGGER fail_fine_restart BEFORE INSERT ON ${FineObservationRollups.TABLE}
                    BEGIN SELECT RAISE(ABORT, 'synthetic restart aggregation failure'); END""")
            }
            val failed = AggregationMaintenance.runPostSyncMaintenance(context)
            assertTrue("failed aggregation must be reported", failed.failed)
            CirqaDatabase(restarted).use { db ->
                val w = db.writableDatabase
                assertEquals("raw rows must survive failed aggregation and process-style restart",
                    12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                w.execSQL("DROP TRIGGER fail_fine_restart")
            }
            val retried = AggregationMaintenance.runPostSyncMaintenance(restarted)
            assertFalse("retry after restart must succeed", retried.failed)
            assertFalse("retry after restart must finish bounded backfill", retried.pendingBackfill)
            CirqaDatabase(restarted).use { db ->
                val w = db.writableDatabase
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals(12L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertTrue(w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate'") > 0)
                assertTrue(w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24") > 0)
            }
        } finally {
            context.clearPreferences(); restarted.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun reimportAndLateNewSourceAfterCompactionKeepRawAndDoNotDoubleCountRollups() {
        val context = isolated()
        try {
            AggregationPreferences.save(context, settings(rawDays = 1))
            val sha = "7".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)
            assertFalse(AggregationMaintenance.runPostSyncMaintenance(context).failed)
            val day4Start = dayStart(4)
            val day4End = dayStart(3)
            val before = CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals(36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                Triple(
                    w.rawQuery("SELECT value_count,value_sum FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=?",
                        arrayOf(day4Start.toString())).use { c -> c.moveToFirst(); c.getLong(0) to c.getDouble(1) },
                    w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=$day4Start"),
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger")
                )
            }
            // Replaying the full same source after compaction must not recreate raw rows or alter the frozen certificate.
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12, requireWritten = false)
            assertFalse(AggregationMaintenance.runPostSyncMaintenance(context).failed)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("replayed source must not recreate raw rows", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms>=$day4Start AND measured_at_ms<$day4End"))
                assertEquals("rolled-up day must keep its certified count/sum without double counting",
                    before.first, w.rawQuery("SELECT value_count,value_sum FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=?",
                        arrayOf(day4Start.toString())).use { c -> c.moveToFirst(); c.getLong(0) to c.getDouble(1) })
                assertEquals(36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
            // A genuinely new late source for an already compacted day must remain raw when no merge proof exists.
            val late = "8".repeat(64)
            commitFitDays(context, late, listOf(4), samplesPerDay = 12)
            assertFalse(AggregationMaintenance.runPostSyncMaintenance(context).failed)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("late new raw rows must remain preserved when the day is already frozen",
                    12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms>=$day4Start AND measured_at_ms<$day4End"))
                assertEquals("late source must not silently add another ledgered copy", 36L,
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("no duplicate daily rollup may be added", before.second,
                    w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=$day4Start"))
                val shown = ObservationRollups.forDisplay(w, day4Start, day4End)
                    .filter { it.metric == "heart_rate" && it.tierHours == 24 }
                assertTrue("a bucket with raw rows must not be shown as an overlapping rollup", shown.isEmpty())
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun gpsActivityWindowAndSleepDataRemainProtectedDuringLateFitRetention() {
        val context = isolated()
        try {
            AggregationPreferences.save(context, settings(rawDays = 1))
            val sha = "9".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)
            val protectedDay = dayStart(4)
            val trackStart = protectedDay + 12L * 3_600_000L
            val trackId = de.pulselibre.positiontracking.PositionTrackStore(context).use { store ->
                val id = store.startSession(trackStart, null)
                store.add(id, de.pulselibre.positiontracking.PositionPoint(trackStart + 1_000L, 48.0, 11.5, 5f, "gps", 600.0, 1.2f, 45f))
                store.endSession(id, trackStart + 1_800_000L)
                id
            }
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                db.writableDatabase.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('cirqa-fit','sleep_level',?,1,'profile_code','sleep-retention-protect')",
                    arrayOf<Any?>(protectedDay + 13L * 3_600_000L)
                )
            }
            val first = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse(first.failed)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("GPS-overlapping day must keep all raw FIT rows",
                    12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms>=$protectedDay AND measured_at_ms<${dayStart(3)}"))
                assertEquals("unprotected old days may compact", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms>=${dayStart(3)} AND measured_at_ms<${dayStart(1)}"))
                assertEquals(24L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("sleep rows are not FIT monitoring retention candidates", 1L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='sleep_level' AND sample_id='sleep-retention-protect'"))
            }
            de.pulselibre.positiontracking.PositionTrackStore(context).use { it.deleteSession(trackId) }
            val second = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse(second.failed)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("after GPS protection ends, the proven day can compact", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms>=$protectedDay AND measured_at_ms<${dayStart(3)}"))
                assertEquals(36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("sleep retention default remains unlimited", 1L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='sleep_level' AND sample_id='sleep-retention-protect'"))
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

    @Test
    fun concurrentLiveWritesDuringLateFitRetentionPersistAndRetentionStillCompactsOnlyOldFitRawRows() {
        val context = isolated()
        try {
            AggregationPreferences.save(context, settings(rawDays = 1))
            val sha = "a".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)

            val stop = AtomicBoolean(false)
            val appended = AtomicInteger(0)
            val failure = AtomicReference<Throwable?>()
            val writer = Thread {
                try {
                    CirqaDatabase(context).use { db ->
                        var i = 0
                        while (!stop.get() && i < 80) {
                            val ms = nowMs - i * 1_000L
                            val line = """{"schema":1,"type":"reading","received_at_utc":"${Instant.ofEpochMilli(ms)}","service":6,"bpm":${70 + i % 20}}"""
                            if (db.insertLine(line)) appended.incrementAndGet()
                            i++
                            Thread.sleep(1)
                        }
                    }
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }
            writer.start()
            val outcome = AggregationMaintenance.runPostSyncMaintenance(context)
            Thread.sleep(30)
            stop.set(true)
            writer.join(10_000)
            assertFalse("live writer did not finish", writer.isAlive)
            assertTrue("live writer failed: ${failure.get()}", failure.get() == null)
            assertTrue("concurrent live writes must persist", appended.get() > 0)
            assertFalse("retention must not fail while live writes run", outcome.failed)
            assertFalse("four-day late import must finish bounded backfill", outcome.pendingBackfill)

            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("old FIT raw rows must still be compacted after proof",
                    0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals("old days must keep certified ledgers", 36L,
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("all concurrent live events must survive maintenance",
                    appended.get().toLong(), w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                for (day in listOf(4L, 3L, 2L, 1L)) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("retained day -$day needs day aggregate",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=$start") > 0)
                    assertTrue("retained day -$day needs fine aggregate",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                }
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun backupRestoreAfterCompactionKeepsLedgerRollupsAndRawBoundary() {
        val context = isolated()
        try {
            AggregationPreferences.save(context, settings(rawDays = 1))
            val sha = "a".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)
            val first = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("initial maintenance failed", first.failed)
            assertFalse("initial backfill must finish", first.pendingBackfill)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("old days compacted before backup", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals("old days ledgered before backup", 36L,
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            assertTrue("backup must contain bytes", archive.isNotEmpty())

            DatabaseBackup.reset(context)
            CirqaDatabase(context).use { db ->
                assertEquals("reset clears raw observations", 0L,
                    db.readableDatabase.count("SELECT COUNT(*) FROM observations"))
                assertEquals("reset clears ledger", 0L,
                    db.readableDatabase.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("restored compacted old days must not resurrect raw rows", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals("restored ledger must remain intact", 36L,
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("restored raw boundary day keeps its rows", 12L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms >= ${dayStart(1)}"))
                for (day in listOf(4L, 3L, 2L, 1L)) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("restored day -$day needs fine 5m aggregate",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("restored day -$day needs permanent day aggregate",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=$start") > 0)
                }
            }
            val second = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("maintenance after restore must succeed", second.failed)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("post-restore maintenance must not recreate compacted raw rows", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals("post-restore maintenance must not duplicate ledger entries", 36L,
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun missingOrStaleRequiredFiveMinuteFifteenMinuteAndHourlyTiersBlockCleanupPerDay() {
        val context = isolated()
        try {
            val settings = settings(rawDays = 1)
            AggregationPreferences.save(context, settings)
            val sha = "b".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                FineObservationRollups.ensureSchema(w)
                val pass = AggregationMaintenance.runHistoricalPassDetailed(context, w, zone, nowMs, live = false, maxDays = 16)
                assertTrue("historical fine backfill must finish", pass.finished)
                ObservationRollups.update(w, zone, nowMs, settings.enabledCoarseHours(), settings.coarseKeepMs())
                // Sanity: all required tiers are initially present for the affected days.
                assertTrue(w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=${dayStart(4)} AND bucket_start_ms<${dayStart(3)}") > 0)
                assertTrue(w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=${dayStart(3)} AND bucket_start_ms<${dayStart(2)}") > 0)
                assertTrue(w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=${dayStart(2)} AND bucket_start_ms<${dayStart(1)}") > 0)

                // Simulate: missing 5m tier on day -4, stale 15m bucket on day -3, missing 1h tier on day -2.
                w.execSQL("DELETE FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=${dayStart(4)} AND bucket_start_ms<${dayStart(3)}")
                w.execSQL("UPDATE ${FineObservationRollups.TABLE} SET value_sum = value_sum + 1.0 WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=${dayStart(3)} AND bucket_start_ms<${dayStart(2)}")
                w.execSQL("DELETE FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=${dayStart(2)} AND bucket_start_ms<${dayStart(1)}")

                val blocked = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, nowMs, settings, maxDays = 4)
                assertEquals("missing or stale required tier must block raw deletion", 0, blocked.deleted)
                assertTrue("each affected day must expose a visible blocker: ${blocked.blockers}",
                    (blocked.blockers["MISSING_REPLACEMENT"] ?: 0) >= 3)
                for (day in listOf(4L, 3L, 2L)) {
                    assertEquals("raw rows of blocked day -$day must remain", 12L,
                        w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms>=${dayStart(day)} AND measured_at_ms<${dayStart(day - 1)}"))
                }
                assertEquals("blocked cleanup must not create ledger rows", 0L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))

                // Repair the missing/stale tiers, then the same bounded retention pass may delete only proven days.
                FineObservationRollups.recompute(w, zone, dayStart(4), dayStart(3), dayStart(3), setOf(Resolution.FIVE_MINUTES))
                FineObservationRollups.recompute(w, zone, dayStart(3), dayStart(2), dayStart(2), setOf(Resolution.FIFTEEN_MINUTES))
                ObservationRollups.update(w, zone, nowMs, settings.enabledCoarseHours(), settings.coarseKeepMs())
                assertTrue(w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=${dayStart(4)} AND bucket_start_ms<${dayStart(3)}") > 0)
                assertTrue(w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=${dayStart(3)} AND bucket_start_ms<${dayStart(2)}") > 0)
                assertTrue(w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=${dayStart(2)} AND bucket_start_ms<${dayStart(1)}") > 0)
                val allowed = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, nowMs, settings, maxDays = 4)
                assertEquals("proven days must compact after required tiers are repaired", 36, allowed.deleted)
                assertEquals(36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun partialBackfillFailurePersistsCheckpointAndRestartResumesBeforeCleanup() {
        val context = isolated()
        val restarted = context.restarted()
        try {
            val settings = settings(rawDays = 1)
            AggregationPreferences.save(context, settings)
            val sha = "c".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)
            val failStart = dayStart(3)
            val failEnd = dayStart(2)
            CirqaDatabase(context).use { db ->
                FineObservationRollups.ensureSchema(db.writableDatabase)
                db.writableDatabase.execSQL("""CREATE TRIGGER fail_second_day_fine BEFORE INSERT ON ${FineObservationRollups.TABLE}
                    WHEN NEW.bucket_start_ms >= $failStart AND NEW.bucket_start_ms < $failEnd
                    BEGIN SELECT RAISE(ABORT, 'synthetic partial aggregation failure'); END""")
            }
            val failed = AggregationMaintenance.runPostSyncMaintenance(context)
            assertTrue("partial aggregation failure must be reported", failed.failed)
            assertTrue("partial failure must remain pending for follow-up", failed.pendingBackfill)
            CirqaDatabase(restarted).use { db ->
                val w = db.writableDatabase
                assertEquals("all raw rows must survive partial failure", 48L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals("no ledger row before successful proof", 0L,
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertTrue("committed first-day fine aggregates must survive restart",
                    w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND bucket_start_ms>=${dayStart(4)} AND bucket_start_ms<${dayStart(3)}") > 0)
                assertEquals("failing day must have no fine aggregates",
                    0L, w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND bucket_start_ms>=${dayStart(3)} AND bucket_start_ms<${dayStart(2)}"))
                val checkpoint = w.rawQuery("SELECT next_ms FROM aggregation_backfill_state WHERE id=1", null).use {
                    if (it.moveToFirst()) it.getLong(0) else -1L
                }
                assertEquals("checkpoint must preserve committed first-day progress", failStart, checkpoint)
                w.execSQL("DROP TRIGGER fail_second_day_fine")
            }
            val resumed = AggregationMaintenance.runPostSyncMaintenance(restarted)
            assertFalse("resumed maintenance must succeed after transient failure is removed", resumed.failed)
            assertFalse("resumed backfill must finish", resumed.pendingBackfill)
            CirqaDatabase(restarted).use { db ->
                val w = db.writableDatabase
                assertEquals("only yesterday's raw rows may remain", 12L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms>=${dayStart(1)}"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms<${dayStart(1)}"))
                assertEquals(36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                for (day in listOf(4L, 3L, 2L, 1L)) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("fine 5m missing after resume for day -$day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("fine 15m missing after resume for day -$day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("hourly aggregate missing after resume for day -$day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                }
            }
        } finally {
            context.clearPreferences(); restarted.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun lateImportAcrossDstUsesLocalCalendarDaysAndPreservesTheBoundaryDayRaw() {
        val context = isolated()
        try {
            val berlin = ZoneId.of("Europe/Berlin")
            val now = LocalDate.of(2026, 3, 31).atTime(12, 0).atZone(berlin).toInstant().toEpochMilli()
            val settings = settings(rawDays = 1)
            AggregationPreferences.save(context, settings)
            val oldDays = listOf(
                LocalDate.of(2026, 3, 26), LocalDate.of(2026, 3, 27),
                LocalDate.of(2026, 3, 28), LocalDate.of(2026, 3, 29),
            )
            val validHours = listOf(0, 1, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
            val timestamps = ArrayList<Long>()
            for (date in oldDays) for (hour in validHours) {
                timestamps += date.atTime(hour, 30).atZone(berlin).toInstant().toEpochMilli()
            }
            // 00:30 on the kept boundary day is >24h old at 2026-03-31 12:00 but still inside the local calendar day.
            val keptBoundary = LocalDate.of(2026, 3, 30).atTime(0, 30).atZone(berlin).toInstant().toEpochMilli()
            timestamps += keptBoundary
            commitFitTimestamps(context, "d".repeat(64), timestamps)

            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                FineObservationRollups.ensureSchema(w)
                FineObservationRollups.refreshRecent(w, berlin, now, settings)
                val pass = AggregationMaintenance.runHistoricalPassDetailed(context, w, berlin, now, live = false, maxDays = 16)
                assertTrue("DST historical fine backfill must finish", pass.finished)
                ObservationRollups.update(w, berlin, now, settings.enabledCoarseHours(), settings.coarseKeepMs())

                val cutoff = RetentionPolicy.calendarCutoffMs(now, 1, berlin)
                val expectedCutoff = LocalDate.of(2026, 3, 30).atStartOfDay(berlin).toInstant().toEpochMilli()
                assertEquals("retention cutoff must be local midnight, not now-24h", expectedCutoff, cutoff)
                val report = AggregationMaintenance.applySelectiveRetentionWithReport(w, berlin, now, settings, maxDays = 8)
                assertEquals("four expired local days including the 23h DST day must compact", 48, report.deleted)
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < $cutoff"))
                assertEquals("boundary day must remain raw even though its sample is older than 24 hours", 1L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms >= $cutoff"))
                assertEquals(48L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))

                val dstStart = LocalDate.of(2026, 3, 29).atStartOfDay(berlin).toInstant().toEpochMilli()
                val dstEnd = LocalDate.of(2026, 3, 30).atStartOfDay(berlin).toInstant().toEpochMilli()
                assertEquals("Europe/Berlin 2026-03-29 must have 23 hours", 23L * 3_600_000L, dstEnd - dstStart)
                val daily = w.rawQuery("SELECT bucket_end_ms,value_count FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=?",
                    arrayOf(dstStart.toString())).use { c ->
                    assertTrue("DST day permanent bucket must exist", c.moveToFirst())
                    c.getLong(0) to c.getLong(1)
                }
                assertEquals("DST daily bucket must end at the next local midnight", dstEnd, daily.first)
                assertEquals("DST day daily bucket must cover all samples", 12L, daily.second)
                for (day in oldDays) {
                    val start = day.atStartOfDay(berlin).toInstant().toEpochMilli()
                    val end = day.plusDays(1).atStartOfDay(berlin).toInstant().toEpochMilli()
                    assertTrue("5m aggregate missing for DST range day $day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("15m aggregate missing for DST range day $day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("hourly aggregate missing for DST range day $day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                }
            }
        } finally {
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }

    @Test
    fun historyWaitYieldsMaintenanceAtCommittedDayBoundaryAndFollowUpCompletes() {
        val context = isolated()
        try {
            DashboardWorkerWatch.resetMaintenanceYieldForTest()
            AggregationPreferences.save(context, settings(rawDays = 1))
            val sha = "e".repeat(64)
            commitFitDays(context, sha, listOf(4, 3, 2, 1), samplesPerDay = 12)

            val firstCommitted = CountDownLatch(1)
            val releaseProbe = CountDownLatch(1)
            AggregationMaintenance.afterBackfillDayCommitForTest = {
                firstCommitted.countDown()
                assertTrue("test probe release", releaseProbe.await(10, TimeUnit.SECONDS))
            }
            val outcome = AtomicReference<AggregationMaintenance.PostSyncOutcome?>()
            val started = CountDownLatch(1)
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("ap153-instrumented") {
                started.countDown()
                outcome.set(AggregationMaintenance.runPostSyncMaintenance(context))
            })
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue("first day transaction committed", firstCommitted.await(10, TimeUnit.SECONDS))
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("checkpoint must already persist the committed first day", dayStart(3),
                    w.rawQuery("SELECT next_ms FROM aggregation_backfill_state WHERE id=1", null).use {
                        if (it.moveToFirst()) it.getLong(0) else -1L
                    })
                assertTrue("first day fine buckets exist before yield",
                    w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=${dayStart(4)} AND bucket_start_ms<${dayStart(3)}") > 0)
                assertEquals(48L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
            }

            // Admission is held while History waits; only the narrow wait lease requests cooperative yield.
            val historyLease = DashboardWorkerWatch.reserveHistoricalSync()
            val waitLease = DashboardWorkerWatch.beginHistoryMaintenanceWait()
            val waitResult = AtomicReference<Boolean?>()
            val waitDone = CountDownLatch(1)
            Thread({
                waitResult.set(DashboardWorkerWatch.awaitMaintenanceIdle(5_000L))
                waitDone.countDown()
            }, "ap153-history-wait").start()
            assertTrue("maintenance remains active while History waits", DashboardWorkerWatch.isMaintenanceBusy())
            assertTrue(DashboardWorkerWatch.maintenanceShouldYield())
            releaseProbe.countDown()
            assertTrue("History wait observes maintenance slot release", waitDone.await(5, TimeUnit.SECONDS))
            assertTrue("slot must become idle after safe yield", waitResult.get() == true)
            assertFalse(DashboardWorkerWatch.isMaintenanceBusy())
            val yielded = outcome.get()!!
            assertTrue("yield must persist pending follow-up status", yielded.pendingBackfill)
            assertFalse("yield is not a failure", yielded.failed)
            waitLease.release()
            historyLease.release()
            assertFalse(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("yielded run must not delete raw rows before follow-up", 48L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals("yielded run must not create retention ledger before follow-up", 0L,
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }

            // Simulated process restart: in-memory wait/protection signals are gone; database checkpoint survives.
            AggregationMaintenance.afterBackfillDayCommitForTest = null
            DashboardWorkerWatch.resetMaintenanceYieldForTest()
            val followUp = AtomicReference<AggregationMaintenance.PostSyncOutcome?>()
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("ap153-follow-up") {
                followUp.set(AggregationMaintenance.runPostSyncMaintenance(context))
            })
            assertTrue(DashboardWorkerWatch.awaitMaintenanceIdle(5_000L))
            val done = followUp.get()!!
            assertFalse("follow-up must finish without failure", done.failed)
            assertFalse("follow-up must finish pending backfill", done.pendingBackfill)
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals("old raw rows compact only in resumed follow-up", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals(36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                for (day in listOf(4L, 3L, 2L, 1L)) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("5m missing after follow-up day -$day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("15m missing after follow-up day -$day",
                        w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("hourly missing after follow-up day -$day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=1 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("daily missing after follow-up day -$day",
                        w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=$start") > 0)
                }
            }
        } finally {
            AggregationMaintenance.afterBackfillDayCommitForTest = null
            DashboardWorkerWatch.resetMaintenanceYieldForTest()
            context.clearPreferences(); context.root.deleteRecursively()
        }
    }
}
