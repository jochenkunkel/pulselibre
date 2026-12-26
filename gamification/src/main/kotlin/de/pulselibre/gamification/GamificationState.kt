package de.pulselibre.gamification

import java.time.LocalDate

/** Lifecycle of an accepted challenge instance. Results are always derived from its frozen snapshot and data. */
enum class ChallengeInstanceState { ACTIVE, CANCELLED }

data class ChallengeInstance(
    val snapshot: ChallengeSnapshot,
    val state: ChallengeInstanceState = ChallengeInstanceState.ACTIVE,
    val createdAtEpochMs: Long = snapshot.acceptedAtEpochMs,
    val cancelledAtEpochMs: Long? = null,
)

/**
 * Durable locally stored gamification state. Only user decisions and configuration are persisted; progress, medals,
 * streak lengths and badges are deterministically recomputed from the frozen snapshots, goal history and source
 * data (never stale copies).
 */
data class GamificationState(
    val schemaVersion: Int = SCHEMA_VERSION,
    val preferences: StreakPreferences = StreakPreferences(),
    val customRules: List<ChallengeRule> = emptyList(),
    val instances: List<ChallengeInstance> = emptyList(),
    /** Incremented per explicit suggestion request; keeps suggestions deterministic yet fresh. */
    val suggestionNonce: Long = 0L,
) {
    init {
        require(schemaVersion == SCHEMA_VERSION) { "unsupported gamification state schemaVersion $schemaVersion" }
        require(customRules.map { it.ruleId }.toSet().size == customRules.size) { "duplicate custom rule id" }
        require(instances.map { it.snapshot.instanceId }.toSet().size == instances.size) { "duplicate challenge instance id" }
        val validator = ChallengeRuleValidator()
        customRules.forEach { rule ->
            require(validator.validate(rule).isEmpty()) { "stored custom rule '${rule.ruleId}' is invalid" }
        }
        instances.forEach { instance ->
            require(validator.validate(instance.snapshot.rule).isEmpty()) {
                "stored snapshot '${instance.snapshot.instanceId}' is invalid"
            }
        }
    }

    fun activeInstances(): List<ChallengeInstance> = instances.filter { it.state == ChallengeInstanceState.ACTIVE }

    companion object {
        const val SCHEMA_VERSION = 3
        const val LEGACY_SCHEMA_VERSION = 1
    }
}

/**
 * Per-metric durable streak configuration. Each metric has its own goal history; a change is effective forward
 * only. Pauses are neutral and never count as success. Dynamic step goals are capped by [stepDynamicCap].
 * [retroactiveFixedGoals] stores explicitly chosen fixed goals for retroactive what-if evaluations only; it never
 * modifies [histories] or claims historical dynamic targets.
 */
