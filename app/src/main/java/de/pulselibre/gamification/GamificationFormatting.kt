package de.pulselibre.gamification

import android.content.Context
import de.pulselibre.R
import de.pulselibre.activities.SportCatalog
import java.text.NumberFormat
import java.text.ParsePosition
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Localized presentation helpers; all health/achievement wording derives from validated engine results only. */
internal object GamificationFormatting {
    private val dateFormatters = java.util.concurrent.ConcurrentHashMap<Locale, DateTimeFormatter>()

    private fun locale(context: Context): Locale = context.resources.configuration.locales[0]

    /** Numeric date in the selected app language's order/separators (e.g. 31.12.2026 / 12/31/2026). */
    fun formatDate(context: Context, day: LocalDate): String {
        val loc = locale(context)
        val formatter = dateFormatters.getOrPut(loc) {
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(loc, "yMMdd")
            DateTimeFormatter.ofPattern(pattern, loc)
        }
        return day.format(formatter)
    }

    fun number(context: Context, value: Double, maxFraction: Int = 1): String =
        NumberFormat.getNumberInstance(locale(context)).apply {
            maximumFractionDigits = maxFraction
            minimumFractionDigits = 0
        }.format(value)

    /** Editable localized number preserving the stored fractional value instead of rounding it for display. */
    fun editableNumber(context: Context, value: Double): String =
        NumberFormat.getNumberInstance(locale(context)).apply {
            maximumFractionDigits = 20
            minimumFractionDigits = 0
        }.format(java.math.BigDecimal.valueOf(value))

    fun integer(context: Context, value: Long): String =
        NumberFormat.getIntegerInstance(locale(context)).format(value)

    /** Parses exactly the localized number shown by this app context, including locale grouping spaces. */
    fun parseNumber(context: Context, raw: String): Double? {
        val text = raw.trim { it.isWhitespace() || it == '\u00a0' || it == '\u202f' }
        if (text.isEmpty()) return null
        val position = ParsePosition(0)
        val parsed = NumberFormat.getNumberInstance(locale(context)).parse(text, position) ?: return null
        if (position.errorIndex >= 0 || position.index != text.length) return null
        return parsed.toDouble().takeIf(Double::isFinite)
    }

    fun parseInteger(context: Context, raw: String): Int? {
        val parsed = parseNumber(context, raw) ?: return null
        if (parsed % 1.0 != 0.0 || parsed < Int.MIN_VALUE || parsed > Int.MAX_VALUE) return null
        return parsed.toInt()
    }

    fun tierLabel(context: Context, tier: MedalTier): String? = when (tier) {
        MedalTier.GOLD -> context.getString(R.string.gm_medal_gold)
        MedalTier.SILVER -> context.getString(R.string.gm_medal_silver)
        MedalTier.BRONZE -> context.getString(R.string.gm_medal_bronze)
        MedalTier.NONE -> null
    }

    fun difficultyLabel(context: Context, difficulty: Difficulty): String = context.getString(when (difficulty) {
        Difficulty.EASY -> R.string.gm_difficulty_easy
        Difficulty.NORMAL -> R.string.gm_difficulty_normal
        Difficulty.CHALLENGING -> R.string.gm_difficulty_challenging
    })

    fun metricLabel(context: Context, metric: StreakMetric): String = context.getString(when (metric) {
        StreakMetric.STEPS -> R.string.gm_metric_steps
        StreakMetric.ACTIVE_CALORIES_KCAL -> R.string.gm_metric_active_calories
        StreakMetric.ACTIVE_MINUTES -> R.string.gm_metric_active_minutes
        StreakMetric.ENERGY_LEVEL -> R.string.gm_metric_energy
    })
    fun catalogLanguage(context: Context): CatalogLanguage =
        CatalogLanguage.from(context.resources.configuration.locales[0].language)

    private fun catalogTemplate(rule: ChallengeRule): ChallengeTemplate? {
        val number = rule.catalogNumber ?: return null
        val template = ChallengeCatalog.byNumber(number) ?: return null
        return template.takeIf { rule.templateId == template.templateId }
    }

