package de.pulselibre.gamification

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal sealed interface GamificationOutcome<out T> {
    data class Success<T>(val value: T) : GamificationOutcome<T>
    data class Error(val message: String) : GamificationOutcome<Nothing>
}

internal data class ChallengeView(
    val instance: ChallengeInstance,
    val evaluation: ChallengeEvaluation?,
)

internal data class StreakView(
    val metric: StreakMetric,
    val evaluation: StreakEvaluation,
)

internal data class GamificationDashboard(
    val state: GamificationState,
    val challenges: List<ChallengeView>,
    val streaks: List<StreakView>,
    val history: LocalHistorySummary,
    val today: LocalDate,
    val zone: ZoneId,
) {
    val primaryStreak: StreakView? get() = streaks.firstOrNull()

    fun activeChallenges(): List<ChallengeView> = challenges.filter { it.instance.state == ChallengeInstanceState.ACTIVE }
    fun cancelledChallenges(): List<ChallengeView> = challenges.filter { it.instance.state == ChallengeInstanceState.CANCELLED }
    fun completedChallenges(): List<ChallengeView> = activeChallenges().filter { it.evaluation?.status == ChallengeStatus.REACHED }
    fun runningChallenges(): List<ChallengeView> = activeChallenges().filter {
        it.evaluation?.status == ChallengeStatus.IN_PROGRESS || it.evaluation?.status == ChallengeStatus.NOT_STARTED
    }
    fun expiredChallenges(): List<ChallengeView> = activeChallenges().filter { it.evaluation?.status == ChallengeStatus.EXPIRED }
}

/**
 * Application service for Challenges and Streaks. Loads/writes durable state, evaluates from product read ports and
 * never touches SQLite or Android UI directly. Long-running reads must be called off the UI thread by the caller.
 */
