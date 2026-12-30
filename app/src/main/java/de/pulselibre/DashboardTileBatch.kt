package de.pulselibre

import android.content.Context
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Central result cache for #1418 tile statistics. Keys explicitly cover configuration (so enabling a period option
 * never reuses a default render's empty period values), explicit canonical device selection, local day, reception
 * timestamp, step goal, database namespace and a process-wide data generation bumped by successful FIT/import/
 * restore/deletion/device/config changes. TTL only bounds same-input reuse; it is not the invalidation mechanism.
 */
internal object DashboardTileStatisticsCache {
    private const val TTL_MS = 60_000L
    private data class Entry(val stats: DashboardTileStatistics, val storedAt: Long, val requestSequence: Long)
    private val entries = ConcurrentHashMap<String, Entry>()
    private val generation = AtomicLong(0)
    private val requests = AtomicLong(0)

    fun currentGeneration(): Long = generation.get()

    /** N2: process-wide request ordering so an older render/view can never overwrite a newer cached result. */
    fun nextRequestSequence(): Long = requests.incrementAndGet()

    fun get(key: String): DashboardTileStatistics? =
        entries[key]?.takeIf { System.currentTimeMillis() - it.storedAt < TTL_MS }?.stats

    fun put(key: String, stats: DashboardTileStatistics, requestSequence: Long) {
        if (entries.size > 512) {
            val cutoff = System.currentTimeMillis() - TTL_MS
            entries.entries.filter { it.value.storedAt < cutoff }.forEach { entries.remove(it.key, it.value) }
            if (entries.size > 512) entries.clear()
        }
        val now = System.currentTimeMillis()
        entries.compute(key) { _, previous ->
            if (previous != null && previous.requestSequence > requestSequence) previous
            else Entry(stats, now, requestSequence)
        }
    }

    /** Global invalidation after data/settings/selection changes; in-flight results also carry the key generation. */
    fun invalidate() {
        generation.incrementAndGet()
        entries.clear()
    }

    internal fun clearForTest() {
        entries.clear()
        generation.incrementAndGet()
    }
}

/** Observable batch counters for tests/acceptance evidence (not a user-facing metric). */
internal object DashboardTileBatchDiagnostics {
    private val batchCalls = AtomicLong(0)
    private val itemCount = AtomicLong(0)
    private val hookFailures = AtomicLong(0)
    @Volatile var lastBatchSize: Int = 0
        private set
    @Volatile var lastDatabaseSessions: Int = 0
        private set
    @Volatile var lastHookFailure: String? = null
        private set

    fun record(items: Int, sessions: Int) {
        batchCalls.incrementAndGet()
        itemCount.addAndGet(items.toLong())
        lastBatchSize = items
        lastDatabaseSessions = sessions
    }

    fun recordHookFailure(key: String, failure: Throwable) {
        hookFailures.incrementAndGet()
        lastHookFailure = "$key:${failure.javaClass.simpleName}:${failure.message?.take(120).orEmpty()}"
    }

    fun reset() {
        batchCalls.set(0)
        itemCount.set(0)
        hookFailures.set(0)
        lastBatchSize = 0
        lastDatabaseSessions = 0
        lastHookFailure = null
    }

    fun batchCalls(): Long = batchCalls.get()
    fun items(): Long = itemCount.get()
    fun hookFailureCount(): Long = hookFailures.get()
}

internal data class DashboardTileBatchItem(
    val key: String,
    val descriptor: DashboardTileDescriptor,
    val measurement: DashboardMeasurement,
    val metric: DashboardMetric,
    val config: Set<DashboardTileFeature>,
)

internal data class DashboardTileBatchResult(val key: String, val stats: DashboardTileStatistics)

/** One batched background read for all visible numeric overview tiles of a render pass. */
internal fun interface DashboardTileBatchReadPort {
    fun read(
        items: List<DashboardTileBatchItem>,
        now: Instant,
        zone: ZoneId,
        stepGoal: Int?,
    ): List<DashboardTileBatchResult>
}

internal fun dashboardTileNeedsPeriod(config: Set<DashboardTileFeature>): Boolean = config.any {
    it == DashboardTileFeature.WEEK_MIN || it == DashboardTileFeature.WEEK_AVG ||
        it == DashboardTileFeature.WEEK_MAX || it == DashboardTileFeature.MONTH_MIN ||
        it == DashboardTileFeature.MONTH_AVG || it == DashboardTileFeature.MONTH_MAX ||
        it == DashboardTileFeature.PREVIOUS_PERIOD || it == DashboardTileFeature.TREND
}