    fun challengeTitle(context: Context, rule: ChallengeRule): String {
        val language = catalogLanguage(context)
        val template = catalogTemplate(rule)
        if (template != null) return ChallengeCatalogLocalization.title(template.catalogNumber, language) ?: rule.title
        // Offline-generated titles are structured data and localized for display; custom free-text titles stay verbatim.
        return GeneratedChallengeLocalization.title(rule, language) ?: rule.title
    }

    fun challengeDescription(context: Context, rule: ChallengeRule): String {
        val language = catalogLanguage(context)
        val template = catalogTemplate(rule)
        if (template != null) return ChallengeCatalogLocalization.description(template.catalogNumber, language) ?: rule.description
        return GeneratedChallengeLocalization.description(rule, language) ?: rule.description
    }

    fun templateTitle(context: Context, template: ChallengeTemplate): String =
        ChallengeCatalogLocalization.title(template.catalogNumber, catalogLanguage(context)) ?: template.title

    fun templateDescription(context: Context, template: ChallengeTemplate): String =
        ChallengeCatalogLocalization.description(template.catalogNumber, catalogLanguage(context)) ?: template.description

    fun challengeCategory(context: Context, category: String): String =
        ChallengeCatalogLocalization.category(category, catalogLanguage(context))


    private fun sportScope(context: Context, goal: GoalSpec): String {
        val parts = ArrayList<String>()
        goal.sportGroup?.let { group ->
            parts += context.getString(when (group) {
                SportGroup.ENDURANCE -> R.string.gm_sport_group_endurance
                SportGroup.STRENGTH -> R.string.gm_sport_group_strength
                SportGroup.MOBILITY -> R.string.gm_sport_group_mobility
                SportGroup.GYMNASTICS -> R.string.gm_sport_group_gymnastics
                SportGroup.YOGA -> R.string.gm_sport_group_yoga
            })
        }
        goal.sports.sorted().forEach { parts += SportCatalog.label(context, it) }
        return if (parts.isEmpty()) context.getString(R.string.gm_sport_any) else parts.distinct().joinToString(" · ")
    }

    /** Concrete target with units, sport scope and per-activity minimums (scale lets medal tiers show their threshold). */
    private fun goalDetailBody(context: Context, goal: GoalSpec, scale: Double = 1.0): String {
        val value = goal.target * scale
        val body = when (goal.kind) {
            GoalKind.ACTIVITY_COUNT -> {
                val count = kotlin.math.ceil(value - 1e-9).toInt()
                context.getString(R.string.gm_goal_detail_count, count, sportScope(context, goal))
            }
            GoalKind.TOTAL_DISTANCE_METERS ->
                context.getString(R.string.gm_goal_detail_distance, number(context, value / 1000.0, 2), sportScope(context, goal))
            GoalKind.TOTAL_DURATION_SECONDS ->
                context.getString(R.string.gm_goal_detail_duration, number(context, value / 60.0, 1), sportScope(context, goal))
            GoalKind.ACTIVE_CALORIES_KCAL ->
                context.getString(R.string.gm_goal_detail_calories, number(context, value, 1))
            GoalKind.STEPS ->
                context.getString(R.string.gm_goal_detail_steps, integer(context, kotlin.math.ceil(value - 1e-9).toLong()))
            GoalKind.DISTINCT_SPORTS ->
                context.getString(R.string.gm_goal_detail_sports, kotlin.math.ceil(value - 1e-9).toInt(), sportScope(context, goal))
            GoalKind.DISTINCT_ACTIVE_DAYS ->
                context.getString(R.string.gm_goal_detail_days, kotlin.math.ceil(value - 1e-9).toInt(), sportScope(context, goal))
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES ->
                context.getString(
                    R.string.gm_goal_detail_each,
                    kotlin.math.ceil(value - 1e-9).toInt(),
                    goal.perSportMinActivities ?: 1,
                    sportScope(context, goal),
                )
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> when (goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS) {
                SingleActivityMetric.DISTANCE_METERS -> context.getString(
                    R.string.gm_goal_detail_single_distance, number(context, value / 1000.0, 2), sportScope(context, goal)
                )
                SingleActivityMetric.DURATION_SECONDS -> context.getString(
                    R.string.gm_goal_detail_single_duration, number(context, value / 60.0, 1), sportScope(context, goal)
                )
            }
        }
        val minimums = buildList {
            goal.minActivityDistanceMeters?.let {
                add(context.getString(R.string.gm_goal_min_distance, number(context, it / 1000.0, 2)))
            }
            goal.minActivityDurationSeconds?.let {
                add(context.getString(R.string.gm_goal_min_duration, number(context, it / 60.0, 1)))
            }
        }
        return if (minimums.isEmpty()) body else body + " · " + minimums.joinToString(", ")
    }

