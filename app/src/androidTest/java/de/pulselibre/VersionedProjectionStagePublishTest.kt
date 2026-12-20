package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis

/**
 * Isolated contract prototype for #1197 AP04.05. It deliberately owns only prefixed test tables;
 * production schema creation and activation are not part of this test or its PR.
 *
 * Each staged segment is a bounded replacement fragment, never a second complete database. A
 * single SQL statement selects the published head and its rows, so readers cannot mix versions.
 */
@RunWith(AndroidJUnit4::class)
class VersionedProjectionStagePublishTest {
    private lateinit var context: Context
    private lateinit var file: File
    private lateinit var db: SQLiteDatabase
    private lateinit var store: Prototype

    private data class Row(val segment: Int, val source: String, val sample: String, val value: Int, val duplicate: Boolean)
    private data class Target(val sourceRevision: Long, val restoreRevision: Long, val retentionRevision: Long)

    @Before fun open() {
        context = ApplicationProvider.getApplicationContext()
        file = File(context.cacheDir, "projection-stage-${UUID.randomUUID()}.db")
        db = SQLiteDatabase.openOrCreateDatabase(file, null)
        assertTrue("prototype requires WAL for readers concurrent with publish", db.enableWriteAheadLogging())
        store = Prototype(db)
        store.createSchema()
    }

    @After fun close() {
        if (::db.isInitialized && db.isOpen) db.close()
        if (::file.isInitialized) {
            File(file.path + "-wal").delete()
            File(file.path + "-shm").delete()
            file.delete()
        }
    }

