package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.measureNanoTime

/** Batch-entrypoint regression and same-fixture comparison for #1200 AP07. */
@RunWith(AndroidJUnit4::class)
class ScienceDashboardBatchReadTest {
    private class DatabaseOpenCounts {
        private val counts = ConcurrentHashMap<String, Int>()
        fun opened(name: String) { counts.merge(name, 1, Int::plus) }
        fun get(name: String): Int = counts[name] ?: 0
        fun clear() = counts.clear()
    }

    private class IsolatedCountingContext(base: Context, private val root: File, private val counts: DatabaseOpenCounts) : ContextWrapper(base) {
        fun opens(name: String): Int = counts.get(name)
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase {
            counts.opened(name)
            return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
    }

    private data class BatchRun(val result: ScienceDashboardReadResult, val opens: Int, val legacyOpens: Int, val refreshes: Int)

    @Test fun batchReadMatchesLegacyOutputAndRemovesPerCardDatabaseCopyChecks() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "science-batch-read-").toFile()
        val counts = DatabaseOpenCounts()
        val context = IsolatedCountingContext(base, root, counts)
        val specs = listOf(
            ScienceSeriesLoader.HEART_RATE_BAND,
            ScienceSeriesLoader.HEART_RATE_BAND_ACTIVITY,
            ScienceSeriesLoader.DISTANCE_BAND,
            ScienceSeriesLoader.SPEED_BAND,
            ScienceSeriesLoader.SPO2_BAND,
            ScienceSeriesLoader.RESPIRATION_BAND,
            ScienceSeriesLoader.STRESS_BAND,
            ScienceSeriesLoader.HRV_BAND,
            ScienceSeriesLoader.RESTING_HR_BAND,
            ScienceSeriesLoader.HEART_RATE_LIVE,
            ScienceSeriesLoader.SPO2_LIVE,
            ScienceSeriesLoader.RESPIRATION_LIVE,
            ScienceSeriesLoader.STRESS_LIVE
        )
        val start = 1_800_000_000_000L
        val end = start + 30L * DAY_MS
        val aggregateSpecs = specs.filter { ScienceSeriesLoader.verifiedFitSource(it) == null }
        val fitMetricCount = specs.mapNotNull { ScienceSeriesLoader.verifiedFitSource(it)?.metric }.distinct().size
        val legacyExpectedOpens = 1 + aggregateSpecs.size + fitMetricCount

