package de.pulselibre

import android.content.Context
import java.time.Instant

/** Read-only history projection. SQL emits bounded time/value histograms instead of materializing raw chart points. */
class CirqaHistoryReader(private val context: Context) {
    /** [sections]: History layout keys currently shown; hidden charts and a hidden table are not queried. null = all. */
    fun read(range: HistoryRange, now: Instant = Instant.now(), offset: Int = 0, sections: Set<String>? = null, cancellation: android.os.CancellationSignal? = null): HistorySnapshot =
        CirqaSqliteBusyRetry.runPatiently { cancellation?.throwIfCanceled(); readOnce(range, now, offset, sections, cancellation) }

    private fun readOnce(range: HistoryRange, now: Instant, offset: Int, sections: Set<String>?, cancellation: android.os.CancellationSignal?): HistorySnapshot {
        val specs = HistoryMetricCatalog.specsFor(sections)
        val metrics = specs.flatMap { it.metrics }.toSet()
        val windowEnd = range.windowEnd(now, offset.coerceIn(0, range.maxOffset()))
        val start = range.startAt(windowEnd)
        val startMs = start.toEpochMilli()
        val endMs = windowEnd.toEpochMilli()
        val resolution = HistoryResolution.forRange(range)
        return CirqaDatabase(context).use { helper ->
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
            val dayOffset = java.time.ZoneId.systemDefault().rules.getOffset(windowEnd).totalSeconds * 1000L
            val restingCandidates = ArrayList<RestingPulseDaily.Candidate>()
            val restingShown = specs.any { it.key == "resting_heart_rate" }
            if (restingShown) restingCandidates += unified.restingPulseCandidates(startMs, endMs, dayOffset)
            ObservationRollups.forDisplay(db, startMs, endMs, cancellation)
                .filter { it.metric in metrics && ObservationRollups.KINDS[it.metric] == ObservationRollups.Kind.GAUGE }
                .forEach { row ->
                    cancellation?.throwIfCanceled()
                    if (row.metric in RestingPulseDaily.METRICS) {
                        if (row.count > 0 && row.metric == RestingPulseDaily.BAND_DAY_METRIC)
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
                    if (row.metric in RestingPulseDaily.METRICS) {
                        if (row.count > 0 && row.metric == RestingPulseDaily.LIVE_METRIC)
                            restingCandidates += RestingPulseDaily.Candidate(row.lastMs, row.lastValue, false)
                        return@forEach
                    }
                    compactedRows += HistoryChartAggregation.rollupRows(row.metric, slot((row.startMs + row.endMs) / 2),
                        row.count, row.sum, row.min, row.max)
                }
            val resting = RestingPulseDaily.pick(restingCandidates, dayOffset)
            resting.picks.forEach { compactedRows += HistoryChartAggregation.CountRow("resting_bpm", slot(it.timeMs), Math.round(it.value).toInt(), 1) }
            cancellation?.throwIfCanceled()
            val chartSeries = unified.historyChartSeries(startMs, endMs, resolution, compactedRows, specs)
            val offset = java.time.ZoneId.systemDefault().rules.getOffset(windowEnd).totalSeconds * 1000L
            val allData = if (HistoryMetricCatalog.includesAllData(sections)) unified.dailySummary(startMs, endMs, offset) else emptyList()
            cancellation?.throwIfCanceled()
            val liveHeartRateCount = unified.historyMetricCount("bpm", MeasurementOrigin.LIVE, startMs, endMs)
            val fitHeartRateCount = unified.historyMetricCount("heart_rate", MeasurementOrigin.BAND, startMs, endMs)
            HistorySnapshot(range, start, windowEnd,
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
