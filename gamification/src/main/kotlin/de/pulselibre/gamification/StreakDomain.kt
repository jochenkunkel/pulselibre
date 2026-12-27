package de.pulselibre.gamification

import java.time.LocalDate

/**
 * Pure streak domain (Issue #1379). A streak counts consecutive local calendar days on which a personal daily goal
 * was demonstrably reached. It is independent of Android, databases and the challenge engine.
 */

enum class StreakMetric { STEPS, ACTIVE_CALORIES_KCAL, ACTIVE_MINUTES, ENERGY_LEVEL }

/** How the daily step goal is determined. Fixed is independent from the dynamic product step goal. */
sealed interface StepGoalRule {
    data class Fixed(val steps: Int) : StepGoalRule {
        init { require(steps in MIN_STEPS..MAX_STEPS) { "fixed step goal out of range" } }
    }

    /** Uses the existing effective daily goal path, capped at [capSteps] when present. */
    data class DynamicEffective(val capSteps: Int? = null) : StepGoalRule {
        init {
            if (capSteps != null) require(capSteps in MIN_STEPS..MAX_STEPS) { "dynamic step goal cap out of range" }
        }
    }

    companion object {
        const val MIN_STEPS = 100
        const val MAX_STEPS = 100_000
    }
}

/** Personal goal configuration for one validity period. Validated on construction; no retroactive rewriting. */
data class StreakGoalSettings(
    val metric: StreakMetric = StreakMetric.STEPS,
    val stepRule: StepGoalRule? = if (metric == StreakMetric.STEPS) StepGoalRule.Fixed(12_000) else null,
    /** Fixed target for ACTIVE_CALORIES_KCAL (kcal) or ACTIVE_MINUTES (minutes); unused for STEPS/ENERGY_LEVEL. */
    val fixedTarget: Double? = null,
) {
    init {
        when (metric) {
            StreakMetric.STEPS -> {
                require(stepRule != null) { "steps streak needs a step goal rule" }
                require(fixedTarget == null) { "steps streak uses stepRule, not fixedTarget" }
            }
            StreakMetric.ACTIVE_CALORIES_KCAL -> {
                require(stepRule == null) { "calorie streak must not carry a step rule" }
                require(fixedTarget != null && fixedTarget.isFinite() && fixedTarget in 50.0..20_000.0) {
                    "active calorie goal out of validated range"
                }
            }
            StreakMetric.ACTIVE_MINUTES -> {
                require(stepRule == null) { "minute streak must not carry a step rule" }
                require(fixedTarget != null && fixedTarget.isFinite() && fixedTarget in 5.0..1_440.0) {
                    "active minute goal out of validated range"
                }
            }
            StreakMetric.ENERGY_LEVEL -> {
                require(stepRule == null) { "energy-level streak must not carry a step rule" }
                require(fixedTarget == null) { "energy-level goal comes from the existing forecast, not a new target" }
            }
        }
    }

    companion object {
        fun stepsFixed(steps: Int) = StreakGoalSettings(StreakMetric.STEPS, StepGoalRule.Fixed(steps))
        fun stepsDynamic(capSteps: Int? = null) = StreakGoalSettings(StreakMetric.STEPS, StepGoalRule.DynamicEffective(capSteps))
        fun activeCalories(kcal: Double) = StreakGoalSettings(StreakMetric.ACTIVE_CALORIES_KCAL, null, kcal)
        fun activeMinutes(minutes: Double) = StreakGoalSettings(StreakMetric.ACTIVE_MINUTES, null, minutes)
        fun energyLevel() = StreakGoalSettings(StreakMetric.ENERGY_LEVEL, null, null)
    }
}

enum class GoalHistoryOrigin {
    /** Explicitly configured/recorded user goal change (or an explicit API choice). */
    RECORDED,
    /** Built-in default created when a new installation first initializes, valid from that install day. */
    INSTALLATION_DEFAULT,
    /** Synthetic pre-G8.8 default entry (effective 1970-01-01) preserved losslessly but never evaluated as history. */
    LEGACY_DEFAULT_1970,
}

