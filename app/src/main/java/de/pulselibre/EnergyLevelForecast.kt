package de.pulselibre

import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.roundToInt

/** Local planning estimate for movement energy; it is not a measured calorie deficit or a weight-loss prediction. */
internal object EnergyLevelForecast {
    const val MIN_CALIBRATION_DAYS = 7
    const val CALIBRATION_WINDOW_DAYS = 14
    const val MAX_SAMPLE_AGE_HOURS = 8L
    /** Do not assign a deficit by default; the user may explicitly choose a planning margin. */
    const val DEFAULT_DEFICIT_KCAL = 0
    const val MIN_DEFICIT_KCAL = 0
    const val MAX_DEFICIT_KCAL = 750
    const val LIKELY_SCORE_THRESHOLD = 55

    enum class ActivityLevel(val pal: Double) {
        LOW(1.20), LIGHT(1.375), MODERATE(1.55), HIGH(1.725)
    }
    enum class Status { RELAX, LIKELY, MOVE, UNAVAILABLE }
    enum class Quality { GOOD, LIMITED, NONE }

    data class Profile(
        val ageYears: Int?,
        val heightCm: Double?,
        val weightKg: Double?,
        /** Mifflin–St Jeor formula parameter (MALE/FEMALE); unset uses the male variant as a marked default (#951). */
        val formulaParameter: String?,
    )
    data class Settings(
        val enabled: Boolean = true,
        val goalEnabled: Boolean = true,
        val targetDeficitKcal: Int = DEFAULT_DEFICIT_KCAL,
        val activityLevel: ActivityLevel = ActivityLevel.MODERATE,
        val autoCalibration: Boolean = true,
        val intakeKcal: Int? = null,
    )
    data class ActiveEnergy(val kcal: Double, val measuredAt: ZonedDateTime, val source: String)
    data class Result(
        val status: Status,
        /** 0 is right (unlikely), 50 center, 100 left (target reached/surpassed). */
        val score: Int?,
        val quality: Quality,
        val bmrKcal: Int? = null,
        val baselineActiveKcal: Int? = null,
        val targetActiveKcal: Int? = null,
        val measuredActiveKcal: Int? = null,
        val projectedActiveKcal: Int? = null,
        val uncertaintyKcal: Int? = null,
        val calibrationDays: Int = 0,
        val targetDeficitKcal: Int = DEFAULT_DEFICIT_KCAL,
        val targetSource: String = "activity_level",
        val measuredAt: ZonedDateTime? = null,
        val source: String? = null,
        val reason: String? = null,
        /** true when no formula parameter was chosen and the male default (+5) was used; the UI marks this. */
        val formulaDefaulted: Boolean = false,
    )

    /** Owner decision #951 (2026-12-04): no validated neutral variant exists; an unset choice uses the male variant. */
    fun usesDefaultFormula(profile: Profile): Boolean = profile.formulaParameter != "MALE" && profile.formulaParameter != "FEMALE"

    /** Mifflin–St Jeor; returns null instead of guessing when age, height or weight is missing. */
    fun bmrKcal(profile: Profile): Double? {
        val age = profile.ageYears?.takeIf { it in 18..100 } ?: return null
        val height = profile.heightCm?.takeIf { it.isFinite() && it in 120.0..230.0 } ?: return null
        val weight = profile.weightKg?.takeIf { it.isFinite() && it in 30.0..300.0 } ?: return null
        val sexConstant = when (profile.formulaParameter) {
            "MALE" -> 5.0
            "FEMALE" -> -161.0
            else -> 5.0 // default (#951); only replaces a missing formula choice, never missing body data
        }
        return (10.0 * weight + 6.25 * height - 5.0 * age + sexConstant).takeIf { it in 500.0..5000.0 }
    }