    fun goalDetail(context: Context, goal: GoalSpec, index: Int, scale: Double = 1.0): String =
        context.getString(R.string.gm_goal_numbered, index + 1, goalDetailBody(context, goal, scale))

    fun challengeGoalLines(context: Context, rule: ChallengeRule, scale: Double = 1.0): List<String> =
        rule.goals.mapIndexed { index, goal -> goalDetail(context, goal, index, scale) }

    fun challengeWindowText(context: Context, window: CalendarWindow, zoneId: ZoneId): String =
        context.getString(
            R.string.gm_challenge_window,
            formatDate(context, window.start),
            formatDate(context, window.endExclusive.minusDays(1)),
            zoneId.id,
        )

    fun challengeMedalThresholdLines(context: Context, rule: ChallengeRule): List<String> {
        val medals = rule.medals
        val rows = ArrayList<String>()
        fun add(tier: MedalTier, ratio: Double?) {
            val label = tierLabel(context, tier) ?: return
            rows += if (ratio == null) {
                context.getString(R.string.gm_medal_threshold_unavailable, label)
            } else {
                context.getString(
                    R.string.gm_medal_threshold_line,
                    label,
                    number(context, ratio, 2),
                    rule.goals.mapIndexed { index, goal -> goalDetail(context, goal, index, ratio) }.joinToString(" ; "),
                )
            }
        }
        add(MedalTier.BRONZE, medals.bronzeRatio)
        add(MedalTier.SILVER, medals.silverRatio)
        add(MedalTier.GOLD, medals.goldRatio)
        return rows
    }

    fun challengePreviewText(context: Context, rule: ChallengeRule, window: CalendarWindow, zoneId: ZoneId): String = buildString {
        append(challengeTitle(context, rule))
        val description = challengeDescription(context, rule)
        if (description.isNotBlank() && description != challengeTitle(context, rule)) {
            append('\n')
            append(context.getString(R.string.gm_challenge_description_line, description))
        }
        append('\n')
        append(challengeWindowText(context, window, zoneId))
        append('\n')
        append(context.getString(R.string.gm_challenge_goals_header))
        challengeGoalLines(context, rule).forEach { append('\n'); append(it) }
        append('\n')
        append(context.getString(R.string.gm_challenge_medals_header))
        challengeMedalThresholdLines(context, rule).forEach { append('\n'); append(it) }
        append('\n')
        append(context.getString(R.string.gm_challenge_preview_note))
    }

    fun sportLabel(context: Context, snapshot: ChallengeSnapshot): String {
        val ids = snapshot.rule.goals.flatMap { it.sports }.distinct().sorted()
        if (ids.isEmpty()) return context.getString(R.string.gm_sport_any)
        val labels = ids.take(3).map { SportCatalog.label(context, it) }
        val suffix = if (ids.size > 3) " +${ids.size - 3}" else ""
        return labels.joinToString(" · ") + suffix
    }

    fun sportIcon(snapshot: ChallengeSnapshot): Int? {
        val id = snapshot.rule.goals.flatMap { it.sports }.firstOrNull() ?: return null
        return SportCatalog.of(id)?.icon
    }

