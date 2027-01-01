package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** One table for live, imported and band data: incremental, idempotent, origins stay apart. */
@RunWith(AndroidJUnit4::class)
class UnifiedMeasurementsTest {
    private lateinit var db: SQLiteDatabase
    private val day = 86_400_000L
    private val t0 = 1_795_000_000_000L - 1_795_000_000_000L % day // midnight UTC of some day

    private data class ProjectionRow(
        val origin: String,
        val device: String,
        val metric: String,
        val measuredAtMs: Long,
        val value: Double,
        val unit: String,
        val sampleId: String,
        val receivedAtMs: Long?,
        val fitMessage: Int?,
        val duplicate: Int,
    )

    private fun projectionRows(): List<ProjectionRow> = db.rawQuery(
        """SELECT origin,device_id,metric,measured_at_ms,value,unit,sample_id,received_at_ms,fit_message,display_duplicate
           FROM unified_measurements ORDER BY origin,device_id,metric,measured_at_ms,sample_id""", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ProjectionRow(
                cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3),
                cursor.getDouble(4), cursor.getString(5), cursor.getString(6),
                if (cursor.isNull(7)) null else cursor.getLong(7),
                if (cursor.isNull(8)) null else cursor.getInt(8), cursor.getInt(9)
            ))
        }
    }

    @Before fun open() {
        db = SQLiteDatabase.create(null)
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, payload_json TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE observations(device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
            value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER,
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))""")
        db.execSQL("CREATE TABLE fit_observation_provenance(sample_id TEXT PRIMARY KEY NOT NULL, source_sha256 TEXT NOT NULL, measured_at_ms INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("""CREATE TABLE fit_generation_observations(generation_id TEXT NOT NULL, sample_id TEXT NOT NULL,
            device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL, value REAL NOT NULL,
            unit TEXT NOT NULL, received_at_ms INTEGER, global_message_number INTEGER NOT NULL DEFAULT 55,
            timestamp_origin TEXT NOT NULL DEFAULT 'DIRECT', PRIMARY KEY(generation_id, sample_id))""")
        db.execSQL("CREATE TABLE fit_active_generations(source_sha256 TEXT PRIMARY KEY NOT NULL, generation_id TEXT NOT NULL UNIQUE)")
        db.execSQL("CREATE TABLE fit_decoder_generations(generation_id TEXT PRIMARY KEY NOT NULL, output_count INTEGER NOT NULL, source_sha256 TEXT NOT NULL)")
    }

    @After fun close() = db.close()

    private fun live(bpm: Int, ms: Long) = db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)",
        arrayOf("""{"schema":1,"type":"reading","service":6,"received_at_utc":"${java.time.Instant.ofEpochMilli(ms)}","bpm":$bpm}"""))

    private fun band(id: String, value: Double, ms: Long, generation: String = "g1", message: Int = 55,
                     origin: String = "DIRECT", device: String = "fit", unit: String = "bpm") {
        val source = "s" + generation.drop(1)
        db.execSQL("INSERT OR IGNORE INTO fit_decoder_generations VALUES(?, 0, ?)", arrayOf(generation, source))
        // One active generation per source file; the file of generation gN is "sN".
        db.execSQL("INSERT OR IGNORE INTO fit_active_generations VALUES(?, ?)", arrayOf("s" + generation.drop(1), generation))
        db.execSQL("""INSERT INTO fit_generation_observations(generation_id, sample_id, device_id, metric, measured_at_ms, value,
            unit, received_at_ms, global_message_number, timestamp_origin) VALUES(?, ?, ?, 'heart_rate', ?, ?, ?, NULL, ?, ?)""",
            arrayOf<Any>(generation, id, device, ms, value, unit, message, origin))
        db.execSQL("UPDATE fit_decoder_generations SET output_count = (SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id = ?) WHERE generation_id = ?",
            arrayOf(generation, generation))
        db.execSQL("INSERT OR REPLACE INTO fit_observation_provenance(sample_id, source_sha256, measured_at_ms) VALUES(?, ?, ?)", arrayOf<Any?>(id, source, ms))
    }

    @Test fun chartSeriesCountsOnlyValidCatalogRowsOfTheWindow() {
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        fun row(origin: String, metric: String, at: Long, value: Double, id: String, duplicate: Int = 0) = db.execSQL(
            """INSERT INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id, display_duplicate)
               VALUES(?, 'd', ?, ?, ?, 'u', ?, ?)""", arrayOf<Any>(origin, metric, at, value, id, duplicate))
        row("live", "bpm", t0 + 1_000, 70.0, "a")
        row("band", "heart_rate", t0 + 2_000, 72.0, "b")            // second alias of the same chart
        row("band", "spo2_percent", t0 + 3_000, 97.0, "c")
        row("live", "stress", t0 + 4_000, 40.0, "d")
        row("live", "bpm", t0 + 5_000, 300.0, "invalid")             // above the valid range
        row("band", "bpm", t0 + 6_000, 80.0, "dup", duplicate = 1)   // counted in another file
        row("live", "steps", t0 + 7_000, 5_000.0, "foreign")         // not a chart metric
        row("live", "bpm", t0 + day + 1_000, 75.0, "later")          // outside the window
        val series = unified.historyChartSeries(t0, t0 + day - 1, HistoryResolution.FIFTEEN_MINUTES)
        assertEquals(2, series.getValue("heart_rate").count)
        assertEquals(1, series.getValue("spo2").count)
        assertEquals(1, series.getValue("stress").count)
        assertEquals(4, series.values.sumOf { it.count })
    }

    @Test fun dailySummaryReportsTimestampOriginFromTheActiveGenerationOnly() {
        band("direct", 60.0, t0 + 1_000, origin = "DIRECT")
        band("ts16", 61.0, t0 + 2_000, origin = "RECONSTRUCTED_TS16")
        band("compressed", 62.0, t0 + 3_000, origin = "RECONSTRUCTED_COMPRESSED")
        band("unknown", 63.0, t0 + 4_000, origin = "UNKNOWN")
        // An inactive generation must not contaminate the visible provenance counts.
        db.execSQL("INSERT INTO fit_decoder_generations VALUES('inactive', 1, 'inactive-source')")
        db.execSQL("INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,timestamp_origin) VALUES('inactive','inactive-row','fit','heart_rate',?,99,'bpm','RECONSTRUCTED_COMPRESSED')", arrayOf<Any>(t0 + 5_000))

        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val row = unified.dailySummary(t0, t0 + day, 0).single { it.origin == MeasurementOrigin.BAND }
        assertEquals(4, row.count)
        assertEquals(FitTimestampOriginCounts(direct = 1, reconstructedTs16 = 1,
            reconstructedCompressed = 1, unknown = 1), row.timestampOrigins)
    }

    @Test fun sameMeasurementInTwoFilesCountsOnceButStaysExported() {
        // R1 (FIT, 25.11.2026): same device, metric, valid time, unit and value in two different files.
        band("a1", 60.0, t0 + 1000, "g1"); band("b1", 60.0, t0 + 1000, "g2")
        // Not duplicates: other value, other unit, other device, unknown time base, or twice inside one file.
        band("a2", 61.0, t0 + 2000, "g1"); band("b2", 62.0, t0 + 2000, "g2")
        band("a3", 63.0, t0 + 3000, "g1"); band("b3", 63.0, t0 + 3000, "g2", unit = "count")
        band("a4", 64.0, t0 + 4000, "g1"); band("b4", 64.0, t0 + 4000, "g2", device = "other")
        band("a5", 65.0, t0 + 5000, "g1", origin = "UNKNOWN"); band("b5", 65.0, t0 + 5000, "g2", origin = "UNKNOWN")
        band("a6", 66.0, t0 + 6000, "g1"); band("a7", 66.0, t0 + 6000, "g1")
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val shown = unified.points(MeasurementOrigin.BAND, "heart_rate", t0, t0 + day)
        assertEquals(11, shown.size)
        assertEquals(1, shown.count { it.measuredAtMs == t0 + 1000 })
        assertEquals(1, unified.bandDuplicateCount("heart_rate", t0, t0 + day))
        assertEquals(11, unified.bandKindCounts("heart_rate", t0, t0 + day)[BandRecordKind.MONITORING])
        assertEquals(10, unified.dailySummary(t0, t0 + day, 0).single { it.unit == "bpm" }.count)
        // The export keeps every original row, the duplicate included.
        assertEquals(12, unified.records(t0, t0 + day).size)
    }

    @Test fun combinedBandSummaryCountsMatchSeparateQueriesAtHalfOpenBoundaries() {
        band("start", 60.0, t0, message = 55)
        band("activity", 70.0, t0 + 1_000, message = 20)
        band("unknown", 80.0, t0 + 2_000, message = 999)
        band("duplicate", 81.0, t0 + 3_000, message = 20)
        band("end", 90.0, t0 + day, message = 55)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        db.execSQL(
            """INSERT INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id, fit_message)
               VALUES('band', 'legacy', 'heart_rate', ?, 75.0, 'bpm', 'legacy-null-message', NULL)""",
            arrayOf(t0 + 2_500)
        )
        db.execSQL("UPDATE unified_measurements SET display_duplicate = 1 WHERE sample_id = 'duplicate'")

        val separate = unified.bandKindCounts("heart_rate", t0, t0 + day) to
            unified.bandDuplicateCount("heart_rate", t0, t0 + day)
        val combined = unified.bandSummaryCounts("heart_rate", t0, t0 + day)
        assertEquals(mapOf(
            BandRecordKind.MONITORING to 1,
            BandRecordKind.ACTIVITY to 1,
            BandRecordKind.OTHER to 2
        ) to 1, combined)
        assertEquals(separate, combined)
    }

    @Test fun completeProjectionMatchesIndependentGoldenRows() {
        live(70, t0 + 1_000)
        db.execSQL("INSERT INTO observations VALUES('legacy-device','steps',?,12,'steps','legacy',NULL)",
            arrayOf<Any>(t0 + 20_000))
        db.execSQL("INSERT INTO observations VALUES('fit','heart_rate',?,60,'bpm','paired',NULL)",
            arrayOf<Any>(t0 + 25_000))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id, source_sha256, measured_at_ms) VALUES('paired','s1',?)", arrayOf<Any?>(t0 + 25_000))

        band("shared-a", 60.0, t0 + 30_000, "g1")
        band("shared-b", 60.0, t0 + 30_000, "g2")
        band("unknown-a", 65.0, t0 + 40_000, "g1", origin = "UNKNOWN")
        band("unknown-b", 65.0, t0 + 40_000, "g2", origin = "UNKNOWN")
        band("different-value", 61.0, t0 + 30_000, "g1")
        db.execSQL("INSERT INTO fit_decoder_generations VALUES('inactive', 1, 'inactive-source')")
        db.execSQL("""INSERT INTO fit_generation_observations(
            generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,global_message_number,timestamp_origin)
            VALUES('inactive','not-active','fit','heart_rate',?,88,'bpm',55,'DIRECT')""", arrayOf<Any>(t0 + 60_000))

        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val actual = db.rawQuery(
            """SELECT origin,device_id,metric,measured_at_ms,value,unit,sample_id,received_at_ms,fit_message,display_duplicate
               FROM unified_measurements ORDER BY origin,device_id,metric,measured_at_ms,sample_id""", null
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ProjectionRow(
                    cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3),
                    cursor.getDouble(4), cursor.getString(5), cursor.getString(6),
                    if (cursor.isNull(7)) null else cursor.getLong(7),
                    if (cursor.isNull(8)) null else cursor.getInt(8), cursor.getInt(9)
                ))
            }
        }
        val expected = listOf(
            ProjectionRow("band", "fit", "heart_rate", t0 + 30_000, 61.0, "bpm", "different-value", null, 55, 0),
            ProjectionRow("band", "fit", "heart_rate", t0 + 30_000, 60.0, "bpm", "shared-a", null, 55, 0),
            ProjectionRow("band", "fit", "heart_rate", t0 + 30_000, 60.0, "bpm", "shared-b", null, 55, 1),
            ProjectionRow("band", "fit", "heart_rate", t0 + 40_000, 65.0, "bpm", "unknown-a", null, 55, 0),
            ProjectionRow("band", "fit", "heart_rate", t0 + 40_000, 65.0, "bpm", "unknown-b", null, 55, 0),
            ProjectionRow("import", "legacy-device", "steps", t0 + 20_000, 12.0, "steps", "legacy", null, null, 0),
            ProjectionRow("live", "CIRQA", "bpm", t0 + 1_000, 70.0, "bpm", "event-1-bpm", t0 + 1_000, null, 0),
        )
        assertEquals(expected, actual)
    }

    @Test fun restoredEventsWithNewIdsDoNotDoubleTheLiveRows() {
        // S10 26.11.2026: after a restore the Verlauf showed every live value twice. Events are AUTOINCREMENT, so the
        // re-inserted rows got ids above the old cursor and the "MAX(id) < cursor" check never fired.
        live(70, t0 + 1000); live(71, t0 + 2000)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        db.execSQL("DELETE FROM events")
        live(70, t0 + 1000); live(71, t0 + 2000); live(72, t0 + 3000) // restored plus one new reading
        unified.refresh()
        assertEquals(listOf(70.0, 71.0, 72.0), unified.points(MeasurementOrigin.LIVE, "bpm", t0, t0 + day).map { it.value })
    }

    @Test fun layoutFourGainsSeriesIndexInPlaceWithoutRebuildingRows() {
        live(70, t0 + 1000)
        band("b1", 64.0, t0 + 2000)
        UnifiedMeasurements(db).refresh()
        // Simulate a layout-4 table: same rows, no series index, old marker; plus a marker row a rebuild would drop.
        db.execSQL("DROP INDEX unified_measurements_by_series")
        db.execSQL("UPDATE unified_state SET value = '4' WHERE key = 'schema'")
        db.execSQL("INSERT INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id) VALUES('import', 'x', 'bpm', ?, 71, 'bpm', 'kept')",
            arrayOf<Any>(t0 + 3000))
        val before = db.rawQuery("SELECT origin, metric, measured_at_ms, value, sample_id FROM unified_measurements ORDER BY 1, 2, 3, 5", null)
            .use { c -> buildList { while (c.moveToNext()) add((0..4).joinToString("|") { c.getString(it) }) } }
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        val after = db.rawQuery("SELECT origin, metric, measured_at_ms, value, sample_id FROM unified_measurements ORDER BY 1, 2, 3, 5", null)
            .use { c -> buildList { while (c.moveToNext()) add((0..4).joinToString("|") { c.getString(it) }) } }
        assertEquals(before, after)
        assertEquals("5", db.rawQuery("SELECT value FROM unified_state WHERE key = 'schema'", null).use { it.moveToFirst(); it.getString(0) })
        val plan = db.rawQuery("""EXPLAIN QUERY PLAN SELECT MAX(measured_at_ms) FROM unified_measurements
            WHERE origin = 'band' AND metric = 'heart_rate' AND measured_at_ms <= 1""", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString() }
        assertTrue(plan, plan.contains("unified_measurements_by_series"))
        assertEquals(t0 + 2000, unified.latest(MeasurementOrigin.BAND, "heart_rate", Long.MAX_VALUE / 4))
        assertEquals(1, unified.historyMetricCount("heart_rate", MeasurementOrigin.BAND, t0, t0 + day))
    }

    @Test fun layoutThreeIsRebuiltOnceToDropStaleRows() {
        live(70, t0 + 1000)
        UnifiedMeasurements(db).refresh()
        // A stale live row from an earlier restore, and the old layout marker.
        db.execSQL("INSERT INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id) VALUES('live', 'CIRQA', 'bpm', ?, 70, 'bpm', 'stale')",
            arrayOf<Any>(t0 + 1000))
        db.execSQL("UPDATE unified_state SET value = '3' WHERE key = 'schema'")
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(listOf(70.0), unified.points(MeasurementOrigin.LIVE, "bpm", t0, t0 + day).map { it.value })
    }

    @Test fun normalHistoryAndActivityStayDistinguishable() {
        band("m1", 60.0, t0 + 1000, message = 55); band("m2", 61.0, t0 + 2000, message = 55)
        band("a1", 140.0, t0 + 3000, message = 20); band("x1", 70.0, t0 + 4000, message = 999)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val kinds = unified.bandKindCounts("heart_rate", t0, t0 + day)
        assertEquals(2, kinds[BandRecordKind.MONITORING]); assertEquals(1, kinds[BandRecordKind.ACTIVITY])
        assertEquals(1, kinds[BandRecordKind.OTHER])
        // An activity alone is no normal history: nothing of it may be counted as monitoring.
        assertEquals(mapOf(BandRecordKind.ACTIVITY to 1), unified.bandKindCounts("heart_rate", t0 + 2500, t0 + 3500))
    }

    @Test fun activatingSameSizeReplacementGenerationRefreshesBandProjection() {
        val source = "s1"
        band("old-sample", 60.0, t0 + 1000, generation = "g1")
        // A second immutable decoder output has the same row count but different content.
        db.execSQL("UPDATE fit_decoder_generations SET output_count=1 WHERE generation_id='g1'")
        db.execSQL("INSERT OR IGNORE INTO fit_decoder_generations VALUES('g2', 0, 's1')")
        db.execSQL("UPDATE fit_decoder_generations SET output_count=1 WHERE generation_id='g2'")
        db.execSQL("""INSERT INTO fit_generation_observations(generation_id, sample_id, device_id, metric,
            measured_at_ms, value, unit, received_at_ms, global_message_number, timestamp_origin)
            VALUES('g2', 'new-sample', 'fit', 'heart_rate', ?, 75.0, 'bpm', NULL, 55, 'DIRECT')""",
            arrayOf<Any>(t0 + 1000))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id, source_sha256, measured_at_ms) VALUES('new-sample','s1',?)", arrayOf<Any?>(t0 + 1000))
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(listOf(60.0), unified.points(
            MeasurementOrigin.BAND, "heart_rate", t0, t0 + day
        ).map { it.value })

        db.execSQL("UPDATE fit_active_generations SET generation_id='g2' WHERE source_sha256=?", arrayOf(source))
        unified.refresh()
        assertEquals(listOf(75.0), unified.points(
            MeasurementOrigin.BAND, "heart_rate", t0, t0 + day
        ).map { it.value })
    }

    @Test fun changedActiveGenerationReprojectsOnlyItsRowsAndMatchesFullReference() {
        band("old-source-row", 60.0, t0 + 1_000, "g1")
        band("other-source-row", 60.0, t0 + 1_000, "g2")
        band("unrelated-row", 75.0, t0 + day + 1_000, "g3")
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(1, projectionRows().single { it.sampleId == "other-source-row" }.duplicate)

        db.execSQL("CREATE TABLE projection_delete_audit(sample_id TEXT NOT NULL)")
        db.execSQL("CREATE TRIGGER count_projection_deletes AFTER DELETE ON unified_measurements WHEN OLD.origin='band' BEGIN INSERT INTO projection_delete_audit VALUES(OLD.sample_id); END")
        db.execSQL("INSERT OR IGNORE INTO fit_decoder_generations VALUES('g4', 1, 's1')")
        db.execSQL("INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,global_message_number,timestamp_origin) VALUES('g4','new-source-row','fit','heart_rate',?,70,'bpm',55,'DIRECT')", arrayOf<Any>(t0 + 1_000))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id, source_sha256, measured_at_ms) VALUES('new-source-row','s1',?)", arrayOf<Any?>(t0 + 1_000))
        db.execSQL("UPDATE fit_active_generations SET generation_id='g4' WHERE source_sha256='s1'")
        unified.refresh()

        assertEquals(listOf("old-source-row"), db.rawQuery("SELECT sample_id FROM projection_delete_audit", null).use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }
        })
        val incremental = projectionRows()
        assertTrue(incremental.none { it.sampleId == "old-source-row" })
        assertEquals(0, incremental.single { it.sampleId == "other-source-row" }.duplicate)
        assertTrue(incremental.any { it.sampleId == "unrelated-row" })

        // The global implementation remains the independent recovery oracle for the same database contents.
        db.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
        unified.refresh()
        assertEquals(incremental, projectionRows())
    }

    @Test fun activeGenerationRowRemovalUpdatesProjectionAndDuplicateWinner() {
        band("retired-row", 60.0, t0 + 1_000, "g1")
        band("surviving-row", 62.0, t0 + 2_000, "g1")
        band("other-source-row", 60.0, t0 + 1_000, "g2")
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(1, projectionRows().single { it.sampleId == "other-source-row" }.duplicate)

        // Models policy retention editing an otherwise immutable active generation in place.
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id='g1' AND sample_id='retired-row'")
        db.execSQL("UPDATE fit_decoder_generations SET output_count=1 WHERE generation_id='g1'")
        unified.refresh()
        val rows = projectionRows()
        assertTrue(rows.none { it.sampleId == "retired-row" })
        assertEquals(0, rows.single { it.sampleId == "other-source-row" }.duplicate)
        assertTrue(rows.any { it.sampleId == "surviving-row" })
    }

    @Test fun missingActiveGenerationFailsClosedWithoutAdvancingProjectionSignature() {
        band("surviving-row", 62.0, t0 + 2_000, "g1")
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val signature = db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null).use {
            assertTrue(it.moveToFirst()); it.getString(0)
        }

        db.execSQL("DELETE FROM fit_decoder_generations WHERE generation_id='g1'")
        var failed = false
        try { unified.refresh() } catch (_: IllegalStateException) { failed = true }

        assertTrue("an active generation without its decoder record must not look like an empty projection", failed)
        assertEquals(signature, db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null).use {
            assertTrue(it.moveToFirst()); it.getString(0)
        })
        assertEquals(listOf(62.0), unified.points(MeasurementOrigin.BAND, "heart_rate", t0, t0 + day).map { it.value })
    }

    @Test fun versionOneTableIsUpgradedInPlaceWithoutReReadingLiveEvents() {
        // A copy from before `fit_message`, with its live cursor already at the newest event.
        live(80, t0 + 500)
        db.execSQL("""CREATE TABLE unified_measurements(origin TEXT NOT NULL, device_id TEXT NOT NULL, metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL, value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '',
            received_at_ms INTEGER, PRIMARY KEY(origin, device_id, metric, measured_at_ms, sample_id)) WITHOUT ROWID""")
        db.execSQL("INSERT INTO unified_measurements VALUES('live', 'CIRQA', 'bpm', ?, 77, 'bpm', 'kept', NULL)", arrayOf<Any>(t0 + 10))
        db.execSQL("INSERT INTO unified_measurements VALUES('band', 'fit', 'heart_rate', ?, 99, 'bpm', 'stale', NULL)", arrayOf<Any>(t0 + 20))
        db.execSQL("CREATE TABLE unified_state(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        db.execSQL("INSERT INTO unified_state VALUES('live_event_id', '1')")
        db.execSQL("INSERT INTO unified_state VALUES('historical_signature', 'old')")
        band("m1", 60.0, t0 + 1000, message = 55)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        // Live rows stay as they were (no full re-read of all events); event 1 is not parsed again.
        assertEquals(listOf(77.0), unified.points(MeasurementOrigin.LIVE, "bpm", t0, t0 + day).map { it.value })
        // Band rows are rebuilt with their kind; the stale band row is gone.
        assertEquals(listOf(60.0), unified.points(MeasurementOrigin.BAND, "heart_rate", t0, t0 + day).map { it.value })
        assertEquals(mapOf(BandRecordKind.MONITORING to 1), unified.bandKindCounts("heart_rate", t0, t0 + day))
    }

    @Test fun tableOfBuild2171IsRebuiltOnceCompletely() {
        // Build 2171 created the new layout but no schema marker, and could lose live rows: rebuild once.
        live(80, t0 + 1000); live(81, t0 + 2000)
        UnifiedMeasurements(db).ensureSchema()
        db.execSQL("DELETE FROM unified_state")                       // as left by 2171: no schema marker
        db.execSQL("INSERT INTO unified_state VALUES('live_event_id', '2')")   // cursor claims all events are done
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(listOf(80.0, 81.0), unified.points(MeasurementOrigin.LIVE, "bpm", t0, t0 + day).map { it.value })
        // Afterwards the marker exists and nothing is rebuilt again.
        live(82, t0 + 3000)
        unified.refresh()
        assertEquals(3, unified.points(MeasurementOrigin.LIVE, "bpm", t0, t0 + day).size)
    }

    @Test fun parallelRefreshesFromSeveralThreadsLoseNothing() {
        for (i in 0 until 3000) live(60 + i % 40, t0 + i * 1000L)
        val path = java.io.File.createTempFile("unified", ".db").apply { delete() }
        val file = SQLiteDatabase.openOrCreateDatabase(path, null)
        try {
            // Same schema in a real file so several connections can work on it at once.
            for (sql in listOf("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, payload_json TEXT NOT NULL)",
                    "CREATE TABLE observations(device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL, value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER, PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))",
                    "CREATE TABLE fit_observation_provenance(sample_id TEXT PRIMARY KEY NOT NULL, source_sha256 TEXT NOT NULL, measured_at_ms INTEGER NOT NULL DEFAULT 0)",
                    "CREATE TABLE fit_generation_observations(generation_id TEXT NOT NULL, sample_id TEXT NOT NULL, device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL, value REAL NOT NULL, unit TEXT NOT NULL, received_at_ms INTEGER, global_message_number INTEGER NOT NULL DEFAULT 55, timestamp_origin TEXT NOT NULL DEFAULT 'DIRECT', PRIMARY KEY(generation_id, sample_id))",
                    "CREATE TABLE fit_active_generations(source_sha256 TEXT PRIMARY KEY NOT NULL, generation_id TEXT NOT NULL UNIQUE)",
                    "CREATE TABLE fit_decoder_generations(generation_id TEXT PRIMARY KEY NOT NULL, output_count INTEGER NOT NULL, source_sha256 TEXT NOT NULL)")) file.execSQL(sql)
        } finally { file.close() }
        val copy = SQLiteDatabase.openOrCreateDatabase(path, null)
        copy.beginTransaction()
        try {
            db.rawQuery("SELECT kind, payload_json FROM events ORDER BY id", null).use { c ->
                while (c.moveToNext()) copy.execSQL("INSERT INTO events(kind, payload_json) VALUES(?, ?)", arrayOf(c.getString(0), c.getString(1)))
            }
            copy.setTransactionSuccessful()
        } finally { copy.endTransaction(); copy.close() }
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val threads = (1..4).map {
            Thread {
                try { SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { UnifiedMeasurements(it).refresh() } }
                catch (t: Throwable) { errors.add(t) }
            }
        }
        threads.forEach { it.start() }; threads.forEach { it.join(60_000) }
        assertTrue(errors.toString(), errors.isEmpty())
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            assertEquals(3000, UnifiedMeasurements(it).points(MeasurementOrigin.LIVE, "bpm", t0, t0 + day).size)
        }
        SQLiteDatabase.deleteDatabase(path)
    }

    @Test fun liveBandAndImportSitInOneTableWithSeparateOrigins() {
        live(80, t0 + 1000); live(90, t0 + 2000)
        band("s1", 60.0, t0 + 3000); band("s2", 100.0, t0 + 4000)
        db.execSQL("INSERT INTO observations VALUES('old', 'steps', ?, 5, 'steps', 'a', NULL)", arrayOf<Any>(t0 + 5000))
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val rows = unified.dailySummary(t0, t0 + day, 0)
        assertEquals(setOf(MeasurementOrigin.LIVE, MeasurementOrigin.BAND, MeasurementOrigin.IMPORT), rows.map { it.origin }.toSet())
        val liveRow = rows.single { it.origin == MeasurementOrigin.LIVE }
        assertEquals(2, liveRow.count); assertEquals(80.0, liveRow.minimum, 0.0); assertEquals(85.0, liveRow.mean, 0.0)
        val bandRow = rows.single { it.origin == MeasurementOrigin.BAND }
        assertEquals("heart_rate", bandRow.metric); assertEquals(100.0, bandRow.maximum, 0.0)
    }

    @Test fun refreshIsIdempotentAndIncremental() {
        live(80, t0 + 1000)
        val unified = UnifiedMeasurements(db)
        unified.refresh(); unified.refresh()
        assertEquals(1, unified.dailySummary(t0, t0 + day, 0).single().count)
        live(82, t0 + 2000)
        unified.refresh()
        assertEquals(2, unified.dailySummary(t0, t0 + day, 0).single().count)
    }

    @Test fun replacedEventsRebuildTheLiveOrigin() {
        live(80, t0 + 1000); live(81, t0 + 2000)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        db.execSQL("DELETE FROM events"); db.execSQL("DELETE FROM sqlite_sequence WHERE name = 'events'")
        live(70, t0 + 3000)
        unified.refresh()
        val row = unified.dailySummary(t0, t0 + day, 0).single()
        assertEquals(1, row.count); assertEquals(70.0, row.minimum, 0.0)
    }

    @Test fun changedBandGenerationReplacesItsRows() {
        band("s1", 60.0, t0 + 1000)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        db.execSQL("DELETE FROM fit_generation_observations"); db.execSQL("DELETE FROM fit_active_generations")
        band("n1", 70.0, t0 + 2000, "g2"); band("n2", 72.0, t0 + 3000, "g2")
        unified.refresh()
        val row = unified.dailySummary(t0, t0 + day, 0).single()
        assertEquals(2, row.count); assertEquals(70.0, row.minimum, 0.0)
    }

    @Test fun daysFollowTheGivenOffsetAndNewestComesFirst() {
        live(80, t0 + day - 1000) // 23:59:59 UTC
        live(81, t0 + 2 * day + 1000)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val rows = unified.dailySummary(t0, t0 + 3 * day, 3_600_000L)
        assertTrue(rows[0].dayIndex > rows[1].dayIndex)
        assertEquals(t0 / day + 1, rows[1].dayIndex) // +1 h pushes 23:59:59 UTC to the next local day
    }

    @Test fun dailySummariesAndRestingPulseUseActualLocalDayAcrossDst() {
        val zone = java.time.ZoneId.of("America/New_York")
        val times = listOf(
            java.time.Instant.parse("2026-03-08T04:30:00Z").toEpochMilli(), // Mar 7, 23:30 EST
            java.time.Instant.parse("2026-03-08T05:30:00Z").toEpochMilli(), // Mar 8, 00:30 EST
            java.time.Instant.parse("2026-03-09T03:30:00Z").toEpochMilli()  // Mar 8, 23:30 EDT
        )
        val start = java.time.Instant.parse("2026-03-08T04:00:00Z").toEpochMilli()
        val end = java.time.Instant.parse("2026-03-09T04:00:00Z").toEpochMilli()
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        times.forEachIndexed { index, at ->
            db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id)
                VALUES('live','phone','bpm',?, ?, 'bpm', ?)""", arrayOf<Any>(at, 70 + index, "b$index"))
            db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id)
                VALUES('live','phone','resting_bpm',?, ?, 'bpm', ?)""", arrayOf<Any>(at, 60 + index, "r$index"))
        }

        val pulse = unified.dailySummary(start, end, zone).filter { it.metric == "bpm" }.associateBy { it.dayIndex }
        assertEquals(setOf(java.time.LocalDate.of(2026, 3, 7).toEpochDay(), java.time.LocalDate.of(2026, 3, 8).toEpochDay()), pulse.keys)
        assertEquals(1, pulse.getValue(java.time.LocalDate.of(2026, 3, 7).toEpochDay()).count)
        assertEquals(2, pulse.getValue(java.time.LocalDate.of(2026, 3, 8).toEpochDay()).count)

        val candidates = unified.restingPulseCandidates(start, end, zone)
        assertEquals(2, candidates.size)
        assertEquals(2, RestingPulseDaily.pick(candidates, zone).picks.size)
    }

    @Test fun localDayGroupingKeepsRepeatedFallBackHourOnTheSameDay() {
        val zone = java.time.ZoneId.of("America/New_York")
        val times = listOf(
            "2026-11-01T03:30:00Z", // Oct 31, 23:30 EDT
            "2026-11-01T04:30:00Z", // Nov 1, 00:30 EDT
            "2026-11-01T05:30:00Z", // Nov 1, 01:30 EDT
            "2026-11-01T06:30:00Z", // Nov 1, 01:30 EST (repeated wall time)
            "2026-11-02T04:30:00Z"  // Nov 1, 23:30 EST
        ).map { java.time.Instant.parse(it).toEpochMilli() }
        val start = java.time.Instant.parse("2026-11-01T03:00:00Z").toEpochMilli()
        val end = java.time.Instant.parse("2026-11-02T05:00:00Z").toEpochMilli()
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        times.forEachIndexed { index, at ->
            db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id)
                VALUES('live','phone','bpm',?, ?, 'bpm', ?)""", arrayOf<Any>(at, 70 + index, "fall-b$index"))
            db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id)
                VALUES('live','phone','resting_bpm',?, ?, 'bpm', ?)""", arrayOf<Any>(at, 60 + index, "fall-r$index"))
        }

        val days = unified.dailySummary(start, end, zone).filter { it.metric == "bpm" }.associateBy { it.dayIndex }
        assertEquals(2, days.size)
        assertEquals(1, days.getValue(java.time.LocalDate.of(2026, 10, 31).toEpochDay()).count)
        assertEquals(4, days.getValue(java.time.LocalDate.of(2026, 11, 1).toEpochDay()).count)
        val candidates = unified.restingPulseCandidates(start, end, zone)
        assertEquals(2, RestingPulseDaily.pick(candidates, zone).picks.size)
    }

    @Test fun historyReadersUseStartInclusiveEndExclusiveWindows() {
        val start = t0
        val end = t0 + day
        val unified = UnifiedMeasurements(db)
        unified.ensureSchema()
        listOf(start to "start", (end - 1) to "before-end", end to "at-end").forEachIndexed { index, (at, id) ->
            db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id)
                VALUES('live','phone','bpm',?, ?, 'bpm', ?)""", arrayOf<Any>(at, 70 + index, id))
        }
        listOf(start to "rest-start", end to "rest-end").forEach { (at, id) ->
            db.execSQL("""INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id)
                VALUES('live','phone','resting_bpm',?, 60, 'bpm', ?)""", arrayOf<Any>(at, id))
        }

        assertEquals(2, unified.points(MeasurementOrigin.LIVE, "bpm", start, end).size)
        assertEquals(2, unified.seriesRows(setOf("bpm"), start, end).size)
        assertEquals(2, unified.dailySummary(start, end, java.time.ZoneOffset.UTC).single { it.metric == "bpm" }.count)
        assertEquals(2, unified.historyChartSeries(start, end, HistoryResolution.FIFTEEN_MINUTES)
            .getValue("heart_rate").count)
        assertEquals(2, unified.historyMetricCount("bpm", MeasurementOrigin.LIVE, start, end))
        assertEquals(1, unified.restingPulseCandidates(start, end, java.time.ZoneOffset.UTC).size)
    }

    @Test fun readersServeBandPointsExportRecordsAndUnreadableEvents() {
        live(80, t0 + 1000)
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', 'kaputt')")
        db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)",
            arrayOf("""{"schema":1,"type":"reading","service":6,"received_at_utc":"gestern","bpm":70}"""))
        band("b1", 61.0, t0 + 2000); band("b2", 62.0, t0 + 3000)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        assertEquals(2L, unified.unreadableLiveEvents())
        assertEquals(listOf(61.0, 62.0), unified.points(MeasurementOrigin.BAND, "heart_rate", t0, t0 + day).map { it.value })
        assertEquals(1, unified.points(MeasurementOrigin.BAND, "heart_rate", t0, t0 + day, limit = 1).size)
        assertEquals(t0 + 3000, unified.latest(MeasurementOrigin.BAND, "heart_rate", Long.MAX_VALUE / 4))
        assertTrue(unified.exists(MeasurementOrigin.BAND, "heart_rate"))
        assertEquals(3, unified.records(t0, t0 + day).size)
        assertEquals(0, unified.records(t0 + day, t0 + 2 * day).size)
    }

    private fun liveRaw(service: Int, field: String, value: Int, ms: Long) = db.execSQL("INSERT INTO events(kind, payload_json) VALUES('reading', ?)",
        arrayOf("""{"schema":1,"type":"reading","service":$service,"received_at_utc":"${java.time.Instant.ofEpochMilli(ms)}","$field":$value}"""))

    @Test fun statusCodesAreCountedAsInvalidAndNeverAsMeasurements() {
        liveRaw(21, "breaths_per_min", 14, t0 + 1000); liveRaw(21, "breaths_per_min", -100, t0 + 2000)
        liveRaw(21, "breaths_per_min", -200, t0 + 3000); liveRaw(21, "breaths_per_min", -300, t0 + 4000)
        liveRaw(6, "bpm", 0, t0 + 5000); liveRaw(6, "bpm", 70, t0 + 6000)
        liveRaw(13, "stress", -1, t0 + 7000); liveRaw(13, "stress", 30, t0 + 8000)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val rows = unified.dailySummary(t0, t0 + day, 0).associateBy { it.metric }
        val breath = rows.getValue("breaths_per_min")
        assertEquals(1, breath.count); assertEquals(3, breath.invalid)
        assertEquals(14.0, breath.minimum, 0.0); assertEquals(14.0, breath.maximum, 0.0)
        val pulse = rows.getValue("bpm")
        assertEquals(1, pulse.count); assertEquals(1, pulse.invalid); assertEquals(70.0, pulse.minimum, 0.0)
        val stress = rows.getValue("stress")
        assertEquals(1, stress.count); assertEquals(1, stress.invalid); assertEquals(30.0, stress.mean, 0.0)
    }

    @Test fun aRowWithOnlyInvalidValuesHasNoValidCount() {
        liveRaw(21, "breaths_per_min", -100, t0 + 1000)
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val row = unified.dailySummary(t0, t0 + day, 0).single()
        assertEquals(0, row.count); assertEquals(1, row.invalid)
    }
    @Test fun cancellingHistoricalRebuildRollsBackProjectionAndSignature() {
        db.execSQL("INSERT INTO observations VALUES('old','steps',1000,5,'steps','a',NULL)")
        UnifiedMeasurements(db).refresh()
        val signature = db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null).use {
            it.moveToFirst(); it.getString(0)
        }
        db.execSQL("INSERT INTO observations VALUES('new','steps',2000,7,'steps','b',NULL)")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val signal = android.os.CancellationSignal()
        db.setCustomScalarFunction("rebuild_barrier") { value ->
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            value
        }
        db.execSQL("CREATE TRIGGER test_rebuild BEFORE DELETE ON unified_measurements BEGIN SELECT rebuild_barrier(OLD.sample_id); END")
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> {
                try { UnifiedMeasurements(db, signal).refresh(); false }
                catch (_: android.os.OperationCanceledException) { true }
            }
            assertTrue("rebuild did not enter transaction", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            signal.cancel()
            release.countDown()
            assertTrue("refresh did not propagate cancellation", result.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1L, db.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='import' AND sample_id='a'", null).use { it.moveToFirst(); it.getLong(0) })
            assertEquals(signature, db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null).use { it.moveToFirst(); it.getString(0) })
            db.execSQL("DROP TRIGGER test_rebuild")
            UnifiedMeasurements(db).refresh()
            assertEquals(2L, db.rawQuery("SELECT COUNT(*) FROM unified_measurements WHERE origin='import'", null).use { it.moveToFirst(); it.getLong(0) })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun cancellingSourceLocalProjectionKeepsOldRowsAndRetriesAfterward() {
        band("old-source-row", 60.0, t0 + 1_000, "g1")
        band("other-source-row", 60.0, t0 + 1_000, "g2")
        val unified = UnifiedMeasurements(db)
        unified.refresh()
        val signature = db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null).use {
            it.moveToFirst(); it.getString(0)
        }
        db.execSQL("INSERT OR IGNORE INTO fit_decoder_generations VALUES('g4', 1, 's1')")
        db.execSQL("INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,global_message_number,timestamp_origin) VALUES('g4','new-source-row','fit','heart_rate',?,70,'bpm',55,'DIRECT')", arrayOf<Any>(t0 + 1_000))
        db.execSQL("INSERT INTO fit_observation_provenance(sample_id, source_sha256, measured_at_ms) VALUES('new-source-row','s1',?)", arrayOf<Any?>(t0 + 1_000))
        db.execSQL("UPDATE fit_active_generations SET generation_id='g4' WHERE source_sha256='s1'")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val signal = android.os.CancellationSignal()
        db.setCustomScalarFunction("projection_barrier") { value ->
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            value
        }
        db.execSQL("CREATE TRIGGER pause_projection_delete BEFORE DELETE ON unified_measurements WHEN OLD.sample_id='old-source-row' BEGIN SELECT projection_barrier(OLD.sample_id); END")
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> {
                try { UnifiedMeasurements(db, signal).refresh(); false }
                catch (_: android.os.OperationCanceledException) { true }
            }
            assertTrue("source-local delete did not start", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            signal.cancel()
            release.countDown()
            assertTrue("refresh did not propagate cancellation", result.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(signature, db.rawQuery("SELECT value FROM unified_state WHERE key='historical_signature_v2'", null).use { it.moveToFirst(); it.getString(0) })
            assertTrue(projectionRows().any { it.sampleId == "old-source-row" })
            assertTrue(projectionRows().none { it.sampleId == "new-source-row" })
            db.execSQL("DROP TRIGGER pause_projection_delete")
            UnifiedMeasurements(db).refresh()
            assertTrue(projectionRows().none { it.sampleId == "old-source-row" })
            assertTrue(projectionRows().any { it.sampleId == "new-source-row" })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

}

/** Real-series loading for the dashboard: bucketed valid values, invalid/status flagged, origins kept apart. */
@RunWith(AndroidJUnit4::class)
class ScienceSeriesLoaderTest {
    private lateinit var db: SQLiteDatabase
    private val t0 = 1_795_000_000_000L - 1_795_000_000_000L % 86_400_000L

    private val repository = object : HistoricalObservationProjectionQueryPort {
        override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? = error("not used")
        override fun read(query: HistoricalObservationQuery): HistoricalObservationPage = error("not used")
        override fun count(query: HistoricalObservationCountQuery): Long = error("not used")
        override fun scienceProjection(query: HistoricalObservationProjectionQuery): HistoricalObservationProjection =
            readScienceProjection(db, query)
    }

    @Before fun open() {
        db = SQLiteDatabase.create(null)
        UnifiedMeasurements(db).ensureSchema()
    }

    @After fun close() = db.close()

    private fun put(origin: String, metric: String, unit: String, ms: Long, value: Double, id: String) =
        db.execSQL("INSERT INTO unified_measurements VALUES(?, 'd', ?, ?, ?, ?, ?, NULL, NULL, 0)", arrayOf<Any>(origin, metric, ms, value, unit, id))

    @Test fun heartRateIsBucketedAndZeroIsInvalidNotAValue() {
        put("band", "heart_rate", "bpm", t0 + 1_000, 60.0, "a"); put("band", "heart_rate", "bpm", t0 + 2_000, 80.0, "b")
        put("band", "heart_rate", "bpm", t0 + 3_000, 0.0, "c")
        put("live", "bpm", "bpm", t0 + 4_000, 99.0, "d") // other origin, must not leak in
        val data = ScienceSeriesLoader.load(repository, ScienceSeriesLoader.HEART_RATE_BAND, t0, t0 + 86_400_000L)
        val a = SeriesAnalysis.assess(data)
        assertEquals(2, a.valid); assertEquals(1, a.invalid)
        assertEquals(60.0, a.minimum!!, 0.0); assertEquals(80.0, a.maximum!!, 0.0); assertEquals(70.0, a.mean!!, 0.0)
        assertEquals(SeriesOrigin.BAND, data.origin); assertEquals(SeriesTimeBasis.BAND_CLOCK, data.timeBasis)
    }

    @Test fun respirationStatusCodesAreStatusAndOtherNegativesInvalid() {
        put("live", "breaths_per_min", "breaths/min", t0 + 1_000, 14.0, "a")
        put("live", "breaths_per_min", "breaths/min", t0 + 2_000, -100.0, "b"); put("live", "breaths_per_min", "breaths/min", t0 + 3_000, -200.0, "c")
        put("live", "breaths_per_min", "breaths/min", t0 + 4_000, -300.0, "d"); put("live", "breaths_per_min", "breaths/min", t0 + 5_000, -7.0, "e")
        val a = SeriesAnalysis.assess(ScienceSeriesLoader.load(repository, ScienceSeriesLoader.RESPIRATION_LIVE, t0, t0 + 86_400_000L))
        assertEquals(1, a.valid); assertEquals(3, a.status); assertEquals(1, a.invalid)
        assertEquals(14.0, a.minimum!!, 0.0)
    }

    @Test fun spo2StaysUnverifiedAndStressNegativeIsInvalid() {
        put("live", "spo2_percent", "%", t0 + 1_000, 97.0, "a"); put("live", "stress", "device_scale", t0 + 1_000, 30.0, "b")
        put("live", "stress", "device_scale", t0 + 2_000, -1.0, "c")
        val spo2 = SeriesAnalysis.assess(ScienceSeriesLoader.load(repository, ScienceSeriesLoader.SPO2_LIVE, t0, t0 + 86_400_000L))
        assertEquals(1, spo2.unverified); assertEquals(0, spo2.valid)
        val stress = SeriesAnalysis.assess(ScienceSeriesLoader.load(repository, ScienceSeriesLoader.STRESS_LIVE, t0, t0 + 86_400_000L))
        assertEquals(1, stress.valid); assertEquals(1, stress.invalid)
    }

    @Test fun bandSeriesOfIssue696ReadTheCanonicalFitMetrics() {
        put("band", "spo2", "percent", t0 + 1_000, 96.0, "s1")
        put("band", "respiration", "breaths/min", t0 + 1_000, 14.5, "r1")
        put("band", "stress", "device_scale", t0 + 1_000, 42.0, "x1")
        put("live", "stress", "device_scale", t0 + 1_000, 30.0, "live") // never mixed into the band card
        val day = t0 + 86_400_000L
        val spo2 = SeriesAnalysis.assess(ScienceSeriesLoader.load(repository, ScienceSeriesLoader.SPO2_BAND, t0, day))
        assertEquals(1, spo2.unverified); assertEquals(0, spo2.valid)
        val resp = SeriesAnalysis.assess(ScienceSeriesLoader.load(repository, ScienceSeriesLoader.RESPIRATION_BAND, t0, day))
        assertEquals(1, resp.valid); assertEquals(14.5, resp.minimum!!, 0.0)
        val stress = SeriesAnalysis.assess(ScienceSeriesLoader.load(repository, ScienceSeriesLoader.STRESS_BAND, t0, day))
        assertEquals(1, stress.valid); assertEquals(42.0, stress.minimum!!, 0.0)
    }

    @Test fun emptyTableGivesAnEmptySeriesNotZeros() {
        assertEquals(SeriesState.EMPTY, SeriesAnalysis.assess(ScienceSeriesLoader.load(repository, ScienceSeriesLoader.HEART_RATE_LIVE, t0, t0 + 86_400_000L)).state)
    }

    @Test fun queryAdapterPreservesInclusiveBoundsOriginUnitAndValidityFilter() {
        put("band", "heart_rate", "bpm", t0, 1.0, "lower-bound")
        put("band", "heart_rate", "bpm", t0 + 1_000, 240.0, "upper-bound")
        put("band", "heart_rate", "bpm", t0 + 500, 0.0, "invalid")
        put("band", "heart_rate", "count", t0 + 500, 88.0, "other-unit")
        put("live", "heart_rate", "bpm", t0 + 500, 99.0, "other-origin")
        put("band", "heart_rate", "bpm", t0 + 1_001, 90.0, "outside-end")

        val data = ScienceSeriesLoader.load(repository, ScienceSeriesLoader.HEART_RATE_BAND, t0, t0 + 1_000)
        val assessment = SeriesAnalysis.assess(data)
        assertEquals(2, assessment.valid)
        assertEquals(1, assessment.invalid)
        assertEquals(1.0, assessment.minimum!!, 0.0)
        assertEquals(240.0, assessment.maximum!!, 0.0)
        assertEquals((1.0 + 240.0) / 2.0, assessment.mean!!, 0.0)
        assertTrue(data.points.any { it.value == 240.0 && it.timeMs == t0 + 1_000 })
        assertTrue(data.points.none { it.rawCode == 88L || it.rawCode == 99L || it.value == 90.0 })
    }

    @Test fun queryAdapterCombinesSQLiteRollupsWithRawRowsByCountAndSum() {
        val hour = 3_600_000L
        val twoHours = hour * 2
        val thirtyDays = 30L * 24 * hour
        db.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, unit TEXT, measured_at_ms INTEGER, value REAL, sample_id TEXT)")
        ObservationRollups.ensureSchema(db)
        db.execSQL("INSERT OR REPLACE INTO ${ObservationRollups.STATE_TABLE}(key,value) VALUES('raw_cutoff_ms',?)", arrayOf<Any>(twoHours))
        val insertRollup = """INSERT INTO observation_rollups(device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,
            value_count,value_sum,value_min,value_max,first_ms,last_ms,last_value,aggregation_version,computed_at_ms)
            VALUES('band','heart_rate','bpm',1,?,?,2,120,50,70,?, ?,70,?,?)"""
        db.execSQL(insertRollup, arrayOf<Any>(0L, hour, 0L, hour - 1, ObservationRollups.AGGREGATION_VERSION, twoHours))
        db.execSQL(insertRollup, arrayOf<Any>(hour, twoHours, hour, twoHours - 1, ObservationRollups.AGGREGATION_VERSION, twoHours))
        db.execSQL("""INSERT INTO observation_rollups(device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,
            value_count,value_sum,value_min,value_max,first_ms,last_ms,last_value,aggregation_version,computed_at_ms)
            VALUES('band','spo2','percent',1,?,?,2,190,90,100,?, ?,100,?,?)""",
            arrayOf<Any>(0L, hour, 0L, hour - 1, ObservationRollups.AGGREGATION_VERSION, twoHours))
        db.execSQL("""INSERT INTO observation_rollups(device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,
            value_count,value_sum,value_min,value_max,first_ms,last_ms,last_value,aggregation_version,computed_at_ms)
            VALUES('band','heart_rate','count',1,?,?,2,190,90,100,?, ?,100,?,?)""",
            arrayOf<Any>(0L, hour, 0L, hour - 1, ObservationRollups.AGGREGATION_VERSION, twoHours))
        val rawTime = twoHours + 60_000
        put("band", "heart_rate", "bpm", rawTime, 100.0, "raw-after-cutoff")
        db.execSQL("INSERT INTO observations VALUES('band','heart_rate','bpm',?,100,'raw-after-cutoff')", arrayOf<Any>(rawTime))

        val data = ScienceSeriesLoader.load(repository, ScienceSeriesLoader.HEART_RATE_BAND, 0, thirtyDays)
        val combined = data.points.single { it.count == 3 }
        assertEquals(3, combined.count)
        assertEquals(220.0 / 3.0, combined.value!!, 1e-9)
        assertEquals(50.0, combined.low!!, 0.0)
        assertEquals(100.0, combined.high!!, 0.0)
    }


}