        try {
            seed(context, specs, start, end)
            val repository = HistoricalObservationRepository(context)

            counts.clear()
            val oldBatch = legacyBatch(context, repository, specs, end - DAY_MS, end)
            assertNotNull(oldBatch.result.series)
            assertEquals(legacyExpectedOpens, oldBatch.opens)
            assertEquals(legacyExpectedOpens, oldBatch.legacyOpens)
            assertEquals(1, oldBatch.refreshes)

            counts.clear()
            val newBatch = batch(context, repository, specs, end - DAY_MS, end)
            assertNotNull(newBatch.result.series)
            assertEquals(1, newBatch.opens)
            assertEquals(1, newBatch.legacyOpens)
            assertEquals(1, newBatch.refreshes)
            assertEquals(oldBatch.result.inventory, newBatch.result.inventory)
            assertEquals(oldBatch.result.series, newBatch.result.series)
            assertTrue(newBatch.result.series!!.getValue(ScienceSeriesLoader.RESPIRATION_LIVE.key).points.any {
                it.quality == SeriesQuality.STATUS
            })
            assertTrue(newBatch.result.series.getValue(ScienceSeriesLoader.HRV_BAND.key).points.isNotEmpty())
            assertTrue(newBatch.result.series.getValue(ScienceSeriesLoader.STRESS_LIVE.key).points.isNotEmpty())

            val ranges = listOf(1L * DAY_MS, 7L * DAY_MS, 30L * DAY_MS)
            for (windowMs in ranges) {
                val oldWarm = legacyBatch(context, repository, specs, end - windowMs, end)
                val newWarm = batch(context, repository, specs, end - windowMs, end)
                assertEquals(oldWarm.result, newWarm.result)

                val oldTimes = ArrayList<Long>()
                val newTimes = ArrayList<Long>()
                repeat(3) {
                    lateinit var oldResult: ScienceDashboardReadResult
                    oldTimes += measureNanoTime {
                        oldResult = legacyBatch(context, repository, specs, end - windowMs, end).result
                    }
                    lateinit var newResult: ScienceDashboardReadResult
                    newTimes += measureNanoTime {
                        newResult = batch(context, repository, specs, end - windowMs, end).result
                    }
                    assertEquals("$windowMs ms output parity", oldResult, newResult)
                }
                println(
                    "SCIENCE_BATCH_BENCH windowHours=${windowMs / 3_600_000L} repetitions=3 " +
                        "legacyMedianMs=${medianMs(oldTimes)} batchMedianMs=${medianMs(newTimes)} " +
                        "legacyMainOpens=$legacyExpectedOpens batchMainOpens=1 " +
                        "legacyCopyChecks=$legacyExpectedOpens batchCopyChecks=1 refreshPerBatch=1"
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun legacyBatch(
        context: Context,
        repository: HistoricalObservationRepository,
        specs: List<ScienceSeriesSpec>,
        startMs: Long,
        endMs: Long
    ): BatchRun {
        var inventory = CaptureInventory.EMPTY
        var refreshes = 0
        val series = UnifiedMeasurements.retryWhileBusy {
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                inventory = CaptureInventory.load(database.readableDatabase)
                UnifiedMeasurements(database.writableDatabase).refreshForRead()
                refreshes++
                val fitRead = HashMap<ScienceFitSeriesAdapter.Metric, List<HistoricalObservation>>()
                specs.associate { spec ->
                    val fit = ScienceSeriesLoader.verifiedFitSource(spec)
                    val data = if (fit != null) {
                        val rows = fitRead.getOrPut(fit.metric) {
                            ScienceFitSeriesAdapter.readVerifiedObservations(repository, fit.metric, startMs, endMs + 1)
                        }
                        ScienceFitSeriesAdapter.verifiedSeries(fit.metric, rows, startMs, endMs + 1, fit.kind)
                    } else {
                        ScienceSeriesLoader.load(repository, spec, startMs, endMs)
                    }
                    spec.key to data
                }
            }
        }
        val isolated = context as IsolatedCountingContext
        return BatchRun(
            ScienceDashboardReadResult(inventory, series),
            opens = isolated.opens("cirqa_measurements.db"),
            legacyOpens = isolated.opens("pulslibre_readings.db"),
            refreshes = refreshes
        )
    }

    private fun batch(
        context: Context,
        repository: HistoricalObservationRepository,
        specs: List<ScienceSeriesSpec>,
        startMs: Long,
        endMs: Long
    ): BatchRun {
        var refreshes = 0
        val result = repository.readScienceDashboard(startMs, endMs, specs, isCurrent = { true }) {
            refreshes++
        }
        val isolated = context as IsolatedCountingContext
        return BatchRun(
            result,
            opens = isolated.opens("cirqa_measurements.db"),
            legacyOpens = isolated.opens("pulslibre_readings.db"),
            refreshes = refreshes
        )
    }

    private fun seed(context: Context, specs: List<ScienceSeriesSpec>, startMs: Long, endMs: Long) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val database = helper.writableDatabase
            UnifiedMeasurements(database).refreshForRead()
            ObservationRollups.ensureSchema(database)
            LiveRollups.ensureSchema(database)
            database.beginTransaction()
            try {
                val insert = database.compileStatement(
                    """INSERT INTO unified_measurements
                       (origin, device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms, fit_message, display_duplicate)
                       VALUES(?, 'science-fixture', ?, ?, ?, ?, ?, ?, NULL, 0)"""
                )
                val rawSpecs = specs.filter { ScienceSeriesLoader.verifiedFitSource(it) == null }
                val minuteCount = ((endMs - startMs) / 60_000L).toInt()
                for (minute in 0 until minuteCount) {
                    val atMs = startMs + minute * 60_000L
                    for (spec in rawSpecs) {
                        insert.clearBindings()
                        insert.bindString(1, if (spec.origin == MeasurementOrigin.BAND) "band" else "live")
                        insert.bindString(2, spec.metric)
                        insert.bindLong(3, atMs)
                        insert.bindDouble(4, valueFor(spec))
                        insert.bindString(5, spec.unit)
                        insert.bindString(6, "${spec.key}-$minute")
                        insert.bindLong(7, atMs)
                        insert.executeInsert()
                    }
                }
                val respiration = specs.single { it == ScienceSeriesLoader.RESPIRATION_LIVE }
                listOf(-100.0, -200.0, -300.0, -7.0).forEachIndexed { index, value ->
                    insert.clearBindings()
                    insert.bindString(1, "live")
                    insert.bindString(2, respiration.metric)
                    insert.bindLong(3, startMs + index * 1_000L)
                    insert.bindDouble(4, value)
                    insert.bindString(5, respiration.unit)
                    insert.bindString(6, "resp-flag-$index")
                    insert.bindLong(7, startMs + index * 1_000L)
                    insert.executeInsert()
                }
                insertRollups(database, startMs, endMs)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        }
    }

    private fun insertRollups(database: SQLiteDatabase, startMs: Long, endMs: Long) {
        database.execSQL(
            "INSERT OR REPLACE INTO ${ObservationRollups.STATE_TABLE}(key,value) VALUES('raw_cutoff_ms',?)",
            arrayOf(endMs)
        )
        database.execSQL(
            "INSERT OR REPLACE INTO ${ObservationRollups.STATE_TABLE}(key,value) VALUES('live_cutoff_ms',?)",
            arrayOf(endMs)
        )
        val statement: SQLiteStatement = database.compileStatement(
            """INSERT OR REPLACE INTO ${ObservationRollups.TABLE}
               (device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,value_count,value_sum,value_min,value_max,
                first_ms,last_ms,last_value,aggregation_version,computed_at_ms)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"""
        )
        val live = database.compileStatement(
            """INSERT OR REPLACE INTO ${LiveRollups.TABLE}
               (device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,value_count,value_sum,value_min,value_max,
                first_ms,last_ms,last_value,aggregation_version,computed_at_ms)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"""
        )
        var day = startMs
        while (day < endMs) {
            bindRollup(statement, day, "hrv", "ms", 24, 900.0)
            bindRollup(live, day, "stress", "device_scale", 24, 42.0)
            day += DAY_MS
        }
    }

    private fun bindRollup(statement: SQLiteStatement, startMs: Long, metric: String, unit: String, tier: Int, value: Double) {
        statement.clearBindings()
        statement.bindString(1, "science-fixture")
        statement.bindString(2, metric)
        statement.bindString(3, unit)
        statement.bindLong(4, tier.toLong())
        statement.bindLong(5, startMs)
        statement.bindLong(6, startMs + DAY_MS)
        statement.bindLong(7, 60)
        statement.bindDouble(8, value * 60)
        statement.bindDouble(9, value)
        statement.bindDouble(10, value)
        statement.bindLong(11, startMs)
        statement.bindLong(12, startMs + DAY_MS - 1)
        statement.bindDouble(13, value)
        statement.bindLong(14, ObservationRollups.AGGREGATION_VERSION.toLong())
        statement.bindLong(15, startMs + DAY_MS)
        statement.executeInsert()
    }

    private fun valueFor(spec: ScienceSeriesSpec): Double = when (spec.metric) {
        "spo2", "spo2_percent" -> 96.0
        "respiration", "breaths_per_min" -> 15.0
        "stress" -> 42.0
        "current_day_resting_heart_rate" -> 60.0
        else -> 70.0
    }

    private fun medianMs(valuesNanos: List<Long>): String {
        val sorted = valuesNanos.sorted()
        return "%.3f".format(java.util.Locale.US, sorted[sorted.size / 2] / 1_000_000.0)
    }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}
