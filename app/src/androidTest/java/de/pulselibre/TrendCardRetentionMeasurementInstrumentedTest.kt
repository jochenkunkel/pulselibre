package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Isolated SQLite micro-measurement of one complete `DatabaseTrendCardReadPort` refresh (no UI, no rendering, no
 * hardware/energy claim). Complements the pure aggregation measurement in JVM `TrendCardRetentionCostTest`.
 */
@RunWith(AndroidJUnit4::class)
class TrendCardRetentionMeasurementInstrumentedTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    @Test fun completeIsolatedTrendCardReadCostIsMeasuredWithoutChangingProductionPaths() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "trend-retention-measure-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val end = Instant.parse("2026-12-23T00:00:00Z")
            val first = end.minusSeconds(180L * 86_400L)
            fun reading(at: Instant, service: Int, field: String, value: Long) =
                """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$field":$value}"""
            CirqaDatabase(context).use { db ->
                for (day in 0 until 180) {
                    val noon = end.minusSeconds((day + 1L) * 86_400L).plusSeconds(12L * 3_600L)
                    assertTrue(db.insertLine(reading(noon, 6, "resting_bpm", 55L + (day % 6))))
                    assertTrue(db.insertLine(reading(noon, 7, "steps", 4_000L + (day % 9) * 250L)))
                }
            }
            val request = TrendCardReadRequest(
                historyStart = first,
                completeDaysEnd = end,
                stepsWithTodayEnd = end.plusSeconds(86_400L),
                bandWeekStartMs = end.minusSeconds(7L * 86_400L).toEpochMilli(),
                bandWeekEndMs = end.toEpochMilli(),
            )
            val port = DatabaseTrendCardReadPort(context)
            repeat(5) {
                val result = port.read(request)
                assertTrue(result.restingPulseRows.isNotEmpty() && result.stepsRows.isNotEmpty())
            }
            val samples = ArrayList<Long>()
            repeat(25) {
                val started = System.nanoTime()
                val result = port.read(request)
                samples += System.nanoTime() - started
                assertTrue(result.restingPulseRows.isNotEmpty() && result.stepsRows.isNotEmpty())
            }
            val sorted = samples.sorted()
            val medianMs = sorted[sorted.size / 2] / 1_000_000.0
            val p95Ms = sorted[(sorted.size * 95) / 100] / 1_000_000.0
            val maxMs = sorted.last() / 1_000_000.0
            println(
                "TREND_CACHE_SQLITE_READ_COST runs=${samples.size} days=180 " +
                    "medianMs=${String.format(Locale.ROOT, "%.3f", medianMs)} " +
                    "p95Ms=${String.format(Locale.ROOT, "%.3f", p95Ms)} " +
                    "maxMs=${String.format(Locale.ROOT, "%.3f", maxMs)} " +
                    "scope=isolated_sqlite_full_port_read_no_ui_no_energy"
            )
            assertTrue("measured isolated read cost must be positive", medianMs > 0.0)
        } finally {
            root.deleteRecursively()
        }
    }
}
