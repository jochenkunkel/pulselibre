package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.datenaggregation.Resolution
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class FineObservationRollupsTest {
    @Test fun rollupBucketWithRemainingRawValuesIsNotShownTwice() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            db.execSQL("CREATE TABLE observations (device_id TEXT, metric TEXT, unit TEXT, measured_at_ms INTEGER, value REAL, sample_id TEXT NOT NULL DEFAULT '')")
            val h = 3_600_000L
            for (b in 0..1) db.execSQL("INSERT INTO ${ObservationRollups.TABLE} VALUES ('band','heart_rate','bpm',1,?,?,2,140,60,80,?,?,80,?,0)",
                arrayOf<Any>(b * h, (b + 1) * h, b * h, b * h + 60_000, ObservationRollups.AGGREGATION_VERSION))
            db.execSQL("INSERT INTO ${ObservationRollups.STATE_TABLE}(key, value) VALUES('raw_cutoff_ms', ?)", arrayOf<Any>(2 * h))
            // hour 0 still has a raw value: its rollup would count it a second time
            db.execSQL("INSERT INTO observations VALUES ('band','heart_rate','bpm',60000,80,'')")
            val shown = ObservationRollups.forDisplay(db, 0, 2 * h)
            assertEquals(listOf(h), shown.map { it.startMs })
        } finally { db.close() }
    }

    @Test fun expiredFineCacheRequiresExactRawReplacement() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            db.execSQL("CREATE TABLE observations (device_id TEXT, metric TEXT, unit TEXT, measured_at_ms INTEGER, value REAL, sample_id TEXT NOT NULL DEFAULT '')")
            db.execSQL("INSERT INTO observations VALUES ('band','heart_rate','bpm',1000,70,''), ('band','heart_rate','bpm',301000,80,'')")
            FineObservationRollups.recompute(db, ZoneId.of("UTC"), 0, 600000, 600000, setOf(Resolution.FIVE_MINUTES))
            db.execSQL("DELETE FROM observations WHERE measured_at_ms=301000")
            val policy = mapOf(Resolution.FIVE_MINUTES to de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(1)))
            assertEquals(1, FineObservationRollups.pruneExpired(db, 3L * 86400000, policy))
            assertEquals(300000L, FineObservationRollups.read(db, 0, 600000, Resolution.FIVE_MINUTES).single().startMs)
        } finally { db.close() }
    }

    @Test fun fitAndLiveFineCachesStaySeparateThroughBackup() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            for (live in listOf(false, true)) {
                FineObservationRollups.ensureSchema(db, live)
                val table = if (live) FineObservationRollups.LIVE_TABLE else FineObservationRollups.TABLE
                db.execSQL("INSERT INTO $table VALUES ('band','heart_rate','bpm',5,0,300000,1,70,70,70,1000,70,1)")
            }
            val lines = mutableListOf<String>()
            RollupBackup.export(db, lines::add)
            RollupBackup.restore(db, RollupBackup.validateAll(lines.asSequence()))
            assertEquals(1, FineObservationRollups.read(db,0,300000,Resolution.FIVE_MINUTES).size)
            assertEquals(1, FineObservationRollups.read(db,0,300000,Resolution.FIVE_MINUTES, live = true).size)
        } finally { db.close() }
    }

    @Test fun liveProjectionWithoutOriginalEventCannotAuthorizeExpiry() {
        val db = SQLiteDatabase.create(null)
        try {
            db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY, kind TEXT, payload_json TEXT)")
            db.execSQL("CREATE TABLE unified_measurements (origin TEXT, device_id TEXT, metric TEXT, unit TEXT, measured_at_ms INTEGER, value REAL, sample_id TEXT)")
            db.execSQL("INSERT INTO unified_measurements VALUES ('live','CIRQA','bpm','bpm',1000,70,'event-1-bpm')")
            FineObservationRollups.recompute(db, ZoneId.of("UTC"), 0, 300000, 300000,
                setOf(Resolution.FIVE_MINUTES), live = true)
            val policy = mapOf(Resolution.FIVE_MINUTES to de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(1)))
            assertEquals(0, FineObservationRollups.pruneExpired(db, 3L * 86400000, policy, live = true))
            db.execSQL("INSERT INTO events VALUES (1,'reading',?)", arrayOf<Any>(
                """{"schema":1,"type":"reading","received_at_utc":"1970-01-01T00:00:01Z","service":6,"bpm":70}"""))
            assertEquals(1, FineObservationRollups.pruneExpired(db, 3L * 86400000, policy, live = true))
        } finally { db.close() }
    }
    @Test fun historicalReplaySkipsOnlyIncompleteCutoffBuckets() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (device_id TEXT, metric TEXT, unit TEXT,
                measured_at_ms INTEGER, value REAL, sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("INSERT INTO ${ObservationRollups.STATE_TABLE}(key,value) VALUES ('raw_cutoff_ms',120000)")
            db.execSQL("INSERT INTO observations VALUES ('band','heart_rate','bpm',240000,70,''), ('band','heart_rate','bpm',360000,80,'')")
            FineObservationRollups.backfillDay(db, ZoneId.of("UTC"), 0, 86_400_000,
                setOf(Resolution.FIVE_MINUTES))
            val stored = FineObservationRollups.read(db, 0, 86_400_000, Resolution.FIVE_MINUTES)
            assertEquals(1, stored.size)
            assertEquals(300000L, stored.single().startMs)
            assertEquals(80.0, stored.single().lastValue, 0.00001)
        } finally { db.close() }
    }

    @Test fun fineBucketsSurviveValidatedBackupRestore() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""INSERT INTO observation_fine_rollups
                (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                 value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                VALUES ('band','heart_rate','bpm',5,0,300000,2,145,70,75,240000,75,1)""")
            val lines = mutableListOf<String>()
            RollupBackup.export(db, lines::add)
            assertTrue(lines.any { org.json.JSONObject(it).optString("k") == "f" })
            val parsed = RollupBackup.validateAll(lines.asSequence())
            db.execSQL("DELETE FROM observation_fine_rollups")
            RollupBackup.restore(db, parsed)
            val restored = FineObservationRollups.read(db, 0, 300001, Resolution.FIVE_MINUTES)
            assertEquals(1, restored.size)
            assertEquals(2L, restored.single().count)
            assertEquals(145.0, restored.single().sum, 0.00001)
            assertEquals(75.0, restored.single().lastValue, 0.00001)
        } finally {
            db.close()
        }
    }

    @Test fun partialReplayDoesNotErasePreviouslyStoredBucket() {
        val db = SQLiteDatabase.create(null)
        try {
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
                sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""INSERT INTO observation_fine_rollups
                (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                 value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                VALUES ('band','heart_rate','bpm',5,0,300000,2,145,70,75,240000,75,1)""")
            // The original 00:00–00:05 bucket is no longer reconstructible.
            // A replay beginning at 00:02 must not delete its persisted copy.
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',240000,75)""")
            FineObservationRollups.recompute(db, ZoneId.of("UTC"),
                120000, 600000, 600000, setOf(Resolution.FIVE_MINUTES))
            val preserved = FineObservationRollups.read(db, 0, 300001,
                Resolution.FIVE_MINUTES)
            assertEquals(1, preserved.size)
            assertEquals(2L, preserved.single().count)
            assertEquals(145.0, preserved.single().sum, 0.00001)
        } finally {
            db.close()
        }
    }

    @Test fun partialSourceReplayCannotDowngradeRicherPersistedBucket() {
        val db = SQLiteDatabase.create(null)
        try {
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
                sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""INSERT INTO observation_fine_rollups
                (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                 value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                VALUES ('band','heart_rate','bpm',5,0,300000,2,145,70,75,240000,75,1)""")
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',240000,75)""")
            FineObservationRollups.recompute(db, ZoneId.of("UTC"),
                0, 600000, 600000, setOf(Resolution.FIVE_MINUTES))
            val preserved = FineObservationRollups.read(db, 0, 300001,
                Resolution.FIVE_MINUTES).single()
            assertEquals(2L, preserved.count)
            assertEquals(145.0, preserved.sum, 0.00001)
        } finally {
            db.close()
        }
    }

    @Test fun repeatedReplayReplacesChangedBucketWithoutDuplicates() {
        val db = SQLiteDatabase.create(null)
        try {
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
                sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',60000,70)""")
            val zone = ZoneId.of("UTC")
            val tier = setOf(Resolution.FIVE_MINUTES)
            FineObservationRollups.recompute(db, zone, 0, 600000, 600000, tier)
            FineObservationRollups.recompute(db, zone, 0, 600000, 600000, tier)
            var rows = FineObservationRollups.read(db, 0, 600000, Resolution.FIVE_MINUTES)
            assertEquals(1, rows.size)
            assertEquals(1L, rows.single().count)
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',120000,90)""")
            FineObservationRollups.recompute(db, zone, 0, 600000, 600000, tier)
            rows = FineObservationRollups.read(db, 0, 600000, Resolution.FIVE_MINUTES)
            assertEquals(1, rows.size)
            assertEquals(2L, rows.single().count)
            assertEquals(160.0, rows.single().sum, 0.00001)
            assertEquals(90.0, rows.single().lastValue, 0.00001)
        } finally {
            db.close()
        }
    }

    @Test fun fineExpiryPreservesAggregateAfterLegacyRawThinning() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""INSERT INTO observation_fine_rollups
                (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                 value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                VALUES ('band','heart_rate','bpm',5,0,300000,2,145,70,75,240000,75,1)""")
            db.execSQL("""INSERT INTO ${ObservationRollups.STATE_TABLE}(key,value)
                VALUES ('raw_cutoff_ms',?)""", arrayOf<Any>(86_400_000L))
            val policy = mapOf(Resolution.FIVE_MINUTES to
                de.pulselibre.datenaggregation.Retention(
                    true, java.time.Duration.ofDays(1)))
            val removed = FineObservationRollups.pruneExpired(
                db, 10L * 86_400_000L, policy)
            assertEquals(0, removed)
            assertEquals(1, FineObservationRollups.read(db, 0, 300001,
                Resolution.FIVE_MINUTES).size)
        } finally {
            db.close()
        }
    }

    @Test fun replayWithoutRawSourcePreservesOnlySurvivingFineAggregate() {
        val db = SQLiteDatabase.create(null)
        try {
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
                sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""INSERT INTO observation_fine_rollups
                (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                 value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                VALUES ('band','heart_rate','bpm',5,0,300000,2,145,70,75,240000,75,1)""")
            // Full-window replay has no raw source left for this bucket.
            FineObservationRollups.recompute(db, ZoneId.of("UTC"),
                0, 600000, 600000, setOf(Resolution.FIVE_MINUTES))
            val preserved = FineObservationRollups.read(db, 0, 300001,
                Resolution.FIVE_MINUTES)
            assertEquals(1, preserved.size)
            assertEquals(2L, preserved.single().count)
            assertEquals(145.0, preserved.single().sum, 0.00001)
        } finally {
            db.close()
        }
    }

    @Test fun rawCleanupPreflightIsReadOnlyAndFailsClosed() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
                sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""CREATE TABLE fit_observation_provenance (
                device_id TEXT NOT NULL, metric TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, sample_id TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE fit_generation_observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, sample_id TEXT NOT NULL)""")
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',1000,72)""")
            db.execSQL("""INSERT INTO fit_observation_provenance
                (device_id,metric,measured_at_ms,sample_id)
                VALUES ('band','heart_rate',1000,'')""")
            db.execSQL("""INSERT INTO fit_generation_observations
                (device_id,metric,measured_at_ms,sample_id)
                VALUES ('band','heart_rate',1000,'')""")
            val result = AggregationMaintenance.inspectRawRetention(
                db, ZoneId.of("UTC"), 10L * 86_400_000L, 3)
            assertEquals(1L, result.candidateRows)
            assertEquals(1L, result.missingDayCoverage)
            assertEquals(1L, result.fitProvenanceRows)
            assertEquals(1L, result.generationRows)
            // One raw row is referenced twice; count protected candidates once.
            assertEquals(1L, result.protectedCandidateRows)
            assertEquals(0L, result.unprotectedCandidateRows)
            assertEquals(0L, result.uncoveredUnprotectedRows)
            // A second device with the same metric/time must not be protected
            // merely because another band's FIT record matches the timestamp.
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value,sample_id)
                VALUES ('other','heart_rate','bpm',1000,70,'')""")
            val crossDevice = AggregationMaintenance.inspectRawRetention(
                db, ZoneId.of("UTC"), 10L * 86_400_000L, 3)
            assertEquals(2L, crossDevice.candidateRows)
            assertEquals(1L, crossDevice.protectedCandidateRows)
            assertEquals(1L, crossDevice.unprotectedCandidateRows)
            assertEquals(1L, crossDevice.uncoveredUnprotectedRows)
            assertFalse(result.canDelete)
            val remaining = db.rawQuery("SELECT COUNT(*) FROM observations", null)
                .use { it.moveToFirst(); it.getLong(0) }
            assertEquals(2L, remaining)
            assertEquals(0L, ObservationRollups.rawCutoff(db))
        } finally {
            db.close()
        }
    }

    @Test fun rawCleanupPreflightIgnoresAlreadyThinnedHistory() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
                sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""CREATE TABLE fit_observation_provenance (
                device_id TEXT NOT NULL, metric TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, sample_id TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE fit_generation_observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, sample_id TEXT NOT NULL)""")
            val day = 86_400_000L
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',1000,72)""")
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',?,73)""", arrayOf<Any>(5L * day))
            db.execSQL("""INSERT INTO ${ObservationRollups.STATE_TABLE}(key,value)
                VALUES ('raw_cutoff_ms',?)""", arrayOf<Any>(4L * day))
            val report = AggregationMaintenance.inspectRawRetention(
                db, ZoneId.of("UTC"), 10L * day, 3)
            assertEquals(1L, report.candidateRows)
            assertEquals(1L, report.missingDayCoverage)
            assertFalse(report.canDelete)
            val stale = AggregationMaintenance.inspectRawRetention(
                db, ZoneId.of("UTC"), 6L * day, 3)
            assertEquals(0L, stale.candidateRows)
            assertFalse(stale.canDelete)
            assertEquals(4L * day, ObservationRollups.rawCutoff(db))
        } finally {
            db.close()
        }
    }

    @Test fun rawRetentionCutoffUsesLocalDaysAcrossSpringDst() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT, metric TEXT, unit TEXT, measured_at_ms INTEGER,
                value REAL, sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""CREATE TABLE fit_observation_provenance (
                device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)""")
            db.execSQL("""CREATE TABLE fit_generation_observations (
                device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)""")
            val zone = ZoneId.of("Europe/Berlin")
            // Noon on 2026-03-30 follows the spring DST transition.
            val now = java.time.LocalDate.of(2026, 3, 30)
                .atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val expected = java.time.LocalDate.of(2026, 3, 29)
                .atStartOfDay(zone).toInstant().toEpochMilli()
            val report = AggregationMaintenance.inspectRawRetention(db, zone, now, 1)
            assertEquals(expected, report.cutoffMs)
            assertFalse(report.canDelete)
        } finally {
            db.close()
        }
    }

    @Test fun rawRetentionCutoffUsesLocalDaysAcrossAutumnDst() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT, metric TEXT, unit TEXT, measured_at_ms INTEGER,
                value REAL, sample_id TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""CREATE TABLE fit_observation_provenance (
                device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)""")
            db.execSQL("""CREATE TABLE fit_generation_observations (
                device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)""")
            val zone = ZoneId.of("Europe/Berlin")
            // The local day of 2026-10-25 is 25 hours long.
            val now = java.time.LocalDate.of(2026, 10, 26)
                .atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val expected = java.time.LocalDate.of(2026, 10, 25)
                .atStartOfDay(zone).toInstant().toEpochMilli()
            val report = AggregationMaintenance.inspectRawRetention(db, zone, now, 1)
            assertEquals(expected, report.cutoffMs)
            assertFalse(report.canDelete)
        } finally {
            db.close()
        }
    }

    @Test fun malformedFineBucketIsRejectedBeforeRestore() {
        val invalid = """{"k":"f","device":"band","metric":"heart_rate","unit":"bpm",
            "tier":5,"start":0,"end":300000,"n":0,"sum":0,"min":0,"max":0,
            "last":1000,"lastValue":0,"v":1}"""
        assertThrows(IllegalArgumentException::class.java) {
            RollupBackup.validateAll(sequenceOf(invalid))
        }
    }
}
