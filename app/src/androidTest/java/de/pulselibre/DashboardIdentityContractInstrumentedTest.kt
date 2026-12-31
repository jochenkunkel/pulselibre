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

/**
 * Synthetic identity regression matrix for #1418 AP1: live/FIT/canonical distinct IDs, repeated imports,
 * missing IDs, device switch and raw/rollup mixing. No product data/schema changes.
 */
@RunWith(AndroidJUnit4::class)
class DashboardIdentityContractInstrumentedTest {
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash-identity-$label-").toFile()
        val ctx = IsolatedContext(base, root, "dashidentity-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun line(service: Int, key: String, value: Long, at: Instant, extra: String = ""): String =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$key":$value$extra}"""

    private fun historical(
        device: String,
        metric: String,
        at: Instant,
        value: Double,
        unit: String,
        sampleId: String,
    ) = HistoricalObservation(
        deviceId = device,
        metric = metric,
        measuredAt = at,
        value = value,
        unit = unit,
        sampleId = sampleId,
        receivedAt = at.plusSeconds(1),
        provenance = null,
    )

    private fun typedFitPort(observations: List<HistoricalObservation>): FitHistoryReadPort =
        object : FitHistoryReadPort {
            private val rows = observations.map {
                ProjectionPoint(it.measuredAt.toEpochMilli(), it.value, it.unit)
            }
            override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
                FitHistoryWindowSnapshot(rows, true, false, observations.maxOfOrNull { it.measuredAt }, emptyMap(), 0)
            override fun latest(request: FitHistoryLatestRequest): Instant? =
                observations.map { it.measuredAt }.filter { !it.isAfter(request.notAfter) }.maxOrNull()
            override fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot =
                FitHistoryTypedWindowSnapshot(
                    observations = observations,
                    available = true,
                    truncated = false,
                    newest = observations.maxOfOrNull { it.measuredAt },
                    kinds = emptyMap(),
                    duplicates = 0,
                )
        }

    @Test
    fun liveDistinctEventLinesSameTimeValueSurviveAndRepeatedLineStaysOne() {
        val ctx = isolated("live")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = at.plusSeconds(600)
        val extraA = ",\"sample_id\":\"live-a\""
        val extraB = ",\"sample_id\":\"live-b\""
        val lineA = line(6, "bpm", 70L, at, extraA)
        val lineB = line(6, "bpm", 70L, at, extraB)
        try {
            CirqaDatabase(ctx).use { db ->
                assertTrue(db.insertLine(lineA))
                assertFalse("exact repeated live line must stay one stored record", db.insertLine(lineA))
                assertTrue(db.insertLine(lineB))
                assertTrue(db.insertLine(line(6, "bpm", 80L, later)))
            }
            val day = DashboardDay(today, berlin)
            val series = DashboardDayReader(ctx).read(DashboardMeasurement.PULSE, day, now)
            assertEquals(3, series.count)
            assertEquals(3, series.observations.size)

            val insight = TileInsightReader(ctx).read(DashboardMeasurement.PULSE, berlin, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            val expected = (70.0 + 70.0 + 80.0) / 3.0
            assertEquals(3, stats.todayCount)
            assertEquals(expected, stats.todayAverage.value!!, 0.001)

            val period = DashboardPeriodReader(ctx).read(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 2, now)[today]
            assertEquals(expected, period ?: Double.NaN, 0.001)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun fitDistinctSampleIdsSameTimeValueSurviveRepeatedImportCollapses() {
        val ctx = isolated("fit-ids")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = at.plusSeconds(600)
        val a = historical("band-A", "heart_rate", at, 70.0, "bpm", "sample-a")
        val b = historical("band-A", "heart_rate", at, 70.0, "bpm", "sample-b")
        val c = historical("band-A", "heart_rate", later, 80.0, "bpm", "sample-c")
        val port = typedFitPort(listOf(a, a.copy(), b, c))
        try {
            val insight = TileInsightReader(ctx, fitReaderFactory = { FitHistoryReader(port) })
                .read(DashboardMeasurement.PULSE, berlin, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            val expected = (70.0 + 70.0 + 80.0) / 3.0
            assertEquals("repeated identical FIT sample_id counts once; different ids at equal time/value stay", 3, stats.todayCount)
            assertEquals(expected, stats.todayAverage.value!!, 0.001)

            val period = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                fitReaderFactory = { FitHistoryReader(port) },
            ).read(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 2, now)[today]
            assertEquals(expected, period ?: Double.NaN, 0.001)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun missingFitSampleIdsAreNeverDeduplicatedByEqualTimeAndValue() {
        val ctx = isolated("fit-missing-ids")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = at.plusSeconds(600)
        val port = typedFitPort(listOf(
            historical("band-A", "heart_rate", at, 70.0, "bpm", ""),
            historical("band-A", "heart_rate", at, 70.0, "bpm", ""),
            historical("band-A", "heart_rate", later, 80.0, "bpm", "sample-c"),
        ))
        try {
            val insight = TileInsightReader(ctx, fitReaderFactory = { FitHistoryReader(port) })
                .read(DashboardMeasurement.PULSE, berlin, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            assertEquals("missing IDs must not be guessed equal", 3, stats.todayCount)
            assertEquals((70.0 + 70.0 + 80.0) / 3.0, stats.todayAverage.value!!, 0.001)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun canonicalDistinctSampleIdsSameTimeValueSurviveRepeatedImport() {
        val ctx = isolated("canonical")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = at.plusSeconds(600)
        val device = "band-A"
        val a = CanonicalObservationRecord(device, "heart_rate", at.toEpochMilli(), 70.0, "bpm", "sample-a", at.toEpochMilli() + 100)
        val b = CanonicalObservationRecord(device, "heart_rate", at.toEpochMilli(), 70.0, "bpm", "sample-b", at.toEpochMilli() + 100)
        val c = CanonicalObservationRecord(device, "heart_rate", later.toEpochMilli(), 80.0, "bpm", "sample-c", later.toEpochMilli() + 100)
        try {
            DatabaseCanonicalObservationStore(ctx).use { store ->
                val appended = store.appendAtomic(listOf(a, b, c))
                assertTrue("canonical seed must commit", appended.committed)
                val duplicate = store.appendOne(a)
                assertFalse("repeated identical canonical record must not insert twice", duplicate is CanonicalObservationWriteOutcome.Inserted)
            }
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, device))
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val expected = (70.0 + 70.0 + 80.0) / 3.0
            val insight = TileInsightReader(ctx).read(DashboardMeasurement.PULSE, berlin, now)
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            assertEquals(3, stats.todayCount)
            assertEquals(expected, stats.todayAverage.value!!, 0.001)
            val period = DashboardPeriodReader(ctx).read(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 2, now)[today]
            assertEquals(expected, period ?: Double.NaN, 0.001)
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun canonicalDeviceSwitchKeepsIdentityBoundaryWithoutLeakingOtherDevice() {
        val ctx = isolated("device-switch")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = at.plusSeconds(600)
        val a = "band-A"
        val b = "band-B"
        val records = listOf(
            CanonicalObservationRecord(a, "heart_rate", at.toEpochMilli(), 70.0, "bpm", "a-1", at.toEpochMilli() + 100),
            CanonicalObservationRecord(a, "heart_rate", at.toEpochMilli(), 70.0, "bpm", "a-2", at.toEpochMilli() + 100),
            CanonicalObservationRecord(a, "heart_rate", later.toEpochMilli(), 80.0, "bpm", "a-3", later.toEpochMilli() + 100),
            CanonicalObservationRecord(b, "heart_rate", at.toEpochMilli(), 90.0, "bpm", "b-1", at.toEpochMilli() + 100),
            CanonicalObservationRecord(b, "heart_rate", at.toEpochMilli(), 90.0, "bpm", "b-2", at.toEpochMilli() + 100),
            CanonicalObservationRecord(b, "heart_rate", later.toEpochMilli(), 100.0, "bpm", "b-3", later.toEpochMilli() + 100),
        )
        try {
            DatabaseCanonicalObservationStore(ctx).use { store ->
                assertTrue(store.appendAtomic(records).committed)
            }
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, a))
            val statsA = DashboardStatisticsCalculator.summarize(
                DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!,
                TileInsightReader(ctx).read(DashboardMeasurement.PULSE, berlin, now), emptyMap(), today,
            )
            assertEquals(3, statsA.todayCount)
            assertEquals((70.0 + 70.0 + 80.0) / 3.0, statsA.todayAverage.value!!, 0.001)

            assertTrue(MeasurementDeviceSelectionStore.select(ctx, b))
            val statsB = DashboardStatisticsCalculator.summarize(
                DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!,
                TileInsightReader(ctx).read(DashboardMeasurement.PULSE, berlin, now), emptyMap(), today,
            )
            assertEquals(3, statsB.todayCount)
            assertEquals((90.0 + 90.0 + 100.0) / 3.0, statsB.todayAverage.value!!, 0.001)
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun mixedRawAndRollupCombinesDistinctRawIdentitiesWithoutDoubleCounting() {
        val ctx = isolated("rollup-mix")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val day = today.minusDays(2)
        val rawAt = day.atTime(10, 0).atZone(berlin).toInstant()
        val fitAt = day.atTime(10, 3).atZone(berlin).toInstant()
        val dayStart = day.atStartOfDay(berlin).toInstant().toEpochMilli()
        val dayEnd = day.plusDays(1).atStartOfDay(berlin).toInstant().toEpochMilli()
        val observations = listOf(
            DashboardObservation(DashboardObservationSource.LIVE, rawAt, 70.0, "live-a"),
            DashboardObservation(DashboardObservationSource.LIVE, rawAt, 70.0, "live-b"),
        )
        val rollup = DashboardRollupDay(
            "band-X", "heart_rate", "bpm", dayStart, dayEnd,
            count = 1, sum = 75.0, min = 75.0, max = 75.0,
            lastMs = fitAt.toEpochMilli(), lastValue = 75.0, fit = true,
        )
        val emptyFit = typedFitPort(emptyList())
        try {
            val reader = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                selectionProvider = { CanonicalDeviceSelection.CirqaDefault },
                rollupReadPort = DashboardRollupReadPort { _, _, _, _ -> listOf(rollup) },
                observationReadPort = DashboardObservationReadPort { _, _, _ -> observations },
                fitReaderFactory = { FitHistoryReader(emptyFit) },
            )
            val value = reader.read(DashboardMeasurement.PULSE, berlin, today, 5, now)[day]
            // Distinct raw identities are two measurements; FIT rollup is one -> (70+70+75)/3.
            assertEquals((70.0 + 70.0 + 75.0) / 3.0, value ?: Double.NaN, 0.001)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}
