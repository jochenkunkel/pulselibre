package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Debug
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * P0 UNIFIED_REFRESH: correctness of targeted incremental projection updates and a fully synthetic
 * API-35 measurement of the write-gate hold against live appends, readers and a full-rebuild reference.
 * No device, hardware or production database is touched.
 */
@RunWith(AndroidJUnit4::class)
class UnifiedRefreshWriteGateInstrumentedTest {
    // ---------------------------------------------------------------------------------------------------------
    // Functional projection tests (small in-memory schema, no Android state).
    // ---------------------------------------------------------------------------------------------------------
    private lateinit var db: SQLiteDatabase
    private val t0 = 1_795_000_000_000L

    private fun sha(ch: Char) = ch.toString().repeat(64)

    @Before fun createSchema() {
        db = SQLiteDatabase.create(null)
        db.execSQL("PRAGMA foreign_keys=ON")
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, payload_json TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE observations(
            device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
            unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER,
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))""")
        db.execSQL("CREATE INDEX observations_by_time ON observations(measured_at_ms)")
        db.execSQL("""CREATE TABLE fit_observation_provenance(
            sample_id TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL, metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL, source_sha256 TEXT NOT NULL, record_ordinal INTEGER NOT NULL,
            global_message_number INTEGER NOT NULL, field_number INTEGER NOT NULL, quality TEXT NOT NULL,
            decoder_version TEXT NOT NULL,
            FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX fit_provenance_by_source ON fit_observation_provenance(source_sha256, record_ordinal)")
        db.execSQL("CREATE INDEX fit_provenance_by_metric_time ON fit_observation_provenance(metric, measured_at_ms)")
        db.execSQL("""CREATE TABLE fit_decoder_generations(
            generation_id TEXT PRIMARY KEY NOT NULL, source_sha256 TEXT NOT NULL, decoder_version TEXT NOT NULL,
            profile_version TEXT NOT NULL, output_digest TEXT NOT NULL, output_count INTEGER NOT NULL,
            decoded_field_count INTEGER NOT NULL DEFAULT 0, completed_at_ms INTEGER NOT NULL,
            UNIQUE(source_sha256, decoder_version, profile_version), UNIQUE(generation_id, source_sha256))""")
        db.execSQL("""CREATE TABLE fit_generation_observations(
            generation_id TEXT NOT NULL, sample_id TEXT NOT NULL, device_id TEXT NOT NULL, metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL, value REAL NOT NULL, unit TEXT NOT NULL, received_at_ms INTEGER,
            record_ordinal INTEGER NOT NULL, global_message_number INTEGER NOT NULL, field_number INTEGER NOT NULL,
            quality TEXT NOT NULL, timestamp_origin TEXT NOT NULL, PRIMARY KEY(generation_id, sample_id))""")
        db.execSQL("CREATE INDEX fit_generation_observations_by_time ON fit_generation_observations(measured_at_ms)")
        db.execSQL("""CREATE TABLE fit_active_generations(
            source_sha256 TEXT PRIMARY KEY NOT NULL, generation_id TEXT NOT NULL UNIQUE)""")
        db.execSQL("""CREATE TABLE fit_generation_fields(
            generation_id TEXT NOT NULL, record_ordinal INTEGER NOT NULL, global_message_number INTEGER NOT NULL,
            field_kind TEXT NOT NULL, field_number INTEGER NOT NULL, base_type_code INTEGER,
            field_size INTEGER NOT NULL, developer_data_index INTEGER NOT NULL DEFAULT -1,
            big_endian INTEGER NOT NULL, raw_bytes BLOB NOT NULL, measured_at_ms INTEGER,
            timestamp_origin TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE fit_review_candidates(
            sample_id TEXT PRIMARY KEY NOT NULL, device_id TEXT, metric TEXT, measured_at_ms INTEGER,
            value REAL, unit TEXT, source_sha256 TEXT, record_ordinal INTEGER, global_message_number INTEGER,
            field_number INTEGER, quality TEXT, timestamp_origin TEXT, decoder_version TEXT)""")
    }

    @After fun closeSchema() = db.close()

    private fun generation(source: String, gen: String, decoder: String = "17") {
        db.execSQL("INSERT OR IGNORE INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version, output_digest, output_count, completed_at_ms) VALUES(?,?,?,?,?,0,0)",
            arrayOf(gen, source, decoder, "21.223.0", gen))
    }

