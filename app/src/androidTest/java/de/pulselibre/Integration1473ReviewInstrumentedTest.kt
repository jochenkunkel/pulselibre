package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Review-only probe: merged #1451 write diagnostics must keep UNIFIED_REFRESH on every unified refresh gate path. */
@RunWith(AndroidJUnit4::class)
class Integration1473ReviewInstrumentedTest {
    private lateinit var db: SQLiteDatabase
    private val t0 = 1_795_000_000_000L
    private fun sha(ch: Char) = ch.toString().repeat(64)

    @Before fun open() {
        db = SQLiteDatabase.create(null)
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, payload_json TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE observations(device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
            value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER,
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))""")
        db.execSQL("""CREATE TABLE fit_observation_provenance(sample_id TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL,
            metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL, source_sha256 TEXT NOT NULL, record_ordinal INTEGER NOT NULL,
            global_message_number INTEGER NOT NULL, field_number INTEGER NOT NULL, quality TEXT NOT NULL,
            decoder_version TEXT NOT NULL)""")
        db.execSQL("CREATE INDEX fit_provenance_by_source ON fit_observation_provenance(source_sha256, record_ordinal)")
        db.execSQL("""CREATE TABLE fit_decoder_generations(generation_id TEXT PRIMARY KEY NOT NULL, source_sha256 TEXT NOT NULL,
            decoder_version TEXT NOT NULL, profile_version TEXT NOT NULL, output_digest TEXT NOT NULL, output_count INTEGER NOT NULL,
            decoded_field_count INTEGER NOT NULL DEFAULT 0, completed_at_ms INTEGER NOT NULL,
            UNIQUE(source_sha256, decoder_version, profile_version))""")
        db.execSQL("""CREATE TABLE fit_generation_observations(generation_id TEXT NOT NULL, sample_id TEXT NOT NULL,
            device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
            unit TEXT NOT NULL, received_at_ms INTEGER, record_ordinal INTEGER NOT NULL, global_message_number INTEGER NOT NULL,
            field_number INTEGER NOT NULL, quality TEXT NOT NULL, timestamp_origin TEXT NOT NULL,
            PRIMARY KEY(generation_id, sample_id))""")
        db.execSQL("CREATE INDEX fit_generation_observations_by_time ON fit_generation_observations(measured_at_ms)")
        db.execSQL("CREATE TABLE fit_active_generations(source_sha256 TEXT PRIMARY KEY NOT NULL, generation_id TEXT NOT NULL UNIQUE)")
        db.setCustomScalarFunction("review_owner") { _: String ->
            CirqaSqliteWriteGate.activeOwner()?.name ?: "NONE"
        }
    }

    @After fun close() = db.close()

    private fun createOwnerTriggers() {
        db.execSQL("DROP TABLE IF EXISTS owner_log")
        db.execSQL("CREATE TABLE owner_log(op TEXT NOT NULL, owner TEXT NOT NULL)")
        db.execSQL("CREATE TRIGGER log_u_del AFTER DELETE ON unified_measurements BEGIN INSERT INTO owner_log(op,owner) VALUES('u_delete_'||OLD.origin, review_owner(OLD.sample_id)); END")
        db.execSQL("CREATE TRIGGER log_u_ins AFTER INSERT ON unified_measurements BEGIN INSERT INTO owner_log(op,owner) VALUES('u_insert_'||NEW.origin, review_owner(NEW.sample_id)); END")
        db.execSQL("CREATE TRIGGER log_u_upd AFTER UPDATE OF display_duplicate ON unified_measurements BEGIN INSERT INTO owner_log(op,owner) VALUES('u_update_'||NEW.origin, review_owner(NEW.sample_id)); END")
        db.execSQL("CREATE TRIGGER log_state_ins AFTER INSERT ON unified_state BEGIN INSERT INTO owner_log(op,owner) VALUES('state_insert_'||NEW.key, review_owner(NEW.key)); END")
        db.execSQL("CREATE TRIGGER log_state_upd AFTER UPDATE ON unified_state BEGIN INSERT INTO owner_log(op,owner) VALUES('state_update_'||NEW.key, review_owner(NEW.key)); END")
    }

    private fun logRows(): List<Pair<String, String>> = db.rawQuery("SELECT op, owner FROM owner_log ORDER BY rowid", null)
        .use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }

    private fun clearLog() = db.execSQL("DELETE FROM owner_log")

    private fun addGeneration(source: String, gen: String, sample: String, at: Long, value: Double, decoder: String = "r", profile: String = "r") {
        db.execSQL("INSERT OR IGNORE INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version, output_digest, output_count, completed_at_ms) VALUES(?,?,?,?,?,0,0)",
            arrayOf(gen, source, decoder, profile, gen))
        db.execSQL("""INSERT OR IGNORE INTO fit_generation_observations(generation_id, sample_id, device_id, metric, measured_at_ms,
            value, unit, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
            VALUES(?, ?, 'fit', 'heart_rate', ?, ?, 'bpm', 0, 55, 27, 'PROFILE_VALID', 'DIRECT')""",
            arrayOf<Any?>(gen, sample, at, value))
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?",
            arrayOf(gen, gen))
    }

    private fun liveEvent(bpm: Int, atMs: Long): String =
        """{"schema":1,"type":"reading","service":6,"received_at_utc":"${java.time.Instant.ofEpochMilli(atMs)}","bpm":$bpm}"""

    private fun assertAllUnified(ops: List<Pair<String, String>>, expectedPrefix: String) {
        println("REVIEW_INTEGRATION owners=$ops")
        assertTrue("expected $expectedPrefix rows, got $ops", ops.any { it.first.startsWith(expectedPrefix) })
        assertEquals("all logged gate operations must be UNIFIED_REFRESH: $ops",
            ops.map { it.second }.toSet(), setOf("UNIFIED_REFRESH"))
    }

    @Test fun liveBatchAndResetDeleteKeepUnifiedRefreshOwner() {
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)", arrayOf(liveEvent(70, t0 + 1000)))
        createOwnerTriggers()
        unified.refresh()
        val batchOps = logRows()
        assertAllUnified(batchOps, "u_insert_live")
        assertTrue(batchOps.any { it.first.startsWith("state_") })

        // Trigger the reset path (cursor row gone / events replaced): live DELETE is now under the gate and labeled.
        clearLog()
        db.execSQL("DELETE FROM events")
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)", arrayOf(liveEvent(71, t0 + 2000)))
        unified.refresh()
        val resetOps = logRows()
        assertAllUnified(resetOps, "u_delete_live")
        assertTrue("live insert after reset also logged: $resetOps", resetOps.any { it.first == "u_insert_live" })
    }

    @Test fun incrementalAndFullHistoricalRefreshKeepUnifiedRefreshOwner() {
        val a = sha('a')
        db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('fit','heart_rate',?,60,'bpm','s1')", arrayOf<Any?>(t0 + 1000))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version) VALUES('s1','fit','heart_rate',?,? ,0,55,27,'PROFILE_VALID','r')", arrayOf<Any?>(t0 + 1000, a))
        addGeneration(a, sha('1'), "s1", t0 + 1000, 60.0)
        db.execSQL("INSERT INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)", arrayOf(a, sha('1')))
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        unified.refresh()
        createOwnerTriggers()

        // Incremental: second generation replaces source a and adds a duplicate-relevant row.
        addGeneration(a, sha('2'), "s2", t0 + 2000, 62.0, decoder = "r2", profile = "r2")
        db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('fit','heart_rate',?,62,'bpm','s2')", arrayOf<Any?>(t0 + 2000))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version) VALUES('s2','fit','heart_rate',?,? ,0,55,27,'PROFILE_VALID','r')", arrayOf<Any?>(t0 + 2000, a))
        db.execSQL("UPDATE fit_active_generations SET generation_id=? WHERE source_sha256=?", arrayOf(sha('2'), a))
        unified.refresh()
        val incrementalOps = logRows()
        assertAllUnified(incrementalOps, "u_delete_band")
        assertTrue("incremental must also insert and update: $incrementalOps", incrementalOps.any { it.first == "u_insert_band" })
        assertTrue("incremental must update duplicate flags: $incrementalOps", incrementalOps.any { it.first == "u_update_band" })

        // Full rebuild path: entire historical projection deleted/reinserted in one transaction, still UNIFIED_REFRESH.
        clearLog()
        db.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
        unified.refresh()
        val fullOps = logRows()
        assertAllUnified(fullOps, "u_delete_band")
        assertTrue("full rebuild must insert band rows: $fullOps", fullOps.any { it.first == "u_insert_band" })
        assertTrue("full rebuild must also remove/reinsert import rows: $fullOps", fullOps.any { it.first == "u_delete_import" })
    }
}