data class GoalHistoryEntry(
    val effectiveFrom: LocalDate,
    val settings: StreakGoalSettings,
    val origin: GoalHistoryOrigin = GoalHistoryOrigin.RECORDED,
)

/**
 * Local goal history: a change is valid from its effective date forward only. Earlier days keep the goal that was
 * valid for them; retroactive fixed-goal evaluation is an explicit separate mode, never a silent rewrite.
 */
class StreakGoalHistory(entries: List<GoalHistoryEntry>) {
    val entries: List<GoalHistoryEntry> = entries.sortedBy { it.effectiveFrom }.also { sorted ->
        require(sorted.isNotEmpty()) { "goal history needs at least one entry" }
        require(sorted.zipWithNext().none { (a, b) -> a.effectiveFrom == b.effectiveFrom }) {
            "duplicate effective date in goal history"
        }
    }

    /** Raw lookup (all retained entries, including a preserved legacy marker); use [resolveForEvaluation] for history. */
    fun resolve(day: LocalDate): StreakGoalSettings? = entryFor(day)?.settings

    private fun entryFor(day: LocalDate): GoalHistoryEntry? {
        var low = 0
        var high = entries.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (!entries[mid].effectiveFrom.isAfter(day)) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return if (found >= 0) entries[found] else null
    }

    /**
     * Evaluation lookup: legacy synthetic 1970 defaults are preserved in the history for migration transparency
     * but never claim a historical goal. A recorded user goal always takes precedence over an installation default
     * (even when the recorded change is backdated before the default anchor); an anchored installation default only
     * applies while no recorded change is effective yet.
     */
    fun resolveForEvaluation(day: LocalDate): StreakGoalSettings? =
        entryForEvaluation(day)?.settings

    /** Actual documented timeline, excluding legacy markers and installation defaults superseded by a recorded goal. */
    fun effectiveTimeline(): List<GoalHistoryEntry> {
        val recorded = entries.filter { it.origin == GoalHistoryOrigin.RECORDED }
        return entries.filter { entry ->
            when (entry.origin) {
                GoalHistoryOrigin.LEGACY_DEFAULT_1970 -> false
                GoalHistoryOrigin.RECORDED -> true
                GoalHistoryOrigin.INSTALLATION_DEFAULT ->
                    recorded.none { !it.effectiveFrom.isAfter(entry.effectiveFrom) }
            }
        }
    }

    private fun entryForEvaluation(day: LocalDate): GoalHistoryEntry? {
        val recorded = latestOnOrBefore(day) { it.origin == GoalHistoryOrigin.RECORDED }
        if (recorded != null) return recorded
        return latestOnOrBefore(day) { it.origin == GoalHistoryOrigin.INSTALLATION_DEFAULT }
    }

    private fun latestOnOrBefore(day: LocalDate, predicate: (GoalHistoryEntry) -> Boolean): GoalHistoryEntry? {
        var low = 0
        var high = entries.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (!entries[mid].effectiveFrom.isAfter(day)) {
                if (predicate(entries[mid])) found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return if (found >= 0) entries[found] else null
    }

    override fun equals(other: Any?): Boolean = other is StreakGoalHistory && entries == other.entries
    override fun hashCode(): Int = entries.hashCode()
    override fun toString(): String = "StreakGoalHistory(entries=$entries)"

    fun change(effectiveFrom: LocalDate, settings: StreakGoalSettings): StreakGoalHistory {
        val existing = entries.indexOfFirst { it.effectiveFrom == effectiveFrom }
        if (existing >= 0) {
            require(entries[existing].settings == settings) { "goal for $effectiveFrom already exists" }
            if (entries[existing].origin == GoalHistoryOrigin.LEGACY_DEFAULT_1970) {
                val updated = entries.toMutableList()
                updated[existing] = entries[existing].copy(origin = GoalHistoryOrigin.RECORDED)
                return StreakGoalHistory(updated)
            }
            return this
        }
        return StreakGoalHistory(entries + GoalHistoryEntry(effectiveFrom, settings, GoalHistoryOrigin.RECORDED))
    }

    companion object {
        fun of(
            settings: StreakGoalSettings,
            effectiveFrom: LocalDate = LocalDate.of(1970, 1, 1),
            origin: GoalHistoryOrigin = GoalHistoryOrigin.RECORDED,
        ) = StreakGoalHistory(listOf(GoalHistoryEntry(effectiveFrom, settings, origin)))
    }
}

enum class StepGoalSource { PROFILE_OWN, DEVICE_DYNAMIC }

data class EffectiveDailyStepGoal(val steps: Int, val source: StepGoalSource)

object StepGoalPolicy {
    /**
     * Caps the existing dynamic device step goal at the configured upper bound. Null/invalid input stays null
     * (unknown), never zero; an explicit fixed streak goal is independent and handled by the engine.
     */
    fun cappedDynamicGoal(rawDynamicGoal: Int?, capSteps: Int?): Int? {
        val raw = rawDynamicGoal?.takeIf { it > 0 } ?: return null
        val cap = capSteps?.takeIf { it in StepGoalRule.MIN_STEPS..StepGoalRule.MAX_STEPS } ?: return raw
        return minOf(raw, cap)
    }

