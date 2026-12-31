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

/**
 * Independent control-review probes for #1418 / PR #1436 on c6fffe3a.
 * Synthetic isolated data only; additive tests, no product-code changes.
 *
 * The review requirement states that neither equal value nor equal timestamp alone proves a shared
 * measurement identity. These probes use two genuinely different measurements (different origin or
 * different canonical sample identity) that happen to have both the same instant and the same value.
 */
@RunWith(AndroidJUnit4::class)
class Dashboard1418ControlReviewInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        val prefix: String,
    ) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_${root.name}_$name"
            prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val berlin: ZoneId = ZoneId.of("Europe/Berlin")

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1418-control-$label-").toFile()
        val ctx = IsolatedContext(base, root, "dash1418control-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun line(service: Int, key: String, value: Long, at: Instant): String =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$key":$value}"""

    private fun fitPort(rows: List<ProjectionPoint>, latest: Instant?): FitHistoryReadPort = object : FitHistoryReadPort {
        override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
            FitHistoryWindowSnapshot(rows, true, false, latest, emptyMap(), 0)
        override fun latest(request: FitHistoryLatestRequest): Instant? =
            latest?.takeIf { !it.isAfter(request.notAfter) }
    }

    private fun canonical(
        device: String,
        metric: String,
        at: Long,
        value: Double,
        unit: String,
        sampleId: String,
    ) = CanonicalObservationRecord(device, metric, at, value, unit, sampleId, at + 100L)

    @Test
    fun b6SameInstantAndValueLiveAndFitMustRemainDistinctWithoutSharedIdentity() {
        val ctx = isolated("livefit-same-instant")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val sharedInstant = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = sharedInstant.plusSeconds(600)
        try {
            // Pure merge: the live and FIT rows have no shared sample/record/device identity despite equal time+value.
            val merged = DashboardPeriodReader.mergeLiveAndFit(
                DashboardMeasurement.PULSE,
                berlin,
                listOf(sharedInstant to 70.0, later to 80.0),
                listOf(sharedInstant to 70.0),
            )
            assertEquals(
                "same instant+value alone must not collapse distinct live and FIT measurements",
                3,
                merged.size,
            )

            assertTrue(CirqaDatabase(ctx).use { db ->
                db.insertLine(line(6, "bpm", 70L, sharedInstant)) &&
                    db.insertLine(line(6, "bpm", 80L, later))
            })
            val port = fitPort(listOf(ProjectionPoint(sharedInstant.toEpochMilli(), 70.0, "bpm")), sharedInstant)
            val insight = TileInsightReader(ctx, fitReaderFactory = { FitHistoryReader(port) })
                .read(DashboardMeasurement.PULSE, berlin, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            val expected = (70.0 + 70.0 + 80.0) / 3.0
            assertEquals("today count must include both equal-time/equal-value measurements", 3, stats.todayCount)
            assertEquals(expected, stats.todayAverage.value!!, 0.001)

            val period = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> listOf(sharedInstant to 70.0, later to 80.0) },
                selectionProvider = { CanonicalDeviceSelection.CirqaDefault },
                fitReaderFactory = { FitHistoryReader(port) },
            ).read(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 2, now)[today]
            assertEquals(
                "period average must keep both equal-time/equal-value measurements",
                expected,
                period ?: Double.NaN,
                0.001,
            )
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun b6CanonicalDistinctSampleIdsSameInstantAndValueMustRemainDistinct() {
        val ctx = isolated("canonical-same-instant")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val sharedInstant = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = sharedInstant.plusSeconds(600)
        val device = "band-A"
        try {
            // The observations primary key explicitly distinguishes records by sample_id. These are two
            // stored, distinct measurements from the same device at the same time and equal value.
            val records = listOf(
                canonical(device, "heart_rate", sharedInstant.toEpochMilli(), 70.0, "bpm", "same-time-a"),
                canonical(device, "heart_rate", sharedInstant.toEpochMilli(), 70.0, "bpm", "same-time-b"),
                canonical(device, "heart_rate", later.toEpochMilli(), 80.0, "bpm", "same-time-c"),
            )
            val write = DatabaseCanonicalObservationStore(ctx).use { it.appendAtomic(records) }
            assertTrue("canonical seed must commit: $write", write.committed)
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, device))

            val insight = TileInsightReader(ctx).read(DashboardMeasurement.PULSE, berlin, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            val expected = (70.0 + 70.0 + 80.0) / 3.0
            assertEquals(
                "canonical today path must preserve distinct sample_ids at equal instant+value",
                3,
                stats.todayCount,
            )
            assertEquals(expected, stats.todayAverage.value!!, 0.001)

            val period = DashboardPeriodReader(ctx).read(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 2, now)[today]
            assertEquals(
                "canonical period path must preserve distinct sample_ids at equal instant+value",
                expected,
                period ?: Double.NaN,
                0.001,
            )
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}
