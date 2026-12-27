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
) {
    /** Non-empty for preserved legacy rules that the current validated data path cannot evaluate reliably. */
    val unavailableReasons: List<String> get() = instance.snapshot.rule.unavailableReasons
}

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
    fun completedChallenges(): List<ChallengeView> = activeChallenges().filter {
        it.unavailableReasons.isEmpty() && it.evaluation?.status == ChallengeStatus.REACHED
    }
    fun runningChallenges(): List<ChallengeView> = activeChallenges().filter {
        it.unavailableReasons.isEmpty() &&
            (it.evaluation?.status == ChallengeStatus.IN_PROGRESS || it.evaluation?.status == ChallengeStatus.NOT_STARTED)
    }
    fun expiredChallenges(): List<ChallengeView> = activeChallenges().filter {
        it.unavailableReasons.isEmpty() && it.evaluation?.status == ChallengeStatus.EXPIRED
    }
    fun unavailableChallenges(): List<ChallengeView> = activeChallenges().filter { it.unavailableReasons.isNotEmpty() }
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
    /** Canonical normal dynamic-goal cap shared with [StepGoalSettings]; null in pure unit fixtures. */
    private val dynamicCapProvider: (() -> Int)? = null,
) {
    constructor(context: Context) : this(
        store = GamificationStore(context),
        readPort = DatabaseGamificationReadPort(context),
        dynamicCapProvider = { de.pulselibre.StepGoalSettings.dynamicCap(context) },
    )

    private fun now(): Long = nowProvider()
    private fun zone(): ZoneId = zoneProvider()
    private fun today(zone: ZoneId = zone(), nowMs: Long = now()): LocalDate =
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

    fun loadState(): GamificationOutcome<GamificationState> {
        val state = when (val loaded = store.load()) {
            is GamificationStore.Load.Empty -> {
                when (val initialized = store.withLock {
                    when (val current = store.load()) {
                        is GamificationStore.Load.Loaded -> GamificationOutcome.Success(current.state)
                        is GamificationStore.Load.Corrupt ->
                            GamificationOutcome.Error("Gamification-Zustand ist beschädigt: ${current.reason}")
                        GamificationStore.Load.Empty -> {
                            val fresh = freshState()
                            if (store.save(fresh)) GamificationOutcome.Success(fresh)
                            else GamificationOutcome.Error("Gamification-Zustand konnte nicht initialisiert werden")
                        }
                    }
                }) {
                    is GamificationOutcome.Error -> return initialized
                    is GamificationOutcome.Success -> initialized.value
                }
            }
            is GamificationStore.Load.Loaded -> loaded.state
            is GamificationStore.Load.Corrupt ->
                return GamificationOutcome.Error("Gamification-Zustand ist beschädigt: ${loaded.reason}")
        }
        // The normal dynamic-goal cap lives in the shared step_goals store. Reconcile a stale/mismatched mirror
        // from legacy backups or interrupted older saves deterministically towards that canonical value. The
        // potentially intercepted provider read is outside the store lock. Before writing, reload under the lock
        // so a newer controller/restore state is reconciled instead of overwritten by this stale snapshot.
        val cap = dynamicCapProvider?.invoke()
        if (cap != null && state.preferences.stepDynamicCap != cap) {
            return store.withLock {
                val latest = when (val current = store.load()) {
                    is GamificationStore.Load.Loaded -> current.state
                    is GamificationStore.Load.Empty -> {
                        val fresh = freshState()
                        if (!store.save(fresh)) {
                            return@withLock GamificationOutcome.Error("Gamification-Zustand konnte nicht initialisiert werden")
                        }
                        fresh
                    }
                    is GamificationStore.Load.Corrupt ->
                        return@withLock GamificationOutcome.Error("Gamification-Zustand ist beschädigt: ${current.reason}")
                }
                val currentCap = dynamicCapProvider.invoke()
                val reconciled = if (latest.preferences.stepDynamicCap == currentCap) latest
                else latest.copy(preferences = latest.preferences.copy(stepDynamicCap = currentCap))
                if (reconciled != latest && !store.save(reconciled)) {
                    return@withLock GamificationOutcome.Error("Dynamisches Schrittziel konnte nicht abgeglichen werden")
                }
                GamificationOutcome.Success(reconciled)
            }
        }
        return GamificationOutcome.Success(state)
    }

    private fun freshState(): GamificationState =
        GamificationState.newInstall(today(), dynamicCapProvider?.invoke() ?: StreakPreferences.DEFAULT_STEP_CAP)

    private fun saveState(state: GamificationState): Boolean {
        val cap = dynamicCapProvider?.invoke()
        val synchronized = if (cap != null && state.preferences.stepDynamicCap != cap) {
            state.copy(preferences = state.preferences.copy(stepDynamicCap = cap))
        } else state
        return store.save(synchronized)
    }

    fun loadDashboard(): GamificationOutcome<GamificationDashboard> {
        val state = when (val loaded = loadState()) {
            is GamificationOutcome.Error -> return loaded
            is GamificationOutcome.Success -> loaded.value
        }
        return loadScoped(true, enabledStreakMetrics(state), true, state)
    }

    /** Home card: only the first enabled metric is displayed; no challenge/activity/history queries are needed. */
    fun loadHomeStreak(): GamificationOutcome<GamificationDashboard> {
        val state = when (val loaded = loadState()) {
            is GamificationOutcome.Error -> return loaded
            is GamificationOutcome.Success -> loaded.value
        }
        val prefs = state.preferences
        if (!prefs.gamificationEnabled || !prefs.streaksEnabled) {
            val zone = zone()
            val nowMs = now()
            return GamificationOutcome.Success(
                GamificationDashboard(
                    state, emptyList(), emptyList(),
                    SuggestionPlanner.summarize(emptyList(), today(zone, nowMs), zone),
                    today(zone, nowMs), zone,
                )
            )
        }
        val primary = STREAK_ORDER.firstOrNull { it in prefs.enabledMetrics }
        return loadScoped(
            includeChallenges = false,
            streakMetrics = listOfNotNull(primary),
            includeHistory = false,
            stateOverride = state,
        )
    }

    /** Streak detail: all enabled streaks, without challenge evaluation or activity history. */
    fun loadStreaks(): GamificationOutcome<GamificationDashboard> {
        val state = when (val loaded = loadState()) {
            is GamificationOutcome.Error -> return loaded
            is GamificationOutcome.Success -> loaded.value
        }
        return loadScoped(false, enabledStreakMetrics(state), false, state)
    }

    /** Challenges screen: bounded challenge windows, no streak history; history summary only covers the last 28 days. */
    fun loadChallenges(): GamificationOutcome<GamificationDashboard> {
        val state = when (val loaded = loadState()) {
            is GamificationOutcome.Error -> return loaded
            is GamificationOutcome.Success -> loaded.value
        }
        return loadScoped(true, emptyList(), true, state)
    }

    private fun enabledStreakMetrics(state: GamificationState): List<StreakMetric> =
        STREAK_ORDER.filter { it in state.preferences.enabledMetrics }

    private data class ZonePlan(
        var from: LocalDate,
        var to: LocalDate,
        var includeActivities: Boolean = false,
        var activityFrom: LocalDate? = null,
        var activityTo: LocalDate? = null,
        var includeSteps: Boolean = false,
        var includeStepGoals: Boolean = false,
        var includeActiveCalories: Boolean = false,
        var includeActiveMinutes: Boolean = false,
    )

    private fun loadScoped(
        includeChallenges: Boolean,
        streakMetrics: List<StreakMetric>,
        includeHistory: Boolean,
        stateOverride: GamificationState? = null,
    ): GamificationOutcome<GamificationDashboard> {
        val state = stateOverride ?: when (val loaded = loadState()) {
            is GamificationOutcome.Error -> return loaded
            is GamificationOutcome.Success -> loaded.value
        }
        val zone = zone()
        val nowMs = now()
        val today = today(zone, nowMs)
        val activeChallenges = if (includeChallenges) {
            state.instances.filter { it.state == ChallengeInstanceState.ACTIVE }
        } else emptyList()
        val metrics = streakMetrics.filter { it in state.preferences.enabledMetrics }
        val plans = LinkedHashMap<ZoneId, ZonePlan>()
        fun planFor(readZone: ZoneId): ZonePlan = plans.getOrPut(readZone) {
            val readToday = Instant.ofEpochMilli(nowMs).atZone(readZone).toLocalDate()
            ZonePlan(from = readToday, to = readToday)
        }

        if (metrics.isNotEmpty()) {
            val devicePlan = planFor(zone)
            devicePlan.from = minOf(devicePlan.from, STREAK_HISTORY_START, today.minusDays(27))
            devicePlan.to = maxOf(devicePlan.to, today)
            if (includeHistory) devicePlan.from = minOf(devicePlan.from, today.minusDays(27))
        }
        if (includeHistory) {
            val devicePlan = planFor(zone)
            devicePlan.from = minOf(devicePlan.from, today.minusDays(27))
            devicePlan.to = maxOf(devicePlan.to, today)
            devicePlan.includeActivities = true
            devicePlan.activityFrom = minOf(devicePlan.activityFrom ?: today.minusDays(27), today.minusDays(27))
            devicePlan.activityTo = maxOf(devicePlan.activityTo ?: today, today)
        }
        for (instance in activeChallenges) {
            if (instance.snapshot.rule.unavailableReasons.isNotEmpty()) continue
            val snapshot = instance.snapshot
            val snapshotZone = ZoneId.of(snapshot.zoneId)
            val plan = planFor(snapshotZone)
            val start = snapshot.window.start
            val endInclusive = snapshot.window.endExclusive.minusDays(1)
            plan.from = minOf(plan.from, start)
            plan.to = maxOf(plan.to, endInclusive)
            plan.includeActivities = true
            plan.activityFrom = minOf(plan.activityFrom ?: start, start)
            plan.activityTo = maxOf(plan.activityTo ?: endInclusive, endInclusive)
            if (snapshot.rule.goals.any { it.kind == GoalKind.STEPS }) plan.includeSteps = true
            if (snapshot.rule.goals.any { it.kind == GoalKind.ACTIVE_CALORIES_KCAL }) plan.includeActiveCalories = true
        }
        if (metrics.isNotEmpty()) {
            val devicePlan = plans.getValue(zone)
            if (StreakMetric.STEPS in metrics) {
                devicePlan.includeSteps = true
                // Fixed/retroactive step goals never consult device/profile goal readings; skip that historical query.
                val hasDynamicStepGoal = state.preferences.retroactiveFixedGoals[StreakMetric.STEPS] == null &&
                    state.preferences.historyFor(StreakMetric.STEPS).entries.any {
                        it.settings.stepRule is StepGoalRule.DynamicEffective
                    }
                devicePlan.includeStepGoals = hasDynamicStepGoal
            }
            if (StreakMetric.ACTIVE_CALORIES_KCAL in metrics) devicePlan.includeActiveCalories = true
            if (StreakMetric.ACTIVE_MINUTES in metrics) devicePlan.includeActiveMinutes = true
        }
        // History is summarized only from the device zone; no activity query for streak-only zones.
        if (metrics.isNotEmpty() && !includeHistory && activeChallenges.isEmpty()) {
            val devicePlan = plans.getValue(zone)
            devicePlan.includeActivities = false
            devicePlan.activityFrom = null
            devicePlan.activityTo = null
        }

        val sources: Map<ZoneId, GamificationSourceData> = try {
            val loaded = LinkedHashMap<ZoneId, GamificationSourceData>()
            for ((readZone, plan) in plans) {
                val zoneTodayForRead = Instant.ofEpochMilli(nowMs).atZone(readZone).toLocalDate()
                loaded[readZone] = readPort.readFor(
                    GamificationReadSpec(
                        from = plan.from,
                        to = plan.to,
                        zone = readZone,
                        today = zoneTodayForRead,
                        deviceToday = today,
                        includeActivities = plan.includeActivities,
                        includeSteps = plan.includeSteps,
                        includeStepGoals = plan.includeStepGoals,
                        includeActiveCalories = plan.includeActiveCalories,
                        includeActiveMinutes = plan.includeActiveMinutes,
                        activitiesFrom = plan.activityFrom,
                        activitiesTo = plan.activityTo,
                        nowEpochMs = nowMs,
                        deviceZone = zone,
                    )
                )
            }
            loaded
        } catch (e: Exception) {
            return GamificationOutcome.Error("Daten konnten nicht gelesen werden: ${e.javaClass.simpleName}")
        }

        val source = sources[zone]
        val preparedByZone = HashMap<ZoneId, PreparedChallengeData>()
        val challenges = if (!includeChallenges) emptyList() else {
            // Only active instances need source conversion; cancelled instances keep a null evaluation.
            val challengeDataByZone = if (activeChallenges.isEmpty()) emptyMap() else sources.mapValues { (_, zoneSource) ->
                ChallengeData(
                    activities = zoneSource.activities,
                    dailySteps = zoneSource.dailySteps.map { (day, daily) ->
                        day to DailyStepRecord(
                            day,
                            daily.value?.let { kotlin.math.round(it).toLong() },
                            daily.completeness,
                        )
                    }.toMap(),
                    dailyActiveCalories = zoneSource.dailyActiveCalories.mapValues { (_, daily) -> daily.value },
                    dailyActiveCaloriesCompleteness = zoneSource.dailyActiveCalories.mapValues { (_, daily) ->
                        daily.completeness
                    },
                )
            }
            state.instances.map { instance ->
                val evaluation = if (instance.state == ChallengeInstanceState.CANCELLED ||
                    instance.snapshot.rule.unavailableReasons.isNotEmpty()) null
                else {
                    val snapshotZone = ZoneId.of(instance.snapshot.zoneId)
                    val prepared = preparedByZone.getOrPut(snapshotZone) {
                        ChallengeEngine.prepare(
                            challengeDataByZone[snapshotZone] ?: ChallengeData.EMPTY,
                            nowMs,
                        )
                    }
                    ChallengeEngine.evaluatePrepared(instance.snapshot, prepared, nowMs, validator)
                }
                ChallengeView(instance, evaluation)
            }
        }

        val deviceDynamicGoals = if (source != null && StreakMetric.STEPS in metrics) {
            source.dailyStepGoals.mapNotNull { (day, goal) -> goal.deviceDynamicSteps?.let { day to it } }.toMap()
        } else emptyMap()
        val profileStepGoals = if (source != null && StreakMetric.STEPS in metrics) {
            source.dailyStepGoals.mapNotNull { (day, goal) -> goal.profileOwnSteps?.let { day to it } }.toMap()
        } else emptyMap()
        val streaks = if (source == null) emptyList() else metrics.map { metric ->
            val daily: Map<LocalDate, GamificationDailyValue> = when (metric) {
                StreakMetric.STEPS -> source.dailySteps
                StreakMetric.ACTIVE_CALORIES_KCAL -> source.dailyActiveCalories
                StreakMetric.ACTIVE_MINUTES -> source.dailyActiveMinutes
                StreakMetric.ENERGY_LEVEL -> emptyMap()
            }
            val data = StreakDataMapper.fromDailyValues(
                metric = metric,
                values = daily.mapValues { it.value.value },
                today = today,
                dynamicStepGoals = if (metric == StreakMetric.STEPS) deviceDynamicGoals else emptyMap(),
                energyLevelTargets = source.energyLevelTargets,
                energyGoalSupported = source.energyGoalSupported,
                completeness = daily.mapValues { it.value.completeness },
                profileStepGoals = if (metric == StreakMetric.STEPS) profileStepGoals else emptyMap(),
            )
            StreakView(
                metric,
                StreakEngine.evaluate(
                    state.preferences.historyFor(metric),
                    data,
                    today,
                    pauseDates = state.preferences.pauseDates,
                    retroactiveFixedGoal = state.preferences.retroactiveFixedGoals[metric],
                ),
            )
        }
        val history = if (includeHistory && source != null) {
            SuggestionPlanner.summarize(source.activities, today, zone)
        } else SuggestionPlanner.summarize(emptyList(), today, zone)
        return GamificationOutcome.Success(
            GamificationDashboard(state, challenges, streaks, history, today, zone)
        )
    }

    fun acceptRule(rule: ChallengeRule, saveAsTemplate: Boolean = false): GamificationOutcome<List<ChallengeInstance>> =
        store.withLock {
            val state = when (val outcome = loadState()) {
                is GamificationOutcome.Error -> return@withLock outcome
                is GamificationOutcome.Success -> outcome.value
            }
            if (rule.unavailableReasons.isNotEmpty()) {
                return@withLock GamificationOutcome.Error("Challenge ist nicht mehr auswertbar: ${rule.unavailableReasons.joinToString("; ")}")
            }
            if (saveAsTemplate && rule.ruleId !in state.customRules.map { it.ruleId }) {
                val errors = validator.validate(rule)
                if (errors.isNotEmpty()) return@withLock GamificationOutcome.Error(errors.joinToString("; "))
                val capability = validator.capability(rule)
                if (!capability.supported) return@withLock GamificationOutcome.Error(capability.reasons.joinToString("; "))
            }
            val zone = zone()
            val nowMs = now()
            val anchor = today(zone, nowMs)
            val accepted = ChallengeSnapshots.accept(rule, anchor, zone, nowMs, rule.ruleId, validator)
            val series = when (accepted) {
                is AcceptanceResult.Rejected -> return@withLock GamificationOutcome.Error(accepted.errors.joinToString("; "))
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
            if (!saveState(updated)) return@withLock GamificationOutcome.Error("Challenge konnte nicht gespeichert werden")
            GamificationOutcome.Success(instances)
        }

    fun cancelInstance(instanceId: String): GamificationOutcome<GamificationState> =
        store.withLock {
            val state = when (val outcome = loadState()) {
                is GamificationOutcome.Error -> return@withLock outcome
                is GamificationOutcome.Success -> outcome.value
            }
            val target = state.instances.firstOrNull { it.snapshot.instanceId == instanceId }
                ?: return@withLock GamificationOutcome.Error("Challenge nicht gefunden")
            if (target.state != ChallengeInstanceState.ACTIVE) return@withLock GamificationOutcome.Success(state)
            val updated = state.copy(
                instances = state.instances.map { instance ->
                    if (instance.snapshot.instanceId == instanceId) {
                        instance.copy(state = ChallengeInstanceState.CANCELLED, cancelledAtEpochMs = now())
                    } else instance
                }
            )
            if (!saveState(updated)) return@withLock GamificationOutcome.Error("Änderung konnte nicht gespeichert werden")
            GamificationOutcome.Success(updated)
        }

    fun saveCustomRule(rule: ChallengeRule): GamificationOutcome<GamificationState> =
        store.withLock {
            val state = when (val outcome = loadState()) {
                is GamificationOutcome.Error -> return@withLock outcome
                is GamificationOutcome.Success -> outcome.value
            }
            val errors = validator.validate(rule)
            if (errors.isNotEmpty()) return@withLock GamificationOutcome.Error(errors.joinToString("; "))
            val capability = validator.capability(rule)
            if (!capability.supported) return@withLock GamificationOutcome.Error(capability.reasons.joinToString("; "))
            val existing = state.customRules.firstOrNull { it.ruleId == rule.ruleId }
            if (existing == rule) return@withLock GamificationOutcome.Success(state)
            if (existing != null) return@withLock GamificationOutcome.Error("Vorlagen-ID ist bereits vergeben")
            val updated = state.copy(customRules = state.customRules + rule)
            if (!saveState(updated)) return@withLock GamificationOutcome.Error("Vorlage konnte nicht gespeichert werden")
            GamificationOutcome.Success(updated)
        }

    fun removeCustomRule(ruleId: String): GamificationOutcome<GamificationState> =
        store.withLock {
            val state = when (val outcome = loadState()) {
                is GamificationOutcome.Error -> return@withLock outcome
                is GamificationOutcome.Success -> outcome.value
            }
            val updated = state.copy(customRules = state.customRules.filterNot { it.ruleId == ruleId })
            if (!saveState(updated)) return@withLock GamificationOutcome.Error("Vorlage konnte nicht entfernt werden")
            GamificationOutcome.Success(updated)
        }

    fun updatePreferences(transform: (StreakPreferences) -> StreakPreferences): GamificationOutcome<GamificationState> =
        store.withLock {
            val state = when (val outcome = loadState()) {
                is GamificationOutcome.Error -> return@withLock outcome
                is GamificationOutcome.Success -> outcome.value
            }
            val updated = try {
                state.copy(preferences = transform(state.preferences))
            } catch (e: IllegalArgumentException) {
                return@withLock GamificationOutcome.Error(e.message ?: "Ungültige Einstellungen")
            }
            if (!saveState(updated)) return@withLock GamificationOutcome.Error("Einstellungen konnten nicht gespeichert werden")
            GamificationOutcome.Success(updated)
        }

    /** Sets or clears an explicitly chosen retroactive fixed goal; real goal history is never rewritten. */
    fun setRetroactiveFixedGoal(metric: StreakMetric, target: Double?): GamificationOutcome<GamificationState> =
        updatePreferences { preferences -> preferences.withRetroactiveFixedGoal(metric, target) }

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
        val zone = zone()
        val nowMs = now()
        val today = today(zone, nowMs)
        // Suggestions only need the bounded activity history; do not load steps, calories, minutes or goal series.
        // The database read happens outside the persistent store lock so no long query blocks other state writes.
        val source = try {
            readPort.readFor(
                GamificationReadSpec(
                    from = today.minusDays(27),
                    to = today,
                    zone = zone,
                    today = today,
                    deviceToday = today,
                    includeActivities = true,
                    includeSteps = false,
                    includeStepGoals = false,
                    includeActiveCalories = false,
                    includeActiveMinutes = false,
                    nowEpochMs = nowMs,
                    deviceZone = zone,
                )
            )
        } catch (e: Exception) {
            return GamificationOutcome.Error("Historie konnte nicht gelesen werden: ${e.javaClass.simpleName}")
        }
        val history = SuggestionPlanner.summarize(
            source.activities.filter { it.startedAtMs <= nowMs },
            today,
            zone,
        )
        return store.withLock {
            val state = when (val outcome = loadState()) {
                is GamificationOutcome.Error -> return@withLock outcome
                is GamificationOutcome.Success -> outcome.value
            }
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
            if (!saveState(updated)) return@withLock GamificationOutcome.Error("Vorschlagszähler konnte nicht gespeichert werden")
            val request = SuggestRequest(
                seed = nonce,
                today = today,
                zone = zone,
                history = history,
                existingFingerprints = existingFingerprints,
                existingRuleIds = existingIds,
                perDifficulty = perDifficulty,
            )
            GamificationOutcome.Success(SuggestionPlanner.suggest(request))
        }
    }

    fun resetAll(): GamificationOutcome<GamificationState> = store.withLock {
        val fresh = freshState()
        if (!store.save(fresh)) GamificationOutcome.Error("Zurücksetzen fehlgeschlagen")
        else GamificationOutcome.Success(fresh)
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
        /** Technical lower bound (Unix epoch); no rolling history window truncates old records or milestones. */
        val STREAK_HISTORY_START: LocalDate = LocalDate.of(1970, 1, 1)
        val STREAK_ORDER = listOf(
            StreakMetric.STEPS,
            StreakMetric.ACTIVE_CALORIES_KCAL,
            StreakMetric.ACTIVE_MINUTES,
            StreakMetric.ENERGY_LEVEL,
        )
    }
}
