package de.pulselibre

import java.time.LocalDate

/**
 * "Letzte 7 Tage" (#265): the seven complete days before today, each row with its own coverage ("x von 7 Tagen").
 * Averages are taken only over days that have a value; missing days are never counted as 0 and resting pulse is
 * only what the device reported (no minimum-of-day estimate). No score, no rating.
 */
internal object WeekSummary {
    const val DAYS = 7

    data class Row(
        val label: String,
        /** Formatted value, or null when no day of the week has data. */
        val value: String?,
        val validDays: Int,
        /** Optional second line, e.g. the goal statement. */
        val detail: String? = null,
    ) {
        fun text() = "$label: ${value ?: "keine Daten"}"
        fun coverage() = "$validDays von $DAYS Tagen"
        fun description() = text() + (if (value != null) ", ${coverage()}" else "") + (detail?.let { ". $it" } ?: "")
    }

    data class Result(val rows: List<Row>, val unavailable: String) {
        val days: Int get() = DAYS
    }

    /** Sources that are not backed by validated daily values yet. */
    const val UNAVAILABLE = "Ohne Tageswerte (noch keine geprüften Tagesreihen; Gerätewerte erscheinen nur live): Schlafdauer."
    const val STRESS_LABEL = "Ø Stress (Band, Geräteskala)"
    const val ACTIVE_KCAL_LABEL = "Ø aktive Kalorien pro Tag (Band)"
    const val INTENSITY_LABEL = "Ø Intensitätsminuten pro Tag (Band, mäßig + 2 × hoch)"

    /**
     * [stressDaily] (#329): per-day mean of the band's FIT stress values (1–100, device scale, status codes already
     * excluded by the decoder). Days without a band value are missing, never 0.
     */
    fun build(stepsDaily: Map<LocalDate, Double>, restDaily: Map<LocalDate, Double>, today: LocalDate,
              stepGoal: Int?, stressDaily: Map<LocalDate, Double> = emptyMap(),
              activeKcalDaily: Map<LocalDate, Double> = emptyMap(), intensityDaily: Map<LocalDate, Double> = emptyMap(),
              stepGoalForDay: ((LocalDate) -> Int?)? = null,
              format: (Double) -> String): Result {
        val days = (1..DAYS).map { today.minusDays(it.toLong()) }
        fun valid(m: Map<LocalDate, Double>) = days.mapNotNull { d -> m[d]?.takeIf { it.isFinite() && it >= 0.0 } }
        val steps = valid(stepsDaily)
        val rest = valid(restDaily).filter { it > 0.0 }
        val stress = valid(stressDaily).filter { it in 1.0..100.0 }
        val kcal = valid(activeKcalDaily)
        val intensity = valid(intensityDaily)
        val goalDetail = if (stepGoalForDay != null) {
            val evaluated = days.mapNotNull { day ->
                val value = stepsDaily[day]?.takeIf { it.isFinite() && it >= 0.0 } ?: return@mapNotNull null
                val goal = stepGoalForDay(day)?.takeIf { it > 0 } ?: return@mapNotNull null
                value to goal
            }
            val goals = evaluated.map { it.second }.distinct()
            when {
                evaluated.isEmpty() -> null
                goals.size == 1 -> "Ziel (${goals.single()}) erreicht an ${evaluated.count { it.first >= it.second }} von ${evaluated.size} Tagen mit Daten."
                else -> "Jeweiliges Tagesziel erreicht an ${evaluated.count { it.first >= it.second }} von ${evaluated.size} Tagen mit Daten."
            }
        } else stepGoal?.takeIf { it > 0 && steps.isNotEmpty() }?.let { goal ->
            "Ziel ($goal) erreicht an ${steps.count { it >= goal }} von ${steps.size} Tagen mit Daten."
        }
        return Result(listOf(
            Row("Ø Schritte pro Tag", steps.takeIf { it.isNotEmpty() }?.let { format(it.average()) }, steps.size, goalDetail),
            Row("Schritte gesamt", steps.takeIf { it.isNotEmpty() }?.let { format(it.sum()) + " (nur Tage mit Daten)" }, steps.size),
            Row("Ø Geräte-Ruhepuls", rest.takeIf { it.isNotEmpty() }?.let { format(it.average()) + " bpm" }, rest.size),
            Row(STRESS_LABEL, stress.takeIf { it.isNotEmpty() }?.let { format(it.average()) }, stress.size),
            Row(ACTIVE_KCAL_LABEL, kcal.takeIf { it.isNotEmpty() }?.let { format(it.average()) + " kcal" }, kcal.size),
            Row(INTENSITY_LABEL, intensity.takeIf { it.isNotEmpty() }?.let { format(it.average()) + " min" }, intensity.size),
        ), UNAVAILABLE)
    }