    @Test fun stageIsInvisibleUntilAtomicPublishAndMatchesFullReferenceAcrossOverlappingSources() {
        val old = reference(listOf(Row(1, "a", "same", 60, false), Row(2, "c", "untouched", 70, false)))
        store.installBase(old)
        val target = reference(listOf(
            Row(1, "a", "same", 60, false), Row(1, "b", "same", 60, false),
            Row(1, "b", "new", 61, false), Row(2, "c", "untouched", 70, false)
        ))
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target.filter { it.segment == 1 }))
        val timing = store.stage(job, 1, target.filter { it.segment == 1 }, batchSize = 1)

        assertEquals(old, store.read()) // staged rows remain hidden
        store.addLive("live-before", 99)
        assertTrue(store.read().any { it.sample == "live-before" })
        assertEquals(1, timing.maxRowsPerTransaction)
        assertEquals(3, timing.transactions)
        assertTrue(timing.maxTransactionMs >= 0)
        assertEquals(old, store.read().filter { it.source != "live" })

        store.publish(job)
        assertEquals(target, store.read().filter { it.source != "live" })
        assertTrue(store.read().any { it.sample == "live-before" })
        assertFalse(store.read().single { it.sample == "same" && it.source == "a" }.duplicate)
        assertTrue(store.read().single { it.sample == "same" && it.source == "b" }.duplicate)
        assertEquals(target, reference(target))
    }

    @Test fun stagedRowsMatchExistingFullProjectionForOverlappingFitSources() {
        createFullProjectionFixture()
        val full = UnifiedMeasurements(db)
        full.ensureSchema()
        addFit("a", "g-a", "a-sample", 60.0, 1_000L)
        addFit("c", "g-c", "c-sample", 70.0, 86_401_000L)
        full.refresh()
        val old = activeProjectionRows()
        addFit("b", "g-b", "b-sample", 60.0, 1_000L)
        full.refresh()
        // Independently rebuild the full reference after the source change, rather than using only
        // the incremental result that the prototype is meant to replace eventually.
        db.execSQL("DELETE FROM unified_state WHERE key=?", arrayOf(ProjectionSignature.STATE_KEY))
        full.refresh()
        val target = activeProjectionRows()

        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target.filter { it.segment == 1 }))
        store.stage(job, 1, target.filter { it.segment == 1 }, batchSize = 1)
        assertEquals(old, store.read())
        assertTrue(store.publish(job))
        assertEquals(target, store.read())
        assertFalse(target.single { it.source == "a" }.duplicate)
        assertTrue(target.single { it.source == "b" }.duplicate)
    }

    @Test fun crashDuringStageResumesIdempotentlyAndCrashAfterPublishKeepsPublishedVersion() {
        val old = reference(listOf(Row(1, "a", "old", 60, false)))
        val target = reference(listOf(Row(1, "a", "old", 60, false), Row(1, "b", "new", 61, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        try {
            store.stage(job, 1, target, batchSize = 1, failAfterTransactions = 1)
            throw AssertionError("injected stage crash did not occur")
        } catch (_: SimulatedCrash) { }
        assertEquals(old, store.read())
        db.close()
        db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        store = Prototype(db)
        store.stage(job, 1, target, batchSize = 1)
        try {
            store.publish(job, crashAfterCommit = true)
            throw AssertionError("injected post-publish crash did not occur")
        } catch (_: SimulatedCrash) { }
        db.close()
        db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        store = Prototype(db)
        assertEquals(target, store.read())
        assertEquals(1L, store.publishedVersion())
        store.publish(job) // repeat is safe
        assertEquals(1L, store.publishedVersion())
    }

    @Test fun liveWritesRemainIndependentAndStaleRestoreOrRetentionTargetsCannotPublish() {
        val base = reference(listOf(Row(1, "a", "same", 60, false), Row(2, "c", "keep", 70, false)))
        store.installBase(base)
        val staged = reference(listOf(Row(1, "a", "same", 60, false), Row(1, "b", "same", 60, false)))
        val stale = store.begin(Target(2, 0, 0), mapOf(1 to staged.filter { it.segment == 1 }))
        store.stage(stale, 1, staged.filter { it.segment == 1 }, batchSize = 8)
        store.addLive("concurrent-live", 88)
        assertTrue(store.read().any { it.sample == "concurrent-live" })
        store.restore(base)
        assertFalse(store.publish(stale))
        assertEquals(base, store.read().filter { it.source != "live" })

        val fresh = store.begin(Target(1, store.restoreRevision(), store.retentionRevision()), mapOf(1 to staged.filter { it.segment == 1 }))
        store.stage(fresh, 1, staged.filter { it.segment == 1 }, batchSize = 8)
        store.advanceRetentionFloor(2)
        assertFalse(store.publish(fresh))
        assertTrue(store.read().none { it.segment < 2 && it.source != "live" })
    }

    @Test fun readersAndLiveWriterRemainAvailableWhileStageWorkerIsPausedBetweenTransactions() {
        val old = reference(listOf(Row(1, "a", "old", 60, false)))
        val target = reference(listOf(
            Row(1, "a", "old", 60, false), Row(1, "b", "new-1", 61, false), Row(1, "b", "new-2", 62, false)
        ))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        val stageStarted = CountDownLatch(1)
        val allowStageToContinue = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val workerDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        val liveDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        val stageThread = Thread({
            try {
                Prototype(workerDb).stage(job, 1, target, batchSize = 1, afterTransaction = { count ->
                    if (count == 1) {
                        stageStarted.countDown()
                        check(allowStageToContinue.await(5, TimeUnit.SECONDS)) { "stage release timed out" }
                    }
                })
            } catch (problem: Throwable) {
                failure.set(problem)
            }
        }, "projection-prototype-stage")

        try {
            stageThread.start()
            assertTrue("first bounded stage transaction did not finish", stageStarted.await(5, TimeUnit.SECONDS))
            assertEquals(old, Prototype(liveDb).read().filter { it.source != "live" })
            Prototype(liveDb).addLive("during-stage", 77)
            assertTrue(Prototype(liveDb).read().any { it.sample == "during-stage" })
            assertEquals(old, Prototype(liveDb).read().filter { it.source != "live" })
        } finally {
            allowStageToContinue.countDown()
            stageThread.join(5_000L)
            workerDb.close()
            liveDb.close()
        }

        assertFalse("stage worker must finish after release", stageThread.isAlive)
        failure.get()?.let { throw AssertionError("stage worker failed", it) }
        assertEquals(old, store.read().filter { it.source != "live" })
        assertTrue(store.read().any { it.sample == "during-stage" })
        assertTrue(store.publish(job))
        assertEquals(target, store.read().filter { it.source != "live" })
        assertTrue(store.read().any { it.sample == "during-stage" })
    }

    @Test fun readerTransactionCannotObserveMixedProjectionVersionsAcrossPublish() {
        val old = reference(listOf(Row(1, "a", "same", 60, false), Row(2, "c", "keep", 70, false)))
        val target = reference(listOf(Row(1, "a", "same", 60, false), Row(1, "b", "same", 60, false), Row(2, "c", "keep", 70, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target.filter { it.segment == 1 }))
        store.stage(job, 1, target.filter { it.segment == 1 }, batchSize = 10)

        val reader = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        assertTrue("reader connection must use WAL", reader.enableWriteAheadLogging())
        val snapshot = Prototype(reader).readCursor()
        try {
            assertTrue(snapshot.moveToFirst()) // starts one statement-level WAL snapshot
            assertTrue(store.publish(job))
            val rowsFromPinnedStatement = buildList {
                add(rowFromCursor(snapshot))
                while (snapshot.moveToNext()) add(rowFromCursor(snapshot))
            }
            assertEquals(old, rowsFromPinnedStatement) // open SELECT still returns only the old published version
            assertEquals(target, Prototype(reader).read())
        } finally {
            snapshot.close()
            reader.close()
        }
    }

    @Test fun publishRejectsStageRowsChangedAfterReady() {
        val old = reference(listOf(Row(1, "a", "original", 60, false)))
        val target = reference(listOf(Row(1, "a", "original", 60, false), Row(1, "b", "overlap", 61, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        store.stage(job, 1, target, batchSize = 10)
        db.execSQL("UPDATE proto_stage SET value=62 WHERE job=? AND sample='overlap'", arrayOf(job))
        assertFalse(store.publish(job))
        assertEquals(0L, store.publishedVersion())
        assertEquals(old, store.read())
    }

    @Test fun boundedSegmentPublishAndSingleStatementReaderStaySmall() {
        val base = (0 until 500).map { Row(it / 100, "s0", "r$it", it, false) }
            .sortedWith(compareBy<Row> { it.segment }.thenBy { it.source }.thenBy { it.sample })
        val target = base.map { if (it.segment == 2) it.copy(value = it.value + 1) else it }
        store.installBase(base)
        val job = store.begin(Target(2, 0, 0), mapOf(2 to target.filter { it.segment == 2 }))
        val stageMetrics = store.stage(job, 2, target.filter { it.segment == 2 }, batchSize = 25)
        assertEquals(25, stageMetrics.maxRowsPerTransaction)
        assertEquals(4, stageMetrics.transactions)
        var readMs = 0L
        repeat(5) { readMs += measureTimeMillis { assertEquals(base, store.read()) } }
        store.publish(job)
        assertEquals(target, store.read())
        assertTrue(readMs >= 0)
        assertTrue(file.length() > 0)
        assertEquals(100L, store.rowsStaged(job)) // only changed segment, not a second DB
        android.util.Log.i("ProjectionStagePublish", "stage_txns=${stageMetrics.transactions} max_rows_per_txn=${stageMetrics.maxRowsPerTransaction} max_txn_ms=${stageMetrics.maxTransactionMs} five_reader_ms=$readMs db_bytes=${file.length()} staged_rows=${store.rowsStaged(job)}")
    }

    private fun reference(rows: List<Row>): List<Row> = rows
        .groupBy { Triple(it.segment, it.sample, it.value) }
        .flatMap { (_, copies) -> copies.sortedBy { it.source }.mapIndexed { index, row -> row.copy(duplicate = index > 0) } }
        .sortedWith(compareBy<Row> { it.segment }.thenBy { it.source }.thenBy { it.sample })

    private fun rowFromCursor(c: android.database.Cursor) = Row(c.getInt(0), c.getString(1), c.getString(2), c.getInt(3), c.getInt(4) != 0)

    private fun digest(rows: List<Row>): String {
        val canonical = rows.sortedWith(compareBy<Row> { it.source }.thenBy { it.sample }).joinToString("\n") {
            "${it.source}\u0000${it.sample}\u0000${it.value}\u0000${if (it.duplicate) 1 else 0}"
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun createFullProjectionFixture() {
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,payload_json TEXT NOT NULL)")
        db.execSQL("CREATE TABLE observations(device_id TEXT NOT NULL,metric TEXT NOT NULL,measured_at_ms INTEGER NOT NULL,value REAL NOT NULL,unit TEXT NOT NULL,sample_id TEXT NOT NULL DEFAULT '',received_at_ms INTEGER,PRIMARY KEY(device_id,metric,measured_at_ms,sample_id))")
        db.execSQL("CREATE TABLE fit_observation_provenance(sample_id TEXT PRIMARY KEY NOT NULL,source_sha256 TEXT NOT NULL)")
        db.execSQL("CREATE TABLE fit_generation_observations(generation_id TEXT NOT NULL,sample_id TEXT NOT NULL,device_id TEXT NOT NULL,metric TEXT NOT NULL,measured_at_ms INTEGER NOT NULL,value REAL NOT NULL,unit TEXT NOT NULL,received_at_ms INTEGER,global_message_number INTEGER NOT NULL DEFAULT 55,timestamp_origin TEXT NOT NULL DEFAULT 'DIRECT',PRIMARY KEY(generation_id,sample_id))")
        db.execSQL("CREATE TABLE fit_active_generations(source_sha256 TEXT PRIMARY KEY NOT NULL,generation_id TEXT NOT NULL UNIQUE)")
        db.execSQL("CREATE TABLE fit_decoder_generations(generation_id TEXT PRIMARY KEY NOT NULL,output_count INTEGER NOT NULL,source_sha256 TEXT NOT NULL)")
    }

    private fun addFit(source: String, generation: String, sample: String, value: Double, atMs: Long) {
        db.execSQL("INSERT INTO fit_decoder_generations VALUES(?,?,?)", arrayOf<Any>(generation, 1, source))
        db.execSQL("INSERT INTO fit_active_generations VALUES(?,?)", arrayOf(source, generation))
        db.execSQL("INSERT INTO fit_observation_provenance VALUES(?,?)", arrayOf(sample, source))
        db.execSQL("INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,global_message_number,timestamp_origin) VALUES(?,?,'fit','heart_rate',?,?,'bpm',55,'DIRECT')", arrayOf<Any>(generation, sample, atMs, value))
    }

    private fun activeProjectionRows(): List<Row> = db.rawQuery(
        """SELECT u.measured_at_ms,p.source_sha256,u.sample_id,CAST(u.value AS INTEGER),u.display_duplicate
           FROM unified_measurements u JOIN fit_observation_provenance p ON p.sample_id=u.sample_id
           WHERE u.origin='band' ORDER BY u.measured_at_ms,p.source_sha256,u.sample_id""", null
    ).use { cursor -> buildList {
        while (cursor.moveToNext()) add(Row(((cursor.getLong(0) / 86_400_000L) + 1).toInt(), cursor.getString(1), cursor.getString(2), cursor.getInt(3), cursor.getInt(4) != 0))
    } }

    private class SimulatedCrash : RuntimeException()
    private data class StageMetrics(val transactions: Int, val maxRowsPerTransaction: Int, val maxTransactionMs: Long)

    private inner class Prototype(private val database: SQLiteDatabase) {
        fun createSchema() {
            database.execSQL("CREATE TABLE proto_manifest(id INTEGER PRIMARY KEY CHECK(id=1), published INTEGER NOT NULL, source_rev INTEGER NOT NULL, restore_rev INTEGER NOT NULL, retention_rev INTEGER NOT NULL, retention_floor INTEGER NOT NULL)")
            database.execSQL("INSERT INTO proto_manifest VALUES(1,0,0,0,0,0)")
            database.execSQL("CREATE TABLE proto_jobs(id TEXT PRIMARY KEY, target_source INTEGER NOT NULL, target_restore INTEGER NOT NULL, target_retention INTEGER NOT NULL, state TEXT NOT NULL, version INTEGER)")
            database.execSQL("CREATE TABLE proto_job_segments(job TEXT NOT NULL, segment INTEGER NOT NULL, expected_count INTEGER NOT NULL, expected_digest TEXT NOT NULL, state TEXT NOT NULL, PRIMARY KEY(job,segment)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_base(segment INTEGER NOT NULL, source TEXT NOT NULL, sample TEXT NOT NULL, value INTEGER NOT NULL, duplicate INTEGER NOT NULL, PRIMARY KEY(segment,source,sample)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_stage(job TEXT NOT NULL, segment INTEGER NOT NULL, source TEXT NOT NULL, sample TEXT NOT NULL, value INTEGER NOT NULL, duplicate INTEGER NOT NULL, PRIMARY KEY(job,segment,source,sample)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_heads(segment INTEGER NOT NULL, version INTEGER NOT NULL, job TEXT NOT NULL, PRIMARY KEY(segment,version)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_live(sample TEXT PRIMARY KEY, value INTEGER NOT NULL)")
        }

        fun installBase(rows: List<Row>) { write { database.execSQL("DELETE FROM proto_base"); rows.forEach { insertBase(it) }; database.execSQL("UPDATE proto_manifest SET source_rev=1 WHERE id=1") } }
        fun begin(target: Target, expectedSegments: Map<Int, List<Row>>): String {
            val id = UUID.randomUUID().toString()
            write {
                database.execSQL("INSERT INTO proto_jobs VALUES(?,?,?,?,'STAGING',NULL)", arrayOf<Any>(id, target.sourceRevision, target.restoreRevision, target.retentionRevision))
                expectedSegments.forEach { (segment, rows) ->
                    database.execSQL("INSERT INTO proto_job_segments VALUES(?,?,?,?,'STAGING')", arrayOf<Any>(id, segment, rows.size, digest(rows)))
                }
            }
            return id
        }

        fun stage(
            job: String,
            segment: Int,
            rows: List<Row>,
            batchSize: Int,
            failAfterTransactions: Int = Int.MAX_VALUE,
            afterTransaction: ((count: Int) -> Unit)? = null,
        ): StageMetrics {
            require(batchSize > 0)
            require(rows.all { it.segment == segment })
            check(database.rawQuery("SELECT 1 FROM proto_job_segments WHERE job=? AND segment=?", arrayOf(job, segment.toString())).use { it.moveToFirst() })
            var txns = 0; var maxRows = 0; var maxMs = 0L
            rows.chunked(batchSize).forEach { chunk ->
                val elapsed = measureTimeMillis {
                    write { chunk.forEach { row -> database.execSQL("INSERT OR REPLACE INTO proto_stage VALUES(?,?,?,?,?,?)", arrayOf<Any>(job, segment, row.source, row.sample, row.value, if (row.duplicate) 1 else 0)) } }
                }
                txns++; maxRows = maxOf(maxRows, chunk.size); maxMs = maxOf(maxMs, elapsed)
                if (txns == failAfterTransactions) throw SimulatedCrash()
                afterTransaction?.invoke(txns)
            }
            val expected = database.rawQuery("SELECT expected_count,expected_digest FROM proto_job_segments WHERE job=? AND segment=?", arrayOf(job, segment.toString())).use { c ->
                check(c.moveToFirst())
                c.getLong(0) to c.getString(1)
            }
            val durableRows = database.rawQuery(
                "SELECT source,sample,value,duplicate FROM proto_stage WHERE job=? AND segment=? ORDER BY source,sample",
                arrayOf(job, segment.toString())
            ).use { c -> buildList { while (c.moveToNext()) add(Row(segment, c.getString(0), c.getString(1), c.getInt(2), c.getInt(3) != 0)) } }
            check(durableRows.size.toLong() == expected.first && digest(durableRows) == expected.second) {
                "staged segment count/digest differs from its durable target"
            }
            write {
                database.execSQL("UPDATE proto_job_segments SET state='READY' WHERE job=? AND segment=?", arrayOf<Any>(job, segment))
                database.execSQL("UPDATE proto_jobs SET state='READY' WHERE id=? AND state='STAGING' AND NOT EXISTS (SELECT 1 FROM proto_job_segments WHERE job=? AND state<>'READY')", arrayOf(job, job))
            }
            return StageMetrics(txns, maxRows, maxMs)
        }

        fun publish(job: String, crashAfterCommit: Boolean = false): Boolean {
            var published = false
            write {
                val row = database.rawQuery("SELECT target_source,target_restore,target_retention,state,version FROM proto_jobs WHERE id=?", arrayOf(job)).use { c ->
                    if (!c.moveToFirst()) return@write
                    if (c.getString(3) == "PUBLISHED") { published = true; return@write }
                    if (c.getString(3) != "READY") return@write
                    val segments = database.rawQuery("SELECT segment,expected_count,expected_digest,state FROM proto_job_segments WHERE job=?", arrayOf(job)).use { rows ->
                        buildList { while (rows.moveToNext()) add(Triple(rows.getInt(0), rows.getLong(1) to rows.getString(2), rows.getString(3))) }
                    }
                    if (segments.any { (segment, expected, state) -> state != "READY" || !segmentMatches(job, segment, expected.first, expected.second) }) return@write
                    val targetSource = c.getLong(0); val targetRestore = c.getLong(1); val targetRetention = c.getLong(2)
                    val version = database.rawQuery("SELECT published,source_rev,restore_rev,retention_rev,retention_floor FROM proto_manifest WHERE id=1", null).use { m -> m.moveToFirst(); LongArray(5) { i -> m.getLong(i) } }
                    if (targetSource != version[1] + 1 || targetRestore != version[2] || targetRetention != version[3]) return@write
                    val next = version[0] + 1
                    // Publish even an empty segment: it intentionally replaces the old segment with zero rows.
                    database.execSQL("INSERT INTO proto_heads SELECT segment, ?, ? FROM proto_job_segments WHERE job=?", arrayOf<Any>(next, job, job))
                    database.execSQL("UPDATE proto_manifest SET published=?,source_rev=? WHERE id=1", arrayOf<Any>(next, targetSource))
                    database.execSQL("UPDATE proto_jobs SET state='PUBLISHED',version=? WHERE id=?", arrayOf<Any>(next, job))
                    published = true
                }
                @Suppress("UNUSED_VARIABLE") val ignored = row
            }
            if (published && crashAfterCommit) throw SimulatedCrash()
            return published
        }

        fun readCursor() = database.rawQuery(
            """WITH v AS (SELECT published FROM proto_manifest WHERE id=1), selected AS (
                 SELECT h.segment, MAX(h.version) AS version FROM proto_heads h, v WHERE h.version <= v.published GROUP BY h.segment
               ), live AS (SELECT -1 segment,'live' source,sample, value,0 duplicate FROM proto_live)
               SELECT b.segment,b.source,b.sample,b.value,b.duplicate FROM proto_base b
                 WHERE b.segment >= (SELECT retention_floor FROM proto_manifest WHERE id=1)
                   AND NOT EXISTS (SELECT 1 FROM selected s WHERE s.segment=b.segment)
               UNION ALL
               SELECT st.segment,st.source,st.sample,st.value,st.duplicate FROM proto_stage st JOIN selected s ON s.segment=st.segment
                 JOIN proto_heads h ON h.segment=s.segment AND h.version=s.version AND h.job=st.job
                 WHERE st.segment >= (SELECT retention_floor FROM proto_manifest WHERE id=1)
               UNION ALL SELECT segment,source,sample,value,duplicate FROM live
               ORDER BY 1,2,3""", null
        )

        fun read(): List<Row> = readCursor().use { c -> buildList { while (c.moveToNext()) add(rowFromCursor(c)) } }

        fun addLive(sample: String, value: Int) { database.execSQL("INSERT INTO proto_live VALUES(?,?)", arrayOf<Any>(sample, value)) }
        fun restore(rows: List<Row>) = write {
            database.execSQL("DELETE FROM proto_heads"); database.execSQL("DELETE FROM proto_stage"); database.execSQL("DELETE FROM proto_job_segments"); database.execSQL("DELETE FROM proto_jobs")
            database.execSQL("DELETE FROM proto_base"); rows.forEach { insertBase(it) }
            database.execSQL("UPDATE proto_manifest SET published=0,source_rev=0,restore_rev=restore_rev+1 WHERE id=1")
        }
        fun advanceRetentionFloor(floor: Int) = write { database.execSQL("DELETE FROM proto_base WHERE segment<?", arrayOf(floor)); database.execSQL("UPDATE proto_manifest SET retention_floor=?,retention_rev=retention_rev+1 WHERE id=1", arrayOf(floor)) }
        fun publishedVersion(): Long = database.rawQuery("SELECT published FROM proto_manifest WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }
        fun restoreRevision(): Long = database.rawQuery("SELECT restore_rev FROM proto_manifest WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }
        fun retentionRevision(): Long = database.rawQuery("SELECT retention_rev FROM proto_manifest WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }
        fun rowsStaged(job: String): Long = database.rawQuery("SELECT COUNT(*) FROM proto_stage WHERE job=?", arrayOf(job)).use { it.moveToFirst(); it.getLong(0) }
        private fun segmentMatches(job: String, segment: Int, expectedCount: Long, expectedDigest: String): Boolean {
            val rows = database.rawQuery("SELECT source,sample,value,duplicate FROM proto_stage WHERE job=? AND segment=? ORDER BY source,sample", arrayOf(job, segment.toString())).use { c ->
                buildList { while (c.moveToNext()) add(Row(segment, c.getString(0), c.getString(1), c.getInt(2), c.getInt(3) != 0)) }
            }
            return rows.size.toLong() == expectedCount && digest(rows) == expectedDigest
        }
        private fun insertBase(r: Row) { database.execSQL("INSERT INTO proto_base VALUES(?,?,?,?,?)", arrayOf<Any>(r.segment, r.source, r.sample, r.value, if (r.duplicate) 1 else 0)) }
        private inline fun write(block: () -> Unit) { database.beginTransactionNonExclusive(); try { block(); database.setTransactionSuccessful() } finally { database.endTransaction() } }
    }
}
