package de.pulselibre.gamification

import java.time.LocalDate

/** Truthful classification of a streak share card before localized text is applied. */
data class StreakSharePlan(
    val metric: StreakMetric,
    val days: Int,
    val usesLongestRecord: Boolean,
    val runStart: LocalDate?,
    val runEnd: LocalDate?,
    val unbrokenFixedGoal: Boolean,
    val containsPause: Boolean,
    val retroactive: Boolean,
    val variableGoal: Boolean,
    val needsSync: Boolean,
    val fixedGoalValue: Double?,
    val record: Int,
    val highestBadge: StreakMilestone?,
    val nextBadge: Int?,
)

/**
 * Decides which truthful wording a streak share card may use. "Tage in Folge – jeden Tag mindestens X" is only
 * produced for a verified, unbroken run against one fixed goal without pauses, retroactive evaluation or variable
 * daily goals. Every other case gets an explicit alternative qualifier; missing data never produces a success claim.
 */
data class MilestoneSharePlan(
    val milestoneDays: Int,
    val achievedOn: LocalDate,
    val runStart: LocalDate,
    val runEnd: LocalDate,
    val containsPause: Boolean,
    val retroactive: Boolean,
    val variableGoal: Boolean,
    val fixedGoalValue: Double?,
    val record: Int,
)

object GamificationSharePlanner {
    /**
     * Classifies a current/longest run. [forceHistoricalRecord] explicitly shares the longest historical record even
     * while a (shorter) current run exists; wording remains truthful for pauses/variable goals/retroactive mode.
     */
    fun planStreak(
        evaluation: StreakEvaluation,
        history: StreakGoalHistory,
        forceHistoricalRecord: Boolean = false,
    ): StreakSharePlan {
        val preferCurrent = !forceHistoricalRecord && evaluation.currentStreak > 0 && evaluation.currentRun != null
        val run = if (preferCurrent) evaluation.currentRun else evaluation.longestRun
        return planForRun(evaluation, history, run, usesLongestRecord = !preferCurrent)
    }

    /** Plans a share card for one already achieved milestone/badge (uses its run start/end and achieved date). */
    fun planMilestone(evaluation: StreakEvaluation, history: StreakGoalHistory, milestone: StreakMilestone): MilestoneSharePlan? {
        if (!milestone.achieved) return null
        val achievedOn = milestone.firstAchievedOn ?: return null
        val run = evaluation.runs
            .filter { it.length >= milestone.days }
            .minByOrNull { it.start } ?: return null
        val (variableGoal, fixedValue) = goalClassification(evaluation, history, run.start, run.endInclusive)
        return MilestoneSharePlan(
            milestoneDays = milestone.days,
            achievedOn = achievedOn,
            runStart = run.start,
            runEnd = run.endInclusive,
            containsPause = run.containsPause,
            retroactive = evaluation.retroactive,
            variableGoal = variableGoal,
            fixedGoalValue = fixedValue,
            record = evaluation.longestStreak,
        )
    }

    private fun planForRun(
        evaluation: StreakEvaluation,
        history: StreakGoalHistory,
        run: StreakRun?,
        usesLongestRecord: Boolean,
    ): StreakSharePlan {
        val days = if (run != null) run.length else 0
        val start = run?.start
        val end = run?.endInclusive
        val containsPause = run?.containsPause == true
        val (variableGoal, fixedValue) = goalClassification(evaluation, history, start, end)
        val unbrokenFixed = run != null && !containsPause && !evaluation.retroactive && !variableGoal
        val highestBadge = evaluation.milestones.lastOrNull { it.achieved }
        return StreakSharePlan(
            metric = evaluation.metric,
            days = days,
            usesLongestRecord = usesLongestRecord && run != null,
            runStart = start,
            runEnd = end,
            unbrokenFixedGoal = unbrokenFixed,
            containsPause = containsPause,
            retroactive = evaluation.retroactive,
            variableGoal = variableGoal,
            needsSync = evaluation.needsSync && days == 0 || evaluation.provisional && days == 0,
            fixedGoalValue = fixedValue,
            record = evaluation.longestStreak,
            highestBadge = highestBadge,
            nextBadge = evaluation.nextMilestone,
        )
    }

    private fun goalClassification(
        evaluation: StreakEvaluation,
        history: StreakGoalHistory,
        start: LocalDate?,
        end: LocalDate?,
    ): Pair<Boolean, Double?> {
        val evaluatedEntries = history.effectiveTimeline()
        val entriesInRange = if (start != null && end != null) {
            val entries = evaluatedEntries
            entries.filterIndexed { index, entry ->
                !entry.effectiveFrom.isAfter(end) &&
                    (index == entries.size - 1 || entries[index + 1].effectiveFrom.isAfter(start))
            }
        } else emptyList()
        val settingsAtStart = start?.let { history.resolveForEvaluation(it) }
        val variableGoal = if (evaluation.retroactive) false else when (val rule = settingsAtStart?.stepRule) {
            is StepGoalRule.DynamicEffective -> true
            else -> entriesInRange.map { it.settings }.distinct().size > 1
        }
        val fixedValue: Double? = if (evaluation.retroactive) {
            evaluation.retroactiveFixedGoal
        } else if (!variableGoal && evaluation.metric == StreakMetric.STEPS) {
            (settingsAtStart?.stepRule as? StepGoalRule.Fixed)?.steps?.toDouble()
        } else if (!variableGoal && entriesInRange.map { it.settings }.distinct().size <= 1) {
            settingsAtStart?.fixedTarget
        } else null
        return variableGoal to fixedValue
    }
}