    /**
     * Resolves the effective daily step goal with the existing product priority: a valid own profile goal wins
     * over the device-provided dynamic goal (and is not altered by the dynamic cap). Without an own goal the device
     * dynamic goal is bounded by [capSteps]. Missing/invalid information stays null, never zero.
     */
    fun effectiveDailyStepGoal(
        profileOwnSteps: Int?,
        deviceDynamicSteps: Int?,
        capSteps: Int?,
    ): EffectiveDailyStepGoal? {
        val own = profileOwnSteps?.takeIf { it in StepGoalRule.MIN_STEPS..StepGoalRule.MAX_STEPS }
        if (own != null) return EffectiveDailyStepGoal(own, StepGoalSource.PROFILE_OWN)
        val device = deviceDynamicSteps?.takeIf { it > 0 } ?: return null
        val cap = capSteps?.takeIf { it in StepGoalRule.MIN_STEPS..StepGoalRule.MAX_STEPS }
        return EffectiveDailyStepGoal(if (cap != null) minOf(device, cap) else device, StepGoalSource.DEVICE_DYNAMIC)
    }
}

/**
 * Validation and semantic boundary for explicitly chosen retroactive fixed streak goals. Such a goal is a
 * personal what-if evaluation over historical data; it is never written into the real goal history and never
 * invents historical dynamic targets.
 */
object RetroactiveGoalPolicy {
    fun isValid(metric: StreakMetric, target: Double): Boolean {
        if (!target.isFinite()) return false
        return when (metric) {
            StreakMetric.STEPS -> target == kotlin.math.floor(target) &&
                target >= StepGoalRule.MIN_STEPS && target <= StepGoalRule.MAX_STEPS
            StreakMetric.ACTIVE_CALORIES_KCAL -> target >= 50.0 && target <= 20_000.0
            StreakMetric.ACTIVE_MINUTES -> target >= 5.0 && target <= 1_440.0
            StreakMetric.ENERGY_LEVEL -> false
        }
    }

