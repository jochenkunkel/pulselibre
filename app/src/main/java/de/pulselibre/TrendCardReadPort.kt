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
    val vigorousMinutes: List<Pair<Long, Double>>,
    /** Transparent device/origin note for explicitly selected canonical device reads; null on CIRQA default. */
    val dataOriginNote: String? = null,
    /** Daily step-goal counter history (FIT/live goal values) used by the independent streak path. */
    val stepGoals: List<Pair<Instant, Double>> = emptyList(),
)

/** Typed, batched read boundary for one dashboard trend refresh. */
internal fun interface TrendCardReadPort {
    fun read(request: TrendCardReadRequest): TrendCardReadResult
}

/**
 * SQLite adapter: default selection keeps the existing single-helper CIRQA event/BAND/observation queries.
 * An explicit canonical device selection reads only that device's admitted canonical observations (no CIRQA mixing).
 */
internal class DatabaseTrendCardReadPort(
    private val context: Context,
    private val selectionProvider: (Context) -> CanonicalDeviceSelection = { MeasurementDeviceSelectionStore.read(it) },
    private val includeBandStressProjection: Boolean = true,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
) : TrendCardReadPort {
    override fun read(request: TrendCardReadRequest): TrendCardReadResult = helperFactory(context).use { helper ->
        val selection = selectionProvider(context)
        if (selection is CanonicalDeviceSelection.Device) {
            helper.ensureHistoricalStoreCopied()
            val reader = CanonicalDeviceObservationReader(context)
            val db = helper.readableDatabase
            fun rows(metric: String, startMs: Long, endMs: Long): List<CanonicalReading> =
                reader.readRange(db, selection.deviceId, metric, startMs, endMs)
            val restReadings = rows("resting_heart_rate", request.historyStart.toEpochMilli(), request.completeDaysEnd.toEpochMilli())
            val rest = restReadings.map { Instant.ofEpochMilli(it.measuredAtMs) to it.normalizedValue }
            val stepReadings = rows("steps", request.historyStart.toEpochMilli(), request.completeDaysEnd.toEpochMilli())
            val steps = stepReadings.map { Instant.ofEpochMilli(it.measuredAtMs) to it.normalizedValue }
            val stepTodayReadings = rows("steps", request.historyStart.toEpochMilli(), request.stepsWithTodayEnd.toEpochMilli())
            val stepsWithToday = stepTodayReadings.map { Instant.ofEpochMilli(it.measuredAtMs) to it.normalizedValue }
            val stressReadings = rows("stress", request.bandWeekStartMs, request.bandWeekEndMs)
            val stress = stressReadings.map { it.measuredAtMs to it.normalizedValue }
            val goalReadings = rows("step_goal", request.historyStart.toEpochMilli(), request.stepsWithTodayEnd.toEpochMilli())
            val activeReadings = rows("active_calories", request.bandWeekStartMs, request.bandWeekEndMs)
            val activeCalories = activeReadings
                .map { MonitoringDailyTotals.Sample(it.measuredAtMs, GENERIC_CANONICAL_ACTIVITY_TYPE, it.normalizedValue) }
            val moderateReadings = rows("moderate_activity_minutes", request.bandWeekStartMs, request.bandWeekEndMs)
            val moderate = moderateReadings.map { it.measuredAtMs to it.normalizedValue }
            val vigorousReadings = rows("vigorous_activity_minutes", request.bandWeekStartMs, request.bandWeekEndMs)
            val vigorous = vigorousReadings.map { it.measuredAtMs to it.normalizedValue }
            val allReadings = restReadings + stepTodayReadings + stressReadings + activeReadings + moderateReadings + vigorousReadings
            val origins = allReadings
                .map { "${it.originDisplayLabel()} · Qualität ${it.qualityDisplayText()}" }
                .distinct()
                .joinToString(", ")
                .ifBlank { "keine Daten" }
            return@use TrendCardReadResult(
                rest, steps, stepsWithToday, stress, activeCalories, moderate, vigorous,
                dataOriginNote = "Gerät: ${selection.deviceId} · Quelle: $origins · Qualität über MeasurementAnalysisContract geprüft",
                stepGoals = goalReadings.map { Instant.ofEpochMilli(it.measuredAtMs) to it.normalizedValue },
            )
        }
        val db = helper.readableDatabase
        val rest = DatabaseDailyValueReadPort.readEvents(
            db, DashboardMeasurement.RESTING_PULSE, request.historyStart, request.completeDaysEnd
        )
        val (steps, stepsWithToday) = DatabaseDailyValueReadPort.readEventsForNestedWindows(
            db, DashboardMeasurement.STEPS, request.historyStart,
            request.completeDaysEnd, request.stepsWithTodayEnd
        )

        val stress = if (includeBandStressProjection) {
            try {
                UnifiedMeasurements(helper.writableDatabase).also { it.refreshForRead() }
                    .points(MeasurementOrigin.BAND, "stress", request.bandWeekStartMs, request.bandWeekEndMs)
                    .map { it.measuredAtMs to it.value }
            } catch (_: Exception) { emptyList() }
        } else emptyList()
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

        val stepGoals = try {
            DatabaseDailyValueReadPort.readEvents(
                db, DashboardMeasurement.GOAL, request.historyStart, request.stepsWithTodayEnd
            )
        } catch (_: Exception) { emptyList() }
        TrendCardReadResult(rest, steps, stepsWithToday, stress, activeCalories, moderate, vigorous,
            stepGoals = stepGoals)
    }

    private companion object {
        const val GENERIC_CANONICAL_ACTIVITY_TYPE = 0
    }
}