    /**
     * Baseline movement energy is calibrated from the median of complete prior local days (at least seven), or from
     * the user's explicitly selected activity level. The current direct active-energy counter is the sole movement
     * energy input: steps, heart rate and sport-session calories are not added to it.
     */
    fun calculate(
        profile: Profile,
        settings: Settings,
        now: ZonedDateTime,
        activeToday: ActiveEnergy?,
        priorDailyActiveKcal: Map<LocalDate, Double>,
    ): Result {
        if (!settings.enabled) return Result(Status.UNAVAILABLE, null, Quality.NONE, reason = "display_disabled")
        if (!settings.goalEnabled) return Result(Status.UNAVAILABLE, null, Quality.NONE, reason = "goal_disabled")
        val bmr = bmrKcal(profile) ?: return Result(Status.UNAVAILABLE, null, Quality.NONE,
            reason = "profile_missing")
        val active = activeToday?.takeIf {
            it.kcal.isFinite() && it.kcal in 0.0..20_000.0 && it.measuredAt.toLocalDate() == now.toLocalDate() &&
                !it.measuredAt.isAfter(now) && Duration.between(it.measuredAt, now) <= Duration.ofHours(MAX_SAMPLE_AGE_HOURS)
        } ?: return Result(Status.UNAVAILABLE, null, Quality.NONE, bmrKcal = bmr.roundToInt(),
            reason = "active_energy_missing")

        val calibration = priorDailyActiveKcal.entries
            .filter { (day, kcal) -> day.isBefore(now.toLocalDate()) && !day.isBefore(now.toLocalDate().minusDays(CALIBRATION_WINDOW_DAYS.toLong())) && kcal.isFinite() && kcal in 0.0..20_000.0 }
            .sortedBy { it.key }
        val calibrated = settings.autoCalibration && calibration.size >= MIN_CALIBRATION_DAYS
        val bmrValue = bmr
        val baseline = if (calibrated) median(calibration.map { it.value }) else bmrValue * (settings.activityLevel.pal - 1.0)
        if (!baseline.isFinite() || baseline < 0.0) return Result(Status.UNAVAILABLE, null, Quality.NONE,
            reason = "baseline_missing")
        val deficit = settings.targetDeficitKcal.coerceIn(MIN_DEFICIT_KCAL, MAX_DEFICIT_KCAL)
        val intake = settings.intakeKcal?.takeIf { it in 800..8_000 }
        val goal = intake?.let { it + deficit - bmrValue }?.coerceAtLeast(0.0)
            ?: (baseline + deficit)
        if (intake != null && intake + deficit <= bmrValue) return Result(Status.UNAVAILABLE, null, Quality.NONE,
            bmrKcal = bmrValue.roundToInt(), reason = "intake_target_invalid")

        val dayStart = now.toLocalDate().atStartOfDay(now.zone)
        val dayEnd = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
        val elapsed = (Duration.between(dayStart, now).seconds.toDouble() /
            Duration.between(dayStart, dayEnd).seconds.toDouble()).coerceIn(0.0, 1.0)
        val remaining = 1.0 - elapsed
        val forecast = active.kcal + baseline * remaining
        val deviations = calibration.map { abs(it.value - baseline) }
        val uncertaintyPerDay = if (calibrated) median(deviations) * 1.4826 else baseline * 0.35
        val uncertainty = uncertaintyPerDay * kotlin.math.sqrt(remaining.coerceAtLeast(0.0))
        val baseConfidence = when {
            calibrated -> 0.90
            else -> 0.62
        }
        val uncertaintyRatio = if (goal <= 0.0) 0.0 else (uncertainty / goal).coerceIn(0.0, 1.0)
        val confidence = baseConfidence * (1.0 - 0.75 * uncertaintyRatio)
        val ratio = if (goal <= 0.0) 1.0 else forecast / goal
        // A forecast may say "likely", but only measured target completion can put the marker fully at the green end.
        val rawScore = (ratio * 100.0).coerceIn(0.0, 90.0)
        val score = (50.0 + (rawScore - 50.0) * confidence).roundToInt().coerceIn(0, 100)
        // Keep a fresh, partial morning from being judged like a finished day; there is still most of the day to move.
        val displayedScore = if (elapsed < 0.45 && active.kcal < goal) maxOf(score, LIKELY_SCORE_THRESHOLD) else score
        val status = when {
            goal <= 0.0 || active.kcal >= goal -> Status.RELAX
            displayedScore >= LIKELY_SCORE_THRESHOLD -> Status.LIKELY
            else -> Status.MOVE
        }
        return Result(
            status = status,
            score = if (goal <= 0.0 || active.kcal >= goal) 100 else displayedScore,
            quality = if (calibrated) Quality.GOOD else Quality.LIMITED,
            bmrKcal = bmrValue.roundToInt(),
            baselineActiveKcal = baseline.roundToInt(),
            targetActiveKcal = goal.roundToInt(),
            measuredActiveKcal = active.kcal.roundToInt(),
            projectedActiveKcal = forecast.roundToInt(),
            uncertaintyKcal = uncertainty.roundToInt(),
            calibrationDays = if (calibrated) calibration.size else 0,
            targetDeficitKcal = deficit,
            targetSource = if (intake != null) "intake" else "activity_level",
            measuredAt = active.measuredAt,
            source = active.source,
            formulaDefaulted = usesDefaultFormula(profile),
        )
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2.0
    }
}