internal fun dashboardTileCacheKey(
    context: Context,
    descriptorId: String,
    day: LocalDate,
    receivedAt: Instant?,
    config: Set<DashboardTileFeature>,
    stepGoal: Int?,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val app = context.applicationContext
    val featureKey = config.sortedBy { it.ordinal }.joinToString(",") { it.key }
    val selection = MeasurementDeviceSelectionStore.selectedDeviceId(app) ?: "cirqa"
    val dbPath = app.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
    val updated = receivedAt?.toEpochMilli() ?: 0L
    // N7: the 30-minute week-at-this-time window depends on the current time of day; a minute bucket bounds reuse
    // to the same TTL window instead of serving yesterday's 10:00 window all day under an unchanged receivedAt.
    val timeBucket = if (DashboardTileFeature.WEEK_SAME_TIME in config) {
        nowMs / 60_000L
    } else 0L
    // The step goal only changes the steps tile statistics/reference; other tiles keep their cache identity.
    val stepKey = if (descriptorId == DashboardTileCatalog.STEPS) stepGoal ?: -1 else -1
    return "$dbPath|$descriptorId|$day|$updated|$featureKey|$selection|$stepKey|${DashboardTileStatisticsCache.currentGeneration()}|$timeBucket"
}

/**
 * Default batch reader. It opens one database helper/session and one background thread per render pass (instead of
 * one thread and several helpers per tile), reuses the existing typed day/week/FIT/period/active-calorie read ports
 * bound to that session, and shares one 60-day period read per metric between period statistics and the
 * week-at-this-time value. Explicit canonical device selection reads only that device's admitted canonical rows.
 */
