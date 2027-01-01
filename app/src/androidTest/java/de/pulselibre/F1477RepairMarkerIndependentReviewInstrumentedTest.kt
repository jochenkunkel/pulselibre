package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Review-only checks for F1477-1 repair_v1 marker/signature transaction boundaries and restart. */
@RunWith(AndroidJUnit4::class)
class F1477RepairMarkerIndependentReviewInstrumentedTest {
    private lateinit var db: SQLiteDatabase
    private val t0 = 1_795_000_000_000L
    private fun sha(ch: Char) = ch.toString().repeat(64)

    @Before fun open() {
        db = SQLiteDatabase.create(null)
        db.execSQL("PRAGMA foreign_keys=ON")
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, payload_json TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE observations(device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
            value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER,
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))""")
        db.execSQL("""CREATE TABLE fit_observation_provenance(sample_id TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL,
            metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL, source_sha256 TEXT NOT NULL, record_ordinal INTEGER NOT NULL,
            global_message_number INTEGER NOT NULL, field_number INTEGER NOT NULL, quality TEXT NOT NULL, decoder_version TEXT NOT NULL,
            FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE)""")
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
    }

    @After fun close() = db.close()

    private fun addSource(source: String, gen: String, sample: String, at: Long, value: Double) {
        db.execSQL("INSERT OR IGNORE INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version, output_digest, output_count, completed_at_ms) VALUES(?,?,?,?,?,0,0)",
            arrayOf(gen, source, "r", "r", gen))
        db.execSQL("INSERT INTO fit_active_generations(source_sha256, generation_id) VALUES(?,?)", arrayOf(source, gen))
        db.execSQL("""INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,record_ordinal,global_message_number,field_number,quality,timestamp_origin)
            VALUES(?,?,'fit','heart_rate',?,?,'bpm',0,55,27,'PROFILE_VALID','DIRECT')""", arrayOf<Any?>(gen, sample, at, value))
        db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('fit','heart_rate',?,?,'bpm',?)", arrayOf<Any?>(at, value, sample))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version) VALUES(?, 'fit','heart_rate',?,?,0,55,27,'PROFILE_VALID','r')", arrayOf<Any?>(sample, at, source))
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?", arrayOf(gen, gen))
    }

    private fun addRow(gen: String, source: String, sample: String, at: Long, value: Double) {
        db.execSQL("""INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,record_ordinal,global_message_number,field_number,quality,timestamp_origin)
            VALUES(?,?,'fit','heart_rate',?,?,'bpm',1,55,27,'PROFILE_VALID','DIRECT')""", arrayOf<Any?>(gen, sample, at, value))
        db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('fit','heart_rate',?,?,'bpm',?)", arrayOf<Any?>(at, value, sample))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version) VALUES(?, 'fit','heart_rate',?,? ,0,55,27,'PROFILE_VALID','r')", arrayOf<Any?>(sample, at, source))
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?", arrayOf(gen, gen))
    }

    private fun snapshot(): List<String> = db.rawQuery(
        """SELECT origin,device_id,metric,measured_at_ms,value,unit,sample_id,display_duplicate
           FROM unified_measurements ORDER BY origin,metric,measured_at_ms,sample_id""", null
    ).use { c -> buildList { while (c.moveToNext()) add((0 until 8).joinToString("|") { c.getString(it) }) } }

    private fun stateValue(key: String): String? = db.rawQuery("SELECT value FROM unified_state WHERE key=?", arrayOf(key))
        .use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun deleteAsRetention(gen: String, sample: String) {
        db.execSQL("DELETE FROM observations WHERE device_id='fit' AND sample_id=?", arrayOf(sample))
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id=? AND sample_id=?", arrayOf(gen, sample))
        db.execSQL("UPDATE fit_decoder_generations SET output_count=(SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id=?) WHERE generation_id=?", arrayOf(gen, gen))
    }

    @Test fun repairMarkerAndSignatureWrittenOnlyAfterCompleteRebuildAndSurviveRollbackCancelRestart() {
        val a = sha('a'); val b = sha('b'); val gA = sha('1'); val gB = sha('2')
        addSource(a, gA, "a1", t0 + 1000, 60.0)
        addRow(gA, a, "a2", t0 + 5000, 62.0)
        addSource(b, gB, "b1", t0 + 1000, 60.0)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(1, snapshot().single { it.contains("|b1|") }.split('|').last().toInt())
        val initialSignature = stateValue("historical_signature_v2")!!

        // Create old-buggy DB state: current signature already advanced, stale winner row leaked, repair marker absent.
        val oldStale = snapshot()
        deleteAsRetention(gA, "a1")
        unified.refresh() // new code repairs to get the current active signature
        val repairedSignature = stateValue("historical_signature_v2")!!
        db.execSQL("DELETE FROM unified_state WHERE key='projection_repair_v1'")
        db.execSQL("DELETE FROM unified_measurements WHERE origin='band'")
        db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id,received_at_ms,fit_message,display_duplicate)
            VALUES('band','fit','heart_rate',?,60.0,'bpm','a1',NULL,55,0)""", arrayOf<Any?>(t0 + 1000))
        db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id,received_at_ms,fit_message,display_duplicate)
            VALUES('band','fit','heart_rate',?,60.0,'bpm','b1',NULL,55,1)""", arrayOf<Any?>(t0 + 1000))
        val stale = snapshot()
        assertTrue(stale != oldStale)
        assertEquals(repairedSignature, stateValue("historical_signature_v2"))
        assertEquals(null, stateValue("projection_repair_v1"))

        // 1) Error during rebuild: trigger aborts inserting the rebuilt b1 row. Projection, signature and marker roll back.
        db.execSQL("CREATE TRIGGER fail_repair BEFORE INSERT ON unified_measurements WHEN NEW.sample_id='b1' BEGIN SELECT RAISE(ABORT,'repair failure'); END")
        assertThrows(android.database.sqlite.SQLiteException::class.java) { UnifiedMeasurements(db).refresh() }
        assertEquals(stale, snapshot())
        assertEquals(repairedSignature, stateValue("historical_signature_v2"))
        assertEquals("marker must not exist after failed rebuild", null, stateValue("projection_repair_v1"))
        db.execSQL("DROP TRIGGER fail_repair")

        // 2) Cancellation during rebuild: old projection/signature/marker unchanged.
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        db.setCustomScalarFunction("cancel_repair") { value ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            value
        }
        db.execSQL("CREATE TRIGGER pause_repair BEFORE DELETE ON unified_measurements WHEN OLD.sample_id='a1' BEGIN SELECT cancel_repair(OLD.sample_id); END")
        val executor = Executors.newSingleThreadExecutor()
        val signal = android.os.CancellationSignal()
        try {
            val result = executor.submit<Boolean> {
                try { UnifiedMeasurements(db, signal).refresh(); false }
                catch (_: android.os.OperationCanceledException) { true }
            }
            assertTrue("rebuild must enter delete phase", entered.await(5, TimeUnit.SECONDS))
            signal.cancel(); release.countDown()
            assertTrue("cancellation must propagate", result.get(5, TimeUnit.SECONDS))
            assertEquals(stale, snapshot())
            assertEquals(repairedSignature, stateValue("historical_signature_v2"))
            assertEquals("marker must not exist after cancelled rebuild", null, stateValue("projection_repair_v1"))
        } finally {
            release.countDown(); executor.shutdownNow()
        }
        db.execSQL("DROP TRIGGER pause_repair")

        // 3) Restart/new helper instance succeeds once: stale row gone, duplicate winner flag rebuilt, marker+signature committed.
        UnifiedMeasurements(db).refresh()
        assertTrue("stale row removed", snapshot().none { it.contains("|a1|") })
        assertEquals("b1 becomes sole winner with duplicate=0", 0, snapshot().single { it.contains("|b1|") }.split('|').last().toInt())
        assertEquals("1", stateValue("projection_repair_v1"))
        assertEquals(repairedSignature, stateValue("historical_signature_v2"))
        val stable = snapshot()
        UnifiedMeasurements(db).refresh()
        assertEquals("repeated refresh must be a no-op", stable, snapshot())
        assertEquals("1", stateValue("projection_repair_v1"))
        assertEquals(repairedSignature, stateValue("historical_signature_v2"))

        // 4) invalidateHistorical clears marker+signature; next refresh rebuilds and re-establishes both.
        UnifiedMeasurements.invalidateHistorical(db)
        assertEquals(null, stateValue("projection_repair_v1"))
        assertEquals(null, stateValue("historical_signature_v2"))
        UnifiedMeasurements(db).refresh()
        assertEquals(stable, snapshot())
        assertEquals("1", stateValue("projection_repair_v1"))
        assertEquals(repairedSignature, stateValue("historical_signature_v2"))
        assertTrue(initialSignature != repairedSignature)
        println("REVIEW_F1477_MARKER staleRowsBefore=${stale.size} stableRows=${stable.size} marker=1 signatureStable=true")
    }
}