    fun requireValid(metric: StreakMetric, target: Double) {
        require(isValid(metric, target)) { "invalid retroactive fixed goal for $metric" }
    }
}

enum class DayCompleteness { COMPLETE, PARTIAL, UNKNOWN, MISSING }

/** One daily observation from one source. [value] null or non-finite means no reliable value. */
data class StreakObservation(
    val day: LocalDate,
    val value: Double?,
    val completeness: DayCompleteness,
    val sourceDeviceId: String = "",
    val sourceRecordId: String = "",
)

/** Input of one deterministic evaluation. Days without an entry are unknown, never zero. */
data class StreakData(
    val observations: List<StreakObservation> = emptyList(),
    /** Raw dynamic step goals delivered by the existing daily-goal path. */
    val dynamicStepGoals: Map<LocalDate, Int> = emptyMap(),
    /** Explicit targets for ENERGY_LEVEL from the existing forecast; absent days are unavailable. */
    val energyLevelTargets: Map<LocalDate, Double> = emptyMap(),
    /** True only when a reliable historical energy-level evaluation path exists. */
    val energyGoalSupported: Boolean = false,
    /** Historical own profile step goals effective on each day (never filled with today's value retroactively). */
    val profileStepGoals: Map<LocalDate, Int> = emptyMap(),
)

enum class DayState { REACHED, NOT_REACHED, OPEN, UNKNOWN, PAUSED }

/** Explicit provenance of the goal used for a day: real forward history or a chosen retroactive what-if goal. */
enum class StreakGoalSource { HISTORICAL_ACTUAL, RETROACTIVE_FIXED }

data class EvaluatedDay(
    val day: LocalDate,
    val state: DayState,
    val value: Double?,
    val goal: Double?,
    val hasData: Boolean,
    val detail: String? = null,
    val completeness: DayCompleteness = DayCompleteness.UNKNOWN,
    val goalSource: StreakGoalSource? = null,
)

/** Consecutive successful days; paused days are neutral and explicitly distinguished from an unbroken run. */
data class StreakRun(
    val start: LocalDate,
    val endInclusive: LocalDate,
    /** Number of REACHED days (paused days do not count as success). */
    val length: Int,
    val successfulDays: List<LocalDate>,
    val pausedDays: List<LocalDate>,
) {
    val containsPause: Boolean get() = pausedDays.isNotEmpty()
}

data class StreakMilestone(
    val days: Int,
    val achieved: Boolean,
    val firstAchievedOn: LocalDate?,
    /** True when this badge comes from an explicitly chosen retroactive fixed-goal evaluation. */
    val retroactive: Boolean = false,
)

enum class StreakStatus { REACHED_TODAY, PENDING_TODAY, IN_PROGRESS, PAUSED_TODAY, UNKNOWN_DATA, EMPTY }

data class StreakEvaluation(
    val metric: StreakMetric,
    val today: LocalDate,
    val currentStreak: Int,
    val longestStreak: Int,
    val currentRun: StreakRun?,
    val longestRun: StreakRun?,
    val runs: List<StreakRun>,
    val totalSuccessfulDays: Int,
    val totalPausedDays: Int,
    val days: List<EvaluatedDay>,
    val milestones: List<StreakMilestone>,
    val nextMilestone: Int?,
    val todayState: DayState,
    val todayValue: Double?,
    val todayGoal: Double?,
    val provisional: Boolean,
    val needsSync: Boolean,
    val blockedByUnknownDate: LocalDate?,
    val retroactive: Boolean,
    /** The explicitly chosen fixed goal used for this retroactive evaluation; null for historical evaluation. */
    val retroactiveFixedGoal: Double? = null,
)

object StreakEngine {
    val MILESTONES: List<Int> = listOf(7, 14, 30, 50, 100, 200, 365, 500, 730, 1000, 1500, 2000)

