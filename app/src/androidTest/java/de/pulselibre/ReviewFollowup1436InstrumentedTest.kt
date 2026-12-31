package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent follow-up control probes for #1436 on fe2fc66c; synthetic isolated data only. */
@RunWith(AndroidJUnit4::class)
class ReviewFollowup1436InstrumentedTest {
    private class IsolatedContext(private val base: Context, val root: File, val prefix: String) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_${root.name}_$name"; prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() { prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }; root.deleteRecursively() }
    }

    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val berlin: ZoneId = ZoneId.of("Europe/Berlin")

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "review1436-$label-").toFile()
        val ctx = IsolatedContext(base, root, "review1436-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun fitObservation(sample: String, sourceSha: String, at: Instant, value: Double) = HistoricalObservation(
        deviceId = "band-A", metric = "heart_rate", measuredAt = at, value = value, unit = "bpm", sampleId = sample,
        receivedAt = at.plusSeconds(1),
        provenance = HistoricalObservation.Provenance(
            sourceFileSha256 = sourceSha, recordOrdinal = 7, globalMessageNumber = 20, fieldNumber = 3,
            quality = "PROFILE_VALID", decoderVersion = "decoder-1", timestampOrigin = "DIRECT",
        ),
    )

    @Test
    fun sameFitMeasurementContainedInTwoSourceFilesMustCountOnceInDashboardStats() {
        val ctx = isolated("fit-cross-file-duplicate")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val first = fitObservation("sample-file-a", "a".repeat(64), at, 70.0)
        val second = fitObservation("sample-file-b", "b".repeat(64), at, 70.0)
        assertEquals("existing R1 rule counts cross-file duplicate once", 1, CrossFileDuplicates.countOnce(listOf(first, second)).size)
        val rows = listOf(ProjectionPoint(at.toEpochMilli(), 70.0, "bpm"))
        val typed = FitHistoryTypedWindowSnapshot(
            observations = listOf(first, second), available = true, truncated = false,
            newest = at, kinds = mapOf(BandRecordKind.MONITORING to 2), duplicates = 1,
        )
        val port = object : FitHistoryReadPort {
            override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
                FitHistoryWindowSnapshot(rows, true, false, at, mapOf(BandRecordKind.MONITORING to 1), 1)
            override fun latest(request: FitHistoryLatestRequest): Instant? = at.takeIf { !it.isAfter(request.notAfter) }
            override fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot = typed
        }
        try {
            val insight = TileInsightReader(ctx, fitReaderFactory = { FitHistoryReader(port) })
                .read(DashboardMeasurement.PULSE, berlin, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            assertEquals("same FIT measurement in two source files must count once in today stats", 1, stats.todayCount)

            val period = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                fitReaderFactory = { FitHistoryReader(port) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 2, now)
            assertEquals("same FIT measurement in two source files must count once in period sample count", 1, period.sampleCounts[today])
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun liveLinesWithDistinctStoredPayloadsRemainDistinctAndExactRepeatsStaySingle() {
        val ctx = isolated("live-lines")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        fun line(extra: String = "") = """{"schema":1,"type":"reading","received_at_utc":"$at","service":6,"bpm":70$extra}"""
        try {
            val a = line(",\"sample_id\":\"live-a\"")
            val b = line(",\"sample_id\":\"live-b\"")
            CirqaDatabase(ctx).use { db ->
                assertTrue(db.insertLine(a))
                assertFalse("exact duplicate stored payload stays one record", db.insertLine(a))
                assertTrue(db.insertLine(b))
            }
            val series = DashboardDayReader(ctx).read(DashboardMeasurement.PULSE, DashboardDay(today, berlin), now)
            assertEquals(2, series.count)
            assertEquals(2, series.observations.size)
            assertEquals(0, series.duplicate)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}
