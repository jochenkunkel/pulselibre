package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent control-review probes for #1465 on ee4513e3.
 * Synthetic isolated data only; additive tests, no product-code changes.
 */
@RunWith(AndroidJUnit4::class)
class Dashboard1465ControlReviewInstrumentedTest {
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1465-control-$label-").toFile()
        val ctx = IsolatedContext(base, root, "dash1465control-${System.nanoTime()}")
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

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test
    fun nightAndHrvTilesKeepSubGapBottomMarginOnInitialRenderAndReuse() {
        val ctx = isolated("margins")
        try {
            val view = DashboardOverviewView(ctx)
            view.render(emptyList())
            val expected = (8 * ctx.resources.displayMetrics.density + 0.5f).toInt()
            val night = view.findViewWithTag<View>("dashboard_night_oxygen_insights")
            val hrv = view.findViewWithTag<View>("dashboard_hrv")
            assertNotNull("night card missing", night)
            assertNotNull("HRV card missing", hrv)
            assertEquals(
                "night tile must keep the previous 8dp bottom gap on first render",
                expected,
                (night!!.layoutParams as LinearLayout.LayoutParams).bottomMargin,
            )
            assertEquals(
                "HRV tile must keep the previous 8dp bottom gap on first render",
                expected,
                (hrv!!.layoutParams as LinearLayout.LayoutParams).bottomMargin,
            )

            // A second render exercises the tile reuse path.
            view.render(emptyList())
            val nightReused = view.findViewWithTag<View>("dashboard_night_oxygen_insights")
            val hrvReused = view.findViewWithTag<View>("dashboard_hrv")
            assertSame("night tile should be reused", night, nightReused)
            assertSame("HRV tile should be reused", hrv, hrvReused)
            assertEquals(expected, (nightReused!!.layoutParams as LinearLayout.LayoutParams).bottomMargin)
            assertEquals(expected, (hrvReused!!.layoutParams as LinearLayout.LayoutParams).bottomMargin)
        } finally {
            SleepCardCache.invalidate()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun sleepTileReuseResetsMetricValueAfterSleepDataBecomesEmpty() {
        val ctx = isolated("sleep-stale")
        val points = AtomicReference<List<ProjectionPoint>>(emptyList())
        val port = SleepStageReadPort { points.get() }
        try {
            SleepCardCache.invalidate()
            val view = DashboardOverviewView(ctx, port)
            fun renderAndAwaitNights(expectedEmpty: Boolean) {
                view.render(emptyList())
                val deadline = System.currentTimeMillis() + 8_000L
                var ready = false
                while (System.currentTimeMillis() < deadline) {
                    val nights = SleepCardCache.snapshot().nights?.first
                    if (nights != null && nights.isEmpty() == expectedEmpty) { ready = true; break }
                    Thread.sleep(30)
                }
                assertTrue("sleep cache did not publish expectedEmpty=$expectedEmpty", ready)
                // Standalone view is not attached; re-render to apply the published cache synchronously.
                view.render(emptyList())
            }

            renderAndAwaitNights(expectedEmpty = true)
            val baseline = view.findViewWithTag<View>("dashboard_metric_Schlaf")!!
                .findViewWithTag<TextView>("metric_value")!!.text.toString()

            val now = System.currentTimeMillis()
            points.set(listOf(
                ProjectionPoint(now - 3_600_000L, 1.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
                ProjectionPoint(now - 1_800_000L, 2.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
            ))
            SleepCardCache.invalidate()
            renderAndAwaitNights(expectedEmpty = false)
            val withSleep = view.findViewWithTag<View>("dashboard_metric_Schlaf")!!
                .findViewWithTag<TextView>("metric_value")!!.text.toString()
            assertNotEquals("non-empty sleep nights should change the sleep tile headline", baseline, withSleep)
            assertNotNull("sleep stages should have rendered", view.findViewWithTag<View>("sleep_origin_title"))

            // Delete/retention removes all nights; refreshing the reused tile must restore the original metric value.
            points.set(emptyList())
            SleepCardCache.invalidate()
            renderAndAwaitNights(expectedEmpty = true)
            assertTrue("sleep stages box must be hidden after empty nights",
                view.findViewWithTag<View>("sleep_band_stages")?.visibility != View.VISIBLE)
            // One more render while the cache stays empty exercises the reuse guard.
            view.render(emptyList())
            val afterEmpty = view.findViewWithTag<View>("dashboard_metric_Schlaf")!!
                .findViewWithTag<TextView>("metric_value")!!.text.toString()
            assertEquals(
                "reused sleep tile must restore the original metric value after all nights are gone",
                baseline,
                afterEmpty,
            )
        } finally {
            SleepCardCache.invalidate()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun b6SameInstantAndValueLiveAndFitStillMustRemainDistinctOn1465() {
        val ctx = isolated("b6-same-instant")
        val today = LocalDate.of(2026, 12, 30)
        val now = today.atTime(12, 0).atZone(berlin).toInstant()
        val sharedInstant = today.atTime(10, 0).atZone(berlin).toInstant()
        val later = sharedInstant.plusSeconds(600)
        try {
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
}