    private fun goalCriterion(context: Context, goal: GoalSpec, index: Int): String {
        val sports = goal.sports.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(" · ") { SportCatalog.label(context, it) }
            ?: context.getString(R.string.gm_sport_any)
        val base = when (goal.kind) {
            GoalKind.ACTIVITY_COUNT -> context.getString(R.string.gm_goal_activity_count)
            GoalKind.TOTAL_DISTANCE_METERS -> context.getString(R.string.gm_goal_distance)
            GoalKind.TOTAL_DURATION_SECONDS -> context.getString(R.string.gm_goal_duration)
            GoalKind.ACTIVE_CALORIES_KCAL -> context.getString(R.string.gm_goal_calories)
            GoalKind.STEPS -> context.getString(R.string.gm_goal_steps)
            GoalKind.DISTINCT_SPORTS -> context.getString(R.string.gm_goal_distinct_sports)
            GoalKind.DISTINCT_ACTIVE_DAYS -> context.getString(R.string.gm_goal_active_days)
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> context.getString(R.string.gm_goal_sports_each) +
                " (${goal.perSportMinActivities ?: 1})"
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> when (goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS) {
                SingleActivityMetric.DISTANCE_METERS -> context.getString(R.string.gm_goal_single_distance)
                SingleActivityMetric.DURATION_SECONDS -> context.getString(R.string.gm_goal_single_duration)
            }
        }
        val minimums = buildList {
            goal.minActivityDistanceMeters?.let {
                add(context.getString(R.string.gm_goal_min_distance, number(context, it / 1000.0, 2)))
            }
            goal.minActivityDurationSeconds?.let {
                add(context.getString(R.string.gm_goal_min_duration, number(context, it / 60.0, 1)))
            }
        }
        val requirements = if (minimums.isEmpty()) "" else " · " + minimums.joinToString(", ")
        return "$base #${index + 1} · $sports$requirements"
    }

    fun progressLine(context: Context, goal: GoalSpec, progress: GoalProgress, index: Int): String {
        val label = goalCriterion(context, goal, index)
        val unknown = if (progress.hasUnknownData) context.getString(R.string.gm_goal_unknown_data) else ""
        return when (goal.kind) {
            GoalKind.ACTIVITY_COUNT -> context.getString(R.string.gm_goal_line_count, label,
                progress.current.roundToInt(), goal.target.roundToInt())
            GoalKind.TOTAL_DISTANCE_METERS -> context.getString(R.string.gm_goal_line_distance, label,
                number(context, progress.current / 1000.0), number(context, progress.target / 1000.0))
            GoalKind.TOTAL_DURATION_SECONDS -> context.getString(R.string.gm_goal_line_duration, label,
                number(context, progress.current / 60.0), number(context, progress.target / 60.0))
            GoalKind.ACTIVE_CALORIES_KCAL -> context.getString(R.string.gm_goal_line_calories, label,
                number(context, progress.current), number(context, progress.target))
            GoalKind.STEPS -> context.getString(R.string.gm_goal_line_steps, label,
                integer(context, progress.current.toLong()), integer(context, progress.target.toLong()))
            GoalKind.DISTINCT_SPORTS -> context.getString(R.string.gm_goal_line_sports, label,
                progress.current.roundToInt(), goal.target.roundToInt())
            GoalKind.DISTINCT_ACTIVE_DAYS -> context.getString(R.string.gm_goal_line_days, label,
                progress.current.roundToInt(), goal.target.roundToInt())
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> context.getString(R.string.gm_goal_line_sports, label,
                progress.current.roundToInt(), goal.target.roundToInt())
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> when (goal.singleActivityMetric) {
                SingleActivityMetric.DURATION_SECONDS -> context.getString(R.string.gm_goal_line_duration, label,
                    number(context, progress.current / 60.0), number(context, progress.target / 60.0))
                else -> context.getString(R.string.gm_goal_line_distance, label,
                    number(context, progress.current / 1000.0), number(context, progress.target / 1000.0))
            }
        } + unknown
    }

    fun goalLines(context: Context, evaluation: ChallengeEvaluation): List<Pair<GoalSpec, String>> {
        val goals = evaluation.snapshot.rule.goals
        return evaluation.goals.mapIndexed { index, progress ->
            val goal = goals.firstOrNull { it.id == progress.goalId } ?: goals.getOrElse(index) { goals.first() }
            goal to progressLine(context, goal, progress, index)
        }
    }

