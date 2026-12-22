package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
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
}
