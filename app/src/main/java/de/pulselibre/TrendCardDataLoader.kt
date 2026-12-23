package de.pulselibre

import java.time.LocalDate
import java.time.ZoneId

/** Purely combines the one batched trend-card read with the existing daily and trend projections. */
internal class TrendCardDataLoader(private val port: TrendCardReadPort) {
    fun load(today: LocalDate, zone: ZoneId): TrendCardView.Data {
        val first = today.minusDays(180)
        val bandFirst = today.minusDays(WeekSummary.DAYS.toLong())
        val result = port.read(
            TrendCardReadRequest(
                historyStart = first.atStartOfDay(zone).toInstant(),
                completeDaysEnd = today.atStartOfDay(zone).toInstant(),
                stepsWithTodayEnd = today.plusDays(1).atStartOfDay(zone).toInstant(),
                bandWeekStartMs = bandFirst.atStartOfDay(zone).toInstant().toEpochMilli(),
                bandWeekEndMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
            )
        )
        val rest = DailyAggregation.group(result.restingPulseRows, zone, steps = false)
        val steps = DailyAggregation.group(result.stepsRows, zone, steps = true)
        val stepsWithToday = DailyAggregation.group(result.stepsWithTodayRows, zone, steps = true)
        val windows = listOf(7, 28, 90)
        val restTrends = windows.map { TrendAnalysis.analyze(rest, today, it, 1.0) }
        val stepTrends = windows.map { TrendAnalysis.analyze(steps, today, it, 500.0) }
        // Sleep and HRV are not decoded from the band yet (FIT): those hypotheses stay named and "not computable".
        val hypotheses = RelationshipHypotheses.evaluate(steps, rest)
        val primary = hypotheses.first()
        return TrendCardView.Data(
            FitnessOverview.assess(stepTrends[1], restTrends[1]), restTrends, stepTrends,
            primary.primary!!.copy(verdict = primary.verdict),
            PairedCorrelation.pair(steps, rest, 1).map { it.second to it.third }, rest, steps, today,
            PairedCorrelation.sensitivity(steps, rest, 1), stepsWithToday, hypotheses,
            WeekSummary.dailyMean(result.stressRows, zone),
            WeekSummary.activeKcalDaily(result.activeCalories, zone),
            WeekSummary.intensityDaily(result.moderateMinutes, result.vigorousMinutes, zone),
            dataOriginNote = result.dataOriginNote,
        )
    }
}