    fun statusLabel(context: Context, evaluation: ChallengeEvaluation): String = context.getString(when (evaluation.status) {
        ChallengeStatus.NOT_STARTED -> R.string.gm_status_not_started
        ChallengeStatus.IN_PROGRESS -> R.string.gm_status_in_progress
        ChallengeStatus.REACHED -> R.string.gm_status_reached
        ChallengeStatus.EXPIRED -> R.string.gm_status_expired
    })

    fun periodText(context: Context, evaluation: ChallengeEvaluation): String {
        val window = evaluation.snapshot.window
        return context.getString(R.string.gm_period, formatDate(context, window.start), formatDate(context, window.endExclusive.minusDays(1)))
    }

    fun remainingText(context: Context, evaluation: ChallengeEvaluation): String? {
        if (evaluation.status == ChallengeStatus.IN_PROGRESS && evaluation.remainingMs > 0) {
            val hours = evaluation.remainingMs / 3_600_000L
            return if (hours >= 48) context.getString(R.string.gm_remaining_days, (hours / 24).toInt())
            else context.getString(R.string.gm_remaining_hours, hours.coerceAtLeast(1).toInt())
        }
        return null
    }

    fun goalsSummary(context: Context, snapshot: ChallengeSnapshot): String =
        challengeGoalLines(context, snapshot.rule).joinToString(" ; ")

    fun medalTierRuleText(context: Context, medals: MedalSpec): String {
        val silver = medals.silverRatio
        val gold = medals.goldRatio
        return when {
            silver != null && gold != null -> context.getString(
                R.string.gm_medal_tier_rule, number(context, silver, 2), number(context, gold, 2)
            )
            silver != null -> context.getString(R.string.gm_medal_tier_rule_silver_only, number(context, silver, 2))
            else -> context.getString(R.string.gm_medal_tier_rule_bronze_only)
        }
    }

    fun targetText(context: Context, snapshot: ChallengeSnapshot): String {
        val goals = snapshot.rule.goals.size
        val silver = snapshot.rule.medals.silverRatio
        val gold = snapshot.rule.medals.goldRatio
        return when {
            silver != null && gold != null -> context.getString(
                R.string.gm_share_target_summary, goals, number(context, silver, 2), number(context, gold, 2)
            )
            silver != null -> context.getString(R.string.gm_share_target_summary_silver_only, goals, number(context, silver, 2))
            else -> context.getString(R.string.gm_share_target_summary_bronze_only, goals)
        }
    }

    fun challengeShareContent(context: Context, evaluation: ChallengeEvaluation): GamificationShareImage.ChallengeContent {
        val satisfied = evaluation.goals.count { it.satisfied }
        val resultText = if (evaluation.goals.isNotEmpty() && satisfied == evaluation.goals.size) {
            context.getString(R.string.gm_share_result_all)
        } else context.getString(R.string.gm_share_result_progress, satisfied, evaluation.goals.size)
        return GamificationShareImage.ChallengeContent(
            eyebrow = context.getString(R.string.gm_challenge_eyebrow),
            title = challengeTitle(context, evaluation.snapshot.rule),
            sportLabel = sportLabel(context, evaluation.snapshot),
            sportIconRes = sportIcon(evaluation.snapshot),
            resultText = resultText,
            targetText = targetText(context, evaluation.snapshot),
            periodText = periodText(context, evaluation),
            tier = evaluation.medal,
            tierLabel = tierLabel(context, evaluation.medal),
            goalLines = goalLines(context, evaluation).map { (goal, text) ->
                GamificationShareImage.GoalLine(text, evaluation.goals.firstOrNull { it.goalId == goal.id }?.satisfied)
            },
            dateText = formatDate(context, java.time.LocalDate.now()),
            footerNote = context.getString(R.string.gm_medal_no_placement),
        )
    }

