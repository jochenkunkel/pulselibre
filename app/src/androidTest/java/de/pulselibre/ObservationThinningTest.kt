package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** #810 step 4: thinning keeps rollups, survives backup/restore and is not refilled by a re-import. */
@RunWith(AndroidJUnit4::class)
class ObservationThinningTest {
    private val sha = "%064x".format(810)
    private val zone = ZoneId.systemDefault()
    private val now = System.currentTimeMillis()
    // noon of a day 20 days ago: the hour of test data never crosses midnight (the CI once ran at 23:30 and got two days)
    private val old = java.time.Instant.ofEpochMilli(now - 20L * 86_400_000L).atZone(zone).toLocalDate().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun commit(db: CirqaDatabase, metric: FitHistoricalObservations.Metric = FitHistoricalObservations.Metric.HEART_RATE,
                       decoder: String = FitHistoricalObservations.DECODER_VERSION,
                       profile: String = FitHistoricalObservations.PROFILE_VERSION,
                       messageOverride: Int? = null, fieldOverride: Int? = null,
                       sourceOverride: String = sha,
                       reviewCandidates: List<FitHistoricalObservations.ReviewCandidate> = emptyList(),
                       sourceFileType: Int? = 32) = db.commitFitFile(
        sourceSha256 = sourceOverride, fileBytes = 1_000, relativePath = "verified_fit/$sourceOverride.fit", validatedAtEpochMillis = old,
        decoderVersion = decoder, profileVersion = profile,
        observations = (0 until 60).map { i ->
            FitHistoricalObservations.Observation(
                metric = metric, timestampEpochMillis = old + i * 60_000L,
                value = 60.0 + i % 20, unit = metric.unit, sourceFileSha256 = sourceOverride, recordOrdinal = i + 1,
                globalMessageNumber = messageOverride ?: if (metric == FitHistoricalObservations.Metric.RESTING_HEART_RATE ||
                    metric == FitHistoricalObservations.Metric.CURRENT_DAY_RESTING_HEART_RATE) 211 else 55,
                fieldNumber = fieldOverride ?: when (metric) {
                    FitHistoricalObservations.Metric.RESTING_HEART_RATE -> 0
                    FitHistoricalObservations.Metric.CURRENT_DAY_RESTING_HEART_RATE -> 1
                    FitHistoricalObservations.Metric.ACTIVE_CALORIES -> 19
                    FitHistoricalObservations.Metric.ACTIVE_TIME -> 4
                    FitHistoricalObservations.Metric.MODERATE_ACTIVITY_MINUTES -> 33
                    FitHistoricalObservations.Metric.VIGOROUS_ACTIVITY_MINUTES -> 34
                    else -> 27
                }, quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                idempotencyKey = "$sourceOverride-thin-$i", duplicateFingerprint = "$sourceOverride-thin-fp-$i")
        }, deviceMetadata = emptyList(), reviewCandidates = reviewCandidates,
        decodedFields = sourceFileType?.let { type -> listOf(FitHistoricalObservations.DecodedField(
            sourceFileSha256 = sourceOverride, recordOrdinal = 1, globalMessageNumber = 0,
            fieldNumber = 0, fieldKind = "STANDARD", baseTypeCode = 0, fieldSize = 1,
            developerDataIndex = null, bigEndian = false, rawBytes = byteArrayOf(type.toByte()),
            timestampEpochMillis = null, timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN
        )) } ?: emptyList())

    private fun SQLiteDatabase.count(sql: String) = rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

    @Test fun oldRetentionLedgerMigratesSourceAndReplaysBySource() {
        val db = SQLiteDatabase.create(null)
        try {
            val source = "%064x".format(813)
            val digest = "%064x".format(814)
            val generation = FitDecoderGeneration.id(source, "decoder", "profile")
            val coverage = FitRetentionLedger.Coverage(1, 70.0, 70.0, 70.0, 1, 70.0, digest)
            val entry = FitRetentionLedger.Entry(generation, source, "sample", "device", "heart_rate", "bpm",
                1, 0, 86_400_000, digest, 1, 55, 27, "decoder", "profile", "DIRECT", "PROFILE_VALID", "{}", coverage)
            db.execSQL("""CREATE TABLE fit_retention_ledger (
                generation_id TEXT NOT NULL, sample_id TEXT NOT NULL, device_id TEXT NOT NULL,
                metric TEXT NOT NULL, unit TEXT NOT NULL, day_start_ms INTEGER NOT NULL,
                day_end_ms INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(generation_id,sample_id))""")
            db.execSQL("""INSERT INTO fit_retention_ledger VALUES(?,?,?,?,?,?,?,?)""",
                arrayOf<Any?>(generation, "sample", "device", "heart_rate", "bpm", 0, 86_400_000, entry.json().toString()))
            FitRetentionLedger.ensureSchema(db)
            assertEquals(source, FitRetentionLedger.replayEntries(db, generation, source).getValue("sample").source)
            assertEquals(1L, db.count("SELECT COUNT(*) FROM fit_retention_ledger WHERE source_sha256='$source'"))
        } finally { db.close() }
    }