data class StreakPreferences(
    val gamificationEnabled: Boolean = true,
    val challengesEnabled: Boolean = true,
    val streaksEnabled: Boolean = true,
    val showOnHome: Boolean = true,
    val enabledMetrics: Set<StreakMetric> = setOf(StreakMetric.STEPS),
    val stepDynamicCap: Int = DEFAULT_STEP_CAP,
    val histories: Map<StreakMetric, StreakGoalHistory> = defaultHistories(),
    val pauseDates: Set<LocalDate> = emptySet(),
    val retroactiveFixedGoals: Map<StreakMetric, Double> = emptyMap(),
) {
    init {
        require(stepDynamicCap in StepGoalRule.MIN_STEPS..StepGoalRule.MAX_STEPS) { "dynamic step cap out of range" }
        require(histories.isNotEmpty()) { "at least one goal history is required" }
        histories.forEach { (metric, history) ->
            require(history.entries.all { it.settings.metric == metric }) {
                "goal history for $metric contains settings for another metric"
            }
        }
        require(enabledMetrics.all { it in histories }) { "enabled streak metric has no goal history" }
        retroactiveFixedGoals.forEach { (metric, target) ->
            require(RetroactiveGoalPolicy.isValid(metric, target)) {
                "invalid retroactive fixed goal for $metric"
            }
        }
        if (StreakMetric.ENERGY_LEVEL in enabledMetrics) {
            require(histories.getValue(StreakMetric.ENERGY_LEVEL).entries.all { it.settings.metric == StreakMetric.ENERGY_LEVEL }) {
                "energy-level goal history is invalid"
            }
        }
    }

    fun historyFor(metric: StreakMetric): StreakGoalHistory = histories[metric] ?: defaultHistory(metric)

    fun withGoalChange(metric: StreakMetric, effectiveFrom: LocalDate, settings: StreakGoalSettings): StreakPreferences {
        require(settings.metric == metric) { "goal settings metric mismatch" }
        val previous = histories[metric]
        val updated = if (previous == null) StreakGoalHistory(listOf(GoalHistoryEntry(effectiveFrom, settings)))
        else previous.change(effectiveFrom, settings)
        return copy(histories = histories + (metric to updated), enabledMetrics = enabledMetrics + metric)
    }

    fun enableMetric(metric: StreakMetric, effectiveFrom: LocalDate, defaultSettings: StreakGoalSettings): StreakPreferences {
        require(defaultSettings.metric == metric) { "default metric mismatch" }
        val base = this
        val withHistory = if (metric in histories) base else base.copy(histories = histories + (metric to StreakGoalHistory.of(defaultSettings, effectiveFrom)))
        return withHistory.copy(enabledMetrics = withHistory.enabledMetrics + metric)
    }

    fun disableMetric(metric: StreakMetric): StreakPreferences = copy(enabledMetrics = enabledMetrics - metric)

    /** Sets or clears an explicit retroactive fixed goal for [metric] without altering real goal history. */
    fun withRetroactiveFixedGoal(metric: StreakMetric, target: Double?): StreakPreferences {
        if (target == null) return copy(retroactiveFixedGoals = retroactiveFixedGoals - metric)
        RetroactiveGoalPolicy.requireValid(metric, target)
        return copy(retroactiveFixedGoals = retroactiveFixedGoals + (metric to target))
    }

    companion object {
        const val DEFAULT_STEP_CAP = 10_000
        private val DEFAULT_EFFECTIVE = LocalDate.of(1970, 1, 1)

        fun defaultHistory(metric: StreakMetric): StreakGoalHistory = when (metric) {
            StreakMetric.STEPS -> StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), DEFAULT_EFFECTIVE)
            StreakMetric.ACTIVE_CALORIES_KCAL -> StreakGoalHistory.of(StreakGoalSettings.activeCalories(500.0), DEFAULT_EFFECTIVE)
            StreakMetric.ACTIVE_MINUTES -> StreakGoalHistory.of(StreakGoalSettings.activeMinutes(30.0), DEFAULT_EFFECTIVE)
            StreakMetric.ENERGY_LEVEL -> StreakGoalHistory.of(StreakGoalSettings.energyLevel(), DEFAULT_EFFECTIVE)
        }

        fun defaultHistories(): Map<StreakMetric, StreakGoalHistory> = mapOf(StreakMetric.STEPS to defaultHistory(StreakMetric.STEPS))
    }
}

/** Truthful local text plan; localized strings are applied by the UI layer, structure stays testable. */
data class StreakHomeSummary(
    val metric: StreakMetric,
    val evaluation: StreakEvaluation,
    val goalText: String?,
    val todayProgressText: String?,
    val lastSevenDays: List<EvaluatedDay>,
    val nextMilestone: Int?,
    val personalRecord: Int,
    val paused: Boolean,
)


/** Surrogate-safe splitting of the serialized state into backup-portable preference chunks. */
object GamificationStateChunks {
    const val DEFAULT_CHUNK_SIZE = 15_000
    const val MAX_CHUNKS = 200

    fun split(text: String, chunkSize: Int = DEFAULT_CHUNK_SIZE): List<String> {
        require(chunkSize >= 1) { "chunkSize must be positive" }
        if (text.isEmpty()) return listOf("")
        val chunks = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + chunkSize, text.length)
            if (end < text.length && end > start + 1 && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) {
                end--
            }
            chunks += text.substring(start, end)
            start = end
        }
        require(chunks.size <= MAX_CHUNKS) { "gamification state exceeds ${MAX_CHUNKS * chunkSize} characters" }
        return chunks
    }

    fun join(chunks: List<String>): String = chunks.joinToString("")
}
