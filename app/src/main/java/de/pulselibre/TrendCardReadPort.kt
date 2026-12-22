package de.pulselibre

import android.content.Context
import java.time.Instant

/** All source rows needed by one trend-card refresh, with their original query windows. */
internal data class TrendCardReadRequest(
    val historyStart: Instant,
    val completeDaysEnd: Instant,
    val stepsWithTodayEnd: Instant,
    val bandWeekStartMs: Long,
    val bandWeekEndMs: Long
)

internal data class TrendCardReadResult(
    val restingPulseRows: List<Pair<Instant, Double>>,
    val stepsRows: List<Pair<Instant, Double>>,
    val stepsWithTodayRows: List<Pair<Instant, Double>>,
    val stressRows: List<Pair<Long, Double>>,
    val activeCalories: List<MonitoringDailyTotals.Sample>,
    val moderateMinutes: List<Pair<Long, Double>>,
    val vigorousMinutes: List<Pair<Long, Double>>
)

/** Typed, batched read boundary for one dashboard trend refresh. */
internal fun interface TrendCardReadPort {
    fun read(request: TrendCardReadRequest): TrendCardReadResult
}

/** SQLite adapter: every trend-card input is read through one database helper and one refresh attempt. */
internal class DatabaseTrendCardReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : TrendCardReadPort {
    override fun read(request: TrendCardReadRequest): TrendCardReadResult = helperFactory(context).use { helper ->
        val db = helper.readableDatabase
        val rest = DatabaseDailyValueReadPort.readEvents(
            db, DashboardMeasurement.RESTING_PULSE, request.historyStart, request.completeDaysEnd
        )
        val (steps, stepsWithToday) = DatabaseDailyValueReadPort.readEventsForNestedWindows(
            db, DashboardMeasurement.STEPS, request.historyStart,
            request.completeDaysEnd, request.stepsWithTodayEnd
        )

        val stress = try {
            UnifiedMeasurements(helper.writableDatabase).also { it.refreshForRead() }
                .points(MeasurementOrigin.BAND, "stress", request.bandWeekStartMs, request.bandWeekEndMs)
                .map { it.measuredAtMs to it.value }
        } catch (_: Exception) { emptyList() }
        val activeCalories = try {
            // Existing counter rule includes a record stamped exactly at today's midnight as the prior day's close.
            MonitoringDailyTotals.readActiveCalories(helper.readableDatabase, request.bandWeekStartMs, request.bandWeekEndMs)
        } catch (_: Exception) { emptyList() }
        val (moderate, vigorous) = try {
            fun read(metric: String) = helper.readableDatabase.rawQuery(
                "SELECT measured_at_ms, value FROM observations WHERE metric=? AND measured_at_ms>=? AND measured_at_ms<?",
                arrayOf(metric, request.bandWeekStartMs.toString(), request.bandWeekEndMs.toString())
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getDouble(1)) } }
            read("moderate_activity_minutes") to read("vigorous_activity_minutes")
        } catch (_: Exception) { emptyList<Pair<Long, Double>>() to emptyList() }

        TrendCardReadResult(rest, steps, stepsWithToday, stress, activeCalories, moderate, vigorous)
    }
}
