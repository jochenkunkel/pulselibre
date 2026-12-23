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
import org.junit.Assert.assertEquals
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
    @Test fun fullLoaderPipelineMeasuresSqliteAggregationReadsAndCacheHitRate() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "trend-cache-full-measure-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val end = Instant.parse("2026-12-23T00:00:00Z")
            lateinit var delegate: DatabaseTrendCardReadPort
            CirqaDatabase(context).use { db ->
                for (day in 0 until 180) {
                    val noon = end.minusSeconds((day + 1L) * 86_400L).plusSeconds(12L * 3_600L)
                    val reading = """{"schema":1,"type":"reading","received_at_utc":"$noon","service":%d,"%s":%d}"""
                    assertTrue(db.insertLine(reading.format(6, "resting_bpm", 55L + (day % 6))))
                    assertTrue(db.insertLine(reading.format(7, "steps", 4_000L + (day % 9) * 250L)))
                }
                delegate = DatabaseTrendCardReadPort(context)
            }
            var reads = 0
            val counting = TrendCardReadPort { request -> reads++; delegate.read(request) }
            val loader = TrendCardDataLoader(counting)
            val today = java.time.LocalDate.of(2026, 12, 23)
            val zone = java.time.ZoneOffset.UTC
            val cold = ArrayList<Long>()
            repeat(10) {
                TrendCache.invalidate()
                val token = TrendCache.beginRefresh()
                val started = System.nanoTime()
                val result = loader.load(today, zone)
                val accepted = TrendCache.acceptIfCurrent(token, result, "measure:cirqa")
                cold += System.nanoTime() - started
                assertTrue(accepted != null && accepted === result)
            }
            assertEquals("one batched SQLite port read per cold refresh", 10, reads)
            val hits = ArrayList<Long>()
            repeat(500) {
                val started = System.nanoTime()
                val fresh = TrendCache.fresh(today = today, key = "measure:cirqa")
                hits += System.nanoTime() - started
                assertTrue(fresh != null)
            }
            assertEquals("cache hits perform no SQLite read", 10, reads)
            val sortedCold = cold.sorted()
            val sortedHits = hits.sorted()
            println(
                "TREND_CACHE_FULL_REFRESH_COST coldRuns=${cold.size} readCalls=$reads days=180 " +
                    "coldMedianMs=${String.format(Locale.ROOT, "%.3f", sortedCold[sortedCold.size / 2] / 1_000_000.0)} " +
                    "coldP95Ms=${String.format(Locale.ROOT, "%.3f", sortedCold[(sortedCold.size * 95) / 100] / 1_000_000.0)} " +
                    "cacheHits=${hits.size} cacheHitRate=${"%.2f".format(Locale.ROOT, hits.size.toDouble() / hits.size)} " +
                    "hitMedianUs=${String.format(Locale.ROOT, "%.1f", sortedHits[sortedHits.size / 2] / 1_000.0)} " +
                    "scope=sqlite_plus_aggregation_plus_cache_no_ui_no_energy"
            )
            assertTrue(sortedCold[sortedCold.size / 2] > 0L)
            assertEquals("full cold pipeline includes SQLite + pure aggregation cost",
                true, sortedCold[sortedCold.size / 2] >= sortedHits[sortedHits.size / 2])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun successfulRollupCommitInvalidatesAndRollbackDoesNot() {
        val db = android.database.sqlite.SQLiteDatabase.create(null)
        try {
            db.execSQL("""CREATE TABLE observations (device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
                value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER,
                PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))""")
            val zone = java.time.ZoneId.of("Europe/Berlin")
            val base = java.time.ZonedDateTime.of(2026, 12, 20, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
            for (i in 0 until 120) {
                db.execSQL("INSERT INTO observations VALUES('dev','heart_rate',?,?,'bpm','',?)",
                    arrayOf<Any>(base + i * 60_000L, 60.0 + i % 20, base + 120 * 60_000L))
            }
            val now = base + 3 * 86_400_000L
            TrendCache.invalidate()
            val before = TrendCache.currentGenerationForTest()
            assertTrue(ObservationRollups.update(db, zone, now) > 0)
            val afterSuccess = TrendCache.currentGenerationForTest()
            assertTrue("successful rollup commit advances generation", afterSuccess > before)
            assertEquals(0, ObservationRollups.update(db, zone, now))
            assertEquals("no committed changes -> no invalidation", afterSuccess, TrendCache.currentGenerationForTest())

            val late = base + 130 * 60_000L
            // received after the previous computed_at_ms makes the local day stale again
            db.execSQL("INSERT INTO observations VALUES('dev','heart_rate',?,?,'bpm','',?)",
                arrayOf<Any>(late, 99.0, now + 5_000L))
            db.execSQL("""CREATE TRIGGER fail_rollup_insert BEFORE INSERT ON observation_rollups
                BEGIN SELECT RAISE(ABORT, 'synthetic rollup failure'); END""")
            var failed = false
            try {
                ObservationRollups.update(db, zone, now + 2_000L)
            } catch (_: android.database.sqlite.SQLiteException) {
                failed = true
            }
            assertTrue(failed)
            assertEquals("rolled-back aggregation must not invalidate cache", afterSuccess, TrendCache.currentGenerationForTest())
        } finally {
            db.close()
            TrendCache.invalidate()
        }
    }

}