    @Test fun dailyStressCompactionRemovesItsReviewCandidateAndDoesNotReplayIt() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "daily-stress-retention-").toFile()
        val context = isolated(base, root)
        val source = "%064x".format(815)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val candidate = FitHistoricalObservations.ReviewCandidate(
                    profileFieldName = "stress_level_value", value = 60.0, unit = "profile_raw",
                    timestampEpochMillis = old, sourceFileSha256 = source, recordOrdinal = 1,
                    globalMessageNumber = 227, fieldNumber = 0,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = "$source-thin-0"
                )
                commit(db, FitHistoricalObservations.Metric.STRESS, messageOverride = 227, fieldOverride = 0,
                    sourceOverride = source, reviewCandidates = listOf(candidate), sourceFileType = 32)
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                val start = ObservationRollups.bucketStart(old, 24, zone)
                val end = ObservationRollups.bucketEnd(start, 24, zone)
                FineObservationRollups.recompute(w, zone, start, end, end, setOf(
                    de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES))
                val settings = AggregationPreferences.Settings(3, de.pulselibre.datenaggregation.AggregationPolicy.defaults())
                val report = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, now, settings)
                assertEquals("retention=$report", 60, report.deleted)
                assertEquals(0L, w.count("SELECT COUNT(*) FROM fit_review_candidates"))
                assertTrue(FitRetentionLedger.entries(w).all { it.message == 227 && it.metric == "stress" })
                assertTrue(FitSelectiveRetention.ownsField("spo2", 269, 0))
                assertTrue(FitSelectiveRetention.ownsField("respiration", 297, 0))
                assertTrue(FitSelectiveRetention.ownsField("hrv", 371, 0))
                assertTrue(FitSelectiveRetention.ownsField("skin_temperature_deviation", 398, 1))
                assertTrue(FitSelectiveRetention.ownsField("skin_temperature_7_day_deviation", 398, 2))
                assertTrue(FitSelectiveRetention.ownsField("monitoring_cycles", 55, 3))
                assertFalse(FitSelectiveRetention.ownsField("spo2", 20, 0))
                val replayCandidate = FitHistoricalObservations.ReviewCandidate(
                    profileFieldName = "stress_level_value", value = 60.0, unit = "profile_raw",
                    timestampEpochMillis = old, sourceFileSha256 = source, recordOrdinal = 1,
                    globalMessageNumber = 227, fieldNumber = 0,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    decoderVersion = "4"
                )
                commit(db, FitHistoricalObservations.Metric.STRESS, decoder = "fixture_decoder_v2", profile = "fixture_profile_v2",
                    messageOverride = 227, fieldOverride = 0, sourceOverride = source, reviewCandidates = listOf(replayCandidate),
                    sourceFileType = 32)
                assertEquals(0L, w.count("SELECT COUNT(*) FROM fit_review_candidates"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun dailyMetricFromActivityFileIsNeverCompacted() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-stress-retention-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                commit(db, FitHistoricalObservations.Metric.STRESS, messageOverride = 227, fieldOverride = 0,
                    sourceOverride = "%064x".format(816), sourceFileType = 4)
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                val start = ObservationRollups.bucketStart(old, 24, zone)
                val end = ObservationRollups.bucketEnd(start, 24, zone)
                FineObservationRollups.recompute(w, zone, start, end, end, setOf(
                    de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES))
                val settings = AggregationPreferences.Settings(3, de.pulselibre.datenaggregation.AggregationPolicy.defaults())
                val report = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, now, settings)
                assertEquals(0, report.deleted)
                assertEquals(60L, w.count("SELECT COUNT(*) FROM observations WHERE metric='stress'"))
                assertTrue(FitRetentionLedger.entries(w).isEmpty())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun maintenanceDiagnosticsExposeCountsAndRedactExceptionMessages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("aggregation_maintenance_diagnostics", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            AggregationMaintenanceDiagnostics.start(context, 1_000L)
            AggregationMaintenanceDiagnostics.recordSelectiveRetention(context,
                AggregationMaintenance.SelectiveRetentionReport(12, 3, 1, mapOf("unproven source" to 1)))
            AggregationMaintenanceDiagnostics.recordFailure(context, "FIT-retention", IllegalStateException("private sample"))
            AggregationMaintenanceDiagnostics.finish(context, 2_000L)
            val snapshot = AggregationMaintenanceDiagnostics.read(context, 2_000L)
            assertEquals("partial", snapshot.status)
            assertEquals(1_000L, snapshot.startedAtMs)
            assertEquals(2_000L, snapshot.finishedAtMs)
            assertEquals(0L, snapshot.lastSuccessfulAtMs)
            assertEquals(12, snapshot.fitDeleted)
            assertEquals(3, snapshot.examinedDays)
            assertEquals(1, snapshot.skippedDays)
            // #875: class plus first app frame only; the message text stays redacted
            assertTrue(snapshot.lastFailure, snapshot.lastFailure.matches(Regex("""FIT-retention \(IllegalStateException; ObservationThinningTest\.[A-Za-z]+:\d+\)""")))
            assertFalse(snapshot.lastFailure.contains("private sample"))
            assertTrue(snapshot.blockers.contains("unproven source:1"))
            AggregationMaintenanceDiagnostics.start(context, 3_000L)
            AggregationMaintenanceDiagnostics.finish(context, 4_000L)
            assertEquals(4_000L, AggregationMaintenanceDiagnostics.read(context, 4_000L).lastSuccessfulAtMs)
        } finally { prefs.edit().clear().commit() }
    }

    @Test fun selectiveMonitoringCompactionKeepsProvenanceAndReplayProtection() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "selective-fit-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied();commit(db,FitHistoricalObservations.Metric.RESTING_HEART_RATE)
                val w=db.writableDatabase
                ObservationRollups.update(w,zone,now)
                val start=ObservationRollups.bucketStart(old,24,zone)
                val end=ObservationRollups.bucketEnd(start,24,zone)
                FineObservationRollups.recompute(w,zone,start,end,end,setOf(
                    de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES))
                val device=w.rawQuery("SELECT device_id FROM observations LIMIT 1",null).use { it.moveToFirst();it.getString(0) }
                val series=FitSelectiveRetention.Series(device,"resting_heart_rate","bpm")
                val settings=AggregationPreferences.Settings(3,de.pulselibre.datenaggregation.AggregationPolicy.defaults())
                assertTrue(FineObservationRollups.pruneExpired(w, now, settings.tiers) > 0)
                assertEquals(0,FitSelectiveRetention.compactDay(w,series,start,end,now,zone,settings,false).deleted)
                val retentionReport = AggregationMaintenance.applySelectiveRetentionWithReport(w,zone,now,settings)
                assertEquals("retention=$retentionReport",60,retentionReport.deleted)
                assertEquals(1,retentionReport.examinedDays)
                assertEquals(0,retentionReport.skippedDays)
                assertEquals(0L,w.count("SELECT COUNT(*) FROM observations"))
                assertEquals(60,FitRetentionLedger.entries(w).size)
                assertEquals(0L,ObservationRollups.rawCutoff(w))
                val tiers = AggregationPreferences.read(context).tiers
                assertEquals(0, FineObservationRollups.pruneExpired(w, now, tiers))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE device_id='$device' AND metric='resting_heart_rate'"))
                assertEquals(60L, w.count("SELECT value_count FROM ${ObservationRollups.TABLE} WHERE device_id='$device' AND metric='resting_heart_rate' AND tier_hours=24"))
                // Once the one-hour retention expires, its exact three-hour parents
                // still prove coverage; the permanent daily certificate remains.
                val future = now + 40L * 86_400_000L
                assertTrue(ObservationRollups.pruneExpired(w, future, AggregationPreferences.read(context)) > 0)
                assertEquals(0L, w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE device_id='$device' AND metric='resting_heart_rate' AND tier_hours=1"))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE device_id='$device' AND metric='resting_heart_rate' AND tier_hours=24"))
                commit(db,FitHistoricalObservations.Metric.RESTING_HEART_RATE,"fixture_decoder_v2","fixture_profile_v2")
                assertEquals(0L,w.count("SELECT COUNT(*) FROM observations"))
                assertEquals(60L,ObservationRollups.forDisplay(w,start,end).sumOf { it.count })
                val lines=mutableListOf<String>()
                RollupBackup.export(w,lines::add)
                val changedDaily = lines.map { line ->
                    val json = org.json.JSONObject(line)
                    if (json.optString("k") == "r" && json.optString("metric") == "resting_heart_rate" && json.optInt("tier") == 24)
                        json.put("sum",json.getDouble("sum") + 1.0).toString()
                    else line
                }
                assertThrows(IllegalArgumentException::class.java) {
                    RollupBackup.validateAll(changedDaily.asSequence())
                }
                RollupBackup.restore(w,RollupBackup.validateAll(lines.asSequence()))
                assertEquals(60,FitRetentionLedger.entries(w).size)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun allDayMonitoringRetentionPreservesCertificateAndSuppressesReimport() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "monitoring-retention-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                commit(db, FitHistoricalObservations.Metric.HEART_RATE)
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                val start = ObservationRollups.bucketStart(old, 24, zone)
                val end = ObservationRollups.bucketEnd(start, 24, zone)
                FineObservationRollups.recompute(w, zone, start, end, end, setOf(
                    de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES))
                val settings = AggregationPreferences.Settings(3, de.pulselibre.datenaggregation.AggregationPolicy.defaults())
                val report = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, now, settings)
                assertEquals("retention=$report", 60, report.deleted)
                assertEquals(60, FitRetentionLedger.entries(w).size)
                assertTrue(FitRetentionLedger.entries(w).all { it.message == 55 })
                commit(db, FitHistoricalObservations.Metric.HEART_RATE, "fixture_decoder_v2", "fixture_profile_v2")
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations"))
                val lines = mutableListOf<String>()
                RollupBackup.export(w, lines::add)
                RollupBackup.restore(w, RollupBackup.validateAll(lines.asSequence()))
                assertTrue(FitRetentionLedger.entries(w).all { it.message == 55 })
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { restored ->
                assertEquals(0L, restored.readableDatabase.count("SELECT COUNT(*) FROM observations"))
                assertTrue(FitRetentionLedger.entries(restored.readableDatabase).all { it.message == 55 })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun allDayCounterMonitoringRetentionKeepsCounterReplacement() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "counter-retention-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                commit(db, FitHistoricalObservations.Metric.ACTIVE_CALORIES)
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                val start = ObservationRollups.bucketStart(old, 24, zone)
                val end = ObservationRollups.bucketEnd(start, 24, zone)
                FineObservationRollups.recompute(w, zone, start, end, end, setOf(
                    de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES))
                val settings = AggregationPreferences.Settings(3, de.pulselibre.datenaggregation.AggregationPolicy.defaults())
                val result = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, now, settings)
                assertEquals("retention=$result", 60, result.deleted)
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations"))
                val certificate = FitRetentionLedger.entries(w).first().coverage
                assertEquals(60L, certificate.count)
                assertEquals(60.0 + 59 % 20, certificate.lastValue, 0.00001)
                val daily = w.rawQuery("""SELECT metric,last_value FROM ${ObservationRollups.TABLE}
                    WHERE device_id=(SELECT device_id FROM fit_retention_ledger LIMIT 1)
                    AND metric='active_calories' AND tier_hours=24 AND bucket_start_ms=?""",
                    arrayOf(start.toString())).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    cursor.getString(0) to cursor.getDouble(1)
                }
                assertEquals("active_calories", daily.first)
                assertEquals(certificate.lastValue, daily.second, 0.00001)
                val backupLines = mutableListOf<String>()
                RollupBackup.export(w, backupLines::add)
                RollupBackup.restore(w, RollupBackup.validateAll(backupLines.asSequence()))
                assertEquals(60, FitRetentionLedger.entries(w).size)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun activityFileHeartRateBlocksMixedSeriesRetention() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-retention-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                commit(db, FitHistoricalObservations.Metric.HEART_RATE)
                commit(db, FitHistoricalObservations.Metric.HEART_RATE,
                    messageOverride = 20, fieldOverride = 3, sourceOverride = "%064x".format(811))
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                val start = ObservationRollups.bucketStart(old, 24, zone)
                val end = ObservationRollups.bucketEnd(start, 24, zone)
                FineObservationRollups.recompute(w, zone, start, end, end, setOf(
                    de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES))
                val settings = AggregationPreferences.Settings(3, de.pulselibre.datenaggregation.AggregationPolicy.defaults())
                val report = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, now, settings)
                assertEquals(0, report.deleted)
                assertEquals(1, report.skippedDays)
                assertTrue(report.blockers.containsKey("unproven or protected source rows"))
                assertEquals(120L, w.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
                assertTrue(FitRetentionLedger.entries(w).isEmpty())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun delayedSourceBeforeLegacyGlobalCutoffIsNotDiscarded() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "late-fit-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val w = db.writableDatabase
                ObservationRollups.ensureSchema(w)
                w.execSQL("INSERT INTO ${ObservationRollups.STATE_TABLE}(key,value) VALUES ('raw_cutoff_ms',?)",
                    arrayOf<Any>(now - 3L * 86400000L))
                commit(db)
                assertEquals(60L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                commit(db)
                assertEquals(60L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun thinningKeepsRollupsAndBackups() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "thin-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied(); commit(db)
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                val dayMean = w.rawQuery("SELECT value_sum / value_count FROM observation_rollups WHERE tier_hours = 24", null).use { it.moveToFirst(); it.getDouble(0) }
                // no retention configured: nothing goes
                assertEquals(0L, ObservationRollups.thin(w, zone, now, ObservationRollups.Retention(0, 30, 365)))
                assertEquals(60L, w.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
                // #859: protected FIT source rows must not be thinned.
                val generations = w.count("SELECT COUNT(*) FROM fit_generation_observations")
                val provenance = w.count("SELECT COUNT(*) FROM fit_observation_provenance")
                assertEquals(0L, ObservationRollups.thin(w, zone, now, ObservationRollups.Retention(7, 30, 365)))
                assertEquals(60L, w.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
                assertEquals(generations, w.count("SELECT COUNT(*) FROM fit_generation_observations"))
                assertEquals(provenance, w.count("SELECT COUNT(*) FROM fit_observation_provenance"))
                assertTrue(w.count("SELECT COUNT(*) FROM observation_rollups WHERE tier_hours = 24") == 1L)
                commit(db) // the same file again: no duplicate raw values
                assertEquals(60L, w.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
                ObservationRollups.update(w, zone, now + 1_000)
                // Raw rows remain the authoritative display source; no duplicate rollups.
                assertTrue(ObservationRollups.forDisplay(w, old - 86_400_000L, now).isEmpty())
                assertEquals(dayMean, w.rawQuery("SELECT value_sum / value_count FROM observation_rollups WHERE tier_hours = 24", null).use { it.moveToFirst(); it.getDouble(0) }, 1e-9)
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { db ->
                assertEquals(1L, db.readableDatabase.count("SELECT COUNT(*) FROM observation_rollups WHERE tier_hours = 24"))
                assertEquals(0L, ObservationRollups.rawCutoff(db.readableDatabase))
                assertEquals(60L, db.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
            }
        } finally { root.deleteRecursively() }
    }

    /** #859: a backup restore keeps the raw cutoff, so a rebuild after restore never fabricates buckets before it. */
    @Test fun restoreKeepsRawCutoffAndRebuildRespectsIt() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cutoff-restore-").toFile()
        val context = isolated(base, root)
        val cutoff = now - 3L * 86400000L
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied(); commit(db)
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                w.execSQL("INSERT OR REPLACE INTO ${ObservationRollups.STATE_TABLE}(key,value) VALUES ('raw_cutoff_ms',?)", arrayOf<Any>(cutoff))
            }
            val before = CirqaDatabase(context).use { it.readableDatabase.count("SELECT COUNT(*) FROM observation_rollups") }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                assertEquals(cutoff, ObservationRollups.rawCutoff(w))
                assertEquals(before, w.count("SELECT COUNT(*) FROM observation_rollups"))
                ObservationRollups.update(w, zone, now + 1_000)
                assertEquals(before, w.count("SELECT COUNT(*) FROM observation_rollups"))
                assertEquals(0L, w.count("""SELECT COUNT(*) FROM observation_rollups a JOIN observation_rollups b
                    ON a.device_id=b.device_id AND a.metric=b.metric AND a.unit=b.unit AND a.tier_hours=b.tier_hours
                    AND a.rowid<b.rowid AND a.bucket_start_ms<b.bucket_end_ms AND b.bucket_start_ms<a.bucket_end_ms"""))
            }
        } finally { root.deleteRecursively() }
    }

    private fun isolated(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
