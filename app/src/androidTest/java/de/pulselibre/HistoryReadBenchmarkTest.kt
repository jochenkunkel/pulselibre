package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reproducible timing of the History read path ([CirqaHistoryReader.read]) on a large SYNTHETIC database
 * (1 year of 1-minute band data in 365 FIT sources, ~1 M values per table, plus 7 days of 1-minute live readings).
 * No real health data is used. Opt-in only, because it takes minutes:
 *
 *   adb -s <emulator> shell am instrument -w -e class de.pulselibre.HistoryReadBenchmarkTest -e perfBenchmark true \
 *       de.pulselibre.test/de.pulselibre.GermanTestRunner
 *
 * Results are printed to logcat (tag `PulseLibreBench`) and to the instrumentation status output.
 */
@RunWith(AndroidJUnit4::class)
class HistoryReadBenchmarkTest {
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val days = 365
    private val liveDays = 7

    @Test fun historyReadTimings() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("perfBenchmark") == "true")
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "history-bench-").toFile()
        val context = isolated(base, root)
        try {
            val populateMs = measure { populate(context) }
            report("populate synthetic db: ${populateMs} ms")
            // First read builds the derived unified table once; not part of a range switch.
            report("first read (builds derived table): ${measure { CirqaHistoryReader(context).read(HistoryRange.DAY, now) }} ms")
            report("second read (warm): ${measure { CirqaHistoryReader(context).read(HistoryRange.DAY, now) }} ms")
            val switches = listOf(HistoryRange.DAY to 0, HistoryRange.WEEK to 0, HistoryRange.DAY to 0,
                HistoryRange.DAY to 1, HistoryRange.DAY to 2, HistoryRange.DAY to 3, HistoryRange.WEEK to 1,
                HistoryRange.MONTH to 0)
            val totals = ArrayList<Long>()
            for ((range, offset) in switches) {
                val ms = measure { CirqaHistoryReader(context).read(range, now, offset) }
                totals += ms
                report("switch read $range offset=$offset: $ms ms")
            }
            report("switch read median: ${totals.sorted()[totals.size / 2]} ms, sum: ${totals.sum()} ms")
            phases(context)
        } finally {
            root.deleteRecursively()
        }
    }

    /** Times every phase of one DAY read separately, using the same calls as [CirqaHistoryReader]. */
    private fun phases(context: Context) {
        val end = now
        val start = HistoryRange.DAY.startAt(end)
        val s = start.toEpochMilli(); val e = end.toEpochMilli()
        repeat(2) { round ->
            CirqaDatabase(context).use { helper ->
                report("[$round] phase ensureHistoricalStoreCopied: ${measure { helper.ensureHistoricalStoreCopied() }} ms")
                val db = helper.writableDatabase
                val unified = UnifiedMeasurements(db)
                report("[$round] phase refreshForRead: ${measure { unified.refreshForRead() }} ms")
                report("[$round] phase fit summary: ${measure { FitHistoryReader(context).summary(unified, start, end) }} ms")
                report("[$round] phase rollups: ${measure { ObservationRollups.forDisplay(db, s, e); LiveRollups.forDisplay(db, s, e) }} ms")
                report("[$round] phase resting candidates: ${measure { unified.restingPulseCandidates(s, e, 0) }} ms")
                report("[$round] phase chart series: ${measure { unified.historyChartSeries(s, e, HistoryResolution.forRange(HistoryRange.DAY)) }} ms")
                report("[$round] phase dailySummary: ${measure { unified.dailySummary(s, e, 0) }} ms")
                report("[$round] phase metric counts: ${measure {
                    unified.historyMetricCount("bpm", MeasurementOrigin.LIVE, s, e)
                    unified.historyMetricCount("heart_rate", MeasurementOrigin.BAND, s, e) }} ms")
                for ((label, sql) in listOf(
                    "latest" to "SELECT MAX(measured_at_ms) FROM unified_measurements WHERE origin = 'band' AND metric = 'heart_rate' AND measured_at_ms <= 9999999999999",
                    "metricCount" to "SELECT COUNT(*) FROM unified_measurements WHERE origin = 'live' AND metric = 'bpm' AND measured_at_ms >= 0 AND measured_at_ms <= 1 AND display_duplicate = 0",
                    "signature" to "SELECT COUNT(*) FROM fit_generation_observations"
                )) db.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { c ->
                    while (c.moveToNext()) report("plan $label: ${c.getString(3)}")
                }
            }
        }
    }

    private fun populate(context: Context) {
        val startMs = now.toEpochMilli() - days * 86_400_000L
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied() // empty legacy store: records the (empty) one-time copy first
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                db.execSQL("""WITH RECURSIVE d(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM d WHERE n < ${days - 1})
                    INSERT INTO fit_sources SELECT printf('%064x', n + 1), 1000, 'synthetic/' || n || '.fit', 0, 'bench', 'bench' FROM d""")
                db.execSQL("""WITH RECURSIVE d(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM d WHERE n < ${days - 1})
                    INSERT INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                        output_digest, output_count, decoded_field_count, completed_at_ms)
                    SELECT printf('%064x', n + 100000), printf('%064x', n + 1), 'bench', 'bench', printf('%064x', 0), 2832, 0, 0 FROM d""")
                db.execSQL("""INSERT INTO fit_active_generations(source_sha256, generation_id)
                    SELECT source_sha256, generation_id FROM fit_decoder_generations""")
                // heart_rate every minute, respiration every 2, stress every 3, SpO2 every 15 minutes.
                db.execSQL("DROP TABLE IF EXISTS temp.bench_rows")
                db.execSQL("""CREATE TEMP TABLE bench_rows AS
                    WITH RECURSIVE m(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM m WHERE n < ${days * 1440 - 1})
                    SELECT n, 'heart_rate' AS metric, 'bpm' AS unit, 50 + (n * 7) % 60 AS value FROM m
                    UNION ALL SELECT n, 'respiration', 'breaths/min', 10 + n % 8 FROM m WHERE n % 2 = 0
                    UNION ALL SELECT n, 'stress', 'device_scale', (n * 13) % 100 FROM m WHERE n % 3 = 0
                    UNION ALL SELECT n, 'spo2', 'percent', 90 + n % 10 FROM m WHERE n % 15 = 0""")
                db.execSQL("""INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                    SELECT 'cirqa-fit', metric, $startMs + n * 60000, value, unit, metric || '-' || n, NULL FROM temp.bench_rows""")
                db.execSQL("""INSERT INTO fit_observation_provenance(sample_id, device_id, metric, measured_at_ms, source_sha256,
                        record_ordinal, global_message_number, field_number, quality, decoder_version)
                    SELECT metric || '-' || n, 'cirqa-fit', metric, $startMs + n * 60000, printf('%064x', n / 1440 + 1),
                        n % 1440, 55, 27, 'PROFILE_VALID', 'bench' FROM temp.bench_rows""")
                db.execSQL("""INSERT INTO fit_generation_observations(generation_id, sample_id, device_id, metric, measured_at_ms,
                        value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                    SELECT printf('%064x', n / 1440 + 100000), metric || '-' || n, 'cirqa-fit', metric, $startMs + n * 60000,
                        value, unit, NULL, n % 1440, 55, 27, 'PROFILE_VALID', 'DIRECT' FROM temp.bench_rows""")
                db.execSQL("DROP TABLE temp.bench_rows")
                val liveStart = now.toEpochMilli() - liveDays * 86_400_000L
                db.execSQL("""WITH RECURSIVE m(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM m WHERE n < ${liveDays * 1440 - 1})
                    INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                    SELECT printf('%064x', n), strftime('%Y-%m-%dT%H:%M:%SZ', ($liveStart + n * 60000) / 1000, 'unixepoch'), NULL,
                        'reading', 6, '{"schema":1,"type":"reading","service":6,"received_at_utc":"' ||
                        strftime('%Y-%m-%dT%H:%M:%SZ', ($liveStart + n * 60000) / 1000, 'unixepoch') || '","bpm":' || (55 + n % 50) || '}'
                    FROM m""")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    private inline fun measure(block: () -> Unit): Long {
        val t = SystemClock.elapsedRealtime(); block(); return SystemClock.elapsedRealtime() - t
    }

    private fun report(line: String) {
        Log.i("PulseLibreBench", line)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", "$line\n") })
    }

    private fun isolated(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, "databases/$name").also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: android.database.sqlite.SQLiteDatabase.CursorFactory?) =
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: android.database.sqlite.SQLiteDatabase.CursorFactory?,
            errorHandler: android.database.DatabaseErrorHandler?) =
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