    fun fixedGoalText(context: Context, metric: StreakMetric, value: Double?): String {
        val formatted = value?.let { if (metric == StreakMetric.STEPS) integer(context, it.toLong()) else number(context, it) }
        return when (metric) {
            StreakMetric.STEPS -> if (formatted != null) context.getString(R.string.gm_streak_value_steps, formatted) else context.getString(R.string.gm_streak_value_energy)
            StreakMetric.ACTIVE_CALORIES_KCAL -> if (formatted != null) context.getString(R.string.gm_streak_value_calories, formatted) else context.getString(R.string.gm_streak_value_energy)
            StreakMetric.ACTIVE_MINUTES -> if (formatted != null) context.getString(R.string.gm_streak_value_minutes, formatted) else context.getString(R.string.gm_streak_value_energy)
            StreakMetric.ENERGY_LEVEL -> context.getString(R.string.gm_streak_value_energy)
        }
    }

    fun goalDisplay(context: Context, metric: StreakMetric, goal: Double?): String {
        if (goal == null) return "–"
        return when (metric) {
            StreakMetric.STEPS -> integer(context, goal.toLong())
            else -> number(context, goal)
        }
    }

    fun streakShareContent(
        context: Context,
        evaluation: StreakEvaluation,
        history: StreakGoalHistory,
        forceHistoricalRecord: Boolean = false,
    ): GamificationShareImage.StreakContent {
        val plan = GamificationSharePlanner.planStreak(evaluation, history, forceHistoricalRecord)
        val metricName = metricLabel(context, evaluation.metric)
        val goalText = fixedGoalText(context, evaluation.metric, plan.fixedGoalValue)
        val goalShort = plan.fixedGoalValue?.let { amount ->
            if (evaluation.metric == StreakMetric.STEPS) integer(context, amount.toLong()) else number(context, amount)
        }
        val days = plan.days
        val successes = context.resources.getQuantityString(R.plurals.gm_streak_headline_success, days)
        val fixedGoalLabel = goalShort ?: goalText
        val shareUnbroken = context.resources.getQuantityString(
            R.plurals.gm_streak_share_unbroken, days, fixedGoalLabel,
        )
        val sharePaused = context.resources.getQuantityString(
            R.plurals.gm_streak_share_paused, days,
        )
        val shareVariable = context.resources.getQuantityString(
            R.plurals.gm_streak_share_variable, days,
        )
        val shareRetroactive = context.resources.getQuantityString(
            R.plurals.gm_streak_share_retroactive, days, fixedGoalLabel,
        )
        val headline = "$metricName · " + when {
            plan.unbrokenFixedGoal -> shareUnbroken
            plan.retroactive -> shareRetroactive
            plan.containsPause -> sharePaused
            plan.variableGoal -> shareVariable
            else -> successes
        }
        val metricText = if (days <= 0) {
            context.getString(R.string.gm_streak_share_none)
        } else when {
            plan.unbrokenFixedGoal -> shareUnbroken
            plan.retroactive -> "$days $shareRetroactive"
            plan.containsPause -> "$days $sharePaused"
            plan.variableGoal -> "$days $shareVariable"
            else -> "$days $successes"
        }
        val qualifier = when {
            days <= 0 && plan.needsSync -> context.getString(R.string.gm_streak_share_unknown_note)
            days <= 0 && evaluation.provisional -> context.getString(R.string.gm_streak_provisional)
            plan.retroactive && plan.containsPause ->
                context.getString(R.string.gm_streak_share_retroactive_note) + " " +
                    context.getString(R.string.gm_streak_share_paused_note)
            plan.retroactive -> context.getString(R.string.gm_streak_share_retroactive_note)
            plan.containsPause -> context.getString(R.string.gm_streak_share_paused_note)
            plan.variableGoal -> context.getString(R.string.gm_streak_share_variable_note)
            days <= 0 -> context.getString(R.string.gm_streak_share_none)
            else -> null
        }
        val heroUnit = when {
            days <= 0 || plan.usesLongestRecord ->
                context.resources.getQuantityString(R.plurals.gm_streak_day_unit, days)
            plan.unbrokenFixedGoal ->
                context.resources.getQuantityString(R.plurals.gm_streak_headline_in_follow, days)
            else -> successes
        }
        val runStart = plan.runStart
        val runEnd = plan.runEnd
        val period = if (runStart != null && runEnd != null) {
            context.getString(R.string.gm_period, formatDate(context, runStart), formatDate(context, runEnd))
        } else context.getString(R.string.gm_remaining_unknown)
        val badge = plan.highestBadge?.let {
            it.firstAchievedOn?.let { day ->
                if (it.retroactive) context.getString(R.string.gm_streak_badge_retroactive_earned, it.days, formatDate(context, day))
                else context.getString(R.string.gm_streak_badge_earned, it.days, formatDate(context, day))
            } ?: context.getString(R.string.gm_streak_badge_open, it.days)
        }
        val next = plan.nextBadge?.let { context.getString(R.string.gm_streak_next_badge, it) }
        return GamificationShareImage.StreakContent(
            eyebrow = context.getString(if (forceHistoricalRecord) R.string.gm_streak_record_eyebrow else R.string.gm_streak_eyebrow),
            heroNumber = integer(context, days.toLong()),
            heroUnit = heroUnit,
            headline = headline,
            metricText = metricText,
            periodText = period,
            recordText = if (plan.record > 0) {
                context.resources.getQuantityString(R.plurals.gm_streak_record, plan.record, plan.record)
            } else null,
            badgeText = badge,
            qualifierText = qualifier,
            nextMilestoneText = next,
            dateText = formatDate(context, LocalDate.now()),
        )
    }

