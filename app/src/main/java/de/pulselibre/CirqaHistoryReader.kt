package de.pulselibre

import android.content.Context
import java.time.Instant

/** Read-only history projection. SQL emits bounded time/value histograms instead of materializing raw chart points. */
class CirqaHistoryReader(private val context: Context) {
    fun read(range: HistoryRange, now: Instant = Instant.now(), offset: Int = 0): HistorySnapshot =
        CirqaSqliteBusyRetry.runPatiently { readOnce(range, now, offset) }

    private fun readOnce(range: HistoryRange, now: Instant, offset: Int): HistorySnapshot {
        val windowEnd = range.windowEnd(now, offset.coerceIn(0, range.maxOffset()))
        val start = range.startAt(windowEnd)
        val startMs = start.toEpochMilli()
        val endMs = windowEnd.toEpochMilli()
        val resolution = HistoryResolution.forRange(range)
        return CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            val unified = UnifiedMeasurements(db)
            unified.refresh()

            var fitFailed = false
            val fit = try { FitHistoryReader(context).summary(unified, start, windowEnd) }
                catch (_: Exception) { fitFailed = true; null }

            val compactedBefore = maxOf(ObservationRollups.rawCutoff(db), LiveRollups.liveCutoff(db))
                .takeIf { it > startMs }?.let(Instant::ofEpochMilli)
            val slotMs = resolution.duration.toMillis()
            val slotCount = ((endMs - startMs + slotMs - 1L) / slotMs).coerceAtLeast(1L)
            fun slot(timeMs: Long): Int = if (timeMs == endMs) (slotCount - 1L).toInt()
                else ((timeMs - startMs) / slotMs).toInt().coerceIn(0, (slotCount - 1L).toInt())
            val compactedRows = ArrayList<HistoryChartAggregation.CountRow>()
            ObservationRollups.forDisplay(db, startMs, endMs)
                .filter { it.metric in HistoryMetricCatalog.ALL_METRICS && ObservationRollups.KINDS[it.metric] == ObservationRollups.Kind.GAUGE }
                .forEach { row ->
                    compactedRows += HistoryChartAggregation.CountRow(row.metric, slot((row.startMs + row.endMs) / 2),
                        kotlin.math.round(row.mean).toInt(), 1)
                }
            LiveRollups.forDisplay(db, startMs, endMs)
                .filter { it.metric in HistoryMetricCatalog.ALL_METRICS && LiveRollups.KINDS[it.metric] == LiveRollups.Kind.GAUGE }
                .forEach { row ->
                    compactedRows += HistoryChartAggregation.CountRow(row.metric, slot((row.startMs + row.endMs) / 2),
                        kotlin.math.round(row.mean).toInt(), 1)
                }
            val chartSeries = unified.historyChartSeries(startMs, endMs, resolution, compactedRows)
            val offset = java.time.ZoneId.systemDefault().rules.getOffset(windowEnd).totalSeconds * 1000L
            val allData = unified.dailySummary(startMs, endMs, offset)
            val liveHeartRateCount = unified.historyMetricCount("bpm", MeasurementOrigin.LIVE, startMs, endMs)
            val fitHeartRateCount = unified.historyMetricCount("heart_rate", MeasurementOrigin.BAND, startMs, endMs)
            HistorySnapshot(range, start, windowEnd,
                heartRate = emptyList(), oxygen = emptyList(),
                fitHeartRate = emptyList(), fitAvailable = fit?.available ?: false,
                fitReadFailed = fitFailed, fitNewest = fit?.newest,
                fitKinds = fit?.kinds.orEmpty(), fitDuplicates = fit?.duplicates ?: 0,
                allData = allData, unified = emptyMap(), compactedBefore = compactedBefore,
                chartSeries = chartSeries, liveHeartRateCount = liveHeartRateCount,
                fitHeartRateCount = fitHeartRateCount)
        }
    }
}