    /**
     * Evaluates the full history deterministically from [data] on [today]. Includes optional [pauseDates] (voluntary
     * recovery pauses, neutral and never counted as success). If [retroactiveFixedGoal] is present the whole history
     * is evaluated against that one explicit fixed goal and flagged as retroactive; dynamic step goals are then not
     * invented for past days.
     */
    fun evaluate(
        settings: StreakGoalHistory,
        data: StreakData,
        today: LocalDate,
        pauseDates: Set<LocalDate> = emptySet(),
        retroactiveFixedGoal: Double? = null,
    ): StreakEvaluation {
        require(retroactiveFixedGoal == null || (retroactiveFixedGoal.isFinite() && retroactiveFixedGoal > 0.0)) {
            "retroactive fixed goal must be positive"
        }
        val metric = settings.resolveForEvaluation(today)?.metric
            ?: settings.entries.lastOrNull { it.origin != GoalHistoryOrigin.LEGACY_DEFAULT_1970 }?.settings?.metric
            ?: settings.entries.last().settings.metric
        if (retroactiveFixedGoal != null) RetroactiveGoalPolicy.requireValid(metric, retroactiveFixedGoal)
        val observationsByDay = normaliseDaily(data.observations)
        val earliest = observationsByDay.keys.minOrNull()
            ?: pauseDates.minOrNull()
            ?: today
        val startScan = minOf(earliest, today)
        val days = ArrayList<EvaluatedDay>((kotlin.math.max(0, today.toEpochDay() - startScan.toEpochDay()) + 1).toInt())
        var day = startScan
        while (!day.isAfter(today)) {
            val daySettings = settings.resolveForEvaluation(day)
            days += evaluateDay(day, today, metric, daySettings, data, observationsByDay, pauseDates, retroactiveFixedGoal)
            day = day.plusDays(1)
        }
        val byDay = days.associateBy { it.day }
        val runs = buildRuns(days)
        val longestRun = runs.maxWithOrNull(
            compareBy<StreakRun> { it.length }.thenByDescending { it.start }
        )
        val current = currentStreak(today, byDay, runs)

        val todayEval = byDay[today] ?: EvaluatedDay(today, DayState.OPEN, null, null, false)
        val unknownToday = todayEval.state == DayState.UNKNOWN
        val blocked = current.blockedByUnknown
        val provisional = unknownToday || blocked != null || (todayEval.state == DayState.OPEN && todayEval.value == null)
        val longest = longestRun?.length ?: 0
        val next = MILESTONES.firstOrNull { it > maxOf(longest, current.length) }
        val firstMilestoneDates = arrayOfNulls<LocalDate>(MILESTONES.size)
        for (run in runs) {
            for (index in MILESTONES.indices) {
                val threshold = MILESTONES[index]
                if (firstMilestoneDates[index] == null && run.length >= threshold) {
                    firstMilestoneDates[index] = run.successfulDays.getOrNull(threshold - 1)
                }
            }
        }
        val milestones = MILESTONES.mapIndexed { index, threshold ->
            val achievedOn = firstMilestoneDates[index]
            StreakMilestone(threshold, achievedOn != null, achievedOn, retroactive = retroactiveFixedGoal != null)
        }
        return StreakEvaluation(
            metric = metric,
            today = today,
            currentStreak = current.length,
            longestStreak = maxOf(longest, current.length),
            currentRun = current.run,
            longestRun = longestRun,
            runs = runs,
            totalSuccessfulDays = days.count { it.state == DayState.REACHED },
            totalPausedDays = days.count { it.state == DayState.PAUSED },
            days = days,
            milestones = milestones,
            nextMilestone = next,
            todayState = todayEval.state,
            todayValue = todayEval.value,
            todayGoal = todayEval.goal,
            provisional = provisional,
            needsSync = unknownToday || blocked != null,
            blockedByUnknownDate = blocked,
            retroactive = retroactiveFixedGoal != null,
            retroactiveFixedGoal = retroactiveFixedGoal,
        )
    }