    fun milestoneShareContent(
        context: Context,
        evaluation: StreakEvaluation,
        history: StreakGoalHistory,
        milestone: StreakMilestone,
    ): GamificationShareImage.StreakContent? {
        val plan = GamificationSharePlanner.planMilestone(evaluation, history, milestone) ?: return null
        val metricName = metricLabel(context, evaluation.metric)
        val goalShort = plan.fixedGoalValue?.let { amount ->
            if (evaluation.metric == StreakMetric.STEPS) integer(context, amount.toLong()) else number(context, amount)
        }
        val qualifiers = buildList {
            if (plan.retroactive) add(context.getString(R.string.gm_streak_share_retroactive_note))
            if (plan.containsPause) add(context.getString(R.string.gm_streak_share_paused_note))
            if (plan.variableGoal) add(context.getString(R.string.gm_streak_share_variable_note))
        }
        val badgeText = if (milestone.retroactive) {
            context.getString(R.string.gm_streak_badge_retroactive_earned, milestone.days, formatDate(context, plan.achievedOn))
        } else {
            context.getString(R.string.gm_streak_badge_earned, milestone.days, formatDate(context, plan.achievedOn))
        }
        return GamificationShareImage.StreakContent(
            eyebrow = context.getString(R.string.gm_streak_milestone_eyebrow),
            heroNumber = integer(context, milestone.days.toLong()),
            heroUnit = context.resources.getQuantityString(R.plurals.gm_streak_day_unit, milestone.days),
            headline = context.getString(R.string.gm_streak_share_milestone_headline, metricName, milestone.days),
            metricText = context.getString(R.string.gm_streak_share_milestone_metric, milestone.days, formatDate(context, plan.achievedOn)),
            periodText = context.getString(
                R.string.gm_period,
                formatDate(context, plan.runStart),
                formatDate(context, plan.achievedOn),
            ),
            recordText = if (plan.record > 0) {
                context.resources.getQuantityString(R.plurals.gm_streak_record, plan.record, plan.record)
            } else null,
            badgeText = badgeText,
            qualifierText = qualifiers.takeIf { it.isNotEmpty() }?.joinToString(" "),
            nextMilestoneText = evaluation.nextMilestone?.let { context.getString(R.string.gm_streak_next_badge, it) },
            dateText = formatDate(context, LocalDate.now()),
        )
    }

    fun progressToday(context: Context, metric: StreakMetric, value: Double?, goal: Double?): String {
        if (value == null || goal == null) return "–"
        return context.getString(R.string.gm_streak_progress_today, goalDisplay(context, metric, value), goalDisplay(context, metric, goal))
    }

    fun goalLine(context: Context, metric: StreakMetric, goal: Double?): String? =
        goal?.let { context.getString(R.string.gm_streak_goal, goalDisplay(context, metric, it)) }
}