    /**
     * #329: daily band active calories from the cumulative monitoring counters (reset at local midnight, #779). Only
     * days whose counters rose monotonically are kept; others are missing, never estimated.
     */
    fun activeKcalDaily(samples: List<MonitoringDailyTotals.Sample>, zone: java.time.ZoneId): Map<LocalDate, Double> =
        MonitoringDailyTotals.totals(samples, zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
            .filterValues { it.monotonic }.mapValues { it.value.total }

    /**
     * Seven complete local days in chronological order. A null value means missing data;
     * a recorded zero is valid and must never be treated as a gap.
     * The caller may render these points with the shared ChartFrame (#816).
     */
    fun dailySeries(values: Map<LocalDate, Double>, today: LocalDate): List<Pair<LocalDate, Double?>> =
        (DAYS downTo 1).map { offset ->
            val day = today.minusDays(offset.toLong())
            val value = values[day]?.takeIf { it.isFinite() && it >= 0.0 }
            day to value
        }

    /**
     * #329: daily intensity minutes from the band's FIT monitoring records (55/33 moderate, 55/34 vigorous). Each record
     * carries the minutes of its own interval, so the day is the sum of the distinct records of that local day, and the
     * total weights vigorous minutes twice. Verified against Garmin Connect on 27.–29.11.2026 (moderate, vigorous and
     * total identical on every day). A record time that is stored twice with different values makes its day ambiguous:
     * that day is missing, never guessed.
     */
    fun intensityDaily(moderate: List<Pair<Long, Double>>, vigorous: List<Pair<Long, Double>>,
                       zone: java.time.ZoneId): Map<LocalDate, Double> =
        perDayMinutes(moderate, vigorous, zone) { m, v -> m + 2.0 * v }

    /**
     * Daily active minutes from the same validated moderate/vigorous FIT records without the intensity weighting
     * (moderate + vigorous). Ambiguous or invalid days remain missing, never estimated.
     */
    fun activeMinutesDaily(moderate: List<Pair<Long, Double>>, vigorous: List<Pair<Long, Double>>,
                           zone: java.time.ZoneId): Map<LocalDate, Double> =
        perDayMinutes(moderate, vigorous, zone) { m, v -> m + v }

    private fun perDayMinutes(moderate: List<Pair<Long, Double>>, vigorous: List<Pair<Long, Double>>,
                              zone: java.time.ZoneId, combine: (Double, Double) -> Double): Map<LocalDate, Double> {
        fun perDay(points: List<Pair<Long, Double>>): Map<LocalDate, Double?> = points
            .filter { it.second.isFinite() && it.second >= 0.0 }
            .groupBy { java.time.Instant.ofEpochMilli(it.first).atZone(zone).toLocalDate() }
            .mapValues { (_, day) ->
                val byTime = day.groupBy({ it.first }, { it.second })
                if (byTime.values.any { it.distinct().size > 1 }) null else byTime.values.sumOf { it.first() }
            }
        val mod = perDay(moderate); val vig = perDay(vigorous)
        return (mod.keys + vig.keys).mapNotNull { day ->
            val m = if (day in mod) mod[day] ?: return@mapNotNull null else 0.0
            val v = if (day in vig) vig[day] ?: return@mapNotNull null else 0.0
            day to combine(m, v)
        }.toMap()
    }

    /** Per local day mean of band stress points (time ms, value); only 1–100. */
    fun dailyMean(points: List<Pair<Long, Double>>, zone: java.time.ZoneId): Map<LocalDate, Double> =
        points.filter { it.second in 1.0..100.0 }
            .groupBy { java.time.Instant.ofEpochMilli(it.first).atZone(zone).toLocalDate() }
            .mapValues { (_, v) -> v.map { it.second }.average() }

}