    private fun evaluateDay(
        day: LocalDate,
        today: LocalDate,
        metric: StreakMetric,
        settings: StreakGoalSettings?,
        data: StreakData,
        observations: Map<LocalDate, DailyValue>,
        pauseDates: Set<LocalDate>,
        retroactiveFixedGoal: Double?,
    ): EvaluatedDay {
        val daily = observations[day]
        val completeness = daily?.completeness ?: DayCompleteness.MISSING
        val hasData = daily?.value != null && completeness != DayCompleteness.UNKNOWN &&
            completeness != DayCompleteness.MISSING
        val goal = resolveGoal(metric, settings, day, data, retroactiveFixedGoal)
        val goalSource = when {
            goal == null || !goal.isFinite() || goal <= 0.0 -> null
            retroactiveFixedGoal != null -> StreakGoalSource.RETROACTIVE_FIXED
            else -> StreakGoalSource.HISTORICAL_ACTUAL
        }
        if (day in pauseDates) {
            return EvaluatedDay(day, DayState.PAUSED, daily?.value, goal, hasData,
                "freiwillige Erholungspause", completeness, goalSource)
        }
        if (goal == null || !goal.isFinite() || goal <= 0.0) {
            return EvaluatedDay(day, DayState.UNKNOWN, daily?.value, null, hasData, "kein belastbares Tagesziel", completeness, null)
        }
        // UNKNOWN/MISSING values are not admissible evidence even if an upstream adapter retained a number for
        // diagnostics. PARTIAL is a trustworthy lower bound: it can prove success above the goal, but not failure.
        val value = daily?.value?.takeIf {
            it.isFinite() && it >= 0.0 &&
                (completeness == DayCompleteness.COMPLETE || completeness == DayCompleteness.PARTIAL)
        }
        if (value == null) {
            val state = when {
                day != today -> DayState.UNKNOWN
                daily != null && completeness == DayCompleteness.UNKNOWN -> DayState.UNKNOWN
                else -> DayState.OPEN
            }
            val detail = when {
                daily?.conflict == true -> "widersprüchliche Gerätewerte"
                completeness == DayCompleteness.MISSING -> if (day == today) "laufender Tag ohne Messwerte" else "fehlende Tagesdaten"
                completeness == DayCompleteness.PARTIAL -> "unvollständige Tagesdaten"
                completeness == DayCompleteness.UNKNOWN -> "unbekannte Tagesdaten"
                day == today && state == DayState.OPEN -> "laufender Tag ohne Messwerte"
                else -> "keine belastbaren Tageswerte"
            }
            return EvaluatedDay(day, state, null, goal, false, detail, completeness, goalSource)
        }
        val reached = value + EPSILON >= goal
        val state = when {
            reached -> DayState.REACHED
            day == today -> if (completeness == DayCompleteness.UNKNOWN) DayState.UNKNOWN else DayState.OPEN
            completeness == DayCompleteness.COMPLETE -> DayState.NOT_REACHED
            else -> DayState.UNKNOWN // partial/unknown/missing past day below goal: not a proven failure and not success
        }
        val detail = when {
            daily.conflict -> "widersprüchliche Gerätewerte"
            completeness == DayCompleteness.PARTIAL -> "unvollständige Tagesdaten"
            completeness == DayCompleteness.MISSING -> "fehlende Tagesdaten"
            completeness == DayCompleteness.UNKNOWN -> "unbekannte Tagesdaten"
            else -> null
        }
        return EvaluatedDay(day, state, value, goal, true, detail, completeness, goalSource)
    }

    private fun resolveGoal(
        metric: StreakMetric,
        settings: StreakGoalSettings?,
        day: LocalDate,
        data: StreakData,
        retroactiveFixedGoal: Double?,
    ): Double? {
        if (retroactiveFixedGoal != null) return retroactiveFixedGoal
        if (settings == null) return null
        return when (metric) {
            StreakMetric.STEPS -> when (val rule = settings.stepRule) {
                is StepGoalRule.Fixed -> rule.steps.toDouble()
                is StepGoalRule.DynamicEffective -> StepGoalPolicy.effectiveDailyStepGoal(
                    profileOwnSteps = data.profileStepGoals[day],
                    deviceDynamicSteps = data.dynamicStepGoals[day],
                    capSteps = rule.capSteps,
                )?.steps?.toDouble()
                null -> null
            }
            StreakMetric.ACTIVE_CALORIES_KCAL, StreakMetric.ACTIVE_MINUTES -> settings.fixedTarget
            StreakMetric.ENERGY_LEVEL -> if (data.energyGoalSupported) data.energyLevelTargets[day]?.takeIf { it.isFinite() && it > 0.0 } else null
        }
    }

    internal data class DailyValue(
        val value: Double?,
        val completeness: DayCompleteness,
        val conflict: Boolean = false,
    )

