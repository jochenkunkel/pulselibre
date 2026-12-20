package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteFullException
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in, reproducible timing of the synthetic SQLite history read path. The default fixture is about one million
 * historical observations (365 days); `perfHistoryDays` also accepts 37, 730, 1825, or 3650 days. Larger fixtures require
 * an explicit `perfMaxDatabaseBytes` budget. Results contain aggregate timings and resource sizes, never sample data.
 *
 * Example on an explicitly selected API-35 emulator after installing the app and test APKs:
 * `adb -s "$ANDROID_SERIAL" shell am instrument -w -e class de.pulselibre.HistoryReadBenchmarkTest -e perfBenchmark true -e perfHistoryDays 365 -e perfRepetitions 5 -e perfCommit <sha> -e perfDeviceAlias api35-emulator de.pulselibre.test/de.pulselibre.GermanTestRunner`
 */
@RunWith(AndroidJUnit4::class)
class HistoryReadBenchmarkTest {
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val args get() = InstrumentationRegistry.getArguments()

    /** The representative SELECT shapes emitted by the opt-in benchmark, also compiled by a normal instrumentation test. */
    @Test
    fun phaseQueryPlansCompileAgainstIsolatedAndroidSchema() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "history-query-plan-").toFile()
        try {
            CirqaDatabase(isolated(base, root)).use { helper ->
                helper.ensureHistoricalStoreCopied()
                val db = helper.writableDatabase
                UnifiedMeasurements(db).refreshForRead()
                ObservationRollups.ensureSchema(db)
                LiveRollups.ensureSchema(db)
                phaseQueryPlans().forEach { (label, sql) ->
                    db.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { rows ->
                        assertTrue("$label returned no SQLite query-plan rows", rows.moveToFirst())
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun historyReadTimings() {
        assumeTrue(args.getString("perfBenchmark") == "true")
        val config = BenchmarkConfig.from(args)
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "history-bench-").toFile()
        try {
            if (root.usableSpace < config.maxDatabaseBytes + MIN_FREE_RESERVE_BYTES) {
                blockForResources("insufficient_initial_space", root.usableSpace,
                    config.maxDatabaseBytes + MIN_FREE_RESERVE_BYTES)
            }
            val context = isolated(base, root)
            reportRunMetadata(config, root)
            val populateNanos = measureNanos { populate(context, root, config) }
            report("fixture_build wall_ms=${ms(populateNanos)} footprint=${footprint(context)}")
            if (root.usableSpace < MIN_READ_RESERVE_BYTES) {
                blockForResources("insufficient_read_reserve", root.usableSpace, MIN_READ_RESERVE_BYTES)
            }

            val counts = rowCounts(context)
            val expectedRows = observationCount(config.historyDays)
            assertEquals("synthetic observation count", expectedRows, counts.observations)
            assertEquals("generation observation count", expectedRows, counts.generationObservations)
            assertEquals("FIT source count", config.historyDays.toLong(), counts.fitSources)
            assertEquals("active generation count", config.historyDays.toLong(), counts.activeGenerations)
            assertEquals("synthetic live event count", (LIVE_DAYS * MINUTES_PER_DAY).toLong(), counts.events)
            report("fixture_rows logical_observations=${counts.observations} " +
                "generation_observations=${counts.generationObservations} events=${counts.events} " +
                "fit_sources=${counts.fitSources} active_generations=${counts.activeGenerations}")

            val reader = CirqaHistoryReader(context)
            val first = timedRead("first_read_projection_cold", 0) { reader.read(HistoryRange.DAY, now) }
            reportSample(first)
            val expectedResults = HashMap<String, String>()
            val scenarios = scenarios()
            scenarios.forEach { scenario ->
                var resultDigest: String? = null
                repeat(config.repetitions) { index ->
                    val sample = timedRead(scenario.name, index + 1) {
                        reader.read(scenario.range, now, scenario.offset, scenario.sections)
                    }
                    reportSample(sample)
                    if (resultDigest == null) resultDigest = sample.resultDigest
                    else assertEquals("${scenario.name} produced a different result", resultDigest, sample.resultDigest)
                }
                expectedResults[scenario.name] = checkNotNull(resultDigest)
            }
            assertEquals("first projection build and warm DAY read differed",
                first.resultDigest, expectedResults.getValue("day"))

            // Repeat the specific 30-day -> 24-hour transition as an ordered pair, rather than infer it from isolated reads.
            val switchSamples = ArrayList<Sample>()
            repeat(config.repetitions) { index ->
                reader.read(HistoryRange.MONTH, now)
                val sample = timedRead("switch_month_to_day", index + 1) { reader.read(HistoryRange.DAY, now) }
                switchSamples += sample
                reportSample(sample)
                assertEquals("range switch changed DAY result", expectedResults.getValue("day"), sample.resultDigest)
            }
            summarize("switch_month_to_day", switchSamples)
            scenarios.forEach { scenario -> summarize(scenario.name, samplesFor(scenario.name)) }
            benchmarkChangedSourceProjection(context, config)
            benchmarkViewRender(context, reader.read(HistoryRange.DAY, now))
            report("fixture_after_reads footprint=${footprint(context)}")
            phases(context)
        } catch (_: SQLiteFullException) {
            report("status=BLOCKED reason=sqlite_full fixture_cleanup=scheduled")
            assumeTrue("Synthetic benchmark reached emulator SQLite/storage capacity", false)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun reportRunMetadata(config: BenchmarkConfig, root: File) {
        val packageInfo = ApplicationProvider.getApplicationContext<Context>().packageManager
            .getPackageInfo(ApplicationProvider.getApplicationContext<Context>().packageName, 0)
        val descriptor = "history-fixture-v2|days=${config.historyDays}|liveDays=$LIVE_DAYS|seed=$FIXTURE_SEED|now=$now"
        val descriptorHash = MessageDigest.getInstance("SHA-256").digest(descriptor.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        report("run commit=${config.commit} alias=${config.deviceAlias} api=${Build.VERSION.SDK_INT} " +
            "abi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"} versionCode=${packageInfo.longVersionCode} " +
            "runStartedUtc=${Instant.now()} historyDays=${config.historyDays} repetitions=${config.repetitions} " +
            "fixtureDescriptorSha256=$descriptorHash maxDatabaseBytes=${config.maxDatabaseBytes} " +
            "usableBytes=${root.usableSpace} zone=${ZoneId.systemDefault().id} " +
            "projectionCold=true osPageCache=uncontrolled")
    }

    private fun scenarios(): List<ReadScenario> = listOf(
        ReadScenario("day", HistoryRange.DAY),
        ReadScenario("day_offset_1", HistoryRange.DAY, offset = 1),
        ReadScenario("week", HistoryRange.WEEK),
        ReadScenario("month", HistoryRange.MONTH),
        ReadScenario("all_data", HistoryRange.MONTH, sections = setOf(HistoryMetricCatalog.ALL_DATA_SECTION)),
        ReadScenario("charts_hidden", HistoryRange.MONTH, sections = emptySet())
    )

    private fun samplesFor(name: String): List<Sample> = recordedSamples.getValue(name).toList()

    private val recordedSamples = LinkedHashMap<String, MutableList<Sample>>()

    private fun timedRead(name: String, repetition: Int, block: () -> HistorySnapshot): Sample {
        val pssBefore = currentPssKb()
        val cpuBeforeMs = Process.getElapsedCpuTime()
        val startedAtNanos = SystemClock.elapsedRealtimeNanos()
        val result = block()
        val elapsedNanos = SystemClock.elapsedRealtimeNanos() - startedAtNanos
        val cpuMs = Process.getElapsedCpuTime() - cpuBeforeMs
        val sample = Sample(name, repetition, elapsedNanos, cpuMs, pssBefore, currentPssKb(), snapshotDigest(result))
        recordedSamples.getOrPut(name) { ArrayList() } += sample
        return sample
    }

    private fun reportSample(sample: Sample) {
        report("sample scenario=${sample.scenario} repetition=${sample.repetition} wall_ms=${ms(sample.wallNanos)} " +
            "cpu_ms=${sample.cpuMs} pss_before_kb=${sample.pssBeforeKb} pss_after_kb=${sample.pssAfterKb} " +
            "resultSha256=${sample.resultDigest}")
    }

    /** A stable content digest, independent of JVM object/hash-map implementation details. */
    private fun snapshotDigest(snapshot: HistorySnapshot): String {
        val canonical = buildString {
            fun atom(value: String?) {
                if (value == null) append("-1:") else append(value.length).append(':').append(value)
                append('|')
            }
            fun number(value: Long) = atom(value.toString())
            fun number(value: Int) = atom(value.toString())
            fun decimal(value: Double) = atom(java.lang.Double.toHexString(value))
            fun points(label: String, values: List<HistoryPoint>) {
                atom(label); number(values.size)
                values.forEach { point -> number(point.receivedAt.toEpochMilli()); number(point.value) }
            }

            atom(snapshot.range.name); number(snapshot.start.toEpochMilli()); number(snapshot.end.toEpochMilli())
            points("heartRate", snapshot.heartRate)
            points("oxygen", snapshot.oxygen)
            points("fitHeartRate", snapshot.fitHeartRate)
            atom(snapshot.fitAvailable.toString()); atom(snapshot.fitReadFailed.toString())
            number(snapshot.fitNewest?.toEpochMilli() ?: -1L)
            snapshot.fitKinds.entries.sortedBy { it.key.name }.forEach { (kind, count) ->
                atom(kind.name); number(count)
            }
            number(snapshot.fitKinds.size); number(snapshot.fitDuplicates)
            number(snapshot.allData.size)
            snapshot.allData.forEach { row ->
                number(row.dayIndex); atom(row.origin.name); atom(row.metric); atom(row.unit); number(row.count)
                decimal(row.minimum); decimal(row.mean); decimal(row.maximum); number(row.invalid)
            }
            val unified = snapshot.unified
            atom(if (unified == null) "unified:null" else "unified:present")
            unified?.toSortedMap()?.forEach { (metric, values) -> points(metric, values) }
            atom(snapshot.compactedBefore?.toEpochMilli()?.toString())
            val chartSeries = snapshot.chartSeries
            atom(if (chartSeries == null) "chartSeries:null" else "chartSeries:present")
            chartSeries?.toSortedMap()?.forEach { (metric, series) ->
                atom(metric); number(series.count); number(series.buckets.size)
                series.buckets.forEach { bucket ->
                    number(bucket.start.toEpochMilli()); number(bucket.end.toEpochMilli())
                    number(bucket.minimum); decimal(bucket.median); number(bucket.maximum); number(bucket.count)
                    decimal(bucket.mean)
                }
                number(series.valuesBySlot.size)
                series.valuesBySlot.forEach { slot ->
                    number(slot.size)
                    slot.forEach { value -> number(value.value); number(value.count) }
                }
            }
            number(snapshot.liveHeartRateCount ?: -1); number(snapshot.fitHeartRateCount ?: -1)
            number(snapshot.restingLiveDays)
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun summarize(name: String, samples: List<Sample>) {
        val sorted = samples.map { it.wallNanos }.sorted()
        check(sorted.isNotEmpty()) { "No timing samples for $name" }
        val middle = sorted.size / 2
        val median = if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2.0 else sorted[middle].toDouble()
        val p95 = if (sorted.size >= MIN_P95_SAMPLES) " p95_ms=${ms(sorted[ceil(sorted.size * 0.95).toInt() - 1])} p95Method=nearest_rank" else ""
        report("summary scenario=$name n=${sorted.size} median_ms=${ms(median)} " +
            "min_ms=${ms(sorted.first())} max_ms=${ms(sorted.last())}$p95 p95Status=" +
            if (sorted.size >= MIN_P95_SAMPLES) "reported" else "insufficient_samples")
    }

    /** Separates Android view-tree construction, measure/layout and Canvas command recording from database reads. */
    private fun benchmarkViewRender(context: Context, snapshot: HistorySnapshot) {
        val view = HistoryOverviewView(context) { _, _, _, _ -> snapshot }
        val width = context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val samples = ArrayList<Triple<Long, Long, Long>>()
        instrumentation.runOnMainSync {
            repeat(6) { index ->
                val cpuBefore = Process.getElapsedCpuTime()
                val treeStart = SystemClock.elapsedRealtimeNanos()
                view.refreshSynchronously()
                val treeNanos = SystemClock.elapsedRealtimeNanos() - treeStart
                val layoutStart = SystemClock.elapsedRealtimeNanos()
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                view.layout(0, 0, width, view.measuredHeight)
                val layoutNanos = SystemClock.elapsedRealtimeNanos() - layoutStart
                val picture = android.graphics.Picture()
                val canvasStart = SystemClock.elapsedRealtimeNanos()
                view.draw(picture.beginRecording(width, view.measuredHeight.coerceAtLeast(1)))
                picture.endRecording()
                val canvasNanos = SystemClock.elapsedRealtimeNanos() - canvasStart
                val cpuMs = Process.getElapsedCpuTime() - cpuBefore
                if (index > 0) samples += Triple(treeNanos, layoutNanos, canvasNanos)
                report("render sample=$index tree_build_ms=${ms(treeNanos)} measure_layout_ms=${ms(layoutNanos)} " +
                    "canvas_record_ms=${ms(canvasNanos)} cpu_ms=$cpuMs children=${view.childCount} " +
                    "height=${view.measuredHeight} resultSha256=${snapshotDigest(snapshot)}")
            }
        }
        fun median(index: Int): Double {
            val sorted = samples.map { sample -> when (index) {
                0 -> sample.first; 1 -> sample.second; else -> sample.third
            } }.sorted()
            return (sorted[2] + sorted[3]) / 2.0
        }
        report("render_warm n=${samples.size} tree_build_median_ms=${ms(median(0))} " +
            "measure_layout_median_ms=${ms(median(1))} canvas_record_median_ms=${ms(median(2))} " +
            "warmStatus=estimated_no_gpu_or_frame_submission")
        view.removeAllViews()
    }

    /** Compare a one-source activation with the conservative full rebuild on the same large synthetic database. */
    private fun benchmarkChangedSourceProjection(context: Context, config: BenchmarkConfig) {
        val source = "%064x".format(Locale.ROOT, 1)
        val generation = FitDecoderGeneration.id(source, "bench-incremental", "bench")
        val sample = "projection-benchmark-${config.historyDays}"
        val measuredAt = now.toEpochMilli() - config.historyDays * 86_400_000L + 60_000L
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            val fullRowsBefore = scalar(db, "SELECT COUNT(*) FROM unified_measurements WHERE origin IN ('import','band')")
            val changedSourceRows = scalar(db, """SELECT COUNT(*) FROM unified_measurements u
                JOIN fit_observation_provenance p ON p.sample_id=u.sample_id
                WHERE u.origin='band' AND p.source_sha256=?""", arrayOf(source))
            db.beginTransaction()
            try {
                db.execSQL("""INSERT INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,
                    output_digest,output_count,decoded_field_count,completed_at_ms) VALUES(?,?, 'bench-incremental','bench',?,1,0,?)""",
                    arrayOf<Any>(generation, source, sha256("benchmark-output"), now.toEpochMilli()))
                db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id,received_at_ms) VALUES('cirqa-fit','heart_rate',?,61,'bpm',?,NULL)",
                    arrayOf<Any>(measuredAt, sample))
                db.execSQL("""INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,
                    record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,'cirqa-fit','heart_rate',?,?,0,20,3,'PROFILE_VALID','bench-incremental')""",
                    arrayOf<Any>(sample, measuredAt, source))
                db.execSQL("""INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,
                    value,unit,received_at_ms,record_ordinal,global_message_number,field_number,quality,timestamp_origin)
                    VALUES(?,?,'cirqa-fit','heart_rate',?,61,'bpm',NULL,0,20,3,'PROFILE_VALID','DIRECT')""",
                    arrayOf<Any>(generation, sample, measuredAt))
                db.execSQL("UPDATE fit_active_generations SET generation_id=? WHERE source_sha256=?", arrayOf(generation, source))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }

            val incremental = timedProjectionRefresh(db, "incremental_source_refresh")
            val incrementalDigest = projectionDigest(db)
            val incrementalRows = scalar(db, "SELECT COUNT(*) FROM unified_measurements WHERE origin IN ('import','band')")
            db.execSQL("DELETE FROM unified_state WHERE key='historical_signature_v2'")
            val full = timedProjectionRefresh(db, "full_rebuild_reference")
            val fullDigest = projectionDigest(db)
            assertEquals("incremental projection differs from full reference", fullDigest, incrementalDigest)
            report("projection_work historyDays=${config.historyDays} sourceRowsBefore=$changedSourceRows " +
                "fullHistoricalRows=$fullRowsBefore incrementalDeletedRows=$changedSourceRows " +
                "incrementalRowsAfter=$incrementalRows fullRowsAfter=" +
                scalar(db, "SELECT COUNT(*) FROM unified_measurements WHERE origin IN ('import','band')") +
                " resultSha256=$incrementalDigest equality=true")
            report("projection_cost scenario=incremental_source_refresh wall_ms=${incremental.wallMs} " +
                "cpu_ms=${incremental.cpuMs} pss_before_kb=${incremental.pssBeforeKb} pss_after_kb=${incremental.pssAfterKb}")
            report("projection_cost scenario=full_rebuild_reference wall_ms=${full.wallMs} cpu_ms=${full.cpuMs} " +
                "pss_before_kb=${full.pssBeforeKb} pss_after_kb=${full.pssAfterKb}")
        }
    }

    private fun timedProjectionRefresh(db: android.database.sqlite.SQLiteDatabase, name: String): ProjectionCost {
        val pssBefore = currentPssKb()
        val cpuBefore = Process.getElapsedCpuTime()
        val started = SystemClock.elapsedRealtimeNanos()
        UnifiedMeasurements(db).refreshForRead()
        val wallMs = ms(SystemClock.elapsedRealtimeNanos() - started)
        return ProjectionCost(name, wallMs, Process.getElapsedCpuTime() - cpuBefore, pssBefore, currentPssKb())
    }

    private fun projectionDigest(db: android.database.sqlite.SQLiteDatabase): String {
        val digest = MessageDigest.getInstance("SHA-256")
        db.rawQuery("""SELECT origin,device_id,metric,measured_at_ms,value,unit,sample_id,received_at_ms,fit_message,display_duplicate
            FROM unified_measurements ORDER BY origin,device_id,metric,measured_at_ms,sample_id""", null).use { rows ->
            while (rows.moveToNext()) for (column in 0 until rows.columnCount) {
                val value = if (rows.isNull(column)) "<null>" else rows.getString(column)
                digest.update(value.toByteArray(Charsets.UTF_8)); digest.update(0)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun scalar(db: android.database.sqlite.SQLiteDatabase, sql: String, args: Array<String>? = null): Long =
        db.rawQuery(sql, args).use { rows -> check(rows.moveToFirst()); rows.getLong(0) }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private data class ProjectionCost(val scenario: String, val wallMs: String, val cpuMs: Long,
                                      val pssBeforeKb: Int, val pssAfterKb: Int)

    /** Times phase boundaries using the same read components as CirqaHistoryReader, outside production code. */
    private fun phases(context: Context) {
        val start = HistoryRange.DAY.startAt(now)
        val startMs = start.toEpochMilli()
        val endMs = now.toEpochMilli()
        repeat(2) { round ->
            CirqaDatabase(context).use { helper ->
                report("phase round=$round ensureHistoricalStoreCopied_ms=${ms(measureNanos { helper.ensureHistoricalStoreCopied() })}")
                val db = helper.writableDatabase
                // Empty live ranges can make `LiveRollups.forDisplay()` return before schema
                // creation. The optional plan inventory still needs a stable isolated schema.
                ObservationRollups.ensureSchema(db)
                LiveRollups.ensureSchema(db)
                val unified = UnifiedMeasurements(db)
                report("phase round=$round refreshForRead_ms=${ms(measureNanos { unified.refreshForRead() })}")
                report("phase round=$round fitSummary_ms=${ms(measureNanos { FitHistoryReader(context).summary(unified, start, now) })}")
                benchmarkFitSummaryLookupCandidates(db, unified)
                report("phase round=$round rollups_ms=${ms(measureNanos {
                    ObservationRollups.forDisplay(db, startMs, endMs)
                    LiveRollups.forDisplay(db, startMs, endMs)
                })}")
                report("phase round=$round restingCandidates_ms=${ms(measureNanos { unified.restingPulseCandidates(startMs, endMs, 0) })}")
                report("phase round=$round chartSeries_ms=${ms(measureNanos {
                    unified.historyChartSeries(startMs, endMs, HistoryResolution.forRange(HistoryRange.DAY))
                })}")
                report("phase round=$round dailySummary_ms=${ms(measureNanos { unified.dailySummary(startMs, endMs, 0) })}")
                report("phase round=$round metricCounts_ms=${ms(measureNanos {
                    unified.historyMetricCount("bpm", MeasurementOrigin.LIVE, startMs, endMs)
                    unified.historyMetricCount("heart_rate", MeasurementOrigin.BAND, startMs, endMs)
                })}")
                val sourceSignatureSql = """SELECT a.source_sha256, a.generation_id, g.output_count
                    FROM fit_active_generations a
                    LEFT JOIN fit_decoder_generations g
                      ON g.generation_id = a.generation_id AND g.source_sha256 = a.source_sha256
                    ORDER BY a.source_sha256"""
                val countedSourceSignatureSql = """SELECT a.source_sha256, a.generation_id,
                        (SELECT COUNT(*) FROM fit_generation_observations g WHERE g.generation_id = a.generation_id)
                    FROM fit_active_generations a ORDER BY a.source_sha256"""
                report("phase round=$round activeSourceSignature_ms=${ms(measureNanos {
                    db.rawQuery(sourceSignatureSql, null).use { c -> while (c.moveToNext()) c.getLong(2) }
                })}")
                if (round == 0) {
                    val metadataRows = sourceSignatureRows(db, sourceSignatureSql)
                    val countedRows = sourceSignatureRows(db, countedSourceSignatureSql)
                    assertEquals("metadata signature differs from the previous observation-count query", countedRows, metadataRows)
                    val digest = sha256(metadataRows.joinToString("\n"))
                    report("signature_sql_result rows=${metadataRows.size} equal=true sha256=$digest")
                    val metadataSamples = ArrayList<SignatureSqlSample>()
                    val countedSamples = ArrayList<SignatureSqlSample>()
                    repeat(5) { repetition ->
                        val order = if (repetition % 2 == 0) listOf(
                            Triple("metadata_backed", sourceSignatureSql, metadataSamples),
                            Triple("count_scan", countedSourceSignatureSql, countedSamples)
                        ) else listOf(
                            Triple("count_scan", countedSourceSignatureSql, countedSamples),
                            Triple("metadata_backed", sourceSignatureSql, metadataSamples)
                        )
                        order.forEach { (scenario, sql, samples) ->
                            val cpuBefore = Process.getElapsedCpuTime()
                            val wall = measureNanos { sourceSignatureRows(db, sql) }
                            samples += SignatureSqlSample(wall, Process.getElapsedCpuTime() - cpuBefore)
                        }
                    }
                    reportSignatureSqlCost("metadata_backed", metadataSamples)
                    reportSignatureSqlCost("count_scan", countedSamples)
                }
                for ((label, sql) in phaseQueryPlans(sourceSignatureSql, countedSourceSignatureSql))
                    db.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { c ->
                    while (c.moveToNext()) report("queryPlan phase=$label ${c.getString(3)}")
                }
            }
        }
    }

    /**
     * Compare the existing FIT summary lookups with two one-statement candidates on the same
     * populated benchmark database. These are measurements only: production readers remain
     * untouched unless a candidate demonstrates parity and a defensible total-cost benefit.
     */
    private fun benchmarkFitSummaryLookupCandidates(db: android.database.sqlite.SQLiteDatabase, unified: UnifiedMeasurements) {
        val metric = "heart_rate"
        val latestLimit = Long.MAX_VALUE / 4
        val oldLatestSql = "SELECT MAX(measured_at_ms) FROM unified_measurements WHERE origin = 'band' AND metric = ? AND measured_at_ms <= ?"
        val newLatestSql = "SELECT COUNT(*), MAX(CASE WHEN measured_at_ms <= ? THEN measured_at_ms END) FROM unified_measurements WHERE origin = 'band' AND metric = ?"
        fun oldLatest(): Pair<Boolean, Long?> = unified.exists(MeasurementOrigin.BAND, metric) to
            unified.latest(MeasurementOrigin.BAND, metric, latestLimit)
        fun newLatest(): Pair<Boolean, Long?> = db.rawQuery(newLatestSql,
            arrayOf(latestLimit.toString(), metric)).use { c ->
            check(c.moveToFirst()); (c.getLong(0) > 0) to if (c.isNull(1)) null else c.getLong(1)
        }
        val oldLatest = oldLatest()
        assertEquals("single aggregate must preserve FIT availability and bounded latest time", oldLatest, newLatest())
        db.rawQuery("EXPLAIN QUERY PLAN SELECT 1 FROM unified_measurements WHERE origin = 'band' AND metric = ? LIMIT 1",
            arrayOf(metric)).use { c -> while (c.moveToNext()) report("fit_summary_query_plan scenario=old_exists ${c.getString(3)}") }
        db.rawQuery("EXPLAIN QUERY PLAN $oldLatestSql", arrayOf(metric, latestLimit.toString())).use { c ->
            while (c.moveToNext()) report("fit_summary_query_plan scenario=old_latest ${c.getString(3)}")
        }
        db.rawQuery("EXPLAIN QUERY PLAN $newLatestSql", arrayOf(latestLimit.toString(), metric)).use { c ->
            while (c.moveToNext()) report("fit_summary_query_plan scenario=combined_exists_latest ${c.getString(3)}")
        }

        val ranges = listOf(HistoryRange.DAY, HistoryRange.WEEK, HistoryRange.MONTH)
        val oldRangeSql = "SELECT fit_message, COUNT(*) FROM unified_measurements WHERE origin = 'band' AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ? AND display_duplicate = 0 GROUP BY fit_message"
        val oldDuplicateSql = "SELECT COUNT(*) FROM unified_measurements WHERE origin = 'band' AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ? AND display_duplicate = 1"
        val combinedRangeSql = """SELECT fit_message,
            COUNT(CASE WHEN display_duplicate = 0 THEN 1 END),
            COUNT(CASE WHEN display_duplicate = 1 THEN 1 END)
            FROM unified_measurements WHERE origin = 'band' AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ?
            GROUP BY fit_message"""
        for (range in ranges) {
            val endMs = range.windowEnd(now, 0).toEpochMilli()
            val startMs = range.startAt(java.time.Instant.ofEpochMilli(endMs)).toEpochMilli()

            // Exact #1228 candidate: compare its conditional heart-rate aggregate against the
            // two prior catalog-bounded, origin-specific COUNT calls on the same half-open range.
            fun oldHeartRateCounts() =
                unified.historyMetricCount("bpm", MeasurementOrigin.LIVE, startMs, endMs) to
                    unified.historyMetricCount("heart_rate", MeasurementOrigin.BAND, startMs, endMs)
            val combinedHeartRateSql = """SELECT
                COUNT(CASE WHEN origin = ? AND metric = ? AND value >= ? AND value <= ? THEN 1 END),
                COUNT(CASE WHEN origin = ? AND metric = ? AND value >= ? AND value <= ? THEN 1 END)
                FROM unified_measurements WHERE measured_at_ms >= ? AND measured_at_ms < ?
                  AND display_duplicate = 0 AND ((origin = ? AND metric = ?) OR (origin = ? AND metric = ?))"""
            fun combinedHeartRateCounts(): Pair<Int, Int> = db.rawQuery(combinedHeartRateSql, arrayOf(
                MeasurementOrigin.LIVE.code, "bpm", HistoryMetricCatalog.specFor("bpm")!!.minValid.toString(),
                HistoryMetricCatalog.specFor("bpm")!!.maxValid.toString(), MeasurementOrigin.BAND.code, "heart_rate",
                HistoryMetricCatalog.specFor("heart_rate")!!.minValid.toString(),
                HistoryMetricCatalog.specFor("heart_rate")!!.maxValid.toString(), startMs.toString(), endMs.toString(),
                MeasurementOrigin.LIVE.code, "bpm", MeasurementOrigin.BAND.code, "heart_rate"
            )).use { c -> check(c.moveToFirst()); c.getInt(0) to c.getInt(1) }
            val expectedHeartRateCounts = oldHeartRateCounts()
            assertEquals("#1228 conditional aggregate changed $range live/FIT counts",
                expectedHeartRateCounts, combinedHeartRateCounts())
            val oldHeartRateSql = """SELECT COUNT(*) FROM unified_measurements
                WHERE origin = ? AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ?
                  AND display_duplicate = 0 AND value >= ? AND value <= ?"""
            for ((label, sql) in listOf(
                "old_live_count" to oldHeartRateSql,
                "old_fit_count" to oldHeartRateSql,
                "conditional_live_fit_counts" to combinedHeartRateSql
            )) {
                val bindArgs = when (label) {
                    "old_live_count" -> arrayOf(MeasurementOrigin.LIVE.code, "bpm", startMs.toString(), endMs.toString(),
                        HistoryMetricCatalog.specFor("bpm")!!.minValid.toString(), HistoryMetricCatalog.specFor("bpm")!!.maxValid.toString())
                    "old_fit_count" -> arrayOf(MeasurementOrigin.BAND.code, "heart_rate", startMs.toString(), endMs.toString(),
                        HistoryMetricCatalog.specFor("heart_rate")!!.minValid.toString(), HistoryMetricCatalog.specFor("heart_rate")!!.maxValid.toString())
                    else -> arrayOf(MeasurementOrigin.LIVE.code, "bpm", HistoryMetricCatalog.specFor("bpm")!!.minValid.toString(),
                        HistoryMetricCatalog.specFor("bpm")!!.maxValid.toString(), MeasurementOrigin.BAND.code, "heart_rate",
                        HistoryMetricCatalog.specFor("heart_rate")!!.minValid.toString(), HistoryMetricCatalog.specFor("heart_rate")!!.maxValid.toString(),
                        startMs.toString(), endMs.toString(), MeasurementOrigin.LIVE.code, "bpm", MeasurementOrigin.BAND.code, "heart_rate")
                }
                db.rawQuery("EXPLAIN QUERY PLAN $sql", bindArgs).use { c ->
                    while (c.moveToNext()) report("fit_summary_query_plan range=${range.name} scenario=$label ${c.getString(3)}")
                }
            }
            val oldHeartRateSamples = ArrayList<LookupCostSample>()
            val combinedHeartRateSamples = ArrayList<LookupCostSample>()
            repeat(5) { repetition ->
                val order = if (repetition % 2 == 0) listOf(
                    "old" to { oldHeartRateCounts() }, "combined" to { combinedHeartRateCounts() }
                ) else listOf("combined" to { combinedHeartRateCounts() }, "old" to { oldHeartRateCounts() })
                for ((scenario, operation) in order) {
                    val cpuBefore = Process.getElapsedCpuTime()
                    val wall = measureNanos {
                        assertEquals(expectedHeartRateCounts, operation())
                    }
                    val sample = LookupCostSample(wall, Process.getElapsedCpuTime() - cpuBefore)
                    if (scenario == "old") oldHeartRateSamples += sample else combinedHeartRateSamples += sample
                }
            }
            reportLookupCost("#1228_heart_rate_${range.name.lowercase(Locale.ROOT)}_old_two_queries", oldHeartRateSamples)
            reportLookupCost("#1228_heart_rate_${range.name.lowercase(Locale.ROOT)}_conditional_aggregate", combinedHeartRateSamples)

            fun oldRange(): Pair<Map<BandRecordKind, Int>, Int> =
                unified.bandKindCounts(metric, startMs, endMs) to unified.bandDuplicateCount(metric, startMs, endMs)
            fun combinedRange(): Pair<Map<BandRecordKind, Int>, Int> {
                val kinds = LinkedHashMap<BandRecordKind, Int>()
                var duplicates = 0
                db.rawQuery(combinedRangeSql, arrayOf(metric, startMs.toString(), endMs.toString())).use { c ->
                    while (c.moveToNext()) {
                        val kindCount = c.getInt(1)
                        if (kindCount > 0) {
                            val kind = BandRecordKind.of(if (c.isNull(0)) null else c.getInt(0))
                            kinds[kind] = (kinds[kind] ?: 0) + kindCount
                        }
                        duplicates += c.getInt(2)
                    }
                }
                return kinds to duplicates
            }
            val expected = oldRange()
            assertEquals("combined $range FIT kind/duplicate aggregate changed output", expected, combinedRange())
            val oldSamples = ArrayList<LookupCostSample>()
            val combinedSamples = ArrayList<LookupCostSample>()
            repeat(5) { repetition ->
                val order = if (repetition % 2 == 0) listOf(
                    "old" to { oldRange() }, "combined" to { combinedRange() }
                ) else listOf("combined" to { combinedRange() }, "old" to { oldRange() })
                for ((scenario, operation) in order) {
                    val cpuBefore = Process.getElapsedCpuTime()
                    val wall = measureNanos { assertEquals(expected, operation()) }
                    val sample = LookupCostSample(wall, Process.getElapsedCpuTime() - cpuBefore)
                    if (scenario == "old") oldSamples += sample else combinedSamples += sample
                }
            }
            db.rawQuery("EXPLAIN QUERY PLAN $oldRangeSql", arrayOf(metric, startMs.toString(), endMs.toString())).use { c ->
                while (c.moveToNext()) report("fit_summary_query_plan range=${range.name} scenario=old_kind_count ${c.getString(3)}")
            }
            db.rawQuery("EXPLAIN QUERY PLAN $oldDuplicateSql", arrayOf(metric, startMs.toString(), endMs.toString())).use { c ->
                while (c.moveToNext()) report("fit_summary_query_plan range=${range.name} scenario=old_duplicate_count ${c.getString(3)}")
            }
            db.rawQuery("EXPLAIN QUERY PLAN $combinedRangeSql", arrayOf(metric, startMs.toString(), endMs.toString())).use { c ->
                while (c.moveToNext()) report("fit_summary_query_plan range=${range.name} scenario=combined_range_count ${c.getString(3)}")
            }
            reportLookupCost("fit_range_counts_${range.name.lowercase(Locale.ROOT)}_old_two_queries", oldSamples)
            reportLookupCost("fit_range_counts_${range.name.lowercase(Locale.ROOT)}_combined", combinedSamples)
        }
        val oldMetadata = ArrayList<LookupCostSample>()
        val combinedMetadata = ArrayList<LookupCostSample>()
        repeat(5) { repetition ->
            val order = if (repetition % 2 == 0) listOf("old" to { oldLatest() }, "combined" to { newLatest() })
                else listOf("combined" to { newLatest() }, "old" to { oldLatest() })
            for ((scenario, operation) in order) {
                val cpuBefore = Process.getElapsedCpuTime()
                val wall = measureNanos { assertEquals(oldLatest, operation()) }
                val sample = LookupCostSample(wall, Process.getElapsedCpuTime() - cpuBefore)
                if (scenario == "old") oldMetadata += sample else combinedMetadata += sample
            }
        }
        reportLookupCost("fit_exists_latest_old_two_queries", oldMetadata)
        reportLookupCost("fit_exists_latest_combined", combinedMetadata)
    }

    private data class LookupCostSample(val wallNanos: Long, val cpuMs: Long)

    private fun reportLookupCost(name: String, samples: List<LookupCostSample>) {
        val wall = samples.map { it.wallNanos }.sorted()
        val cpu = samples.map { it.cpuMs }.sorted()
        report("fit_summary_lookup_cost scenario=$name n=${samples.size} median_wall_ms=${ms(wall[wall.size / 2])} " +
            "min_wall_ms=${ms(wall.first())} max_wall_ms=${ms(wall.last())} median_cpu_ms=${cpu[cpu.size / 2]} " +
            "min_cpu_ms=${cpu.first()} max_cpu_ms=${cpu.last()}")
    }

    /** Representative query shapes for the separately timed reader phases above. */
    private fun phaseQueryPlans(
        sourceSignatureSql: String = """SELECT a.source_sha256, a.generation_id, g.output_count
            FROM fit_active_generations a LEFT JOIN fit_decoder_generations g
              ON g.generation_id = a.generation_id AND g.source_sha256 = a.source_sha256
            ORDER BY a.source_sha256""",
        countedSourceSignatureSql: String = """SELECT a.source_sha256, a.generation_id,
            (SELECT COUNT(*) FROM fit_generation_observations g WHERE g.generation_id = a.generation_id)
            FROM fit_active_generations a ORDER BY a.source_sha256"""
    ): List<Pair<String, String>> = listOf(
        "latest" to "SELECT MAX(measured_at_ms) FROM unified_measurements WHERE origin = 'band' AND metric = 'heart_rate' AND measured_at_ms <= 9999999999999",
        "metricCount" to "SELECT COUNT(*) FROM unified_measurements WHERE origin = 'live' AND metric = 'bpm' AND measured_at_ms >= 0 AND measured_at_ms < 9999999999999 AND display_duplicate = 0",
        "chartSeries" to """SELECT metric, CAST((measured_at_ms - 0) / 3600000 AS INTEGER) AS slot,
            CAST(ROUND(value) AS INTEGER) AS displayed_value, COUNT(*) FROM unified_measurements
            WHERE metric IN ('bpm', 'heart_rate') AND measured_at_ms >= 0 AND measured_at_ms < 9999999999999
              AND display_duplicate = 0
              AND ((metric = 'bpm' AND value >= 1 AND value <= 240)
                OR (metric = 'heart_rate' AND value >= 1 AND value <= 240))
            GROUP BY metric, slot, displayed_value ORDER BY metric, slot, displayed_value""",
        "restingCandidates" to """SELECT (u.measured_at_ms + 0) / 86400000 AS day,
            u.metric = 'resting_bpm' AS band, MAX(u.measured_at_ms), u.value
            FROM unified_measurements u WHERE u.metric IN ('resting_bpm', 'current_day_resting_heart_rate')
              AND u.measured_at_ms >= 0 AND u.measured_at_ms < 9999999999999
              AND u.display_duplicate = 0 AND u.value >= 1 AND u.value <= 240
            GROUP BY day, band""",
        "dailySummary" to """SELECT (u.measured_at_ms + 0) / 86400000 AS day, u.origin, u.metric, u.unit,
            COUNT(*), MIN(u.value), AVG(u.value), MAX(u.value)
            FROM unified_measurements u
            LEFT JOIN fit_observation_provenance p ON u.origin = 'band' AND p.sample_id = u.sample_id
            LEFT JOIN fit_active_generations a ON a.source_sha256 = p.source_sha256
            LEFT JOIN fit_generation_observations g ON g.generation_id = a.generation_id AND g.sample_id = u.sample_id
            WHERE u.measured_at_ms >= 0 AND u.measured_at_ms < 9999999999999 AND u.display_duplicate = 0
            GROUP BY day, u.origin, u.metric, u.unit ORDER BY day DESC, u.origin, u.metric""",
        "observationRollups" to """SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms,
            value_count, value_sum, value_min, value_max, first_ms, last_ms, last_value
            FROM observation_rollups WHERE bucket_end_ms > 0 AND bucket_start_ms < 9999999999999
            ORDER BY tier_hours, bucket_start_ms""",
        "liveRollups" to """SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms,
            value_count, value_sum, value_min, value_max, first_ms, last_ms, last_value
            FROM live_rollups WHERE bucket_end_ms > 0 AND bucket_start_ms < 9999999999999
            ORDER BY tier_hours, bucket_start_ms""",
        "activeSourceSignature.metadata" to sourceSignatureSql,
        "activeSourceSignature.count" to countedSourceSignatureSql
    )

    private fun populate(context: Context, root: File, config: BenchmarkConfig) {
        val historyMinutes = config.historyDays * MINUTES_PER_DAY
        val startMs = now.toEpochMilli() - config.historyDays * 86_400_000L
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            for (firstDay in 0 until config.historyDays step DAYS_PER_BATCH) {
                val lastDayExclusive = minOf(firstDay + DAYS_PER_BATCH, config.historyDays)
                val firstMinute = firstDay * MINUTES_PER_DAY
                val lastMinuteExclusive = lastDayExclusive * MINUTES_PER_DAY
                db.beginTransaction()
                try {
                    db.execSQL("""WITH RECURSIVE d(n) AS (SELECT $firstDay UNION ALL SELECT n + 1 FROM d WHERE n < ${lastDayExclusive - 1})
                        INSERT INTO fit_sources SELECT printf('%064x', n + 1), 1000, 'synthetic/' || n || '.fit', 0, 'bench', 'bench' FROM d""")
                    db.execSQL("""WITH RECURSIVE d(n) AS (SELECT $firstDay UNION ALL SELECT n + 1 FROM d WHERE n < ${lastDayExclusive - 1})
                        INSERT INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                            output_digest, output_count, decoded_field_count, completed_at_ms)
                        SELECT printf('%064x', n + 100000), printf('%064x', n + 1), 'bench', 'bench', printf('%064x', 0),
                            $OBSERVATIONS_PER_DAY, 0, 0 FROM d""")
                    db.execSQL("""WITH RECURSIVE d(n) AS (SELECT $firstDay UNION ALL SELECT n + 1 FROM d WHERE n < ${lastDayExclusive - 1})
                        INSERT INTO fit_active_generations(source_sha256, generation_id)
                        SELECT printf('%064x', n + 1), printf('%064x', n + 100000) FROM d""")
                    db.execSQL("DROP TABLE IF EXISTS temp.bench_rows")
                    db.execSQL("""CREATE TEMP TABLE bench_rows AS
                        WITH RECURSIVE m(n) AS (SELECT $firstMinute UNION ALL SELECT n + 1 FROM m WHERE n < ${lastMinuteExclusive - 1})
                        SELECT n, 'heart_rate' AS metric, 'bpm' AS unit, 50 + ((n + $FIXTURE_SEED) * 7) % 60 AS value FROM m
                        UNION ALL SELECT n, 'respiration', 'breaths/min', 10 + (n + $FIXTURE_SEED) % 8 FROM m WHERE n % 2 = 0
                        UNION ALL SELECT n, 'stress', 'device_scale', ((n + $FIXTURE_SEED) * 13) % 100 FROM m WHERE n % 3 = 0
                        UNION ALL SELECT n, 'spo2', 'percent', 90 + (n + $FIXTURE_SEED) % 10 FROM m WHERE n % 15 = 0""")
                    db.execSQL("""INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                        SELECT 'cirqa-fit', metric, $startMs + n * 60000, value, unit, metric || '-' || n, NULL FROM temp.bench_rows""")
                    db.execSQL("""INSERT INTO fit_observation_provenance(sample_id, device_id, metric, measured_at_ms, source_sha256,
                            record_ordinal, global_message_number, field_number, quality, decoder_version)
                        SELECT metric || '-' || n, 'cirqa-fit', metric, $startMs + n * 60000, printf('%064x', n / $MINUTES_PER_DAY + 1),
                            n % $MINUTES_PER_DAY, 55, 27, 'PROFILE_VALID', 'bench' FROM temp.bench_rows""")
                    db.execSQL("""INSERT INTO fit_generation_observations(generation_id, sample_id, device_id, metric, measured_at_ms,
                            value, unit, received_at_ms, record_ordinal, global_message_number, field_number, quality, timestamp_origin)
                        SELECT printf('%064x', n / $MINUTES_PER_DAY + 100000), metric || '-' || n, 'cirqa-fit', metric,
                            $startMs + n * 60000, value, unit, NULL, n % $MINUTES_PER_DAY, 55, 27, 'PROFILE_VALID', 'DIRECT'
                        FROM temp.bench_rows""")
                    db.execSQL("DROP TABLE temp.bench_rows")
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                enforceDiskBudget(root, context, config.maxDatabaseBytes)
            }

            val liveStart = now.toEpochMilli() - LIVE_DAYS * 86_400_000L
            db.beginTransaction()
            try {
                db.execSQL("""WITH RECURSIVE m(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM m WHERE n < ${LIVE_DAYS * MINUTES_PER_DAY - 1})
                    INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                    SELECT printf('%064x', n), strftime('%Y-%m-%dT%H:%M:%SZ', ($liveStart + n * 60000) / 1000, 'unixepoch'), NULL,
                        'reading', 6, '{"schema":1,"type":"reading","service":6,"received_at_utc":"' ||
                        strftime('%Y-%m-%dT%H:%M:%SZ', ($liveStart + n * 60000) / 1000, 'unixepoch') || '","bpm":' || (55 + n % 50) || '}'
                    FROM m""")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            enforceDiskBudget(root, context, config.maxDatabaseBytes)
        }
        check(historyMinutes > 0) { "empty fixture" }
    }

    private fun enforceDiskBudget(root: File, context: Context, maxDatabaseBytes: Long) {
        val currentBytes = footprintBytes(context)
        if (currentBytes > maxDatabaseBytes) {
            report("status=BLOCKED reason=database_budget_exceeded currentBytes=$currentBytes maxBytes=$maxDatabaseBytes")
            assumeTrue("Synthetic benchmark reached its configured database budget", false)
        }
        if (root.usableSpace < MIN_FREE_RESERVE_BYTES) {
            blockForResources("free_space_reserve", root.usableSpace, MIN_FREE_RESERVE_BYTES)
        }
    }

    private fun blockForResources(reason: String, usableBytes: Long, requiredBytes: Long): Nothing {
        report("status=BLOCKED reason=$reason usableBytes=$usableBytes requiredBytes=$requiredBytes fixture_cleanup=scheduled")
        assumeTrue("Synthetic benchmark resource budget is unavailable: $reason", false)
        error("unreachable")
    }

    private fun rowCounts(context: Context): RowCounts = CirqaDatabase(context).use { helper ->
        val db = helper.readableDatabase
        fun count(table: String): Long = db.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
            check(c.moveToFirst())
            c.getLong(0)
        }
        RowCounts(count("observations"), count("fit_generation_observations"), count("events"),
            count("fit_sources"), count("fit_active_generations"))
    }

    private fun footprint(context: Context): String {
        val database = context.getDatabasePath("cirqa_measurements.db")
        val wal = File(database.path + "-wal")
        val shm = File(database.path + "-shm")
        return "db=${database.length()} wal=${wal.length()} shm=${shm.length()} total=${database.length() + wal.length() + shm.length()}"
    }

    private fun footprintBytes(context: Context): Long {
        val database = context.getDatabasePath("cirqa_measurements.db")
        return database.length() + File(database.path + "-wal").length() + File(database.path + "-shm").length()
    }

    private fun observationCount(days: Int): Long {
        val minutes = days.toLong() * MINUTES_PER_DAY
        return minutes + ceilDiv(minutes, 2) + ceilDiv(minutes, 3) + ceilDiv(minutes, 15)
    }

    private fun ceilDiv(value: Long, divisor: Long): Long = (value + divisor - 1) / divisor

    private fun currentPssKb(): Int {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        return info.totalPss
    }

    private data class SignatureSqlSample(val wallNanos: Long, val cpuMs: Long)

    private fun sourceSignatureRows(db: android.database.sqlite.SQLiteDatabase, sql: String): List<String> =
        db.rawQuery(sql, null).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    check(!rows.isNull(2)) { "Missing decoder-generation count in benchmark fixture" }
                    add("${rows.getString(0)}:${rows.getString(1)},${rows.getLong(2)}")
                }
            }
        }

    private fun reportSignatureSqlCost(name: String, samples: List<SignatureSqlSample>) {
        val wall = samples.map { it.wallNanos }.sorted()
        val cpu = samples.map { it.cpuMs }.sorted()
        report("signature_sql_warm scenario=$name n=${samples.size} median_wall_ms=${ms(wall[wall.size / 2])} " +
            "min_wall_ms=${ms(wall.first())} max_wall_ms=${ms(wall.last())} median_cpu_ms=${cpu[cpu.size / 2]}")
    }

    private fun measureNanos(block: () -> Unit): Long {
        val started = SystemClock.elapsedRealtimeNanos()
        block()
        return SystemClock.elapsedRealtimeNanos() - started
    }

    private fun ms(nanos: Long): String = String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0)
    private fun ms(nanos: Double): String = String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0)

    private fun report(line: String) {
        Log.i("PulseLibreBench", line)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "$line\n") })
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

    private data class ReadScenario(
        val name: String,
        val range: HistoryRange,
        val offset: Int = 0,
        val sections: Set<String>? = null
    )

    private data class Sample(
        val scenario: String,
        val repetition: Int,
        val wallNanos: Long,
        val cpuMs: Long,
        val pssBeforeKb: Int,
        val pssAfterKb: Int,
        val resultDigest: String
    )

    private data class RowCounts(
        val observations: Long,
        val generationObservations: Long,
        val events: Long,
        val fitSources: Long,
        val activeGenerations: Long
    )

    private data class BenchmarkConfig(
        val historyDays: Int,
        val repetitions: Int,
        val maxDatabaseBytes: Long,
        val commit: String,
        val deviceAlias: String
    ) {
        companion object {
            private val supportedDays = setOf(37, 365, 730, 1825, 3650)
            private val commitPattern = Regex("(?:[0-9a-f]{7,40}|unknown)")
            private val aliasPattern = Regex("[A-Za-z0-9._-]{1,48}")

            fun from(args: Bundle): BenchmarkConfig {
                val days = args.getString("perfHistoryDays")?.toIntOrNull() ?: DEFAULT_HISTORY_DAYS
                require(days in supportedDays) { "perfHistoryDays must be one of ${supportedDays.sorted()}" }
                val repetitions = args.getString("perfRepetitions")?.toIntOrNull() ?: DEFAULT_REPETITIONS
                require(repetitions in MIN_REPETITIONS..MAX_REPETITIONS) {
                    "perfRepetitions must be in $MIN_REPETITIONS..$MAX_REPETITIONS"
                }
                require(days <= DEFAULT_HISTORY_DAYS || args.containsKey("perfMaxDatabaseBytes")) {
                    "Fixtures larger than one year need an explicit perfMaxDatabaseBytes budget"
                }
                val maxBytes = args.getString("perfMaxDatabaseBytes")?.toLongOrNull() ?: DEFAULT_DATABASE_BUDGET_BYTES
                require(maxBytes in MIN_DATABASE_BUDGET_BYTES..MAX_DATABASE_BUDGET_BYTES) {
                    "perfMaxDatabaseBytes must be in $MIN_DATABASE_BUDGET_BYTES..$MAX_DATABASE_BUDGET_BYTES"
                }
                val commit = args.getString("perfCommit") ?: "unknown"
                require(commitPattern.matches(commit)) { "perfCommit must be a hexadecimal git SHA or unknown" }
                val alias = args.getString("perfDeviceAlias") ?: "unspecified"
                require(aliasPattern.matches(alias)) { "perfDeviceAlias must be a non-identifying short alias" }
                return BenchmarkConfig(days, repetitions, maxBytes, commit, alias)
            }
        }
    }

    private companion object {
        const val FIXTURE_SEED = 1
        const val MINUTES_PER_DAY = 1440
        const val DAYS_PER_BATCH = 30
        const val LIVE_DAYS = 7
        const val OBSERVATIONS_PER_DAY = 2736
        const val DEFAULT_HISTORY_DAYS = 365
        const val MIN_REPETITIONS = 5
        const val DEFAULT_REPETITIONS = 5
        const val MAX_REPETITIONS = 30
        const val MIN_P95_SAMPLES = 20
        const val DEFAULT_DATABASE_BUDGET_BYTES = 1_500_000_000L
        const val MIN_DATABASE_BUDGET_BYTES = 100_000_000L
        const val MAX_DATABASE_BUDGET_BYTES = 8_000_000_000L
        const val MIN_FREE_RESERVE_BYTES = 512_000_000L
        const val MIN_READ_RESERVE_BYTES = 2_000_000_000L
    }
}
