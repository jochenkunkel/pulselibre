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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Agent-3 follow-up probes for #1436 cross-file FIT duplicates, device selection and raw/rollup transitions. */
@RunWith(AndroidJUnit4::class)
class Dashboard1418CrossFileIdentityFollowupInstrumentedTest {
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "ap2-1436-followup-$label-").toFile()
        val ctx = IsolatedContext(base, root, "ap21436followup-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun fit(
        device: String,
        sample: String,
        sourceSha: String,
        at: Instant,
        value: Double,
        origin: String = "DIRECT",
    ) = HistoricalObservation(
        deviceId = device, metric = "heart_rate", measuredAt = at, value = value, unit = "bpm", sampleId = sample,
        receivedAt = at.plusSeconds(1),
        provenance = HistoricalObservation.Provenance(
            sourceFileSha256 = sourceSha.repeat(64), recordOrdinal = 7, globalMessageNumber = 20, fieldNumber = 3,
            quality = "PROFILE_VALID", decoderVersion = "decoder-1", timestampOrigin = origin,
        ),
    )

    private class MutableTypedFitPort(var observations: List<HistoricalObservation>) : FitHistoryReadPort {
        override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot {
            val deduped = CrossFileDuplicates.countOnce(observations)
            val rows = deduped.map { ProjectionPoint(it.measuredAt.toEpochMilli(), it.value, it.unit) }
            return FitHistoryWindowSnapshot(
                rows = rows, available = observations.isNotEmpty(), truncated = false,
                newest = observations.maxOfOrNull { it.measuredAt }, kinds = emptyMap(), duplicates = 0,
            )
        }

        override fun latest(request: FitHistoryLatestRequest): Instant? =
            observations.map { it.measuredAt }.filter { !it.isAfter(request.notAfter) }.maxOrNull()

        override fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot =
            FitHistoryTypedWindowSnapshot(
                observations = observations, available = observations.isNotEmpty(), truncated = false,
                newest = observations.maxOfOrNull { it.measuredAt }, kinds = emptyMap(), duplicates = 0,
            )
    }

    private fun pulseStats(ctx: IsolatedContext, port: FitHistoryReadPort, today: LocalDate, now: Instant): DashboardTileStatistics {
        val insight = TileInsightReader(ctx, fitReaderFactory = { FitHistoryReader(port) })
            .read(DashboardMeasurement.PULSE, berlin, now)
        val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
        return DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
    }

    @Test
    fun crossFileDuplicateChangesAndDeletionsKeepOneMeasurement() {
        val ctx = isolated("changes")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val a = fit("band-A", "sample-a", "a", at, 70.0)
        val b = fit("band-A", "sample-b", "b", at, 70.0)
        val port = MutableTypedFitPort(listOf(a, b))
        try {
            assertEquals(1, pulseStats(ctx, port, today, now).todayCount)
            assertEquals(1, DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                fitReaderFactory = { FitHistoryReader(port) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today.plusDays(1), 2, now).sampleCounts[today])

            // Delete the smaller source copy: the remaining source is still one measurement.
            port.observations = listOf(b)
            val remaining = pulseStats(ctx, port, today, now)
            assertEquals(1, remaining.todayCount)
            assertEquals(70.0, remaining.todayAverage.value!!, 0.0)

            // Delete both: no measurement remains.
            port.observations = emptyList()
            assertEquals(0, pulseStats(ctx, port, today, now).todayCount)

            // A changed value is a different measurement (at a later time so no same-instant conflict).
            port.observations = listOf(a, fit("band-A", "sample-b2", "b", at.plusSeconds(60), 72.0))
            val changed = pulseStats(ctx, port, today, now)
            assertEquals(2, changed.todayCount)
            assertEquals(71.0, changed.todayAverage.value!!, 1e-9)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun sameFileRepeatsUnknownOriginAndDifferentDevicesAreNotCrossFileDeduplicated() {
        val ctx = isolated("not-duplicates")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val at = today.atTime(10, 0).atZone(berlin).toInstant()
        val port = MutableTypedFitPort(emptyList())
        try {
            // Same source file repeats are preserved even with equal time/value.
            port.observations = listOf(
                fit("band-A", "same-file-1", "a", at, 70.0),
                fit("band-A", "same-file-2", "a", at, 70.0),
            )
            assertEquals(2, pulseStats(ctx, port, today, now).todayCount)

            // Unknown time origin is not eligible for cross-file duplicate merging.
            port.observations = listOf(
                fit("band-A", "unknown-a", "a", at, 70.0, origin = "UNKNOWN"),
                fit("band-A", "unknown-b", "b", at, 70.0, origin = "UNKNOWN"),
            )
            assertEquals(2, pulseStats(ctx, port, today, now).todayCount)

            // Different devices are distinct series even at identical time/value and equal source-file bytes.
            port.observations = listOf(
                fit("band-A", "dev-a", "a", at, 70.0),
                fit("band-B", "dev-b", "b", at, 70.0),
            )
            val devices = pulseStats(ctx, port, today, now)
            assertEquals(2, devices.todayCount)
            assertEquals(70.0, devices.todayAverage.value!!, 0.0)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun rawAndRollupTransitionUsesDedupedCountAndExistingDeviceSelectionStaysExclusive() {
        val ctx = isolated("raw-rollup-device")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val yesterday = today.minusDays(1)
        val at = yesterday.atTime(10, 0).atZone(berlin).toInstant()
        val a = fit("band-A", "sample-a", "a", at, 70.0)
        val b = fit("band-A", "sample-b", "b", at, 70.0)
        val port = MutableTypedFitPort(listOf(a, b))
        val dayStart = yesterday.atStartOfDay(berlin).toInstant().toEpochMilli()
        val dayEnd = today.atStartOfDay(berlin).toInstant().toEpochMilli()
        val rollup = DashboardRollupDay(
            "band-A", "heart_rate", "bpm", dayStart, dayEnd,
            count = 1, sum = 70.0, min = 70.0, max = 70.0,
            lastMs = at.toEpochMilli(), lastValue = 70.0, fit = true,
        )
        try {
            // Raw completed day with cross-file duplicate -> one sample.
            val raw = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                fitReaderFactory = { FitHistoryReader(port) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today, 2, now)
            assertEquals(70.0, raw.values[yesterday]!!, 0.0)
            assertEquals(1, raw.sampleCounts[yesterday])

            // Same day also has a covered FIT rollup: raw origin wins, rollup is not added to it.
            val mixed = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                rollupReadPort = DashboardRollupReadPort { _, _, _, _ -> listOf(rollup) },
                fitReaderFactory = { FitHistoryReader(port) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today, 2, now)
            assertEquals(70.0, mixed.values[yesterday]!!, 0.0)
            assertEquals(1, mixed.sampleCounts[yesterday])

            // After raw deletion, the exact covered day rollup supplies the same one sample.
            port.observations = emptyList()
            val compacted = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                rollupReadPort = DashboardRollupReadPort { _, _, _, _ -> listOf(rollup) },
                fitReaderFactory = { FitHistoryReader(port) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today, 2, now)
            assertEquals(70.0, compacted.values[yesterday]!!, 0.0)
            assertEquals(1, compacted.sampleCounts[yesterday])
            assertTrue(yesterday in compacted.rollupDays)

            // Canonical device selection remains exclusive and ignores the FIT series.
            val canonicalAt = yesterday.atTime(11, 0).atZone(berlin).toInstant()
            DatabaseCanonicalObservationStore(ctx).use { store ->
                assertTrue(store.appendAtomic(listOf(
                    CanonicalObservationRecord("band-A", "heart_rate", canonicalAt.toEpochMilli(), 82.0, "bpm", "canon-1", canonicalAt.toEpochMilli() + 100),
                )).committed)
            }
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, "band-A"))
            val canonicalPort = MutableTypedFitPort(listOf(a, b))
            val canonicalSeries = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> emptyList() },
                fitReaderFactory = { FitHistoryReader(canonicalPort) },
            ).readSeries(DashboardMeasurement.PULSE, berlin, today, 2, now)
            assertNotNull(canonicalSeries.values[yesterday])
            assertEquals(82.0, canonicalSeries.values[yesterday]!!, 0.0)
            assertEquals(1, canonicalSeries.sampleCounts[yesterday])
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}