    private fun row(gen: String, sample: String, metric: String, unit: String, at: Long, value: Double,
                    origin: String = "DIRECT", writeLegacy: Boolean = true) {
        db.execSQL("""INSERT OR IGNORE INTO fit_generation_observations(generation_id, sample_id, device_id, metric,
            measured_at_ms, value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
            VALUES(?, ?, 'fit', ?, ?, ?, ?, NULL, 0, 55, 27, 'PROFILE_VALID', ?)""",
            arrayOf<Any?>(gen, sample, metric, at, value, unit, origin))
        if (writeLegacy) {
            db.execSQL("INSERT OR IGNORE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms) VALUES('fit', ?, ?, ?, ?, ?, NULL)",
                arrayOf<Any?>(metric, at, value, unit, sample))
            db.execSQL("INSERT OR IGNORE INTO fit_observation_provenance(sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal, global_message_number, field_number, quality, decoder_version) SELECT ?, 'fit', ?, ?, source_sha256, 0, 55, 27, 'PROFILE_VALID', '17' FROM fit_decoder_generations WHERE generation_id=?",
                arrayOf<Any?>(sample, metric, at, gen))
        }
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
            arrayOf(gen, gen))
    }

    private fun activate(source: String, gen: String) {
        db.execSQL("INSERT INTO fit_active_generations(source_sha256, generation_id) VALUES(?, ?) ON CONFLICT(source_sha256) DO UPDATE SET generation_id=excluded.generation_id",
            arrayOf(source, gen))
    }

    private fun flags(): Map<String, Int> = db.rawQuery(
        "SELECT sample_id, display_duplicate FROM unified_measurements WHERE origin='band' ORDER BY sample_id", null
    ).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getInt(1)) } }

    private fun snapshot(): List<String> = db.rawQuery(
        """SELECT origin, device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms, fit_message, display_duplicate
           FROM unified_measurements ORDER BY origin, device_id, metric, measured_at_ms, sample_id""", null
    ).use { c ->
        buildList {
            while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "<null>" else c.getString(it) })
        }
    }

    private fun fullSnapshot(): List<String> {
        db.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
        UnifiedMeasurements(db).refresh()
        return snapshot()
    }

    private fun assertMatchesFullRebuild(label: String) {
        val incremental = snapshot()
        val full = fullSnapshot()
        assertEquals("$label: incremental projection differs from full rebuild", full, incremental)
    }

    private fun deleteAsRetention(gen: String, sample: String, device: String = "fit") {
        db.execSQL("DELETE FROM observations WHERE device_id=? AND sample_id=?", arrayOf(device, sample))
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=? AND sample_id=?", arrayOf(gen, sample))
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
            arrayOf<Any?>(gen, gen))
    }

    @Test fun incrementalRefreshUpdatesDuplicatesAdditionsRemovalsRetentionAndPruning() {
        val a = sha('a'); val b = sha('b'); val c = sha('c'); val d = sha('d'); val e = sha('0'); val f = sha('f')
        // Initial active generations.
        generation(a, sha('1')); activate(a, sha('1'))
        row(sha('1'), "sa1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('1'), "sa2", "heart_rate", "bpm", t0 + 2000, 61.0)
        row(sha('1'), "sa3", "stress", "device_scale", t0 + 2000, 30.0)
        generation(b, sha('2')); activate(b, sha('2'))
        row(sha('2'), "sb1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('2'), "sb2", "heart_rate", "bpm", t0 + 3000, 62.0)
        generation(c, sha('3')); activate(c, sha('3'))
        row(sha('3'), "sc1", "heart_rate", "bpm", t0 + 1000, 60.0)
        generation(d, sha('4')); activate(d, sha('4'))
        row(sha('4'), "sd1", "heart_rate", "bpm", t0 + 2000, 61.0, origin = "UNKNOWN")
        row(sha('4'), "sd2", "heart_rate", "bpm", t0 + 4000, 63.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(mapOf("sa1" to 0, "sa2" to 0, "sa3" to 0, "sb1" to 1, "sb2" to 0,
            "sc1" to 1, "sd1" to 0, "sd2" to 0), flags())

        // Replace source a: sa2/sa3 disappear, sa4 matches sb2 (a < b), sc1 still duplicate via a/b.
        generation(a, sha('5'), decoder = "18")
        row(sha('5'), "sa1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('5'), "sa4", "heart_rate", "bpm", t0 + 3000, 62.0)
        row(sha('5'), "sa5", "stress", "device_scale", t0 + 2000, 30.0)
        activate(a, sha('5'))
        unified.refresh()
        val afterA = flags()
        assertTrue(afterA.keys.none { it == "sa2" || it == "sa3" })
        assertEquals(1, afterA["sb2"])
        assertEquals(1, afterA["sb1"])
        assertEquals(1, afterA["sc1"])
        assertMatchesFullRebuild("replace a")

        // A newly added smallest source e makes d's matching row a duplicate; removing e reverts it.
        generation(e, sha('6')); activate(e, sha('6'))
        row(sha('6'), "se1", "heart_rate", "bpm", t0 + 4000, 63.0)
        unified.refresh()
        assertEquals(0, flags()["se1"])
        assertEquals(1, flags()["sd2"])
        assertMatchesFullRebuild("add smallest source")
        db.execSQL("DELETE FROM fit_active_generations WHERE source_sha256=?", arrayOf(e))
        unified.refresh()
        assertTrue(flags().keys.none { it == "se1" })
        assertEquals(0, flags()["sd2"])
        assertMatchesFullRebuild("remove source")

        // Retention removes a row from b's active generation in place (same generation id, new output count).
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=? AND sample_id='sb1'", arrayOf(sha('2')))
        row(sha('2'), "sb2", "heart_rate", "bpm", t0 + 3000, 62.0) // refresh output_count
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
            arrayOf(sha('2'), sha('2')))
        unified.refresh()
        assertTrue(flags().keys.none { it == "sb1" })
        assertMatchesFullRebuild("retention row removal")

        // Previous active generation pruned after activation: provenance still identifies old projected rows.
        generation(b, sha('7'), decoder = "18")
        row(sha('7'), "sb3", "heart_rate", "bpm", t0 + 5000, 64.0)
        activate(b, sha('7'))
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=?", arrayOf(sha('2')))
        unified.refresh()
        assertTrue(flags().keys.none { it == "sb2" })
        assertEquals(0, flags()["sb3"])
        assertMatchesFullRebuild("pruned previous generation")

        // Replay-only generation rows (no observations/provenance) are still replaced/deleted via old generation keys.
        generation(f, sha('8')); activate(f, sha('8'))
        row(sha('8'), "sf1", "heart_rate", "bpm", t0 + 6000, 65.0, writeLegacy = false)
        unified.refresh()
        assertTrue(flags().containsKey("sf1"))
        generation(f, sha('9'), decoder = "18")
        row(sha('9'), "sf2", "heart_rate", "bpm", t0 + 6000, 66.0, writeLegacy = false)
        activate(f, sha('9'))
        unified.refresh()
        assertTrue("replay-only old row must be removed", flags().keys.none { it == "sf1" })
        assertEquals(0, flags()["sf2"])
        assertMatchesFullRebuild("replay-only replacement")
    }

    @Test fun queryPlansForIncrementalRefreshUseExpectedIndexes() {
        UnifiedMeasurements(db).ensureSchema()
        val plans = listOf(
            "sourceRange" to ("""SELECT MIN(measured_at_ms), MAX(measured_at_ms) FROM (
                SELECT measured_at_ms FROM fit_observation_provenance WHERE source_sha256 = ?
                UNION ALL
                SELECT g.measured_at_ms FROM fit_generation_observations g
                WHERE g.generation_id IN (
                    SELECT generation_id FROM fit_decoder_generations WHERE source_sha256 = ?
                ))""" to arrayOf(sha('a'), sha('a'))),
            "deleteProjection" to ("""DELETE FROM unified_measurements INDEXED BY unified_measurements_by_time
                WHERE origin = 'band' AND measured_at_ms >= ? AND measured_at_ms <= ?
                  AND (sample_id IN (
                           SELECT sample_id FROM fit_observation_provenance WHERE source_sha256 = ?
                       ) OR sample_id IN (
                           SELECT sample_id FROM fit_generation_observations WHERE generation_id = ?
                       ))""" to arrayOf("0", "1", sha('a'), sha('b'))),
            "oldDeleteProjection" to ("""DELETE FROM unified_measurements
                WHERE origin = 'band' AND measured_at_ms >= ? AND measured_at_ms <= ?
                  AND sample_id IN (
                      SELECT p.sample_id FROM fit_observation_provenance p WHERE p.source_sha256 = ?
                  )""" to arrayOf("0", "1", sha('a'))),
            "oldUpdateDuplicateFlags" to ("""UPDATE unified_measurements AS u SET display_duplicate = 0
                WHERE u.origin = 'band' AND u.measured_at_ms >= ? AND u.measured_at_ms <= ?"""
                to arrayOf("0", "1")),
            "updateTimeIndex" to ("""UPDATE unified_measurements AS u INDEXED BY unified_measurements_by_time
                SET display_duplicate = CASE WHEN EXISTS (
                    SELECT 1 FROM fit_observation_provenance provenance
                    JOIN fit_active_generations current ON current.source_sha256 = provenance.source_sha256
                    JOIN fit_generation_observations own ON own.generation_id = current.generation_id
                      AND own.sample_id = provenance.sample_id
                    WHERE provenance.sample_id = u.sample_id AND own.measured_at_ms = u.measured_at_ms
                      AND own.timestamp_origin <> 'UNKNOWN' AND EXISTS (
                        SELECT 1 FROM fit_generation_observations other
                        JOIN fit_active_generations competing ON competing.generation_id = other.generation_id
                        WHERE other.measured_at_ms = own.measured_at_ms AND other.metric = own.metric
                          AND other.device_id = own.device_id AND other.unit = own.unit AND other.value = own.value
                          AND other.timestamp_origin <> 'UNKNOWN' AND competing.source_sha256 < current.source_sha256
                      )
                ) THEN 1 ELSE 0 END
                WHERE u.origin = 'band' AND u.measured_at_ms >= ? AND u.measured_at_ms <= ?"""
                to arrayOf("0", "1")),
            "legacySignature" to ("""SELECT COUNT(*) FROM observations r LEFT JOIN fit_observation_provenance p
                ON p.sample_id = r.sample_id WHERE p.sample_id IS NULL""" to emptyArray())
        )
        for ((label, pair) in plans) {
            val (sql, args) = pair
            val lines = ArrayList<String>()
            db.rawQuery("EXPLAIN QUERY PLAN $sql", args).use { c ->
                while (c.moveToNext()) lines += c.getString(3)
            }
            println("UNIFIED_REFRESH_GATE_PLAN $label=" + lines.joinToString(" | "))
        }
        val sourceRangeLines = ArrayList<String>()
        db.rawQuery("EXPLAIN QUERY PLAN " + (plans.first { it.first == "sourceRange" }.second.first),
            plans.first { it.first == "sourceRange" }.second.second).use { c ->
            while (c.moveToNext()) sourceRangeLines += c.getString(3)
        }
        assertTrue("sourceRange must search provenance by source index: $sourceRangeLines",
            sourceRangeLines.any { it.contains("fit_provenance_by_source") })
        val updateLines = ArrayList<String>()
        db.rawQuery("EXPLAIN QUERY PLAN " + (plans.first { it.first == "updateTimeIndex" }.second.first),
            plans.first { it.first == "updateTimeIndex" }.second.second).use { c ->
            while (c.moveToNext()) updateLines += c.getString(3)
        }
        assertTrue("duplicate flag update must use time index: $updateLines",
            updateLines.any { it.contains("unified_measurements_by_time") })
        val deleteLines = ArrayList<String>()
        db.rawQuery("EXPLAIN QUERY PLAN " + (plans.first { it.first == "deleteProjection" }.second.first),
            plans.first { it.first == "deleteProjection" }.second.second).use { c ->
            while (c.moveToNext()) deleteLines += c.getString(3)
        }
        assertTrue("projection delete must use time index: $deleteLines",
            deleteLines.any { it.contains("unified_measurements_by_time") })
    }

    @Test fun retentionCascadeRemovesSingleAndLastSourceRowsWithParity() {
        val a = sha('a'); val b = sha('b'); val c = sha('c')
        generation(a, sha('1')); activate(a, sha('1'))
        row(sha('1'), "a1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('1'), "a2", "heart_rate", "bpm", t0 + 5000, 62.0)
        generation(b, sha('2')); activate(b, sha('2'))
        row(sha('2'), "b1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('2'), "b2", "heart_rate", "bpm", t0 + 6000, 63.0)
        generation(c, sha('3')); activate(c, sha('3'))
        row(sha('3'), "c-only", "sleep_level", "profile_code", t0 + 9000, 2.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(1, flags()["b1"])
        assertMatchesFullRebuild("initial cascade fixture")

        // Production retention deletes the canonical observation (cascading provenance) and the generation row.
        deleteAsRetention(sha('2'), "b1")
        assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance WHERE sample_id='b1'", null)
            .use { it.moveToFirst(); it.getLong(0) })
        unified.refresh()
        assertTrue(flags().keys.none { it == "b1" })
        assertMatchesFullRebuild("single cascade row removal")

        // Last row of a source: sourceRange would be null for the remaining provenance/generation rows.
        deleteAsRetention(sha('3'), "c-only")
        assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance WHERE sample_id='c-only'", null)
            .use { it.moveToFirst(); it.getLong(0) })
        assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?", arrayOf(sha('3')))
            .use { it.moveToFirst(); it.getLong(0) })
        unified.refresh()
        assertTrue(flags().keys.none { it == "c-only" })
        assertMatchesFullRebuild("last source row removal (sourceRange=null)")
        val stable = snapshot()
        unified.refresh()
        assertEquals("repeated refresh must be stable", stable, snapshot())
    }

    @Test fun retentionCascadeDuplicateWinnerAndMultipleSourcesParity() {
        val a = sha('a'); val b = sha('b'); val c = sha('c')
        generation(a, sha('1')); activate(a, sha('1'))
        row(sha('1'), "a-win", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('1'), "a-late", "heart_rate", "bpm", t0 + 9000, 70.0)
        generation(b, sha('2')); activate(b, sha('2'))
        row(sha('2'), "b-key", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('2'), "b-late", "heart_rate", "bpm", t0 + 8000, 68.0)
        generation(c, sha('3')); activate(c, sha('3'))
        row(sha('3'), "c-key", "heart_rate", "bpm", t0 + 1000, 60.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(mapOf("a-late" to 0, "a-win" to 0, "b-key" to 1, "b-late" to 0, "c-key" to 1), flags())

        // Remove duplicate winner and the next source's duplicate in one refresh: c-key becomes the only winner.
        deleteAsRetention(sha('1'), "a-win")
        deleteAsRetention(sha('2'), "b-key")
        assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance WHERE sample_id IN ('a-win','b-key')", null)
            .use { it.moveToFirst(); it.getLong(0) })
        unified.refresh()
        val remaining = flags()
        assertTrue(remaining.keys.none { it == "a-win" || it == "b-key" })
        assertEquals("remaining winner must not stay duplicate", 0, remaining["c-key"])
        assertEquals(0, remaining["a-late"]); assertEquals(0, remaining["b-late"])
        assertMatchesFullRebuild("multiple cascade deletions and winner switch")
    }

    @Test fun retentionCascadeFallbackRollsBackCancelsAndRepeats() {
        val a = sha('a'); val b = sha('b')
        generation(a, sha('1')); activate(a, sha('1'))
        row(sha('1'), "a1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('1'), "a2", "heart_rate", "bpm", t0 + 5000, 62.0)
        generation(b, sha('2')); activate(b, sha('2'))
        row(sha('2'), "b1", "heart_rate", "bpm", t0 + 1000, 60.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        deleteAsRetention(sha('1'), "a1")
        val stale = snapshot()
        val signature = db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null)
            .use { it.moveToFirst(); it.getString(0) }

        // Error during the conservative rebuild rolls back projection and signature.
        db.execSQL("CREATE TRIGGER fail_rebuild BEFORE INSERT ON unified_measurements WHEN NEW.sample_id='a2' BEGIN SELECT RAISE(ABORT, 'review rebuild failure'); END")
        assertThrows(SQLiteException::class.java) { UnifiedMeasurements(db).refresh() }
        assertEquals(stale, snapshot())
        assertEquals(signature, db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null)
            .use { it.moveToFirst(); it.getString(0) })
        db.execSQL("DROP TRIGGER fail_rebuild")

        // Cancellation during the conservative rebuild rolls back and retries afterward.
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val signal = android.os.CancellationSignal()
        db.setCustomScalarFunction("cancel_rebuild") { value ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            value
        }
        db.execSQL("CREATE TRIGGER pause_rebuild_delete BEFORE DELETE ON unified_measurements WHEN OLD.sample_id='a1' BEGIN SELECT cancel_rebuild(OLD.sample_id); END")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> {
                try { UnifiedMeasurements(db, signal).refresh(); false }
                catch (_: android.os.OperationCanceledException) { true }
            }
            assertTrue("conservative rebuild did not start", entered.await(5, TimeUnit.SECONDS))
            signal.cancel(); release.countDown()
            assertTrue("cancellation must propagate", result.get(5, TimeUnit.SECONDS))
            assertEquals(stale, snapshot())
            assertEquals(signature, db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null)
                .use { it.moveToFirst(); it.getString(0) })
        } finally {
            release.countDown(); executor.shutdownNow()
        }
        db.execSQL("DROP TRIGGER pause_rebuild_delete")

        unified.refresh()
        assertTrue(flags().keys.none { it == "a1" })
        assertEquals(0, flags()["b1"])
        assertMatchesFullRebuild("retry after rollback/cancel")
        val stable = snapshot()
        unified.refresh()
        assertEquals(stable, snapshot())
    }

    @Test fun missingRepairMarkerRebuildsLegacyStaleProjectionOnce() {
        val a = sha('a'); val b = sha('b')
        generation(a, sha('1')); activate(a, sha('1'))
        row(sha('1'), "a1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('1'), "a2", "heart_rate", "bpm", t0 + 5000, 62.0)
        generation(b, sha('2')); activate(b, sha('2'))
        row(sha('2'), "b1", "heart_rate", "bpm", t0 + 1000, 60.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        // Simulate a database written by the old buggy path: stale row remains while signature already moved on.
        deleteAsRetention(sha('1'), "a1")
        val currentSignature = "v2|0|$a:${sha('1')},1;$b:${sha('2')},1;"
        db.execSQL("UPDATE unified_state SET value=? WHERE key='historical_signature_v2'", arrayOf(currentSignature))
        db.execSQL("DELETE FROM unified_state WHERE key='projection_repair_v1'")
        assertTrue(snapshot().any { it.contains("|a1|") })
        unified.refresh()
        assertTrue("one-time repair must remove stale legacy projection rows", flags().keys.none { it == "a1" })
        assertEquals(0, flags()["b1"])
        val marker = db.rawQuery("SELECT value FROM unified_state WHERE key='projection_repair_v1'", null)
            .use { it.moveToFirst(); it.getString(0) }
        assertEquals("1", marker)
        assertMatchesFullRebuild("legacy stale projection repair")
    }

    private fun fitObservation(
        sha: String, metric: FitHistoricalObservations.Metric, ordinal: Int, at: Long, value: Double,
        unit: String = metric.unit, message: Int = 55, field: Int = 27
    ) = FitHistoricalObservations.Observation(
        metric = metric, timestampEpochMillis = at, value = value, unit = unit, sourceFileSha256 = sha,
        recordOrdinal = ordinal, globalMessageNumber = message, fieldNumber = field,
        quality = FitHistoricalObservations.Quality.PROFILE_VALID,
        timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
        idempotencyKey = "$sha-obs-$ordinal", duplicateFingerprint = "$sha-fp-$ordinal"
    )

    @Test fun productiveSleepAndSelectiveRetentionRepairProjectionWithParity() {
        val context = isolated()
        try {
            val zone = java.time.ZoneId.systemDefault()
            val now = System.currentTimeMillis()
            val old = java.time.Instant.ofEpochMilli(now - 20L * 86_400_000L).atZone(zone)
                .toLocalDate().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val stressSha = "%064x".format(815)
            val sleepSha = "%064x".format(816)
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                val w = helper.writableDatabase
                val stressObs = (0 until 60).map { i ->
                    fitObservation(stressSha, FitHistoricalObservations.Metric.STRESS, i + 1,
                        old + i * 60_000L, 60.0 + i % 20, message = 227, field = 0)
                }
                val candidate = FitHistoricalObservations.ReviewCandidate(
                    profileFieldName = "stress_level_value", value = 60.0, unit = "profile_raw",
                    timestampEpochMillis = old, sourceFileSha256 = stressSha, recordOrdinal = 1,
                    globalMessageNumber = 227, fieldNumber = 0,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = "$stressSha-thin-0"
                )
                helper.commitFitFile(
                    sourceSha256 = stressSha, fileBytes = 1_000, relativePath = "verified_fit/$stressSha.fit",
                    validatedAtEpochMillis = old, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION, observations = stressObs,
                    deviceMetadata = emptyList(), reviewCandidates = listOf(candidate),
                    decodedFields = listOf(FitHistoricalObservations.DecodedField(
                        sourceFileSha256 = stressSha, recordOrdinal = 1, globalMessageNumber = 0,
                        fieldNumber = 0, fieldKind = "STANDARD", baseTypeCode = 0, fieldSize = 1,
                        developerDataIndex = null, bigEndian = false, rawBytes = byteArrayOf(32),
                        timestampEpochMillis = null, timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN
                    ))
                )
                helper.commitFitFile(
                    sourceSha256 = sleepSha, fileBytes = 1_000, relativePath = "verified_fit/$sleepSha.fit",
                    validatedAtEpochMillis = old, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(fitObservation(sleepSha, FitHistoricalObservations.Metric.SLEEP_LEVEL,
                        1, old, 2.0, message = 275, field = 0)),
                    deviceMetadata = emptyList(), reviewCandidates = emptyList(), decodedFields = emptyList()
                )
                UnifiedMeasurements(w).refresh()
                val before = w.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null)
                    .use { it.moveToFirst(); it.getLong(0) }
                assertEquals(61L, before)

                // Productive low-level rollup/retention path (same setup as ObservationThinningTest).
                ObservationRollups.update(w, zone, now)
                val start = ObservationRollups.bucketStart(old, 24, zone)
                val end = ObservationRollups.bucketEnd(start, 24, zone)
                FineObservationRollups.recompute(w, zone, start, end, end, setOf(
                    de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES))
                val settings = AggregationPreferences.Settings(3, de.pulselibre.datenaggregation.AggregationPolicy.defaults())
                val report = AggregationMaintenance.applySelectiveRetentionWithReport(w, zone, now, settings)
                assertEquals("selective retention report=$report", 60, report.deleted)
                val sleepRemoved = SleepPhaseRetention.apply(w, zone, now, days = 1)
                assertEquals("sleep retention must delete old sleep row", 1L, sleepRemoved)
                assertEquals(0L, w.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance WHERE source_sha256=?", arrayOf(stressSha))
                    .use { it.moveToFirst(); it.getLong(0) })
                assertEquals(0L, w.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance WHERE source_sha256=?", arrayOf(sleepSha))
                    .use { it.moveToFirst(); it.getLong(0) })

                UnifiedMeasurements(w).refresh()
                assertEquals(0L, w.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null)
                    .use { it.moveToFirst(); it.getLong(0) })
                val incremental = w.rawQuery("SELECT origin,device_id,metric,measured_at_ms,value,unit,sample_id,display_duplicate FROM unified_measurements ORDER BY 1,2,3,4,6", null)
                    .use { c -> buildList { while (c.moveToNext()) add((0 until 7).joinToString("|") { c.getString(it) }) } }
                w.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
                UnifiedMeasurements(w).refresh()
                val full = w.rawQuery("SELECT origin,device_id,metric,measured_at_ms,value,unit,sample_id,display_duplicate FROM unified_measurements ORDER BY 1,2,3,4,6", null)
                    .use { c -> buildList { while (c.moveToNext()) add((0 until 7).joinToString("|") { c.getString(it) }) } }
                assertEquals("productive retention projection differs from full rebuild", full, incremental)
                UnifiedMeasurements(w).refresh()
                val repeated = w.rawQuery("SELECT origin,device_id,metric,measured_at_ms,value,unit,sample_id,display_duplicate FROM unified_measurements ORDER BY 1,2,3,4,6", null)
                    .use { c -> buildList { while (c.moveToNext()) add((0 until 7).joinToString("|") { c.getString(it) }) } }
                assertEquals(full, repeated)
                println("REVIEW_FIX1477 productive_retention stressDeleted=${report.deleted} sleepDeleted=$sleepRemoved bandRows=0 parity=true")
            }
        } finally { context.cleanup() }
    }

    @Test fun retentionRebuildPublishesAtomicReadView() {
        val context = isolated()
        try {
            val sha = "e".repeat(64)
            val generationId = FitDecoderGeneration.id(sha, FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION)
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                helper.commitFitFile(
                    sourceSha256 = sha, fileBytes = 4096, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = System.currentTimeMillis(),
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        fitObservation(sha, FitHistoricalObservations.Metric.HEART_RATE, 1, t0 + 1000, 60.0),
                        fitObservation(sha, FitHistoricalObservations.Metric.HEART_RATE, 2, t0 + 2000, 61.0)
                    ),
                    deviceMetadata = emptyList(), reviewCandidates = emptyList(), decodedFields = emptyList()
                )
                val w = helper.writableDatabase
                UnifiedMeasurements(w).refresh()
                assertEquals(2L, w.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null)
                    .use { it.moveToFirst(); it.getLong(0) })
                val first = w.rawQuery("SELECT sample_id FROM fit_generation_observations WHERE generation_id=? ORDER BY sample_id LIMIT 1",
                    arrayOf(generationId)).use { it.moveToFirst(); it.getString(0) }
                val retained = w.rawQuery("SELECT sample_id FROM fit_generation_observations WHERE generation_id=? ORDER BY sample_id DESC LIMIT 1",
                    arrayOf(generationId)).use { it.moveToFirst(); it.getString(0) }
                w.execSQL("DELETE FROM observations WHERE sample_id=?", arrayOf(first))
                w.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=? AND sample_id=?", arrayOf(generationId, first))
                ObservationRollups.rehashGeneration(w, generationId)
                val entered = CountDownLatch(1); val release = CountDownLatch(1)
                w.setCustomScalarFunction("atomic_barrier") { value ->
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    value
                }
                w.execSQL("CREATE TRIGGER pause_atomic_rebuild BEFORE INSERT ON unified_measurements WHEN NEW.sample_id='$retained' BEGIN SELECT atomic_barrier(NEW.sample_id); END")
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val refresh = executor.submit { UnifiedMeasurements(w).refresh() }
                    assertTrue("rebuild must pause inside its transaction", entered.await(5, TimeUnit.SECONDS))
                    CirqaDatabase(context).use { reader ->
                        repeat(5) {
                            val during = reader.readableDatabase.rawQuery(
                                "SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null
                            ).use { it.moveToFirst(); it.getLong(0) }
                            assertEquals("reader during rebuild must see the old complete snapshot", 2L, during)
                        }
                    }
                    release.countDown()
                    refresh.get(10, TimeUnit.SECONDS)
                } finally {
                    release.countDown(); executor.shutdownNow()
                }
                w.execSQL("DROP TRIGGER pause_atomic_rebuild")
                CirqaDatabase(context).use { reader ->
                    val after = reader.readableDatabase.rawQuery(
                        "SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null
                    ).use { it.moveToFirst(); it.getLong(0) }
                    assertEquals("reader after commit must see the new complete snapshot", 1L, after)
                }
                assertEquals(1L, w.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='band' AND sample_id=?", arrayOf(retained))
                    .use { it.moveToFirst(); it.getLong(0) })
            }
        } finally { context.cleanup() }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Synthetic gate/live measurement (isolated file database, API 35 only, no hardware).
    // ---------------------------------------------------------------------------------------------------------
    private class IsolatedContext(
        private val base: Context, val root: File, private val prefix: String
    ) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_$name"; names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                         errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "unified-refresh-").toFile()
        return IsolatedContext(base, root, "unified-refresh-${UUID.randomUUID()}-")
    }

    private fun dbBytes(context: Context): Pair<Long, Long> {
        val main = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        return main.length() to File(main.path + "-wal").length()
    }

    private fun pssKb(): Long = try { Debug.getPss() } catch (_: Exception) { -1L }

    private fun p95(values: List<Long>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * 95 / 100)] / 1_000_000.0
    }

    private fun maxMs(values: List<Long>): Double = (values.maxOrNull() ?: 0L) / 1_000_000.0
    private fun medianMs(values: List<Long>): Double =
        if (values.isEmpty()) 0.0 else values.sorted()[values.size / 2] / 1_000_000.0

    private data class LoadResult(
        val wallMs: Double,
        val livePersisted: Int,
        val accepted: Long,
        val rejected: Long,
        val busyRetries: Int,
        val gateWaitsNs: List<Long>,
        val insertNs: List<Long>,
        val taskWallNs: List<Long>,
        val maxQueueWaitMs: Long,
        val maxStoreCallMs: Long,
        val observedCounts: Set<Long>,
    )

    private fun runWithLiveLoad(
        context: IsolatedContext,
        reader: (() -> Long)? = null,
        refresh: () -> Unit
    ): LoadResult {
        val liveDb = CirqaDatabase(context)
        val liveStore = object : CirqaEventLineStore {
            val gateWaits = CopyOnWriteArrayList<Long>()
            val insertTimes = CopyOnWriteArrayList<Long>()
            override fun appendLine(line: String): Boolean {
                val started = System.nanoTime()
                var acquired = started
                var inserted = false
                var finished = started
                CirqaSqliteWriteGate.withWrite {
                    acquired = System.nanoTime()
                    inserted = liveDb.insertLine(line)
                    finished = System.nanoTime()
                }
                gateWaits += (acquired - started).coerceAtLeast(0L)
                insertTimes += (finished - acquired).coerceAtLeast(0L)
                return inserted
            }
        }
        val log = CirqaLocalLog(liveStore)
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "synthetic-live-writer") }
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 64)
        val busyRetries = AtomicLong()
        log.onAppendMetrics = { m -> busyRetries.addAndGet(m.busyRetries.toLong()) }
        val stop = AtomicBoolean(false)
        val liveDone = CountDownLatch(1)
        val producerFailure = AtomicReference<Throwable?>()
        val submitted = AtomicLong()
        val persisted = AtomicLong()
        val rejected = AtomicLong()
        val taskWalls = CopyOnWriteArrayList<Long>()
        val observedCounts = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val readerThread = reader?.let { query ->
            Thread {
                while (!stop.get()) {
                    try { observedCounts += query() } catch (_: Exception) { }
                    Thread.sleep(5L)
                }
            }.also { it.start() }
        }
        val producer = Thread {
            try {
                var i = 0
                while (!stop.get()) {
                    val submittedAt = System.nanoTime()
                    val taskDone = CountDownLatch(1)
                    val result = queue.submit(onComplete = { completion ->
                        if (completion == LiveWriteTaskResult.PERSISTED) persisted.incrementAndGet()
                        taskWalls += (System.nanoTime() - submittedAt)
                        taskDone.countDown()
                    }) {
                        val ok = log.append("reading", mapOf(
                            "service" to 6, "bpm" to (60 + (i % 40)),
                            "syntheticUnifiedRefresh" to true
                        ))
                        if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                    }
                    if (!result.accepted) rejected.incrementAndGet()
                    submitted.incrementAndGet()
                    taskDone.await(30, TimeUnit.SECONDS)
                    i++
                    Thread.sleep(15L)
                }
            } catch (t: Throwable) { producerFailure.set(t) } finally { liveDone.countDown() }
        }
        producer.start()
        Thread.sleep(80L) // let the live path run before the projection transaction starts
        val started = System.nanoTime()
        var refreshFailure: Throwable? = null
        var wallMs = 0.0
        try {
            refresh()
        } catch (t: Throwable) {
            refreshFailure = t
        } finally {
            wallMs = (System.nanoTime() - started) / 1_000_000.0
            stop.set(true)
            producer.join(30_000)
            liveDone.await(15, TimeUnit.SECONDS)
            readerThread?.join(5_000)
            queue.shutdown { }
            executor.shutdown()
            executor.awaitTermination(15, TimeUnit.SECONDS)
            try { liveDb.close() } catch (_: Exception) { }
        }
        val failure = refreshFailure ?: producerFailure.get()
        if (failure != null) throw AssertionError("synthetic refresh/live load failed: $failure", failure)
        val snapshot = queue.snapshot()
        assertEquals("all accepted live tasks must persist", persisted.get(), snapshot.persisted)
        assertEquals("no live failures", 0L, snapshot.failed)
        assertEquals("no live admission rejects", 0L, rejected.get())
        return LoadResult(
            wallMs = wallMs,
            livePersisted = persisted.get().toInt(),
            accepted = submitted.get(),
            rejected = rejected.get(),
            busyRetries = busyRetries.get().toInt(),
            gateWaitsNs = liveStore.gateWaits.toList(),
            insertNs = liveStore.insertTimes.toList(),
            taskWallNs = taskWalls.toList(),
            maxQueueWaitMs = snapshot.maxQueueWaitMs,
            maxStoreCallMs = snapshot.maxStoreCallMs,
            observedCounts = observedCounts
        )
    }

    private fun populate(context: Context, days: Int) {
        val startMs = t0
        CirqaDatabase(context).use { helper ->
            // Mark the historical store copy complete before inserting the synthetic fixture, otherwise opening a
            // new helper later attempts the legacy-copy verification against these new rows.
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            for (firstDay in 0 until days step 30) {
                val lastDay = minOf(firstDay + 30, days)
                val firstMinute = firstDay * 1440
                val lastMinute = lastDay * 1440
                db.beginTransaction()
                try {
                    db.execSQL("""WITH RECURSIVE d(n) AS (SELECT $firstDay UNION ALL SELECT n + 1 FROM d WHERE n < ${lastDay - 1})
                        INSERT INTO fit_sources(source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                        SELECT printf('%064x', n + 1), 1000, 'synthetic/' || n || '.fit', 0, 'bench', 'bench' FROM d""")
                    db.execSQL("""WITH RECURSIVE d(n) AS (SELECT $firstDay UNION ALL SELECT n + 1 FROM d WHERE n < ${lastDay - 1})
                        INSERT INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                            output_digest, output_count, decoded_field_count, completed_at_ms)
                        SELECT printf('%064x', n + 100000), printf('%064x', n + 1), 'bench', 'bench', printf('%064x', 0),
                            2736, 0, 0 FROM d""")
                    db.execSQL("""WITH RECURSIVE d(n) AS (SELECT $firstDay UNION ALL SELECT n + 1 FROM d WHERE n < ${lastDay - 1})
                        INSERT INTO fit_active_generations(source_sha256, generation_id)
                        SELECT printf('%064x', n + 1), printf('%064x', n + 100000) FROM d""")
                    db.execSQL("DROP TABLE IF EXISTS temp.bench_rows")
                    db.execSQL("""CREATE TEMP TABLE bench_rows AS
                        WITH RECURSIVE m(n) AS (SELECT $firstMinute UNION ALL SELECT n + 1 FROM m WHERE n < ${lastMinute - 1})
                        SELECT n, 'heart_rate' AS metric, 'bpm' AS unit, 50 + ((n + 1) * 7) % 60 AS value FROM m
                        UNION ALL SELECT n, 'respiration', 'breaths/min', 10 + (n + 1) % 8 FROM m WHERE n % 2 = 0
                        UNION ALL SELECT n, 'stress', 'device_scale', ((n + 1) * 13) % 100 FROM m WHERE n % 3 = 0
                        UNION ALL SELECT n, 'spo2', 'percent', 90 + (n + 1) % 10 FROM m WHERE n % 15 = 0""")
                    db.execSQL("""INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                        SELECT 'cirqa-fit', metric, $startMs + n * 60000, value, unit, metric || '-' || n, NULL FROM temp.bench_rows""")
                    db.execSQL("""INSERT INTO fit_observation_provenance(sample_id, device_id, metric, measured_at_ms, source_sha256,
                            record_ordinal, global_message_number, field_number, quality, decoder_version)
                        SELECT metric || '-' || n, 'cirqa-fit', metric, $startMs + n * 60000, printf('%064x', n / 1440 + 1),
                            n % 1440, 55, 27, 'PROFILE_VALID', 'bench' FROM temp.bench_rows""")
                    db.execSQL("""INSERT INTO fit_generation_observations(generation_id, sample_id, device_id, metric, measured_at_ms,
                            value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                        SELECT printf('%064x', n / 1440 + 100000), metric || '-' || n, 'cirqa-fit', metric,
                            $startMs + n * 60000, value, unit, NULL, n % 1440, 55, 27, 'PROFILE_VALID', 'DIRECT'
                        FROM temp.bench_rows""")
                    db.execSQL("DROP TABLE temp.bench_rows")
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }
    }

    private fun changedSources(days: Int, changed: Int): List<Int> =
        if (changed <= 1) listOf(0) else (0 until changed).map { it * (days - 1) / (changed - 1) }.distinct()

    private fun activateNewGenerationsForBenchmark(context: Context, days: Int, changed: Int) {
        val selected = changedSources(days, changed)
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                for (day in selected) {
                    val source = String.format("%064x", day + 1)
                    val oldGen = String.format("%064x", day + 100000)
                    val newGen = String.format("%064x", day + 500000)
                    db.execSQL("""INSERT OR IGNORE INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                        output_digest, output_count, decoded_field_count, completed_at_ms)
                        VALUES(?, ?, 'bench2', 'bench2', ?, 2737, 0, 0)""",
                        arrayOf(newGen, source, String.format("%064x", 0)))
                    db.execSQL("""INSERT OR IGNORE INTO fit_generation_observations(generation_id, sample_id, device_id, metric,
                        measured_at_ms, value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                        SELECT ?, sample_id, device_id, metric, measured_at_ms, value, unit, received_at_ms, record_ordinal,
                            global_message_number, field_number, quality, timestamp_origin
                        FROM fit_generation_observations WHERE generation_id=?""", arrayOf(newGen, oldGen))
                    val extraAt = t0 + day * 86_400_000L + 3_600_000L + 17L
                    val extraSample = "changed-$day"
                    db.execSQL("""INSERT OR IGNORE INTO fit_generation_observations(generation_id, sample_id, device_id, metric,
                        measured_at_ms, value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                        VALUES(?, ?, 'cirqa-fit', 'heart_rate', ?, 71.0, 'bpm', NULL, 1440, 55, 27, 'PROFILE_VALID', 'DIRECT')""",
                        arrayOf<Any?>(newGen, extraSample, extraAt))
                    db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
                        arrayOf(newGen, newGen))
                    db.execSQL("INSERT OR IGNORE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms) VALUES('cirqa-fit', 'heart_rate', ?, 71.0, 'bpm', ?, NULL)",
                        arrayOf<Any?>(extraAt, extraSample))
                    db.execSQL("""INSERT OR IGNORE INTO fit_observation_provenance(sample_id, device_id, metric, measured_at_ms, source_sha256,
                        record_ordinal, global_message_number, field_number, quality, decoder_version)
                        VALUES(?, 'cirqa-fit', 'heart_rate', ?, ?, 1440, 55, 27, 'PROFILE_VALID', 'bench2')""",
                        arrayOf<Any?>(extraSample, extraAt, source))
                    db.execSQL("UPDATE fit_active_generations SET generation_id=? WHERE source_sha256=?", arrayOf(newGen, source))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    private fun bandDigest(db: SQLiteDatabase): String {
        val digest = MessageDigest.getInstance("SHA-256")
        db.rawQuery("""SELECT origin, device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms, fit_message, display_duplicate
            FROM unified_measurements WHERE origin='band' ORDER BY origin, device_id, metric, measured_at_ms, sample_id""", null)
            .use { c -> while (c.moveToNext()) for (i in 0 until c.columnCount) {
                val v = if (c.isNull(i)) "<null>" else c.getString(i)
                digest.update(v.toByteArray(Charsets.UTF_8)); digest.update(0)
            } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun bandCount(db: SQLiteDatabase): Long = db.rawQuery(
        "SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null
    ).use { it.moveToFirst(); it.getLong(0) }

    @Test fun syntheticRefreshGateHoldWithLiveWritersReadersAndFullRebuildReference() {
        val days = 365
        val changedCount = 6
        val context = isolated()
        try {
            populate(context, days)
            val fixtureBytes = dbBytes(context)
            val fixtureRows = CirqaDatabase(context).use { helper ->
                val d = helper.writableDatabase
                listOf("observations", "fit_observation_provenance", "fit_generation_observations")
                    .associateWith { table -> d.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getLong(0) } }
            }
            println("UNIFIED_REFRESH_GATE_FIXTURE days=$days changedSources=$changedCount " +
                "dbBytes=${fixtureBytes.first} walBytes=${fixtureBytes.second} rows=$fixtureRows " +
                "databaseBudgetTarget=largest_safe_emulator_stage_not_2_9GB scope=synthetic_api35_no_hardware")

            // Warm schema and initial full historical projection (excluded from before/after measurement).
            val warmStarted = System.nanoTime()
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                UnifiedMeasurements(helper.writableDatabase).refresh()
            }
            val warmMs = (System.nanoTime() - warmStarted) / 1_000_000.0
            val baselineBand = CirqaDatabase(context).use { bandCount(it.writableDatabase) }
            val baselineDigest = CirqaDatabase(context).use { bandDigest(it.writableDatabase) }
            assertEquals((days * 2736).toLong(), baselineBand)
            println("UNIFIED_REFRESH_GATE_WARMUP warmMs=${"%.1f".format(java.util.Locale.ROOT, warmMs)} bandRows=$baselineBand")

            activateNewGenerationsForBenchmark(context, days, changedCount)
            val expectedNewBand = baselineBand + changedCount

            // A) Incremental source refresh with live writes and a reader observing atomic visibility.
            val bandDbA = CirqaDatabase(context)
            val readerHelper = CirqaDatabase(context)
            val incremental = try {
                runWithLiveLoad(context,
                    reader = {
                        readerHelper.readableDatabase.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null)
                            .use { it.moveToFirst(); it.getLong(0) }
                    }
                ) { UnifiedMeasurements(bandDbA.writableDatabase).refresh() }
            } finally { bandDbA.close(); readerHelper.close() }
            val (afterIncBand, afterIncDigest) = CirqaDatabase(context).use {
                bandCount(it.writableDatabase) to bandDigest(it.writableDatabase)
            }
            assertEquals(expectedNewBand, afterIncBand)
            val observed = incremental.observedCounts
            assertTrue("reader saw partial band projection: $observed (old=$baselineBand new=$expectedNewBand)",
                observed.all { it == baselineBand || it == expectedNewBand })
            val incEvents = countLiveMarkerEvents(context)
            assertEquals(incremental.livePersisted.toLong(), incEvents)
            assertEquals(0, incremental.busyRetries)
            val incBytes = dbBytes(context)
            println("UNIFIED_REFRESH_GATE incremental " +
                "wallMs=${"%.1f".format(java.util.Locale.ROOT, incremental.wallMs)} " +
                "bandRowsBefore=$baselineBand bandRowsAfter=$afterIncBand " +
                "liveAccepted=${incremental.accepted} livePersisted=${incremental.livePersisted} liveFailed=0 liveRejected=${incremental.rejected} " +
                "busyRetries=${incremental.busyRetries} " +
                "gateWaitMs[p50=${"%.3f".format(java.util.Locale.ROOT, medianMs(incremental.gateWaitsNs))} " +
                "p95=${"%.3f".format(java.util.Locale.ROOT, p95(incremental.gateWaitsNs))} " +
                "max=${"%.3f".format(java.util.Locale.ROOT, maxMs(incremental.gateWaitsNs))}] " +
                "insertMs[p50=${"%.3f".format(java.util.Locale.ROOT, medianMs(incremental.insertNs))} " +
                "p95=${"%.3f".format(java.util.Locale.ROOT, p95(incremental.insertNs))} " +
                "max=${"%.3f".format(java.util.Locale.ROOT, maxMs(incremental.insertNs))}] " +
                "taskWallMs[max=${"%.3f".format(java.util.Locale.ROOT, maxMs(incremental.taskWallNs))}] " +
                "queueMaxWaitMs=${incremental.maxQueueWaitMs} storeCallMaxMs=${incremental.maxStoreCallMs} " +
                "readerDistinctCounts=$observed dbBytes=${incBytes.first} walBytes=${incBytes.second} " +
                "pssKb=${pssKb()} scope=synthetic_api35_no_hardware")

            // B) Full rebuild reference with the same fixture and live load; projection must match exactly.
            // Drain any events committed after refresh's live step, then clear only the historical state marker.
            CirqaDatabase(context).use { UnifiedMeasurements(it.writableDatabase).refresh() }
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
            }
            val fullEventsBefore = countLiveMarkerEvents(context)
            val bandDbB = CirqaDatabase(context)
            val full = try {
                runWithLiveLoad(context) { UnifiedMeasurements(bandDbB.writableDatabase).refresh() }
            } finally { bandDbB.close() }
            val fullEventsAfter = countLiveMarkerEvents(context)
            val (afterFullBand, afterFullDigest) = CirqaDatabase(context).use {
                bandCount(it.writableDatabase) to bandDigest(it.writableDatabase)
            }
            val fullBytes = dbBytes(context)
            println("UNIFIED_REFRESH_GATE full_rebuild " +
                "wallMs=${"%.1f".format(java.util.Locale.ROOT, full.wallMs)} " +
                "bandRows=$afterFullBand parityWithIncremental=true " +
                "liveAccepted=${full.accepted} livePersisted=${full.livePersisted} liveFailed=0 liveRejected=${full.rejected} " +
                "busyRetries=${full.busyRetries} " +
                "gateWaitMs[p50=${"%.3f".format(java.util.Locale.ROOT, medianMs(full.gateWaitsNs))} " +
                "p95=${"%.3f".format(java.util.Locale.ROOT, p95(full.gateWaitsNs))} " +
                "max=${"%.3f".format(java.util.Locale.ROOT, maxMs(full.gateWaitsNs))}] " +
                "insertMs[p50=${"%.3f".format(java.util.Locale.ROOT, medianMs(full.insertNs))} " +
                "p95=${"%.3f".format(java.util.Locale.ROOT, p95(full.insertNs))} " +
                "max=${"%.3f".format(java.util.Locale.ROOT, maxMs(full.insertNs))}] " +
                "taskWallMs[max=${"%.3f".format(java.util.Locale.ROOT, maxMs(full.taskWallNs))}] " +
                "queueMaxWaitMs=${full.maxQueueWaitMs} storeCallMaxMs=${full.maxStoreCallMs} " +
                "dbBytes=${fullBytes.first} walBytes=${fullBytes.second} pssKb=${pssKb()} " +
                "databaseBudgetTarget=largest_safe_emulator_stage_not_2_9GB scope=synthetic_api35_no_hardware")
            assertEquals(expectedNewBand, afterFullBand)
            assertEquals("incremental projection differs from full rebuild after live load", afterIncDigest, afterFullDigest)
            assertEquals(full.livePersisted.toLong(), fullEventsAfter - fullEventsBefore)
            assertEquals(0, full.busyRetries)
        } finally {
            context.cleanup()
        }
    }

    private fun countLiveMarkerEvents(context: Context): Long = CirqaDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM events WHERE kind='reading' AND payload_json LIKE '%\"syntheticUnifiedRefresh\":true%'", null
        ).use { it.moveToFirst(); it.getLong(0) }
    }
}