internal class DatabaseDashboardTileBatchReadPort(
    private val context: Context,
    private val selectionProvider: (Context) -> CanonicalDeviceSelection = { MeasurementDeviceSelectionStore.read(it) },
) : DashboardTileBatchReadPort {
    override fun read(
        items: List<DashboardTileBatchItem>,
        now: Instant,
        zone: ZoneId,
        stepGoal: Int?,
    ): List<DashboardTileBatchResult> {
        if (items.isEmpty()) return emptyList()
        val day = DashboardDay(LocalDate.ofEpochDay(now.atZone(zone).toLocalDate().toEpochDay()), zone)
        val selection = selectionProvider(context)
        val results = ArrayList<DashboardTileBatchResult>(items.size)
        CirqaDatabase(context).use { helper ->
            DashboardTileBatchDiagnostics.record(items.size, 1)
            if (selection is CanonicalDeviceSelection.Device) {
                readCanonical(helper, items, day, zone, now, selection.deviceId, stepGoal, results)
            } else {
                readDefault(helper, items, day, zone, now, stepGoal, results)
            }
        }
        return results
    }

    private fun readDefault(
        helper: CirqaDatabase,
        items: List<DashboardTileBatchItem>,
        day: DashboardDay,
        zone: ZoneId,
        now: Instant,
        stepGoal: Int?,
        results: MutableList<DashboardTileBatchResult>,
    ) {
        val db = helper.readableDatabase
        val dayPort = SessionDashboardDayReadPort(db)
        val weekPort = SessionTileWeekTimeReadPort(db)
        val activeCaloriesPort = SessionTileActiveCaloriesReadPort(db)
        val dailyPort = DailyValueReadPort { metric, start, end ->
            DatabaseDailyValueReadPort.readEvents(db, metric, start, end)
        }
        val sharedFitPort = DatabaseFitHistoryReadPort(context, sharedHelper = helper)
        val fitFactory: (Context) -> FitHistoryReader = { FitHistoryReader(sharedFitPort) }
        val selection: CanonicalDeviceSelection = CanonicalDeviceSelection.CirqaDefault
        val rollupPort = SessionDashboardRollupReadPort(db)
        val observationPort = SessionDashboardObservationReadPort(db)
        val periodReader = DashboardPeriodReader(
            context, dailyPort, { selection }, rollupPort, observationPort, fitFactory,
        )
        val insightReader = TileInsightReader(
            context, weekPort, activeCaloriesPort, DashboardDayReader(dayPort), fitFactory,
        ) { selection }
        val periodSeries = HashMap<DashboardMeasurement, DashboardPeriodReader.PeriodSeries>()
        val weekWindows = TileInsightCalc.pastWindows(now, zone)
        for (item in items) {
            try {
                val needsPeriod = dashboardTileNeedsPeriod(item.config)
                val weekRequested = DashboardTileFeature.WEEK_SAME_TIME in item.config
                val series = if (needsPeriod) periodSeries.getOrPut(item.measurement) {
                    periodReader.readSeries(item.measurement, zone, day.date, 60, now)
                } else null
                val points = series?.rawPoints
                val weekOverride = when {
                    points != null -> TileInsightReader.weekValuesFor(item.measurement, points, weekWindows)
                    !weekRequested -> emptyList()
                    else -> null
                }
                val insight = insightReader.read(item.measurement, zone, now, weekOverride)
                val daily = series?.values ?: emptyMap()
                val sampleCounts = series?.sampleCounts ?: emptyMap()
                results += DashboardTileBatchResult(
                    item.key, statistics(item, insight, daily, sampleCounts, day.date, stepGoal),
                )
            } catch (_: Exception) {
                // A single unreadable tile stays unavailable; it never blocks the other tiles.
            }
        }
    }

    private fun readCanonical(
        helper: CirqaDatabase,
        items: List<DashboardTileBatchItem>,
        day: DashboardDay,
        zone: ZoneId,
        now: Instant,
        deviceId: String,
        stepGoal: Int?,
        results: MutableList<DashboardTileBatchResult>,
    ) {
        helper.ensureHistoricalStoreCopied()
        val reader = CanonicalDeviceObservationReader(context)
        val weekWindows = TileInsightCalc.pastWindows(now, zone)
        val startDate = day.date.minusDays(60)
        val start = minOf(
            startDate.atStartOfDay(zone).toInstant(),
            weekWindows.minOfOrNull { it.first } ?: startDate.atStartOfDay(zone).toInstant(),
        )
        val end = minOf(day.end, now.plusSeconds(60))
        val readings = HashMap<DashboardMeasurement, List<DashboardObservation>>()
        for (item in items) {
            try {
                val metricKey = item.measurement.canonicalMetricKey()
                val points = readings.getOrPut(item.measurement) {
                    reader.readRange(
                        helper.readableDatabase, deviceId, metricKey,
                        start.toEpochMilli(), end.toEpochMilli(),
                    ).map { it.toDashboardObservation(deviceId, metricKey) }
                }
                val todayPoints = points.filter { day.includes(it.time, now) }
                val today = todayPoints.map { it.toDayObservation() }
                val weekValues = if (DashboardTileFeature.WEEK_SAME_TIME in item.config) {
                    TileInsightReader.weekValuesFor(
                        item.measurement, points.map { it.time to it.value }, weekWindows,
                    )
                } else emptyList()
                val minutes = todayPoints.map { Duration.between(day.start, it.time).toMinutes() }.distinct().size
                val insight = TileInsightCalc.summarize(
                    item.measurement, today, day, now, weekValues,
                    minutesObserved = minutes, availableMinutes = day.availableMinutes(now),
                )
                val dailySummary = if (dashboardTileNeedsPeriod(item.config)) {
                    val periodStart = startDate.atStartOfDay(zone).toInstant()
                    DashboardDailyValues.summarizeObservationsDetailed(
                        points.filter { !it.time.isBefore(periodStart) && it.time.isBefore(day.start) },
                        item.measurement, zone, startDate, day.date,
                    )
                } else DashboardDailySummary(emptyMap(), emptyMap())
                results += DashboardTileBatchResult(
                    item.key, statistics(item, insight, dailySummary.values, dailySummary.sampleCounts, day.date, stepGoal),
                )
            } catch (_: Exception) {
                // Canonical read errors leave that tile unavailable and never fall back to other sources.
            }
        }
    }

    private fun statistics(
        item: DashboardTileBatchItem,
        insight: TileInsight,
        daily: Map<LocalDate, Double>,
        dailySampleCounts: Map<LocalDate, Int>,
        today: LocalDate,
        stepGoal: Int?,
    ): DashboardTileStatistics {
        val measurement = item.measurement
        val goalValue = if (measurement == DashboardMeasurement.STEPS) stepGoal?.toLong() else null
        val progress = if (measurement == DashboardMeasurement.STEPS && goalValue != null && goalValue > 0 && insight.current != null) {
            100.0 * insight.current / goalValue
        } else null
        return DashboardStatisticsCalculator.summarize(
            item.descriptor, insight, daily, today,
            goal = goalValue,
            goalProgress = progress,
            goalReached = progress?.let { it >= 100.0 },
            lastUpdated = item.metric.receivedAt,
            sourcesNote = item.metric.note,
            dailySampleCounts = dailySampleCounts,
        )
    }
}
