package de.pulselibre

import android.content.Context
import android.os.CancellationSignal
import java.time.Instant
import java.time.ZoneId

/** Window and visible sections requested from the history projection. */
internal data class HistoryReadRequest(
    val range: HistoryRange,
    val now: Instant,
    val offset: Int,
    val sections: Set<String>?
)

/** Typed boundary for one bounded history projection over unified measurements, rollups and band series. */
internal fun interface HistoryReadPort {
    fun read(request: HistoryReadRequest, cancellation: CancellationSignal?): HistorySnapshot
}

/** SQLite adapter retaining the existing single-helper history pipeline and query shapes. */
internal class DatabaseHistoryReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : HistoryReadPort {
    override fun read(request: HistoryReadRequest, cancellation: CancellationSignal?): HistorySnapshot {
        val specs = HistoryMetricCatalog.specsFor(request.sections)
        val metrics = specs.flatMap { it.metrics }.toSet()
        val windowEnd = request.range.windowEnd(request.now, request.offset.coerceIn(0, request.range.maxOffset()))
        val start = request.range.startAt(windowEnd)
        val startMs = start.toEpochMilli()
        val endMs = windowEnd.toEpochMilli()
        val resolution = HistoryResolution.forRange(request.range)
        return helperFactory(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            val unified = UnifiedMeasurements(db, cancellation)
            unified.refreshForRead()

            var fitFailed = false
            val fit = try { FitHistoryReader(context).summary(unified, start, windowEnd) }
                catch (e: android.os.OperationCanceledException) { throw e }
                catch (_: Exception) { fitFailed = true; null }

            val compactedBefore = maxOf(ObservationRollups.rawCutoff(db), LiveRollups.liveCutoff(db))
                .takeIf { it > startMs }?.let(Instant::ofEpochMilli)
            val slotMs = resolution.duration.toMillis()
            val slotCount = ((endMs - startMs + slotMs - 1L) / slotMs).coerceAtLeast(1L)
            fun slot(timeMs: Long): Int = if (timeMs == endMs) (slotCount - 1L).toInt()
                else ((timeMs - startMs) / slotMs).toInt().coerceIn(0, (slotCount - 1L).toInt())
            val compactedRows = ArrayList<HistoryChartAggregation.CountRow>()
            val dayZone = ZoneId.systemDefault()
            val restingCandidates = ArrayList<RestingPulseDaily.Candidate>()
            val restingShown = specs.any { it.key == "resting_heart_rate" }
            if (restingShown) restingCandidates += unified.restingPulseCandidates(startMs, endMs, dayZone)
            ObservationRollups.forDisplay(db, startMs, endMs, cancellation)
                .filter { it.metric in metrics && ObservationRollups.KINDS[it.metric] == ObservationRollups.Kind.GAUGE }
                .forEach { row ->
                    cancellation?.throwIfCanceled()
                    if (row.metric in RestingPulseSources.DAY_SOURCES) {
                        if (row.count > 0 && row.metric == RestingPulseSources.BAND_DAY_METRIC)
                            restingCandidates += RestingPulseDaily.Candidate(row.lastMs, row.lastValue, true)
                        return@forEach
                    }
                    compactedRows += HistoryChartAggregation.rollupRows(row.metric, slot((row.startMs + row.endMs) / 2),
                        row.count, row.sum, row.min, row.max)
                }
            LiveRollups.forDisplay(db, startMs, endMs, cancellation)
                .filter { it.metric in metrics && LiveRollups.KINDS[it.metric] == LiveRollups.Kind.GAUGE }
                .forEach { row ->
                    cancellation?.throwIfCanceled()
                    if (row.metric in RestingPulseSources.DAY_SOURCES) {
                        if (row.count > 0 && row.metric == RestingPulseSources.LIVE_METRIC)
                            restingCandidates += RestingPulseDaily.Candidate(row.lastMs, row.lastValue, false)
                        return@forEach
                    }
                    compactedRows += HistoryChartAggregation.rollupRows(row.metric, slot((row.startMs + row.endMs) / 2),
                        row.count, row.sum, row.min, row.max)
                }
            val resting = RestingPulseDaily.pick(restingCandidates, dayZone)
            resting.picks.forEach { compactedRows += HistoryChartAggregation.CountRow("resting_bpm", slot(it.timeMs), Math.round(it.value).toInt(), 1) }
            cancellation?.throwIfCanceled()
            val chartSeries = unified.historyChartSeries(startMs, endMs, resolution, compactedRows, specs)
            val allData = if (HistoryMetricCatalog.includesAllData(request.sections)) unified.dailySummary(startMs, endMs, dayZone) else emptyList()
            cancellation?.throwIfCanceled()
            val liveHeartRateCount = unified.historyMetricCount("bpm", MeasurementOrigin.LIVE, startMs, endMs)
            val fitHeartRateCount = unified.historyMetricCount("heart_rate", MeasurementOrigin.BAND, startMs, endMs)
            HistorySnapshot(request.range, start, windowEnd,
                heartRate = emptyList(), oxygen = emptyList(),
                fitHeartRate = emptyList(), fitAvailable = fit?.available ?: false,
                fitReadFailed = fitFailed, fitNewest = fit?.newest,
                fitKinds = fit?.kinds.orEmpty(), fitDuplicates = fit?.duplicates ?: 0,
                allData = allData, unified = emptyMap(), compactedBefore = compactedBefore,
                chartSeries = chartSeries, liveHeartRateCount = liveHeartRateCount,
                fitHeartRateCount = fitHeartRateCount, restingLiveDays = resting.liveDays)
        }
    }
}
