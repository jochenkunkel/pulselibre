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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent control probes for cross-file dedup scope/order and raw/rollup transitions on 55c37f5e. */
@RunWith(AndroidJUnit4::class)
class ReviewFollowup1436CoverageInstrumentedTest {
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
        fun cleanup() {
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val berlin: ZoneId = ZoneId.of("Europe/Berlin")

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "review1436b-$label-").toFile()
        val ctx = IsolatedContext(base, root, "review1436b-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun obs(
        device: String,
        sample: String,
        source: String,
        at: Instant,
        value: Double,
        origin: String = "DIRECT",
    ) = HistoricalObservation(
        deviceId = device, metric = "heart_rate", measuredAt = at, value = value, unit = "bpm",
        sampleId = sample, receivedAt = at.plusSeconds(1),
        provenance = HistoricalObservation.Provenance(
            sourceFileSha256 = source.repeat(64), recordOrdinal = 4, globalMessageNumber = 20,
            fieldNumber = 3, quality = "PROFILE_VALID", decoderVersion = "decoder-1", timestampOrigin = origin,
        ),
    )

    private class ListPort(var rows: List<HistoricalObservation>) : FitHistoryReadPort {
        override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot {
            val points = CrossFileDuplicates.countOnce(rows)
                .filter { it.measuredAt >= request.start && it.measuredAt < request.end }
                .map { ProjectionPoint(it.measuredAt.toEpochMilli(), it.value, it.unit) }
            return FitHistoryWindowSnapshot(
                points, rows.isNotEmpty(), false, rows.maxOfOrNull { it.measuredAt },
                mapOf(BandRecordKind.MONITORING to points.size), 0,
            )
        }

        override fun latest(request: FitHistoryLatestRequest): Instant? =
            rows.map { it.measuredAt }.filter { !it.isAfter(request.notAfter) }.maxOrNull()

        override fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot {
            val points = rows.filter { it.measuredAt >= request.start && it.measuredAt < request.end }
            return FitHistoryTypedWindowSnapshot(
                observations = points, available = points.isNotEmpty(), truncated = false,
                newest = points.maxOfOrNull { it.measuredAt }, kinds = emptyMap(), duplicates = 0,
            )
        }
    }

    @Test
    fun distinctMeasurementsSameTimeValueDeviceSourceAndOriginSeparationStay() {
        val ctx = isolated("distinct")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val start = at.minusSeconds(1)
        val end = at.plusSeconds(120)
        fun read(rows: List<HistoricalObservation>) =
            FitHistoryReader(ListPort(rows)).dashboardObservations(BandSeries.HEART_RATE, start, end)
        try {
            // Different source files but different devices at identical time/value: distinct.
            val devices = listOf(obs("band-A", "dev-a", "a", at, 70.0), obs("band-B", "dev-b", "b", at, 70.0))
            assertEquals(2, read(devices).size)

            // Same source file repeats at identical time/value (different sample ids) are not cross-file merged.
            val sameFile = listOf(obs("band-A", "f1", "a", at, 70.0), obs("band-A", "f2", "a", at, 70.0))
            assertEquals(2, read(sameFile).size)

            // Different value or different time is not an exact duplicate.
            assertEquals(2, read(listOf(obs("band-A", "v1", "a", at, 70.0), obs("band-A", "v2", "b", at, 71.0))).size)
            assertEquals(2, read(listOf(obs("band-A", "t1", "a", at, 70.0), obs("band-A", "t2", "b", at.plusSeconds(60), 70.0))).size)

            // UNKNOWN timestamp origin is never eligible for cross-file merging.
            val unknown = listOf(
                obs("band-A", "u1", "a", at, 70.0, "UNKNOWN"),
                obs("band-A", "u2", "b", at, 70.0, "UNKNOWN"),
            )
            assertEquals(2, read(unknown).size)

            // Period path keeps distinct devices at the same time/value as two samples.
            val period = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                fitReaderFactory = { FitHistoryReader(ListPort(devices)) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 1, now)
            assertEquals(2, period.sampleCounts[today])
            assertEquals(70.0, period.values[today]!!, 0.0)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun crossFileDedupChangesDeletionsAndRawRollupTransition() {
        val ctx = isolated("transition")
        val today = LocalDate.of(2026, 12, 30)
        val yesterday = today.minusDays(1)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = yesterday.atTime(10, 0).atZone(berlin).toInstant()
        val start = at.minusSeconds(1)
        val end = at.plusSeconds(120)
        val a = obs("band-A", "a-1", "a", at, 70.0)
        val b = obs("band-A", "b-1", "b", at, 70.0)
        val port = ListPort(listOf(a, b))
        val dayStart = yesterday.atStartOfDay(berlin).toInstant().toEpochMilli()
        val dayEnd = today.atStartOfDay(berlin).toInstant().toEpochMilli()
        val rollup = DashboardRollupDay(
            "band-A", "heart_rate", "bpm", dayStart, dayEnd,
            count = 1, sum = 70.0, min = 70.0, max = 70.0,
            lastMs = at.toEpochMilli(), lastValue = 70.0, fit = true,
        )
        try {
            // Same physical measurement in two source files: one dashboard observation, smallest source kept.
            val once = FitHistoryReader(port).dashboardObservations(BandSeries.HEART_RATE, start, end)
            assertEquals(1, once.size)
            assertEquals(70.0, once.single().value, 0.0)

            // Deleting the smaller source copy leaves exactly one measurement; deleting both leaves zero.
            port.rows = listOf(b)
            assertEquals(1, FitHistoryReader(port).dashboardObservations(BandSeries.HEART_RATE, start, end).size)
            port.rows = emptyList()
            assertEquals(0, FitHistoryReader(port).dashboardObservations(BandSeries.HEART_RATE, start, end).size)

            // A changed value at another time is a separate real measurement.
            port.rows = listOf(a, obs("band-A", "b-2", "b", at.plusSeconds(60), 72.0))
            assertEquals(2, FitHistoryReader(port).dashboardObservations(BandSeries.HEART_RATE, start, end).size)

            // Raw cross-file duplicate on a completed day counts once in the period path.
            port.rows = listOf(a, b)
            fun series(rollups: List<DashboardRollupDay>) = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                rollupReadPort = DashboardRollupReadPort { _, _, _, _ -> rollups },
                fitReaderFactory = { FitHistoryReader(port) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today, 2, now)
            val raw = series(emptyList())
            assertEquals(70.0, raw.values[yesterday]!!, 0.0)
            assertEquals(1, raw.sampleCounts[yesterday])

            // With a covering FIT rollup present, raw origin wins and rollup is not added on top.
            val mixed = series(listOf(rollup))
            assertEquals(70.0, mixed.values[yesterday]!!, 0.0)
            assertEquals(1, mixed.sampleCounts[yesterday])
            assertTrue(yesterday !in mixed.rollupDays)

            // After raw deletion the rollup supplies the same one sample for the covered day.
            port.rows = emptyList()
            val compacted = series(listOf(rollup))
            assertEquals(70.0, compacted.values[yesterday]!!, 0.0)
            assertEquals(1, compacted.sampleCounts[yesterday])
            assertTrue(yesterday in compacted.rollupDays)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}