    /**
     * Deduplicates device records and resolves multiple devices deterministically without double counting:
     * duplicate (device, record) pairs count once; identical complete totals from different devices are one value;
     * conflicting complete totals are marked unknown rather than summed or sorted; partial current values use the
     * highest reading only as provisional value. Unknown/missing rows never provide a value.
     */
    internal fun normaliseDaily(observations: List<StreakObservation>): Map<LocalDate, DailyValue> {
        val deduped = HashMap<String, StreakObservation>()
        observations.forEach { o ->
            // The local day is part of the dedup key: a per-day source record id reused on another day is a
            // distinct day observation, never dropped as a duplicate.
            val key = if (o.sourceRecordId.isNotBlank()) "${o.day}|${o.sourceDeviceId}|${o.sourceRecordId}"
            else "${o.day}|${o.sourceDeviceId}|${o.value}|${o.completeness}"
            deduped.putIfAbsent(key, o)
        }
        return deduped.values.groupBy { it.day }.mapValues { (_, rows) ->
            val completeRows = rows.filter { it.completeness == DayCompleteness.COMPLETE }
            val completeValues = completeRows.mapNotNull { it.value?.takeIf { v -> v.isFinite() && v >= 0.0 } }.distinct()
            when {
                completeValues.size == 1 -> DailyValue(completeValues.single(), DayCompleteness.COMPLETE)
                completeValues.size > 1 -> DailyValue(null, DayCompleteness.UNKNOWN, conflict = true)
                completeRows.isNotEmpty() -> DailyValue(null, DayCompleteness.UNKNOWN)
                else -> {
                    val partial = rows.filter { it.completeness == DayCompleteness.PARTIAL }
                        .mapNotNull { it.value?.takeIf { v -> v.isFinite() && v >= 0.0 } }
                    when {
                        partial.isNotEmpty() -> DailyValue(partial.max(), DayCompleteness.PARTIAL)
                        rows.any { it.completeness == DayCompleteness.UNKNOWN } -> DailyValue(null, DayCompleteness.UNKNOWN)
                        rows.all { it.completeness == DayCompleteness.MISSING } -> DailyValue(null, DayCompleteness.MISSING)
                        else -> DailyValue(null, DayCompleteness.UNKNOWN)
                    }
                }
            }
        }
    }

    private fun buildRuns(days: List<EvaluatedDay>): List<StreakRun> {
        val runs = ArrayList<StreakRun>()
        var start: LocalDate? = null
        var successful = ArrayList<LocalDate>()
        var paused = ArrayList<LocalDate>()
        fun flush() {
            if (successful.isNotEmpty()) {
                // A run spans its successful days; trailing voluntary pauses are listed separately but never extend
                // the reported run end date (mirrors the current-run construction in currentStreak).
                runs += StreakRun(start!!, successful.last(), successful.size, successful.toList(), paused.toList())
            }
            start = null
            successful = ArrayList()
            paused = ArrayList()
        }
        days.forEach { d ->
            if (d.state == DayState.REACHED) {
                if (start == null) start = d.day
                successful += d.day
            } else if (d.state == DayState.PAUSED) {
                if (start != null) paused += d.day
            } else {
                if (start != null) flush()
            }
        }
        if (start != null) flush()
        return runs
    }

    private data class CurrentResult(
        val length: Int,
        val run: StreakRun?,
        val blockedByUnknown: LocalDate?,
    )

    private fun currentStreak(today: LocalDate, byDay: Map<LocalDate, EvaluatedDay>, runs: List<StreakRun>): CurrentResult {
        var day = today
        var successful = ArrayList<LocalDate>()
        var paused = ArrayList<LocalDate>()
        var blocked: LocalDate? = null
        var first = true
        while (true) {
            val d = byDay[day]
            if (d == null) {
                if (first) { first = false; day = day.minusDays(1); continue }
                blocked = day
                break
            }
            when (d.state) {
                DayState.REACHED -> successful += day
                DayState.PAUSED -> paused += day
                DayState.OPEN, DayState.NOT_REACHED -> {
                    // A running day under goal (or not yet complete today) must not break the previous streak.
                    if (!first) break
                }
                DayState.UNKNOWN -> {
                    if (!first) { blocked = day; break }
                    // Today unknown: provisional, does not break the streak ending yesterday.
                }
            }
            first = false
            day = day.minusDays(1)
            if (day.isBefore(byDay.keys.minOrNull() ?: day.minusDays(1))) break
        }
        if (successful.isEmpty()) {
            // Current streak can be zero while a historical run remains the longest.
            return CurrentResult(0, null, blocked)
        }
        val sorted = successful.sorted()
        val run = if (paused.isEmpty()) {
            runs.firstOrNull { it.successfulDays == sorted }
        } else {
            StreakRun(sorted.first(), sorted.last(), sorted.size, sorted, paused.sorted())
        }
        return CurrentResult(sorted.size, run, blocked)
    }

    private const val EPSILON = 1e-9
}