internal class GamificationController(
    private val store: GamificationStore,
    private val readPort: GamificationReadPort,
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val validator: ChallengeRuleValidator = ChallengeRuleValidator(),
) {
    constructor(context: Context) : this(
        store = GamificationStore(context),
        readPort = DatabaseGamificationReadPort(context),
    )

    private fun now(): Long = nowProvider()
    private fun zone(): ZoneId = zoneProvider()
    private fun today(zone: ZoneId = zone(), nowMs: Long = now()): LocalDate =
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

    fun loadState(): GamificationOutcome<GamificationState> = when (val loaded = store.load()) {
        is GamificationStore.Load.Empty -> GamificationOutcome.Success(GamificationState())
        is GamificationStore.Load.Loaded -> GamificationOutcome.Success(loaded.state)
        is GamificationStore.Load.Corrupt -> GamificationOutcome.Error("Gamification-Zustand ist beschädigt: ${loaded.reason}")
    }

    fun loadDashboard(): GamificationOutcome<GamificationDashboard> {
        val state = when (val loaded = loadState()) {
            is GamificationOutcome.Error -> return loaded
            is GamificationOutcome.Success -> loaded.value
        }
        val zone = zone()
        val nowMs = now()
        val today = today(zone, nowMs)
        val active = state.instances.filter { it.state == ChallengeInstanceState.ACTIVE }
        val historyFloor = today.minusYears(STREAK_HISTORY_YEARS).coerceAtLeast(LocalDate.of(2000, 1, 1))
        val streakFrom = minOf(historyFloor, today.minusDays(27))
        // Each frozen snapshot is evaluated in its own frozen zone. Read once per needed zone (current device
        // zone for streaks + every active snapshot's frozen zone) using an instant-complete coverage range.
        val snapshotZones = active.map { ZoneId.of(it.snapshot.zoneId) }.toSet()
        val zonesToRead = linkedSetOf(zone).apply { addAll(snapshotZones) }
        val minRequired = listOfNotNull(
            streakFrom.atStartOfDay(zone).toInstant(),
            active.minOfOrNull { it.snapshot.startEpochMs }?.let { Instant.ofEpochMilli(it) },
        ).minOrNull() ?: today.atStartOfDay(zone).toInstant()
        val maxRequiredInclusive = (
            listOfNotNull(
                today.plusDays(1).atStartOfDay(zone).toInstant(),
                active.maxOfOrNull { it.snapshot.endExclusiveEpochMs }?.let { Instant.ofEpochMilli(it) },
            ).maxOrNull() ?: today.plusDays(1).atStartOfDay(zone).toInstant()
        ).minusNanos(1)
        val sources: Map<ZoneId, GamificationSourceData> = try {
            val loaded = LinkedHashMap<ZoneId, GamificationSourceData>()
            zonesToRead.forEach { readZone ->
                val from = minRequired.atZone(readZone).toLocalDate()
                val to = maxRequiredInclusive.atZone(readZone).toLocalDate()
                val zoneToday = Instant.ofEpochMilli(nowMs).atZone(readZone).toLocalDate()
                loaded[readZone] = readPort.read(from, to, readZone, zoneToday, today)
            }
            loaded
        } catch (e: Exception) {
            return GamificationOutcome.Error("Daten konnten nicht gelesen werden: ${e.javaClass.simpleName}")
        }
        val source = sources.getValue(zone)
        val challengeDataByZone = sources.mapValues { (_, zoneSource) ->
            ChallengeData(
                activities = zoneSource.activities,
                dailySteps = zoneSource.dailySteps.map { (day, daily) ->
                    day to DailyStepRecord(day, daily.value?.let { kotlin.math.round(it).toLong() })
                }.toMap(),
                dailyActiveCalories = zoneSource.dailyActiveCalories.mapValues { (_, daily) -> daily.value },
            )
        }
        val challenges = state.instances.map { instance ->
            val evaluation = if (instance.state == ChallengeInstanceState.CANCELLED) null
            else {
                val snapshotZone = ZoneId.of(instance.snapshot.zoneId)
                ChallengeEngine.evaluate(
                    instance.snapshot,
                    challengeDataByZone.getValue(snapshotZone),
                    nowMs,
                    validator,
                )
            }
            ChallengeView(instance, evaluation)
        }
        val deviceDynamicGoals = source.dailyStepGoals.mapNotNull { (day, goal) ->
            goal.deviceDynamicSteps?.let { day to it }
        }.toMap()
        val profileStepGoals = source.dailyStepGoals.mapNotNull { (day, goal) ->
            goal.profileOwnSteps?.let { day to it }
        }.toMap()
        val streaks = STREAK_ORDER.filter { it in state.preferences.enabledMetrics }.map { metric ->
            val daily: Map<LocalDate, GamificationDailyValue> = when (metric) {
                StreakMetric.STEPS -> source.dailySteps
                StreakMetric.ACTIVE_CALORIES_KCAL -> source.dailyActiveCalories
                StreakMetric.ACTIVE_MINUTES -> source.dailyActiveMinutes
                StreakMetric.ENERGY_LEVEL -> emptyMap()
            }
            val values: Map<LocalDate, Double?> = daily.mapValues { it.value.value }
            val completeness = daily.mapValues { it.value.completeness }
            val data = StreakDataMapper.fromDailyValues(
                metric = metric,
                values = values,
                today = today,
                dynamicStepGoals = if (metric == StreakMetric.STEPS) deviceDynamicGoals else emptyMap(),
                energyLevelTargets = source.energyLevelTargets,
                energyGoalSupported = source.energyGoalSupported,
                completeness = completeness,
                profileStepGoals = if (metric == StreakMetric.STEPS) profileStepGoals else emptyMap(),
            )
            StreakView(
                metric,
                StreakEngine.evaluate(
                    state.preferences.historyFor(metric),
                    data,
                    today,
                    pauseDates = state.preferences.pauseDates,
                ),
            )
        }
        val history = SuggestionPlanner.summarize(source.activities, today, zone)
        return GamificationOutcome.Success(
            GamificationDashboard(state, challenges, streaks, history, today, zone)
        )
    }

    fun acceptRule(rule: ChallengeRule, saveAsTemplate: Boolean = false): GamificationOutcome<List<ChallengeInstance>> {
        val state = when (val outcome = loadState()) {
            is GamificationOutcome.Error -> return outcome
            is GamificationOutcome.Success -> outcome.value
        }
        if (saveAsTemplate && rule.ruleId !in state.customRules.map { it.ruleId }) {
            val errors = validator.validate(rule)
            if (errors.isNotEmpty()) return GamificationOutcome.Error(errors.joinToString("; "))
            val capability = validator.capability(rule)
            if (!capability.supported) return GamificationOutcome.Error(capability.reasons.joinToString("; "))
        }
        val zone = zone()
        val nowMs = now()
        val anchor = today(zone, nowMs)
        val accepted = ChallengeSnapshots.accept(rule, anchor, zone, nowMs, rule.ruleId, validator)
        val series = when (accepted) {
            is AcceptanceResult.Rejected -> return GamificationOutcome.Error(accepted.errors.joinToString("; "))
            is AcceptanceResult.Accepted -> accepted.series
        }
        val used = state.instances.map { it.snapshot.instanceId }.toMutableSet()
        val instances = series.map { snapshot ->
            val id = uniqueInstanceId(snapshot.instanceId, used)
            used += id
            ChallengeInstance(
                snapshot = if (id == snapshot.instanceId) snapshot else snapshot.copy(instanceId = id),
                state = ChallengeInstanceState.ACTIVE,
                createdAtEpochMs = nowMs,
            )
        }
        val customRules = if (saveAsTemplate && state.customRules.none { it.ruleId == rule.ruleId }) {
            state.customRules + rule
        } else state.customRules
        val updated = state.copy(instances = state.instances + instances, customRules = customRules)
        if (!store.save(updated)) return GamificationOutcome.Error("Challenge konnte nicht gespeichert werden")
        return GamificationOutcome.Success(instances)
    }

    fun cancelInstance(instanceId: String): GamificationOutcome<GamificationState> {
        val state = when (val outcome = loadState()) {
            is GamificationOutcome.Error -> return outcome
            is GamificationOutcome.Success -> outcome.value
        }
        val target = state.instances.firstOrNull { it.snapshot.instanceId == instanceId }
            ?: return GamificationOutcome.Error("Challenge nicht gefunden")
        if (target.state != ChallengeInstanceState.ACTIVE) return GamificationOutcome.Success(state)
        val updated = state.copy(
            instances = state.instances.map { instance ->
                if (instance.snapshot.instanceId == instanceId) {
                    instance.copy(state = ChallengeInstanceState.CANCELLED, cancelledAtEpochMs = now())
                } else instance
            }
        )
        if (!store.save(updated)) return GamificationOutcome.Error("Änderung konnte nicht gespeichert werden")
        return GamificationOutcome.Success(updated)
    }

    fun saveCustomRule(rule: ChallengeRule): GamificationOutcome<GamificationState> {
        val state = when (val outcome = loadState()) {
            is GamificationOutcome.Error -> return outcome
            is GamificationOutcome.Success -> outcome.value
        }
        val errors = validator.validate(rule)
        if (errors.isNotEmpty()) return GamificationOutcome.Error(errors.joinToString("; "))
        val capability = validator.capability(rule)
        if (!capability.supported) return GamificationOutcome.Error(capability.reasons.joinToString("; "))
        val existing = state.customRules.firstOrNull { it.ruleId == rule.ruleId }
        if (existing == rule) return GamificationOutcome.Success(state)
        if (existing != null) return GamificationOutcome.Error("Vorlagen-ID ist bereits vergeben")
        val updated = state.copy(customRules = state.customRules + rule)
        if (!store.save(updated)) return GamificationOutcome.Error("Vorlage konnte nicht gespeichert werden")
        return GamificationOutcome.Success(updated)
    }

    fun removeCustomRule(ruleId: String): GamificationOutcome<GamificationState> {
        val state = when (val outcome = loadState()) {
            is GamificationOutcome.Error -> return outcome
            is GamificationOutcome.Success -> outcome.value
        }
        val updated = state.copy(customRules = state.customRules.filterNot { it.ruleId == ruleId })
        if (!store.save(updated)) return GamificationOutcome.Error("Vorlage konnte nicht entfernt werden")
        return GamificationOutcome.Success(updated)
    }

    fun updatePreferences(transform: (StreakPreferences) -> StreakPreferences): GamificationOutcome<GamificationState> {
        val state = when (val outcome = loadState()) {
            is GamificationOutcome.Error -> return outcome
            is GamificationOutcome.Success -> outcome.value
        }
        val updated = try {
            state.copy(preferences = transform(state.preferences))
        } catch (e: IllegalArgumentException) {
            return GamificationOutcome.Error(e.message ?: "Ungültige Einstellungen")
        }
        if (!store.save(updated)) return GamificationOutcome.Error("Einstellungen konnten nicht gespeichert werden")
        return GamificationOutcome.Success(updated)
    }

    /**
     * Enables a metric (creating its first goal entry on [enabledFrom]) or changes its goal from [effectiveFrom]
     * forward. An existing entry on the same effective date is replaced (e.g. correcting tomorrow's goal today).
     */
    fun configureStreakGoal(
        metric: StreakMetric,
        enabled: Boolean,
        settings: StreakGoalSettings?,
        effectiveFrom: LocalDate = today(),
    ): GamificationOutcome<GamificationState> = updatePreferences { preferences ->
        if (!enabled) return@updatePreferences preferences.disableMetric(metric)
        val historySettings = preferences.histories[metric]?.resolve(effectiveFrom)
        val chosen = settings ?: historySettings ?: StreakPreferences.defaultHistory(metric).entries.last().settings
        require(chosen.metric == metric) { "Ziel passt nicht zur Serie" }
        val history = preferences.histories[metric]
        val updatedHistory = when {
            history == null -> StreakGoalHistory(listOf(GoalHistoryEntry(effectiveFrom, chosen)))
            history.entries.any { it.effectiveFrom == effectiveFrom } ->
                StreakGoalHistory(history.entries.map { if (it.effectiveFrom == effectiveFrom) GoalHistoryEntry(effectiveFrom, chosen) else it })
            else -> StreakGoalHistory(history.entries + GoalHistoryEntry(effectiveFrom, chosen))
        }
        preferences
            .copy(histories = preferences.histories + (metric to updatedHistory))
            .copy(enabledMetrics = preferences.enabledMetrics + metric)
    }

    fun setPaused(day: LocalDate, paused: Boolean): GamificationOutcome<GamificationState> =
        updatePreferences { preferences ->
            if (paused) preferences.copy(pauseDates = preferences.pauseDates + day)
            else preferences.copy(pauseDates = preferences.pauseDates - day)
        }

    fun requestSuggestions(perDifficulty: Int = 1): GamificationOutcome<List<SuggestedChallenge>> {
        val state = when (val outcome = loadState()) {
            is GamificationOutcome.Error -> return outcome
            is GamificationOutcome.Success -> outcome.value
        }
        val zone = zone()
        val nowMs = now()
        val today = today(zone, nowMs)
        val source = try {
            readPort.read(today.minusDays(27), today, zone, today, today)
        } catch (e: Exception) {
            return GamificationOutcome.Error("Historie konnte nicht gelesen werden: ${e.javaClass.simpleName}")
        }
        val history = SuggestionPlanner.summarize(source.activities, today, zone)
        val existingFingerprints = (
            state.instances.map { ChallengeGenerator.fingerprint(it.snapshot.rule) } +
                state.customRules.map { ChallengeGenerator.fingerprint(it) }
            ).toSet()
        val existingIds = (
            state.instances.map { it.snapshot.rule.ruleId } +
                state.customRules.map { it.ruleId }
            ).toSet()
        val nonce = state.suggestionNonce + 1
        val updated = state.copy(suggestionNonce = nonce)
        if (!store.save(updated)) return GamificationOutcome.Error("Vorschlagszähler konnte nicht gespeichert werden")
        val request = SuggestRequest(
            seed = nonce,
            today = today,
            zone = zone,
            history = history,
            existingFingerprints = existingFingerprints,
            existingRuleIds = existingIds,
            perDifficulty = perDifficulty,
        )
        return GamificationOutcome.Success(SuggestionPlanner.suggest(request))
    }

    fun resetAll(): GamificationOutcome<GamificationState> {
        if (!store.clear()) return GamificationOutcome.Error("Zurücksetzen fehlgeschlagen")
        return GamificationOutcome.Success(GamificationState())
    }

    private fun uniqueInstanceId(base: String, used: MutableSet<String>): String {
        if (ChallengeRule.isValidId(base) && base !in used) return base
        val stem = base.take(80)
        var counter = 2
        while (true) {
            val candidate = "$stem@$counter"
            if (ChallengeRule.isValidId(candidate) && candidate !in used) return candidate
            counter++
        }
    }

    companion object {
        const val STREAK_HISTORY_YEARS = 6L
        val STREAK_ORDER = listOf(
            StreakMetric.STEPS,
            StreakMetric.ACTIVE_CALORIES_KCAL,
            StreakMetric.ACTIVE_MINUTES,
            StreakMetric.ENERGY_LEVEL,
        )
    }
}
