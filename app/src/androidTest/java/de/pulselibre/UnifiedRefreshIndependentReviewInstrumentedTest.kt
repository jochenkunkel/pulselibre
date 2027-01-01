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
import androidx.work.WorkManager
import de.pulselibre.activities.ActivityMigrationWork
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.locks.LockSupport

/**
 * Independent P0 review probes for PR #1477 (UNIFIED_REFRESH incremental projection + gate hold).
 * All data is synthetic API-35 emulator data; no hardware/S25/production database.
 */
@RunWith(AndroidJUnit4::class)
class UnifiedRefreshIndependentReviewInstrumentedTest {
    // ---------------------------------------------------------------------------------------------------------
    // Functional projection tests on an in-memory schema matching production constraints and indexes.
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
    }

    @After fun closeSchema() = db.close()

    private fun generation(source: String, gen: String, decoder: String = "17") {
        db.execSQL(
            """INSERT OR IGNORE INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                output_digest, output_count, completed_at_ms) VALUES(?,?,?,?,?,0,0)""",
            arrayOf(gen, source, decoder, "21.223.0", gen)
        )
    }

    private fun row(
        gen: String, sample: String, metric: String, unit: String, at: Long, value: Double,
        origin: String = "DIRECT", writeLegacy: Boolean = true, device: String = "fit"
    ) {
        db.execSQL(
            """INSERT OR IGNORE INTO fit_generation_observations(generation_id, sample_id, device_id, metric,
                measured_at_ms, value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                VALUES(?, ?, ?, ?, ?, ?, ?, NULL, 0, 55, 27, 'PROFILE_VALID', ?)""",
            arrayOf<Any?>(gen, sample, device, metric, at, value, unit, origin)
        )
        if (writeLegacy) {
            db.execSQL(
                """INSERT OR REPLACE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                    VALUES(?, ?, ?, ?, ?, ?, NULL)""",
                arrayOf<Any?>(device, metric, at, value, unit, sample)
            )
            db.execSQL(
                """INSERT OR REPLACE INTO fit_observation_provenance(sample_id, device_id, metric, measured_at_ms,
                    source_sha256, record_ordinal, global_message_number, field_number, quality, decoder_version)
                    SELECT ?, ?, ?, ?, source_sha256, 0, 55, 27, 'PROFILE_VALID', '17'
                    FROM fit_decoder_generations WHERE generation_id=?""",
                arrayOf<Any?>(sample, device, metric, at, gen)
            )
        }
        db.execSQL(
            "UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
            arrayOf(gen, gen)
        )
    }

    private fun activate(source: String, gen: String) {
        db.execSQL(
            "INSERT INTO fit_active_generations(source_sha256, generation_id) VALUES(?, ?) ON CONFLICT(source_sha256) DO UPDATE SET generation_id=excluded.generation_id",
            arrayOf(source, gen)
        )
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
        assertEquals("$label: incremental projection differs from full rebuild\nincremental=$incremental\nfull=$full", full, incremental)
        println("REVIEW_1477 parity $label rows=${incremental.size}")
    }

    @Test fun incrementalParityAcrossCorrectionsDuplicatesGenerationsAndReplayOnly() {
        val a = sha('a'); val b = sha('b'); val c = sha('c'); val d = sha('d'); val e = sha('0'); val f = sha('f')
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
        assertMatchesFullRebuild("initial")

        // Replace source a with a same-size generation whose same sample id has a corrected value.
        generation(a, sha('5'), decoder = "18")
        row(sha('5'), "sa1", "heart_rate", "bpm", t0 + 1000, 64.0)
        row(sha('5'), "sa4", "heart_rate", "bpm", t0 + 3000, 62.0)
        row(sha('5'), "sa5", "stress", "device_scale", t0 + 2000, 30.0)
        activate(a, sha('5'))
        unified.refresh()
        val afterA = flags()
        assertTrue(afterA.keys.none { it == "sa2" || it == "sa3" })
        assertEquals("same-sample correction must replace value", 64.0,
            db.rawQuery("SELECT value FROM unified_measurements WHERE sample_id='sa1'", null).use { it.moveToFirst(); it.getDouble(0) }, 0.0)
        assertEquals(1, afterA["sb2"])
        assertEquals("value correction removes duplicate with b/c", 0, afterA["sb1"])
        assertEquals(1, afterA["sc1"])
        assertEquals(0, afterA["sa4"])
        assertMatchesFullRebuild("replace same-size generation with correction")

        // Add a new smallest source making d's matching row a duplicate; removal must revert the flag.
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

        // In-place retention row removal (generation row only remains covered by provenance).
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=? AND sample_id='sb1'", arrayOf(sha('2')))
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
            arrayOf(sha('2'), sha('2')))
        unified.refresh()
        assertTrue(flags().keys.none { it == "sb1" })
        assertMatchesFullRebuild("in-place generation row removal")

        // Old active generation pruned after activation: provenance still identifies old projected rows.
        generation(b, sha('7'), decoder = "18")
        row(sha('7'), "sb3", "heart_rate", "bpm", t0 + 5000, 64.0)
        activate(b, sha('7'))
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=?", arrayOf(sha('2')))
        unified.refresh()
        assertTrue(flags().keys.none { it == "sb2" })
        assertEquals(0, flags()["sb3"])
        assertMatchesFullRebuild("pruned previous generation")

        // Replay-only generations have no observations/provenance rows.
        generation(f, sha('8')); activate(f, sha('8'))
        row(sha('8'), "sf1", "heart_rate", "bpm", t0 + 6000, 65.0, writeLegacy = false)
        unified.refresh()
        assertTrue(flags().containsKey("sf1"))
        assertMatchesFullRebuild("replay-only initial")
        generation(f, sha('9'), decoder = "18")
        row(sha('9'), "sf2", "heart_rate", "bpm", t0 + 6000, 66.0, writeLegacy = false)
        activate(f, sha('9'))
        unified.refresh()
        assertTrue("replay-only old row must be removed", flags().keys.none { it == "sf1" })
        assertEquals(0, flags()["sf2"])
        assertMatchesFullRebuild("replay-only replacement")
    }

    private fun deleteAsRetention(gen: String, sample: String, device: String = "fit") {
        // Production retention deletes the canonical observation (cascading provenance) and the generation row.
        db.execSQL("DELETE FROM observations WHERE sample_id=? AND device_id=?", arrayOf(sample, device))
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=? AND sample_id=?", arrayOf(gen, sample))
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
            arrayOf(gen, gen))
    }

    @Test fun retentionCascadeDeletionRemovesRowsWithFullParity() {
        val a = sha('a'); val b = sha('b')
        generation(a, sha('1')); activate(a, sha('1'))
        row(sha('1'), "a1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('1'), "a2", "heart_rate", "bpm", t0 + 5000, 62.0)
        generation(b, sha('2')); activate(b, sha('2'))
        row(sha('2'), "b1", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('2'), "b2", "heart_rate", "bpm", t0 + 6000, 63.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(1, flags()["b1"]) // a < b: a1 wins, b1 is duplicate

        // Production retention of b's earliest row: observations delete cascades provenance; generation row + count change.
        deleteAsRetention(sha('2'), "b1")
        // Directly verify the production cascade premise on this schema.
        assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance WHERE sample_id='b1'", null).use { it.moveToFirst(); it.getLong(0) })
        unified.refresh()
        val incremental = snapshot()
        val full = fullSnapshot()
        val stray = incremental.filter { it.contains("|b1|") }
        println("REVIEW_1477 retentionCascadeRows incrementalRows=${incremental.size} fullRows=${full.size} stray=$stray")
        assertEquals(
            "retention cascade row must disappear from projection; incremental=${incremental.filter { it.contains("|b1|") }}",
            full, incremental
        )
    }

    @Test fun retentionCascadeDeletionOfAllRowsClearsProjection() {
        val c = sha('c')
        generation(c, sha('3')); activate(c, sha('3'))
        row(sha('3'), "c-only", "sleep_level", "stage", t0 + 9000, 2.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertTrue(flags().containsKey("c-only"))
        deleteAsRetention(sha('3'), "c-only")
        assertEquals(0L, db.rawQuery("SELECT output_count FROM fit_decoder_generations WHERE generation_id=?", arrayOf(sha('3'))).use { it.moveToFirst(); it.getLong(0) })
        unified.refresh()
        val incremental = snapshot()
        val full = fullSnapshot()
        println("REVIEW_1477 retentionAllRows incrementalRows=${incremental.size} fullRows=${full.size}")
        assertEquals("source with all generation rows retained away must not remain projected", full, incremental)
    }

    @Test fun retentionCascadeDeletionOfDuplicateWinnerClearsLoserFlag() {
        val a = sha('a'); val b = sha('b')
        generation(a, sha('1')); activate(a, sha('1'))
        row(sha('1'), "a-win", "heart_rate", "bpm", t0 + 1000, 60.0)
        row(sha('1'), "a-late", "heart_rate", "bpm", t0 + 9000, 70.0)
        generation(b, sha('2')); activate(b, sha('2'))
        row(sha('2'), "b-loser", "heart_rate", "bpm", t0 + 1000, 60.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(1, flags()["b-loser"])
        deleteAsRetention(sha('1'), "a-win")
        unified.refresh()
        val incremental = snapshot()
        val flagIncremental = flags()["b-loser"]
        val full = fullSnapshot()
        val flagFull = flags()["b-loser"]
        println("REVIEW_1477 retentionDuplicateWinner incrementalLoserFlag=$flagIncremental fullLoserFlag=$flagFull")
        assertEquals("duplicate winner removal must recompute loser flag", 0, flagIncremental)
        assertEquals("full rebuild must agree after duplicate winner removal", full, incremental)
    }

    @Test fun queryPlansExposeNewIndexUseAndUnchangedFullPathScans() {
        UnifiedMeasurements(db).ensureSchema()
        fun plan(sql: String, args: Array<String>): List<String> =
            db.rawQuery("EXPLAIN QUERY PLAN $sql", args).use { c -> buildList { while (c.moveToNext()) add(c.getString(3)) } }

        val sourceRange = plan(
            """SELECT MIN(measured_at_ms), MAX(measured_at_ms) FROM (
                SELECT measured_at_ms FROM fit_observation_provenance WHERE source_sha256 = ?
                UNION ALL
                SELECT g.measured_at_ms FROM fit_generation_observations g
                WHERE g.generation_id IN (
                    SELECT generation_id FROM fit_decoder_generations WHERE source_sha256 = ?
                )
            )""", arrayOf(sha('a'), sha('a'))
        )
        val deleteNew = plan(
            """DELETE FROM unified_measurements INDEXED BY unified_measurements_by_time
               WHERE origin = 'band' AND measured_at_ms >= ? AND measured_at_ms <= ?
                 AND (sample_id IN (
                          SELECT sample_id FROM fit_observation_provenance WHERE source_sha256 = ?
                      ) OR sample_id IN (
                          SELECT sample_id FROM fit_generation_observations WHERE generation_id = ?
                      ))""", arrayOf("0", "1", sha('a'), sha('b'))
        )
        val deleteOld = plan(
            """DELETE FROM unified_measurements
               WHERE origin = 'band' AND measured_at_ms >= ? AND measured_at_ms <= ?
                 AND sample_id IN (
                     SELECT p.sample_id FROM fit_observation_provenance p WHERE p.source_sha256 = ?
                 )""", arrayOf("0", "1", sha('a'))
        )
        val updateNew = plan(
            """UPDATE unified_measurements AS u INDEXED BY unified_measurements_by_time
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
               WHERE u.origin = 'band' AND u.measured_at_ms >= ? AND u.measured_at_ms <= ?""",
            arrayOf("0", "1")
        )
        val updateOld = plan(
            """UPDATE unified_measurements AS u SET display_duplicate = 0
               WHERE u.origin = 'band' AND u.measured_at_ms >= ? AND u.measured_at_ms <= ?""",
            arrayOf("0", "1")
        )
        val legacySignature = plan(
            """SELECT COUNT(*) FROM observations r LEFT JOIN fit_observation_provenance p
               ON p.sample_id = r.sample_id WHERE p.sample_id IS NULL""", emptyArray()
        )
        val fullDelete = plan(
            "DELETE FROM unified_measurements WHERE origin IN ('import', 'band')", emptyArray()
        )
        val fullBandInsert = plan(
            """INSERT OR IGNORE INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id,
                received_at_ms, fit_message, display_duplicate)
               SELECT 'band', g.device_id, g.metric, g.measured_at_ms, g.value, g.unit, g.sample_id, g.received_at_ms,
                      g.global_message_number,
                      CASE WHEN g.timestamp_origin <> 'UNKNOWN' AND EXISTS (
                          SELECT 1 FROM fit_generation_observations g2 JOIN fit_active_generations a2 ON a2.generation_id = g2.generation_id
                          WHERE g2.measured_at_ms = g.measured_at_ms AND g2.metric = g.metric AND g2.device_id = g.device_id
                            AND g2.unit = g.unit AND g2.value = g.value AND g2.timestamp_origin <> 'UNKNOWN'
                            AND a2.source_sha256 < a.source_sha256) THEN 1 ELSE 0 END
               FROM fit_generation_observations g JOIN fit_active_generations a ON a.generation_id = g.generation_id""",
            emptyArray()
        )
        println("REVIEW_1477_PLAN sourceRange=${sourceRange.joinToString(" | ")}")
        println("REVIEW_1477_PLAN deleteNew=${deleteNew.joinToString(" | ")}")
        println("REVIEW_1477_PLAN deleteOld=${deleteOld.joinToString(" | ")}")
        println("REVIEW_1477_PLAN updateNew=${updateNew.joinToString(" | ")}")
        println("REVIEW_1477_PLAN updateOld=${updateOld.joinToString(" | ")}")
        println("REVIEW_1477_PLAN legacySignature=${legacySignature.joinToString(" | ")}")
        println("REVIEW_1477_PLAN fullDelete=${fullDelete.joinToString(" | ")}")
        println("REVIEW_1477_PLAN fullBandInsert=${fullBandInsert.joinToString(" | ")}")

        assertTrue("sourceRange must use provenance source index: $sourceRange", sourceRange.any { it.contains("fit_provenance_by_source") })
        assertTrue("sourceRange must not scan unified_measurements: $sourceRange", sourceRange.none { it.contains("unified_measurements") })
        assertTrue("sourceRange generation lookup must use generation_id index: $sourceRange",
            sourceRange.any { it.contains("fit_generation_observations") && it.contains("generation_id=?") })
        assertTrue("new delete must use time index: $deleteNew", deleteNew.any { it.contains("unified_measurements_by_time") })
        assertTrue("new delete must not use origin-only series index: $deleteNew", deleteNew.none { it.contains("unified_measurements_by_series") })
        assertTrue("new duplicate update must use time index: $updateNew", updateNew.any { it.contains("unified_measurements_by_time") })
        assertTrue("old delete still scans origin series index: $deleteOld", deleteOld.any { it.contains("unified_measurements_by_series") })
        assertTrue("old update still scans origin series index: $updateOld", updateOld.any { it.contains("unified_measurements_by_series") })
        assertTrue("legacySignature remains a full observations scan: $legacySignature", legacySignature.any { it.contains("SCAN r") })
        assertTrue("full rebuild plan must be non-empty: $fullBandInsert", fullBandInsert.isNotEmpty())
    }

    private fun liveEvent(service: Int, bpm: Int?, at: Long): String =
        """{"schema":1,"type":"reading","service":$service,"received_at_utc":"${java.time.Instant.ofEpochMilli(at)}"""" +
            (bpm?.let { ",\"bpm\":$it" } ?: "") + "}"

    @Test fun liveRefreshParsingRollbackIdempotenceAndReplacedEvents() {
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)", arrayOf(liveEvent(6, 72, t0 + 1000)))
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)", arrayOf(liveEvent(21, null, t0 + 2000).replace("}", ",\"breaths_per_min\":14}")))
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', 'kaputt')")
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)",
            arrayOf("""{"schema":1,"type":"reading","service":6,"received_at_utc":"gestern","bpm":70}"""))
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)",
            arrayOf("""{"schema":1,"type":"event","service":6,"received_at_utc":"${java.time.Instant.ofEpochMilli(t0 + 3000)}"}"""))
        unified.refresh()
        assertEquals(2L, unified.unreadableLiveEvents())
        assertEquals(1, unified.points(MeasurementOrigin.LIVE, "bpm", t0, t0 + 10000).size)
        assertEquals(1, unified.points(MeasurementOrigin.LIVE, "breaths_per_min", t0, t0 + 10000).size)
        val countBefore = db.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='live'", null).use { it.moveToFirst(); it.getLong(0) }
        // Force reprocessing of the same event ids: INSERT OR IGNORE must not duplicate rows or unreadable counts.
        db.execSQL("UPDATE unified_state SET value='0' WHERE key IN ('live_event_id','live_unreadable')")
        unified.refresh()
        assertEquals(countBefore, db.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='live'", null).use { it.moveToFirst(); it.getLong(0) })
        assertEquals(2L, unified.unreadableLiveEvents())

        // Rollback while writing a live batch: trigger aborts on the new event's row; cursor/state and old rows stay.
        val stateBefore = db.rawQuery("SELECT key||'='||value FROM unified_state WHERE key IN ('live_event_id','live_unreadable') ORDER BY key", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)", arrayOf(liveEvent(6, 75, t0 + 4000)))
        db.execSQL("CREATE TRIGGER abort_live_insert BEFORE INSERT ON unified_measurements WHEN NEW.sample_id LIKE 'event-%-bpm' BEGIN SELECT RAISE(ABORT, 'review live rollback'); END")
        var failed = false
        try { unified.refresh() } catch (_: SQLiteException) { failed = true }
        assertTrue("trigger must fail live write transaction", failed)
        assertEquals("failed live transaction must roll back rows",
            countBefore, db.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='live'", null).use { it.moveToFirst(); it.getLong(0) })
        assertEquals("failed live transaction must not advance state", stateBefore,
            db.rawQuery("SELECT key||'='||value FROM unified_state WHERE key IN ('live_event_id','live_unreadable') ORDER BY key", null)
                .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } })
        db.execSQL("DROP TRIGGER abort_live_insert")
        unified.refresh()
        assertEquals("recovered live batch exactly once", countBefore + 1,
            db.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='live'", null).use { it.moveToFirst(); it.getLong(0) })

        // Replaced events (restore/reset): live rows deleted and rebuilt from new events; unreadable counter resets.
        db.execSQL("DELETE FROM events")
        db.execSQL("DELETE FROM sqlite_sequence WHERE name='events'")
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)", arrayOf(liveEvent(6, 81, t0 + 5000)))
        unified.refresh()
        assertEquals(listOf(81.0), unified.points(MeasurementOrigin.LIVE, "bpm", t0, t0 + 10000).map { it.value })
        assertEquals(0L, unified.unreadableLiveEvents())
        println("REVIEW_1477 liveRefresh rows=${db.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='live'", null).use { it.moveToFirst(); it.getLong(0) }}")
    }

    // ---------------------------------------------------------------------------------------------------------
    // Synthetic 365-day measurement: gate wait, gate hold, transaction lock span, full rebuild, legacy scan.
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
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "unified-review-").toFile()
        return IsolatedContext(base, root, "unified-review-${UUID.randomUUID()}-")
    }

    private fun dbBytes(context: Context): Pair<Long, Long> {
        val main = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        return main.length() to File(main.path + "-wal").length()
    }

    private fun pssKb(): Long = try { Debug.getPss() } catch (_: Exception) { -1L }

    private fun p50(values: List<Long>): Double =
        if (values.isEmpty()) 0.0 else values.sorted()[values.size / 2] / 1_000_000.0
    private fun p95(values: List<Long>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * 95 / 100)] / 1_000_000.0
    }
    private fun maxMs(values: List<Long>): Double = (values.maxOrNull() ?: 0L) / 1_000_000.0
    private fun ms(ns: Long): String = "%.3f".format(java.util.Locale.ROOT, ns / 1_000_000.0)
    private fun fmtList(values: List<Long>): String = values.joinToString(",") { ms(it) }

    private data class LiveSummary(
        val wallMs: Double,
        val offered: Long,
        val accepted: Long,
        val rejected: Long,
        val persisted: Long,
        val failed: Long,
        val insertedEvents: Long,
        val gateWaitsNs: List<Long>,
        val insertNs: List<Long>,
        val taskWallNs: List<Long>,
        val maxQueueWaitMs: Long,
        val maxStoreCallMs: Long,
        val storeCallMaxMs: Long,
        val readerSamples: List<Pair<Long, Long>>, // (offsetNs, count)
        val gateLockIntervalsNs: List<Long>,
    )

    private fun runWithLiveLoad(
        context: IsolatedContext,
        reader: (() -> Long)? = null,
        refresh: () -> Unit
    ): LiveSummary {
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
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "review-live-writer") }
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 64)
        val busyRetries = AtomicLong()
        log.onAppendMetrics = { m -> busyRetries.addAndGet(m.busyRetries.toLong()) }
        val stop = AtomicBoolean(false)
        val liveDone = CountDownLatch(1)
        val producerFailure = AtomicReference<Throwable?>()
        val offered = AtomicLong()
        val accepted = AtomicLong()
        val rejected = AtomicLong()
        val persisted = AtomicLong()
        val taskWalls = CopyOnWriteArrayList<Long>()
        val refreshStartNs = AtomicLong(0L)
        val readerSamples = CopyOnWriteArrayList<Pair<Long, Long>>()
        val readerThread = reader?.let { query ->
            Thread {
                while (!stop.get()) {
                    try {
                        val count = query()
                        val start = refreshStartNs.get()
                        val offset = if (start > 0L) System.nanoTime() - start else 0L
                        readerSamples += offset to count
                    } catch (_: Exception) { }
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
                            "service" to 6,
                            "bpm" to (60 + (i % 40)),
                            "syntheticUnifiedRefresh" to true
                        ))
                        if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                    }
                    offered.incrementAndGet()
                    if (result.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                    taskDone.await(30, TimeUnit.SECONDS)
                    i++
                    Thread.sleep(15L)
                }
            } catch (t: Throwable) { producerFailure.set(t) } finally { liveDone.countDown() }
        }
        val eventsBefore = countLiveMarkerEvents(context)
        producer.start()
        Thread.sleep(80L)
        // Gate-hold observer: a fair tryLock/lock contender blocks on the gate for the whole held interval
        // (unlike isLocked polling, which can miss intervals under emulator thread scheduling).
        val lockIntervals = CopyOnWriteArrayList<Long>()
        val lockPollStop = AtomicBoolean(false)
        val lockPoller = Thread {
            while (!lockPollStop.get()) {
                val acquiredImmediately = try {
                    CirqaSqliteWriteGate.lock.tryLock(0L, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); false
                }
                if (acquiredImmediately) {
                    CirqaSqliteWriteGate.lock.unlock()
                    LockSupport.parkNanos(1_000_000L)
                } else {
                    val waitStart = System.nanoTime()
                    CirqaSqliteWriteGate.lock.lock()
                    val waited = System.nanoTime() - waitStart
                    CirqaSqliteWriteGate.lock.unlock()
                    if (waited >= 5_000_000L) lockIntervals += waited
                    LockSupport.parkNanos(500_000L)
                }
            }
        }.apply { name = "review-gate-hold"; start() }
        Thread.sleep(20L)
        refreshStartNs.set(System.nanoTime())
        val startedNs = System.nanoTime()
        var refreshFailure: Throwable? = null
        var wallNs = 0L
        try {
            refresh()
            wallNs = System.nanoTime() - startedNs
        } catch (t: Throwable) {
            refreshFailure = t
            wallNs = System.nanoTime() - startedNs
            throw t
        } finally {
            lockPollStop.set(true)
            lockPoller.join(2_000L)
            stop.set(true)
            producer.join(30_000L)
            liveDone.await(15L, TimeUnit.SECONDS)
            readerThread?.join(5_000L)
            queue.shutdown { }
            executor.shutdown()
            executor.awaitTermination(15L, TimeUnit.SECONDS)
            try { liveDb.close() } catch (_: Exception) { }
        }
        refreshFailure?.let { throw AssertionError("synthetic refresh failed", it) }
        val failure = producerFailure.get()
        if (failure != null) throw AssertionError("synthetic live load failed", failure)
        val snapshot = queue.snapshot()
        assertEquals("all accepted live tasks must persist", accepted.get(), snapshot.persisted)
        assertEquals("no live failures", 0L, snapshot.failed)
        assertEquals("no live admission rejects", 0L, rejected.get())
        val eventsAfter = countLiveMarkerEvents(context)
        return LiveSummary(
            wallMs = wallNs / 1_000_000.0,
            offered = offered.get(),
            accepted = accepted.get(),
            rejected = rejected.get(),
            persisted = persisted.get(),
            failed = snapshot.failed,
            insertedEvents = eventsAfter - eventsBefore,
            gateWaitsNs = liveStore.gateWaits.toList(),
            insertNs = liveStore.insertTimes.toList(),
            taskWallNs = taskWalls.toList(),
            maxQueueWaitMs = snapshot.maxQueueWaitMs,
            maxStoreCallMs = snapshot.maxStoreCallMs,
            storeCallMaxMs = snapshot.maxStoreCallMs,
            readerSamples = readerSamples.toList(),
            gateLockIntervalsNs = lockIntervals.toList()
        )
    }

    private fun populate(context: Context, days: Int) {
        val startMs = t0
        CirqaDatabase(context).use { helper ->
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

    private fun activateNewGenerationsForBenchmark(
        context: Context, days: Int, changed: Int, cycle: Int
    ) {
        val selected = changedSources(days, changed)
        val genBase = 500000 + cycle * 100000
        val decoder = "bench${cycle + 2}"
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                for (day in selected) {
                    val source = String.format("%064x", day + 1)
                    val oldGen = if (cycle == 0) String.format("%064x", day + 100000)
                        else String.format("%064x", day + 500000 + (cycle - 1) * 100000)
                    val newGen = String.format("%064x", day + genBase)
                    db.execSQL("""INSERT OR IGNORE INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                        output_digest, output_count, decoded_field_count, completed_at_ms)
                        VALUES(?, ?, ?, ?, ?, 2737, 0, 0)""",
                        arrayOf(newGen, source, decoder, decoder, String.format("%064x", 0)))
                    db.execSQL("""INSERT OR IGNORE INTO fit_generation_observations(generation_id, sample_id, device_id, metric,
                        measured_at_ms, value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                        SELECT ?, sample_id, device_id, metric, measured_at_ms, value, unit, received_at_ms, record_ordinal,
                            global_message_number, field_number, quality, timestamp_origin
                        FROM fit_generation_observations WHERE generation_id=?""", arrayOf(newGen, oldGen))
                    val extraAt = t0 + day * 86_400_000L + 3_600_000L + 17L + cycle * 1000L
                    val extraSample = "changed-$cycle-$day"
                    db.execSQL("""INSERT OR IGNORE INTO fit_generation_observations(generation_id, sample_id, device_id, metric,
                        measured_at_ms, value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                        VALUES(?, ?, 'cirqa-fit', 'heart_rate', ?, 71.0, 'bpm', NULL, 1440, 55, 27, 'PROFILE_VALID', 'DIRECT')""",
                        arrayOf<Any?>(newGen, extraSample, extraAt))
                    db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
                        arrayOf(newGen, newGen))
                    db.execSQL("INSERT OR IGNORE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms) VALUES('cirqa-fit', 'heart_rate', ?, 71.0, 'bpm', ?, NULL)",
                        arrayOf<Any?>(extraAt, extraSample))
                    // Remove the previous cycle's extra provenance row before inserting the new cycle's row.
                    db.execSQL("""INSERT OR IGNORE INTO fit_observation_provenance(sample_id, device_id, metric, measured_at_ms, source_sha256,
                            record_ordinal, global_message_number, field_number, quality, decoder_version)
                        VALUES(?, 'cirqa-fit', 'heart_rate', ?, ?, 1440, 55, 27, 'PROFILE_VALID', ?)""",
                        arrayOf<Any?>(extraSample, extraAt, source, decoder))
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

    private fun countLiveMarkerEvents(context: Context): Long = CirqaDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM events WHERE kind='reading' AND payload_json LIKE '%\"syntheticUnifiedRefresh\":true%'", null
        ).use { it.moveToFirst(); it.getLong(0) }
    }

    private fun measureLegacyScan(context: Context, runs: Int = 5): List<Long> {
        val values = ArrayList<Long>()
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            repeat(runs) {
                val start = System.nanoTime()
                val count = db.rawQuery(
                    """SELECT COUNT(*) FROM observations r LEFT JOIN fit_observation_provenance p
                       ON p.sample_id = r.sample_id WHERE p.sample_id IS NULL""", null
                ).use { it.moveToFirst(); it.getLong(0) }
                values += System.nanoTime() - start
                assertEquals(0L, count)
            }
        }
        return values
    }

    /** Refresh without live load while a second connection measures the SQLite write-lock span. */
    private fun refreshWithWriteLockProbe(context: Context, refresh: () -> Unit): Pair<Double, Double> {
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path
        val probeDb = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
        val busy = probeDb.rawQuery("PRAGMA busy_timeout=0", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
        println("REVIEW_1477_TXPROBE busyTimeout=$busy")
        probeDb.execSQL("CREATE TABLE IF NOT EXISTS review_probe_lock(x INTEGER)")
        val stop = AtomicBoolean(false)
        val first = AtomicLong(-1L)
        val last = AtomicLong(-1L)
        val attempts = AtomicLong(0)
        val probeError = AtomicReference<Throwable?>()
        val probe = Thread {
            try {
                val gateDeadline = System.currentTimeMillis() + 10_000L
                while (!CirqaSqliteWriteGate.lock.isLocked && System.currentTimeMillis() < gateDeadline) {
                    Thread.sleep(0L, 200_000)
                }
                if (!CirqaSqliteWriteGate.lock.isLocked) return@Thread
                // Give the refresh thread time to enter db.beginTransaction() after acquiring the gate.
                Thread.sleep(2L)
                while (!stop.get()) {
                    val t = System.nanoTime()
                    try {
                        probeDb.beginTransactionNonExclusive()
                        try {
                            // A real write acquires the SQLite write lock; rolled back immediately when uncontended.
                            probeDb.execSQL("INSERT INTO review_probe_lock(x) VALUES(1)")
                        } finally { probeDb.endTransaction() }
                        if (!CirqaSqliteWriteGate.lock.isLocked && first.get() >= 0L) break
                    } catch (_: SQLiteException) {
                        attempts.incrementAndGet()
                        if (first.get() < 0L) first.set(t)
                        last.set(System.nanoTime())
                    }
                    LockSupport.parkNanos(200_000L)
                }
            } catch (t: Throwable) { probeError.set(t) }
        }.apply { name = "review-tx-lock-probe"; start() }
        val start = System.nanoTime()
        var wallNs = 0L
        var refreshFailure: Throwable? = null
        try {
            refresh()
        } catch (t: Throwable) {
            refreshFailure = t
        } finally {
            wallNs = System.nanoTime() - start
            stop.set(true)
            probe.join(5_000L)
            try { probeDb.close() } catch (_: Exception) { }
        }
        refreshFailure?.let { throw it }
        probeError.get()?.let { throw AssertionError("transaction lock probe failed", it) }
        val lockNs = if (first.get() >= 0L && last.get() >= 0L) (last.get() - first.get()).coerceAtLeast(0L) else -1L
        println("REVIEW_1477_TXPROBE wallMs=${ms(wallNs)} sqliteWriteLockSpanMs=${ms(lockNs)} attempts=${attempts.get()}")
        return wallNs / 1_000_000.0 to lockNs / 1_000_000.0
    }

    private fun summarizeReaderSamples(label: String, samples: List<Pair<Long, Long>>) {
        val groups = LinkedHashMap<Long, LongArray>() // count -> [firstOffsetNs, lastOffsetNs, n]
        for ((offset, count) in samples) {
            val g = groups.getOrPut(count) { longArrayOf(offset, offset, 0L) }
            if (offset < g[0]) g[0] = offset
            if (offset > g[1]) g[1] = offset
            g[2]++
        }
        val chronological = samples.sortedBy { it.first }
        val first = chronological.firstOrNull()
        val last = chronological.lastOrNull()
        println("REVIEW_1477_READER $label samples=${samples.size} chronologicalFirst=${first?.let { "${it.second}@${ms(it.first)}ms" }} " +
            "chronologicalLast=${last?.let { "${it.second}@${ms(it.first)}ms" }} distinct=" +
            groups.entries.joinToString(",") { (count, g) -> "$count[first=${ms(g[0])}ms,last=${ms(g[1])}ms,n=${g[2]}]" })
    }

    @Test fun syntheticGateWaitHoldTransactionLockAndFullRebuildMeasurement() {
        val days = 365
        val changedCount = 6
        val base = ApplicationProvider.getApplicationContext<Context>()
        val context = isolated()
        WorkManager.getInstance(base).cancelUniqueWork(FitImportQueueWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
        WorkManager.getInstance(base).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
        try {
            populate(context, days)
            val fixtureBytes = dbBytes(context)
            val fixtureRows = CirqaDatabase(context).use { helper ->
                val d = helper.writableDatabase
                listOf("observations", "fit_observation_provenance", "fit_generation_observations")
                    .associateWith { table -> d.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getLong(0) } }
            }
            println("REVIEW_1477_FIXTURE days=$days changedSources=$changedCount dbBytes=${fixtureBytes.first} walBytes=${fixtureBytes.second} rows=$fixtureRows scope=synthetic_api35_no_hardware")

            val warmStarted = System.nanoTime()
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                UnifiedMeasurements(helper.writableDatabase).refresh()
            }
            val warmMs = (System.nanoTime() - warmStarted) / 1_000_000.0
            val baselineBand = CirqaDatabase(context).use { bandCount(it.writableDatabase) }
            val baselineDigest = CirqaDatabase(context).use { bandDigest(it.writableDatabase) }
            assertEquals((days * 2736).toLong(), baselineBand)
            println("REVIEW_1477_WARMUP warmMs=${"%.1f".format(java.util.Locale.ROOT, warmMs)} bandRows=$baselineBand")

            val legacySamples = measureLegacyScan(context, runs = 5)
            println("REVIEW_1477_LEGACY_SCAN n=${legacySamples.size} rawMs=[${fmtList(legacySamples)}] " +
                "p50Ms=${"%.3f".format(java.util.Locale.ROOT, p50(legacySamples))} maxMs=${"%.3f".format(java.util.Locale.ROOT, maxMs(legacySamples))}")

            activateNewGenerationsForBenchmark(context, days, changedCount, cycle = 0)
            val expectedAfterCycle0 = baselineBand + changedCount

            // (1) Incremental refresh with live writer + reader + non-intrusive gate-hold observer.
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
            assertEquals(expectedAfterCycle0, afterIncBand)
            val observed = incremental.readerSamples.map { it.second }.toSet()
            assertTrue("reader saw partial band projection: $observed (old=$baselineBand new=$expectedAfterCycle0)",
                observed.all { it == baselineBand || it == expectedAfterCycle0 })
            assertEquals(incremental.persisted, incremental.insertedEvents)
            assertEquals(0L, incremental.rejected)
            assertEquals(0L, incremental.failed)
            val incBytes = dbBytes(context)
            println("REVIEW_1477_INCREMENTAL_LIVE " +
                "wallMs=${"%.1f".format(java.util.Locale.ROOT, incremental.wallMs)} " +
                "bandRowsBefore=$baselineBand bandRowsAfter=$afterIncBand " +
                "offered=${incremental.offered} accepted=${incremental.accepted} rejected=${incremental.rejected} " +
                "persisted=${incremental.persisted} failed=${incremental.failed} insertedEvents=${incremental.insertedEvents} " +
                "duplicates=${incremental.accepted - incremental.persisted} busyRetries=0 " +
                "gateWaitN=${incremental.gateWaitsNs.size} gateWaitMs[p50=${"%.3f".format(java.util.Locale.ROOT, p50(incremental.gateWaitsNs))} " +
                "p95=${"%.3f".format(java.util.Locale.ROOT, p95(incremental.gateWaitsNs))} max=${"%.3f".format(java.util.Locale.ROOT, maxMs(incremental.gateWaitsNs))}] " +
                "gateWaitRawMs=[${fmtList(incremental.gateWaitsNs)}] " +
                "insertMs[p50=${"%.3f".format(java.util.Locale.ROOT, p50(incremental.insertNs))} p95=${"%.3f".format(java.util.Locale.ROOT, p95(incremental.insertNs))} " +
                "max=${"%.3f".format(java.util.Locale.ROOT, maxMs(incremental.insertNs))}] " +
                "gateHoldSamplesN=${incremental.gateLockIntervalsNs.size} gateHoldRawMs=[${fmtList(incremental.gateLockIntervalsNs)}] " +
                "maxQueueWaitMs=${incremental.maxQueueWaitMs} storeCallMaxMs=${incremental.maxStoreCallMs} " +
                "dbBytes=${incBytes.first} walBytes=${incBytes.second} pssKb=${pssKb()} scope=synthetic_api35_no_hardware")
            summarizeReaderSamples("incrementalLive", incremental.readerSamples)

            // (2) Second incremental cycle without live load: measure SQLite write-lock/transaction span.
            activateNewGenerationsForBenchmark(context, days, changedCount, cycle = 1)
            val expectedAfterCycle1 = expectedAfterCycle0 + changedCount
            val (txWallMs, txLockMs) = refreshWithWriteLockProbe(context) {
                CirqaDatabase(context).use { UnifiedMeasurements(it.writableDatabase).refresh() }
            }
            val (afterCycle1Band, afterCycle1Digest) = CirqaDatabase(context).use {
                bandCount(it.writableDatabase) to bandDigest(it.writableDatabase)
            }
            assertEquals(expectedAfterCycle1, afterCycle1Band)
            println("REVIEW_1477_INCREMENTAL_PROBE wallMs=${"%.1f".format(java.util.Locale.ROOT, txWallMs)} " +
                "transactionWriteLockMs=${"%.1f".format(java.util.Locale.ROOT, txLockMs)} bandRows=$afterCycle1Band")

            // (3) Full rebuild with live load: unchanged long single transaction measured separately.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
            }
            val bandDbB = CirqaDatabase(context)
            val fullReaderHelper = CirqaDatabase(context)
            val full = try {
                runWithLiveLoad(context,
                    reader = {
                        fullReaderHelper.readableDatabase.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='band'", null)
                            .use { it.moveToFirst(); it.getLong(0) }
                    }
                ) { UnifiedMeasurements(bandDbB.writableDatabase).refresh() }
            } finally { bandDbB.close(); fullReaderHelper.close() }
            val (afterFullBand, afterFullDigest) = CirqaDatabase(context).use {
                bandCount(it.writableDatabase) to bandDigest(it.writableDatabase)
            }
            assertEquals("full rebuild must reproduce incremental projection digest", afterCycle1Digest, afterFullDigest)
            assertEquals(expectedAfterCycle1, afterFullBand)
            assertEquals(full.persisted, full.insertedEvents)
            assertEquals(0L, full.rejected)
            assertEquals(0L, full.failed)
            val fullBytes = dbBytes(context)
            println("REVIEW_1477_FULL_REBUILD_LIVE " +
                "wallMs=${"%.1f".format(java.util.Locale.ROOT, full.wallMs)} " +
                "bandRows=$afterFullBand parityWithIncremental=true " +
                "offered=${full.offered} accepted=${full.accepted} rejected=${full.rejected} " +
                "persisted=${full.persisted} failed=${full.failed} insertedEvents=${full.insertedEvents} " +
                "duplicates=${full.accepted - full.persisted} busyRetries=0 " +
                "gateWaitN=${full.gateWaitsNs.size} gateWaitMs[p50=${"%.3f".format(java.util.Locale.ROOT, p50(full.gateWaitsNs))} " +
                "p95=${"%.3f".format(java.util.Locale.ROOT, p95(full.gateWaitsNs))} max=${"%.3f".format(java.util.Locale.ROOT, maxMs(full.gateWaitsNs))}] " +
                "gateWaitRawMs=[${fmtList(full.gateWaitsNs)}] " +
                "insertMs[p50=${"%.3f".format(java.util.Locale.ROOT, p50(full.insertNs))} p95=${"%.3f".format(java.util.Locale.ROOT, p95(full.insertNs))} " +
                "max=${"%.3f".format(java.util.Locale.ROOT, maxMs(full.insertNs))}] " +
                "gateHoldSamplesN=${full.gateLockIntervalsNs.size} gateHoldRawMs=[${fmtList(full.gateLockIntervalsNs)}] " +
                "maxQueueWaitMs=${full.maxQueueWaitMs} storeCallMaxMs=${full.storeCallMaxMs} " +
                "dbBytes=${fullBytes.first} walBytes=${fullBytes.second} pssKb=${pssKb()} scope=synthetic_api35_no_hardware")
            summarizeReaderSamples("fullRebuildLive", full.readerSamples)
            assertTrue("reader saw partial band projection during full rebuild: ${full.readerSamples.map { it.second }.toSet()}",
                full.readerSamples.map { it.second }.toSet().all { it == expectedAfterCycle1 })

            // (4) Full rebuild without live load: measure long single transaction span.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
            }
            val (fullProbeWall, fullProbeLock) = refreshWithWriteLockProbe(context) {
                CirqaDatabase(context).use { UnifiedMeasurements(it.writableDatabase).refresh() }
            }
            val finalBand = CirqaDatabase(context).use { bandCount(it.writableDatabase) }
            assertEquals(expectedAfterCycle1, finalBand)
            println("REVIEW_1477_FULL_REBUILD_PROBE wallMs=${"%.1f".format(java.util.Locale.ROOT, fullProbeWall)} " +
                "transactionWriteLockMs=${"%.1f".format(java.util.Locale.ROOT, fullProbeLock)} bandRows=$finalBand")

            // Parity oracle check after all measurements.
            val incrementalDigest = afterCycle1Digest
            val fullDigestAfterFinal = CirqaDatabase(context).use { bandDigest(it.writableDatabase) }
            assertEquals("incremental/full parity", incrementalDigest, fullDigestAfterFinal)
            assertTrue(baselineDigest != afterIncDigest)
        } finally {
            context.cleanup()
        }
    }
}
