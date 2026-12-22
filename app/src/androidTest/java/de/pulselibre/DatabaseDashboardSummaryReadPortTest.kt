package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseDashboardSummaryReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun readsBoundedEventsEnergyAndTotalsOnOneHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-summary-port-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val now = Instant.parse("2026-12-22T12:00:00Z")
            val cutoff = now.plusSeconds(60)
            val windowStart = Instant.parse("2026-12-22T11:00:00Z")
            val todayStart = Instant.parse("2026-12-22T00:00:00Z")
            val activeCaloriesAt = Instant.parse("2026-12-22T11:00:00Z").toEpochMilli()
            fun reading(service: Int, at: Instant, fields: String) =
                """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service$fields}"""

            val pulseOld = reading(6, Instant.parse("2026-12-22T10:00:00Z"), ""","bpm":60""")
            val pulseLatest = reading(6, Instant.parse("2026-12-22T11:55:00Z"), ""","bpm":70""")
            val pulseFuture = reading(6, Instant.parse("2026-12-22T12:02:00Z"), ""","bpm":80""")
            val stepsBeforeWindow = reading(7, Instant.parse("2026-12-22T09:00:00Z"), ""","steps":1000,"goal":10000""")
            val stepsIn1 = reading(7, Instant.parse("2026-12-22T11:00:00Z"), ""","steps":1100,"goal":10000""")
            val stepsIn2 = reading(7, Instant.parse("2026-12-22T11:30:00Z"), ""","steps":1200,"goal":10000""")
            val stepsAfterNow = reading(7, Instant.parse("2026-12-22T12:05:00Z"), ""","steps":1300,"goal":10000""")
            val energyYesterday = reading(8, Instant.parse("2026-12-21T23:59:00Z"), ""","total":100,"active":10""")
            val energyToday1 = reading(8, Instant.parse("2026-12-22T08:00:00Z"), ""","total":300,"active":40""")
            val energyToday2 = reading(8, Instant.parse("2026-12-22T11:00:00Z"), ""","total":900,"active":100""")
            val energyAfterNow = reading(8, Instant.parse("2026-12-22T12:05:00Z"), ""","total":950,"active":120""")
            val unsupported = reading(99, Instant.parse("2026-12-22T10:30:00Z"), ""","x":1""")
            val status = """{"schema":1,"type":"status","received_at_utc":"2026-12-22T10:30:00Z","service":6}"""
            val lines = listOf(
                pulseOld, pulseLatest, pulseFuture,
                stepsBeforeWindow, stepsIn1, stepsIn2, stepsAfterNow,
                energyYesterday, energyToday1, energyToday2, energyAfterNow,
                unsupported, status
            )
            var expectedBytes = 0L
            CirqaDatabase(context).use { db ->
                lines.forEach { assertTrue(db.insertLine(it)) }
                expectedBytes = db.eventBytes()
                val sourceSha = "a".repeat(64)
                val genId = "1".repeat(64)
                db.writableDatabase.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sourceSha, "1", "fit/a.fit", "1000", "1", "1")
                )
                db.writableDatabase.execSQL(
                    "INSERT INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,decoded_field_count,completed_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(genId, sourceSha, "1", "1", "b".repeat(64), "0", "2", "1000")
                )
                db.writableDatabase.execSQL(
                    "INSERT INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)",
                    arrayOf(sourceSha, genId)
                )
                fun observation(sample: String, ordinal: Int, metric: String, value: Double, field: Int) {
                    db.writableDatabase.execSQL(
                        """INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,
                           received_at_ms,record_ordinal,global_message_number,field_number,quality,timestamp_origin)
                           VALUES(?,?,?,?,?,?,?,?,?,55,?,'PROFILE_VALID','DIRECT')""",
                        arrayOf(genId, sample, "band-a", metric, activeCaloriesAt.toString(), value.toString(), "unit",
                            null, ordinal.toString(), field.toString())
                    )
                }
                observation("calories", 100, "active_calories", 100.0, 19)
                observation("activity-type", 101, "monitoring_activity_type", 6.0, 5)
            }
            var helperCreations = 0
            val port = DatabaseDashboardSummaryReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )
            val request = DashboardSummaryReadRequest(
                now = now,
                cutoff = cutoff,
                windowStart = windowStart,
                includeTotals = true,
                energy = DashboardEnergyReadRequest(
                    rangeStartMs = Instant.parse("2026-12-08T00:00:00Z").toEpochMilli(),
                    todayStart = todayStart,
                    now = now
                )
            )

            val snapshot = port.read(request)

            assertEquals(1, helperCreations)
            assertEquals(listOf(pulseLatest, stepsIn2, energyToday2), snapshot.latestPayloads)
            assertEquals(listOf(stepsIn1, stepsIn2), snapshot.windowPayloads)
            assertEquals(8, snapshot.samples)
            assertEquals(expectedBytes, snapshot.bytes)
            val energy = requireNotNull(snapshot.energy)
            assertEquals(
                listOf(MonitoringDailyTotals.Sample(activeCaloriesAt, 6, 100.0)),
                energy.activeCalories
            )
            assertEquals(listOf(energyToday1, energyToday2), energy.livePayloads)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun withoutTotalsAndEnergyLeavesZeroTotalsAndSkipsEnergyQueries() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-summary-empty-").toFile()
        try {
            val context = IsolatedContext(base, root)
            var helperCreations = 0
            val port = DatabaseDashboardSummaryReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )
            val now = Instant.parse("2026-12-22T12:00:00Z")
            val snapshot = port.read(
                DashboardSummaryReadRequest(
                    now = now,
                    cutoff = now.plusSeconds(60),
                    windowStart = now.minusSeconds(300),
                    includeTotals = false,
                    energy = null
                )
            )

            assertEquals(1, helperCreations)
            assertTrue(snapshot.latestPayloads.isEmpty())
            assertTrue(snapshot.windowPayloads.isEmpty())
            assertEquals(0, snapshot.samples)
            assertEquals(0L, snapshot.bytes)
            assertEquals(null, snapshot.energy)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun combinedLatestQueryMatchesLegacyLoopAcrossEdgeCases() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-latest-query-parity-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val now = Instant.parse("2026-12-22T12:00:00Z")
            val cutoff = now.plusSeconds(60)
            fun reading(service: Int, at: String, fields: String) =
                """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service$fields}"""
            val lines = listOf(
                reading(6, "2026-12-22T11:59:00Z", ""","bpm":60"""),
                reading(6, "2026-12-22T11:59:00Z", ""","bpm":61"""),
                reading(6, "2026-12-22T12:02:00Z", ""","bpm":99"""),
                reading(7, "2026-12-22T10:00:00Z", ""","steps":1"""),
                reading(7, "2026-12-22T11:00:00Z", ""","steps":2"""),
                reading(10, "2026-12-22T09:00:00Z", ""","moderate":1"""),
                reading(13, "2026-12-22T11:00:00Z", ""","stress":40"""),
                reading(13, "2026-12-22T11:00:00Z", ""","stress":41"""),
                reading(19, "2026-12-22T08:00:00Z", ""","spo2_percent":97"""),
                reading(21, "2026-12-22T11:30:00Z", ""","breaths_per_min":14"""),
                reading(99, "2026-12-22T11:30:00Z", ""","unknown":1"""),
                """{"schema":1,"type":"status","received_at_utc":"2026-12-22T11:59:00Z","service":12}""",
                """{"schema":1,"type":"reading","received_at_utc":"not-a-time","service":20,"battery_level_percent":50}"""
            )
            CirqaDatabase(context).use { helper ->
                lines.forEach { assertTrue(helper.insertLine(it)) }
            }
            val legacy = ArrayList<String>()
            CirqaDatabase(context).use { helper ->
                val sql = helper.readableDatabase
                for (service in GarminRealtime.SUPPORTED_SERVICES) {
                    sql.rawQuery(
                        """SELECT payload_json FROM events WHERE service = ? AND kind = 'reading'
                           AND dashboard_time <= ? ORDER BY dashboard_time DESC, id ASC LIMIT 1""",
                        arrayOf(service.toString(), CirqaDatabase.timeKey(cutoff))
                    ).use { cursor -> if (cursor.moveToFirst()) legacy.add(cursor.getString(0)) }
                }
            }
            assertEquals(GarminRealtime.SUPPORTED_SERVICES.size, 9)
            assertEquals(6, legacy.size)
            var latestQueries = 0
            val port = DatabaseDashboardSummaryReadPort(
                context,
                latestQueryObserver = { latestQueries++ }
            )

            val snapshot = port.read(DashboardSummaryReadRequest(
                now = now,
                cutoff = cutoff,
                windowStart = now,
                includeTotals = false,
                energy = null
            ))

            assertEquals(1, latestQueries)
            assertEquals(legacy, snapshot.latestPayloads)
            assertEquals(
                listOf(6, 7, 10, 13, 19, 21),
                snapshot.latestPayloads.map { org.json.JSONObject(it).getInt("service") }
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun latestQueryPlanUsesDashboardTimeIndex() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-latest-query-plan-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val services = GarminRealtime.SUPPORTED_SERVICES
            val sql = DatabaseDashboardSummaryReadPort.latestPayloadQuery(services)
            val plan = ArrayList<String>()
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.rawQuery(
                    "EXPLAIN QUERY PLAN $sql",
                    arrayOf("2026-12-22T12:01:00.000000000Z")
                ).use { cursor ->
                    while (cursor.moveToNext()) plan += cursor.getString(3)
                }
            }
            assertTrue("plan should use events_dashboard_time: $plan", plan.any { "events_dashboard_time" in it })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun latestQueryBenchmarkLegacyVersusCombinedOnSameFixture() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-latest-query-bench-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val now = Instant.parse("2026-12-22T12:00:00Z")
            val cutoff = now.plusSeconds(60)
            val services = GarminRealtime.SUPPORTED_SERVICES
            val perService = 2_500
            val startMs = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                val insert = db.compileStatement(
                    """INSERT INTO events(line_sha256,received_at_utc,dashboard_time,kind,service,payload_json)
                       VALUES(?,?,?,'reading',?,?)"""
                )
                db.beginTransaction()
                try {
                    var index = 0L
                    for ((serviceIndex, service) in services.withIndex()) {
                        for (i in 0 until perService) {
                            index++
                            val atMs = startMs + serviceIndex * 1_000L + i * 1_000L + 500L
                            val at = Instant.ofEpochMilli(atMs)
                            val payload = """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"bpm":${60 + i % 40}}"""
                            insert.clearBindings()
                            insert.bindString(1, "%064x".format(index))
                            insert.bindString(2, at.toString())
                            insert.bindString(3, CirqaDatabase.timeKey(at))
                            insert.bindLong(4, service.toLong())
                            insert.bindString(5, payload)
                            insert.executeInsert()
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            fun legacy(sql: MutableList<String>): List<String> {
                val out = ArrayList<String>()
                CirqaDatabase(context).use { helper ->
                    for (service in services) {
                        sql += service.toString()
                        helper.readableDatabase.rawQuery(
                            """SELECT payload_json FROM events WHERE service = ? AND kind = 'reading'
                               AND dashboard_time <= ? ORDER BY dashboard_time DESC, id ASC LIMIT 1""",
                            arrayOf(service.toString(), CirqaDatabase.timeKey(cutoff))
                        ).use { c -> if (c.moveToFirst()) out.add(c.getString(0)) }
                    }
                }
                return out
            }
            val combinedSql = DatabaseDashboardSummaryReadPort.latestPayloadQuery(services)
            val args = arrayOf(CirqaDatabase.timeKey(cutoff))
            fun combined(sql: MutableList<String>): List<String> {
                val out = ArrayList<String>()
                CirqaDatabase(context).use { helper ->
                    sql += combinedSql
                    helper.readableDatabase.rawQuery(combinedSql, args).use { c ->
                        while (c.moveToNext()) if (!c.isNull(1)) out.add(c.getString(1))
                    }
                }
                return out
            }
            val legacySql = ArrayList<String>()
            val combinedQueries = ArrayList<String>()
            val expected = legacy(legacySql)
            val actual = combined(combinedQueries)
            assertEquals("combined query result parity", expected, actual)
            assertEquals(services.size, expected.size)
            repeat(3) {
                legacy(legacySql)
                combined(combinedQueries)
            }
            val legacyQueriesBefore = legacySql.size
            val combinedQueriesBefore = combinedQueries.size
            val reps = 40
            var legacyNs = 0L
            var combinedNs = 0L
            for (i in 0 until reps) {
                // Alternate order per iteration to keep the comparison balanced.
                if (i % 2 == 0) {
                    val t0 = System.nanoTime()
                    val a = legacy(legacySql)
                    legacyNs += System.nanoTime() - t0
                    val t1 = System.nanoTime()
                    val b = combined(combinedQueries)
                    combinedNs += System.nanoTime() - t1
                    assertEquals(a, b)
                } else {
                    val t0 = System.nanoTime()
                    val b = combined(combinedQueries)
                    combinedNs += System.nanoTime() - t0
                    val t1 = System.nanoTime()
                    val a = legacy(legacySql)
                    legacyNs += System.nanoTime() - t1
                    assertEquals(a, b)
                }
            }
            val legacyPerRead = (legacySql.size - legacyQueriesBefore) / reps
            val combinedPerRead = (combinedQueries.size - combinedQueriesBefore) / reps
            assertEquals(services.size, legacyPerRead)
            assertEquals(1, combinedPerRead)
            val msg = "BENCHMARK rows=${services.size * perService} reps=$reps " +
                "legacyQueriesPerRead=$legacyPerRead combinedQueriesPerRead=$combinedPerRead " +
                "legacyTotalMs=${"%.2f".format(java.util.Locale.ROOT, legacyNs / 1_000_000.0)} " +
                "combinedTotalMs=${"%.2f".format(java.util.Locale.ROOT, combinedNs / 1_000_000.0)} " +
                "legacyAvgUs=${"%.1f".format(java.util.Locale.ROOT, legacyNs / 1_000.0 / reps)} " +
                "combinedAvgUs=${"%.1f".format(java.util.Locale.ROOT, combinedNs / 1_000.0 / reps)} " +
                "ratio=${"%.2f".format(java.util.Locale.ROOT, legacyNs.toDouble() / combinedNs.coerceAtLeast(1L))}"
            // Synthetic characterization only: no pass threshold; parity and query counts are asserted above.
            android.util.Log.i("DashboardLatestQueryBenchmark", msg)
        } finally {
            root.deleteRecursively()
        }
    }
}
