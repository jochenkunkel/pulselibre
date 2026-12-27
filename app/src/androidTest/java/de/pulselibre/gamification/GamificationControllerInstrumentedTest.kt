package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class GamificationControllerInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var store: GamificationStore
    private lateinit var port: FakeGamificationReadPort
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 25)
    private val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() {
        context = GamificationTestContext(base)
        store = GamificationStore(context)
        port = FakeGamificationReadPort()
    }

    @After fun tearDown() { context.clear() }

    private fun controller(now: Long = nowMs) = GamificationController(
        store = store, readPort = port, zoneProvider = { zone }, nowProvider = { now }
    )

    private fun source(
        activities: List<ActivityRecord> = emptyList(),
        steps: Map<LocalDate, Double?> = emptyMap(),
        kcal: Map<LocalDate, Double?> = emptyMap(),
        minutes: Map<LocalDate, Double?> = emptyMap(),
        effectiveGoals: Map<LocalDate, Int> = emptyMap(),
        dailySteps: Map<LocalDate, GamificationDailyValue>? = null,
        dailyKcal: Map<LocalDate, GamificationDailyValue>? = null,
        dailyMinutes: Map<LocalDate, GamificationDailyValue>? = null,
        stepGoals: Map<LocalDate, DailyStepGoalInfo>? = null,
    ): GamificationSourceData {
        fun convert(values: Map<LocalDate, Double?>): Map<LocalDate, GamificationDailyValue> =
            values.mapValues { (day, value) ->
                val completeness = when {
                    value == null -> DayCompleteness.UNKNOWN
                    day == today -> DayCompleteness.PARTIAL
                    else -> DayCompleteness.COMPLETE
                }
                GamificationDailyValue(value, completeness)
            }
        return GamificationSourceData(
            activities = activities,
            dailySteps = dailySteps ?: convert(steps),
            dailyActiveCalories = dailyKcal ?: convert(kcal),
            dailyActiveMinutes = dailyMinutes ?: convert(minutes),
            dailyStepGoals = stepGoals ?: effectiveGoals.mapValues { DailyStepGoalInfo(deviceDynamicSteps = it.value) },
        )
    }

    private fun completeValues(days: Int, value: Double): Map<LocalDate, Double?> =
        (0 until days).associate { offset -> today.minusDays(offset.toLong()) to value }

    private fun partialMap(values: Map<LocalDate, Double?>, partialDays: Set<LocalDate>): Map<LocalDate, GamificationDailyValue> =
        values.mapValues { (day, raw) ->
            when {
                raw == null -> GamificationDailyValue(null, DayCompleteness.MISSING)
                day in partialDays || day == today -> GamificationDailyValue(raw, DayCompleteness.PARTIAL)
                else -> GamificationDailyValue(raw, DayCompleteness.COMPLETE)
            }
        }

    private fun activity(day: LocalDate, sport: Int, hour: Int, record: String) = ActivityRecord(
        "band", record, sport,
        day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(),
        1_800.0, distanceMeters = 5_000.0,
    )

    private fun stepSeries(days: Int, value: Double, end: LocalDate = today): Map<LocalDate, Double?> =
        (0 until days).associate { offset -> end.minusDays(offset.toLong()) to value }

    @Test fun defaultStateAcceptEvaluateFreezeCancelPersist() {
        val controller = controller()
        val initial = (controller.loadState() as GamificationOutcome.Success).value
        assertTrue(initial.instances.isEmpty())
        assertFalse(initial.preferences.histories.isEmpty())

        // Unsupported template is rejected without mutation.
        val unsupported = controller.acceptRule(ChallengeCatalog.byNumber(51)!!.rule)
        assertTrue(unsupported is GamificationOutcome.Error)
        assertTrue(store.load() is GamificationStore.Load.Loaded)

        val rule = ChallengeCatalog.byNumber(91)!!.rule
        val first = controller.acceptRule(rule)
        assertTrue(first is GamificationOutcome.Success)
        val instance = (first as GamificationOutcome.Success).value.single()
        assertEquals(rule, instance.snapshot.rule)
        assertEquals(CalendarWindow(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 1)), instance.snapshot.window)

        // No data -> in progress, no success, no medal.
        var dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        var running = dashboard.activeChallenges().single()
        val emptyEvaluation = running.evaluation!!
        assertEquals(ChallengeStatus.IN_PROGRESS, emptyEvaluation.status)
        assertEquals(MedalTier.NONE, emptyEvaluation.medal)
        assertTrue(port.requests.single().from <= today.minusYears(6))
        assertTrue(port.requests.single().to >= today)

        // Synthetic data satisfying the AND-combination reaches bronze.
        port.data = source(activities = listOf(
            activity(today.minusDays(3), SportIds.RUNNING, 8, "r1"),
            activity(today.minusDays(1), SportIds.RUNNING, 8, "r2"),
            activity(today.minusDays(4), SportIds.HIKING, 9, "h1"),
            activity(today.minusDays(2), SportIds.HIKING, 9, "h2"),
            activity(today, SportIds.HIKING, 9, "h3"),
        ))
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        running = dashboard.activeChallenges().single()
        val reached = running.evaluation!!
        assertEquals(ChallengeStatus.REACHED, reached.status)
        assertEquals(MedalTier.BRONZE, reached.medal)
        assertEquals(2, reached.goals.first { it.goalId == "runs" }.current.toInt())
        assertEquals(3, reached.goals.first { it.goalId == "hikes" }.current.toInt())

        // Accepting the same rule again creates a separate instance with a unique id; cancellations are retained.
        val second = controller.acceptRule(rule) as GamificationOutcome.Success
        assertTrue(second.value.single().snapshot.instanceId != instance.snapshot.instanceId)
        val cancelled = controller.cancelInstance(instance.snapshot.instanceId) as GamificationOutcome.Success
        assertEquals(2, cancelled.value.instances.size)
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        assertEquals(1, dashboard.activeChallenges().size)
        assertEquals(1, dashboard.cancelledChallenges().size)
        assertNull(dashboard.cancelledChallenges().single().evaluation)

        // Fresh controller instance reads the same persisted state and frozen snapshot.
        val reloaded = (controller().loadState() as GamificationOutcome.Success).value
        assertEquals(2, reloaded.instances.size)
        assertEquals(rule, reloaded.instances.first { it.snapshot.instanceId == instance.snapshot.instanceId }.snapshot.rule)
    }

    @Test fun streak370DaysAcceptanceAndUnknownDayHandling() {
        port.data = source(steps = stepSeries(370, 12_000.0))
        val controller = controller()
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        var dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        var steps = dashboard.primaryStreak!!
        assertEquals(StreakMetric.STEPS, steps.metric)
        assertEquals(370, steps.evaluation.currentStreak)
        assertEquals(370, steps.evaluation.longestStreak)
        assertEquals(370, steps.evaluation.totalSuccessfulDays)
        assertEquals(DayState.REACHED, steps.evaluation.todayState)
        assertTrue(steps.evaluation.milestones.first { it.days == 365 }.achieved)
        assertEquals(500, steps.evaluation.nextMilestone)
        assertFalse(steps.evaluation.needsSync)

        // Missing day breaks verified continuity; the running day itself only opens, never invents success.
        port.data = source(steps = stepSeries(370, 12_000.0) - today.minusDays(10))
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        steps = dashboard.primaryStreak!!
        assertEquals(10, steps.evaluation.currentStreak)
        assertEquals(today.minusDays(10), steps.evaluation.blockedByUnknownDate)
        assertTrue(steps.evaluation.needsSync)
        assertTrue(steps.evaluation.provisional)
        assertEquals(359, steps.evaluation.longestStreak)
        assertEquals(DayState.UNKNOWN, steps.evaluation.days.first { it.day == today.minusDays(10) }.state)

        // Extra devices / duplicates are resolved by the domain (identical complete value counts once).
        port.data = source(steps = stepSeries(3, 12_000.0) - today + (today to 11_999.0))
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        steps = dashboard.primaryStreak!!
        assertEquals(2, steps.evaluation.currentStreak) // today under goal does not break yesterday
        assertEquals(DayState.OPEN, steps.evaluation.todayState)
    }

    @Test fun dynamicGoalCapFixedIndependenceGoalHistoryPauseAndOtherMetrics() {
        val controller = controller()
        port.data = source(
            steps = mapOf(today.minusDays(1) to 10_500.0, today to 10_500.0),
            effectiveGoals = mapOf(today.minusDays(1) to 20_000, today to 20_000),
            kcal = mapOf(today.minusDays(1) to 520.0, today to 500.0),
            minutes = mapOf(today.minusDays(1) to 35.0, today to 30.0),
        )
        val dynamicState = (controller.updatePreferences { old ->
            old.copy(histories = old.histories + (StreakMetric.STEPS to StreakGoalHistory.of(
                StreakGoalSettings.stepsDynamic(10_000), today.minusDays(100)
            )))
        } as GamificationOutcome.Success).value
        assertNotNull(dynamicState)
        var dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        var steps = dashboard.primaryStreak!!
        assertEquals(10_000.0, steps.evaluation.todayGoal!!, 0.0)
        assertEquals(2, steps.evaluation.currentStreak)

        // Fixed streak goal is independent from the dynamic effective goal.
        controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(100))
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        steps = dashboard.primaryStreak!!
        assertEquals(12_000.0, steps.evaluation.todayGoal!!, 0.0)
        assertEquals(0, steps.evaluation.currentStreak)
        assertTrue(steps.evaluation.milestones.none { it.achieved })

        // Goal change applies forward only (tomorrow) and does not rewrite history.
        val changed = (controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(9_000), effectiveFrom = today.plusDays(1)) as GamificationOutcome.Success).value
        val history = changed.preferences.historyFor(StreakMetric.STEPS)
        assertEquals(12_000.0, (history.resolve(today)!!.stepRule as StepGoalRule.Fixed).steps.toDouble(), 0.0)
        assertEquals(9_000.0, (history.resolve(today.plusDays(1))!!.stepRule as StepGoalRule.Fixed).steps.toDouble(), 0.0)
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        assertEquals(12_000.0, dashboard.primaryStreak!!.evaluation.todayGoal!!, 0.0)
        // A forward goal change for today makes today's 10,500 steps count under 10,000 without touching prior days.
        controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(10_000), effectiveFrom = today)
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        assertEquals(10_000.0, dashboard.primaryStreak!!.evaluation.todayGoal!!, 0.0)
        assertEquals(1, dashboard.primaryStreak!!.evaluation.currentStreak)

        // Voluntary recovery pause is neutral, not success, and marked explicitly.
        controller.setPaused(today, true)
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        steps = dashboard.primaryStreak!!
        assertEquals(DayState.PAUSED, steps.evaluation.todayState)
        assertEquals(1, steps.evaluation.totalPausedDays)
        assertEquals(0, steps.evaluation.currentStreak)
        controller.setPaused(today, false)
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        assertEquals(DayState.REACHED, dashboard.primaryStreak!!.evaluation.todayState)

        // Active calories and active minutes are independent metrics with their own histories.
        controller.configureStreakGoal(StreakMetric.ACTIVE_CALORIES_KCAL, true, StreakGoalSettings.activeCalories(450.0), effectiveFrom = today.minusDays(1))
        controller.configureStreakGoal(StreakMetric.ACTIVE_MINUTES, true, StreakGoalSettings.activeMinutes(30.0), effectiveFrom = today.minusDays(1))
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        val kcal = dashboard.streaks.first { it.metric == StreakMetric.ACTIVE_CALORIES_KCAL }
        val minutes = dashboard.streaks.first { it.metric == StreakMetric.ACTIVE_MINUTES }
        assertEquals(2, kcal.evaluation.currentStreak)
        assertEquals(450.0, kcal.evaluation.todayGoal!!, 0.0)
        assertEquals(2, minutes.evaluation.currentStreak)
        assertEquals(30.0, minutes.evaluation.todayGoal!!, 0.0)

        // Energy-level streak stays honest when no reliable historical source exists.
        controller.configureStreakGoal(StreakMetric.ENERGY_LEVEL, true, StreakGoalSettings.energyLevel(), effectiveFrom = today)
        dashboard = (controller.loadDashboard() as GamificationOutcome.Success).value
        val energy = dashboard.streaks.first { it.metric == StreakMetric.ENERGY_LEVEL }
        assertEquals(0, energy.evaluation.currentStreak)
        assertEquals(DayState.UNKNOWN, energy.evaluation.todayState)
    }

    @Test fun suggestionsCustomRulesCorruptionBackupChunksAndReset() {
        val controller = controller()
        port.data = source()
        val first = (controller.requestSuggestions() as GamificationOutcome.Success).value
        assertEquals(2, first.size) // insufficient history -> conservative EASY/NORMAL only
        assertTrue(first.all { !it.historySufficient && it.rule.difficulty != Difficulty.CHALLENGING })
        val nonce = (controller.loadState() as GamificationOutcome.Success).value.suggestionNonce
        assertEquals(1L, nonce)
        val second = (controller.requestSuggestions() as GamificationOutcome.Success).value
        assertTrue(first.map { it.rule.ruleId }.toSet().intersect(second.map { it.rule.ruleId }.toSet()).isEmpty())

        val rule = first.first().rule
        assertTrue(controller.saveCustomRule(rule) is GamificationOutcome.Success)
        assertTrue(controller.saveCustomRule(rule) is GamificationOutcome.Success) // idempotent
        assertTrue(controller.saveCustomRule(rule.copy(title = "Anderer Titel")) is GamificationOutcome.Error)
        assertEquals(1, (controller.loadState() as GamificationOutcome.Success).value.customRules.size)
        assertTrue(controller.removeCustomRule(rule.ruleId) is GamificationOutcome.Success)
        assertTrue((controller.loadState() as GamificationOutcome.Success).value.customRules.isEmpty())

        // Big state forces chunk splitting; backup export/restore roundtrips the exact state.
        val bigDescription = "Beschreibung ".repeat(2_000) // > 15,000 chars
        val bigRule = ChallengeRule(
            ruleId = "custom-big",
            category = "Eigene",
            title = "Große Vorlage",
            description = bigDescription,
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))),
        )
        val bigState = GamificationState(customRules = listOf(bigRule), suggestionNonce = 7L)
        assertTrue(store.save(bigState))
        val prefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
        val chunkKeys = prefs.all.keys.filter { it.startsWith(GamificationStore.KEY_PREFIX) }.sorted()
        assertTrue("expected multiple chunks, got $chunkKeys", chunkKeys.size >= 2)
        assertEquals(GamificationStore.key(0), chunkKeys.first())
        assertEquals(bigState, (store.load() as GamificationStore.Load.Loaded).state)

        val lines = ArrayList<String>()
        de.pulselibre.AppSettingsBackup.export(context, lines::add)
        assertTrue(lines.any { it.contains("\"store\":\"gamification\"") })
        assertTrue(lines.all { it.length < 16_384 })
        store.clear()
        assertTrue(store.load() is GamificationStore.Load.Empty)
        de.pulselibre.AppSettingsBackup.restore(context, de.pulselibre.AppSettingsBackup.validateAll(lines.asSequence()))
        assertEquals(bigState, (controller.loadState() as GamificationOutcome.Success).value)

        // Restore from a backup without the store resets to defaults (AppSettingsBackup semantics).
        de.pulselibre.AppSettingsBackup.restore(context, emptyList())
        assertTrue(store.load() is GamificationStore.Load.Empty)

        // Corrupt stored block is reported as error, never silently reset or shown as zero.
        prefs.edit().putString(GamificationStore.key(0), "{broken").commit()
        assertTrue(controller.loadState() is GamificationOutcome.Error)
        assertTrue(controller.loadDashboard() is GamificationOutcome.Error)
        val reset = controller.resetAll() as GamificationOutcome.Success
        val resetLoaded = store.load() as GamificationStore.Load.Loaded
        assertEquals(reset.value, resetLoaded.state)
        assertEquals(today, resetLoaded.state.preferences.historyFor(StreakMetric.STEPS).entries
            .single { it.origin == GoalHistoryOrigin.INSTALLATION_DEFAULT }.effectiveFrom)

        // Disabled gamification still loads state without inventing progress (goal explicitly recorded for both days).
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(1),
        ) is GamificationOutcome.Success)
        controller.updatePreferences { it.copy(gamificationEnabled = false, showOnHome = false) }
        port.data = source(steps = stepSeries(2, 12_000.0))
        val hidden = (controller.loadDashboard() as GamificationOutcome.Success).value
        assertFalse(hidden.state.preferences.gamificationEnabled)
        assertFalse(hidden.state.preferences.showOnHome)
        assertEquals(2, hidden.primaryStreak?.evaluation?.currentStreak)
    }

    @Test fun readFailureIsReportedAsErrorNotAsZeroProgress() {
        port.failure = IllegalStateException("synthetic read failure")
        val outcome = controller().loadDashboard()
        assertTrue(outcome is GamificationOutcome.Error)
        assertTrue((outcome as GamificationOutcome.Error).message.contains("synthetic", ignoreCase = true) ||
            outcome.message.contains("gelesen"))
    }


    // G8.1 regression: 12.000/11.999 boundary, completeness and missing goal info.
    @Test fun g81BoundaryCompletenessAndMissingGoalInformation() {
        val controller = controller()
        // G8.8-D: a fresh installation default applies only from its anchor; record this test goal explicitly.
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(2),
        ) is GamificationOutcome.Success)
        // Today is partial by construction; yesterday is explicitly complete.
        port.data = source(stepGoals = mapOf(
            today.minusDays(1) to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
            today to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
        ), dailySteps = mapOf(
            today.minusDays(1) to GamificationDailyValue(11_999.0, DayCompleteness.COMPLETE),
            today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL),
        ))
        var eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(DayState.NOT_REACHED, eval.days.first { it.day == today.minusDays(1) }.state)
        assertEquals(DayCompleteness.COMPLETE, eval.days.first { it.day == today.minusDays(1) }.completeness)
        assertEquals(DayState.REACHED, eval.todayState)
        assertEquals(DayCompleteness.PARTIAL, eval.days.last { d -> d.day == today }.completeness)
        assertEquals(1, eval.currentStreak)

        // Past partial day below goal and missing day are unknown, never failure and never success.
        port.data = source(stepGoals = mapOf(
            today.minusDays(2) to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
            today.minusDays(1) to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
            today to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
        ), dailySteps = mapOf(
            today.minusDays(2) to GamificationDailyValue(11_999.0, DayCompleteness.PARTIAL),
            today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL),
        ))
        eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        val partialDay = eval.days.first { it.day == today.minusDays(2) }
        assertEquals(DayState.UNKNOWN, partialDay.state)
        assertEquals(DayCompleteness.PARTIAL, partialDay.completeness)
        assertEquals("unvollständige Tagesdaten", partialDay.detail)
        val missingDay = eval.days.first { it.day == today.minusDays(1) }
        assertEquals(DayState.UNKNOWN, missingDay.state)
        assertEquals(DayCompleteness.MISSING, missingDay.completeness)
        assertEquals("fehlende Tagesdaten", missingDay.detail)
        assertEquals(1, eval.currentStreak)
        assertEquals(today.minusDays(1), eval.blockedByUnknownDate)
        assertTrue(eval.needsSync)

        // Missing goal information is unknown even with a numeric step value (dynamic rule without device/profile goal).
        controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsDynamic(12_000), effectiveFrom = today.minusDays(2))
        port.data = source(dailySteps = mapOf(
            today.minusDays(1) to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE),
            today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL),
        ))
        eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(DayState.UNKNOWN, eval.days.first { it.day == today.minusDays(1) }.state)
        assertEquals("kein belastbares Tagesziel", eval.days.first { it.day == today.minusDays(1) }.detail)
        assertEquals(0, eval.currentStreak)
    }

    @Test fun g81HistoricalStepGoalsCapAndFixedStreakGoalAreDistinct() {
        val controller = controller()
        port.data = source(
            stepGoals = mapOf(
                today.minusDays(2) to DailyStepGoalInfo(deviceDynamicSteps = 20_000),
                today.minusDays(1) to DailyStepGoalInfo(deviceDynamicSteps = 20_000),
                today to DailyStepGoalInfo(deviceDynamicSteps = 20_000),
            ),
            dailySteps = mapOf(
                today.minusDays(2) to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE),
                today.minusDays(1) to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE),
                today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL),
            ),
        )
        // Dynamic effective mode with cap 12,000 caps the device's 20,000 goal.
        controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsDynamic(12_000), effectiveFrom = today.minusDays(2))
        var eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(12_000.0, eval.todayGoal!!, 0.0)
        assertEquals(3, eval.currentStreak)

        // Lower cap makes 12,000 steps insufficient (11,999/12,000 boundary).
        controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsDynamic(10_000), effectiveFrom = today.minusDays(2))
        eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(10_000.0, eval.todayGoal!!, 0.0)

        // Fixed streak goal is independent of the dynamic cap and profile/device goals.
        controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(2))
        eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(12_000.0, eval.todayGoal!!, 0.0)
        assertEquals(3, eval.currentStreak)

        // Historical own profile goal wins over device goal for the days where it applied, not retroactively.
        port.data = source(
            stepGoals = mapOf(
                today.minusDays(2) to DailyStepGoalInfo(deviceDynamicSteps = 15_000),
                today.minusDays(1) to DailyStepGoalInfo(deviceDynamicSteps = 15_000, profileOwnSteps = 12_000),
                today to DailyStepGoalInfo(deviceDynamicSteps = 15_000, profileOwnSteps = 13_000),
            ),
            dailySteps = mapOf(
                today.minusDays(2) to GamificationDailyValue(15_000.0, DayCompleteness.COMPLETE),
                today.minusDays(1) to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE),
                today to GamificationDailyValue(12_500.0, DayCompleteness.PARTIAL),
            ),
        )
        controller.configureStreakGoal(StreakMetric.STEPS, true, StreakGoalSettings.stepsDynamic(10_000), effectiveFrom = today.minusDays(2))
        eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        val day2 = eval.days.first { it.day == today.minusDays(2) }
        val day1 = eval.days.first { it.day == today.minusDays(1) }
        assertEquals(10_000.0, day2.goal!!, 0.0) // device 15k capped to 10k, no retroactive profile goal
        assertEquals(DayState.REACHED, day2.state)
        assertEquals(12_000.0, day1.goal!!, 0.0) // own profile goal wins, not capped
        assertEquals(DayState.REACHED, day1.state)
        assertEquals(13_000.0, eval.todayGoal!!, 0.0)
        assertEquals(DayState.OPEN, eval.todayState)
    }

    @Test fun g81SyncGapLateDataAndDeviceSwitchCorrection() {
        val controller = controller()
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(2),
        ) is GamificationOutcome.Success)
        val base = source(stepGoals = mapOf(
            today.minusDays(2) to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
            today.minusDays(1) to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
            today to DailyStepGoalInfo(deviceDynamicSteps = 12_000),
        ), dailySteps = mapOf(
            today.minusDays(2) to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE),
            today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL),
        ))
        port.data = base
        var eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(1, eval.currentStreak)
        assertEquals(today.minusDays(1), eval.blockedByUnknownDate)
        assertTrue(eval.needsSync)

        // Late arriving complete data for the gap corrects streak exactly once.
        port.data = base.copy(dailySteps = base.dailySteps + (today.minusDays(1) to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE)))
        eval = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(3, eval.currentStreak)
        assertEquals(3, eval.longestStreak)
        assertNull(eval.blockedByUnknownDate)
        assertFalse(eval.needsSync)
    }


    @Test fun g83FrozenChallengeZoneSurvivesTravelWhileStreakUsesCurrentZone() {
        val berlin = ZoneId.of("Europe/Berlin")
        val newYork = ZoneId.of("America/New_York")
        val day = LocalDate.of(2026, 12, 25)
        val fixedNow = day.atTime(12, 0).atZone(berlin).toInstant().toEpochMilli()
        var currentZone = berlin
        val frozenController = GamificationController(
            store = store,
            readPort = port,
            zoneProvider = { currentZone },
            nowProvider = { fixedNow },
        )
        val rule = ChallengeRule(
            ruleId = "frozen-zone-day-steps",
            category = "Test",
            title = "10.000 Schritte am Tag",
            description = "test",
            period = PeriodSpec.day(),
            goals = listOf(GoalSpec("steps", GoalKind.STEPS, 10_000.0)),
        )
        assertTrue(frozenController.acceptRule(rule) is GamificationOutcome.Success)
        port.dataByZone = mapOf(
            berlin to source(
                dailySteps = mapOf(day to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL)),
                stepGoals = mapOf(day to DailyStepGoalInfo(deviceDynamicSteps = 12_000)),
            ),
            newYork to source(
                dailySteps = mapOf(day to GamificationDailyValue(5_000.0, DayCompleteness.PARTIAL)),
                stepGoals = mapOf(day to DailyStepGoalInfo(deviceDynamicSteps = 12_000)),
            ),
        )
        // Travel to New York: the accepted Berlin snapshot must stay on its frozen Berlin day and data.
        currentZone = newYork
        val dashboard = (frozenController.loadDashboard() as GamificationOutcome.Success).value
        val challenge = dashboard.activeChallenges().single().evaluation!!
        assertEquals(ChallengeStatus.REACHED, challenge.status)
        assertEquals(12_000.0, challenge.goals.single().current, 0.0)
        assertTrue(challenge.goals.single().satisfied)
        // The streak is a current-zone feature and uses the New York request/day series (5.000 of 12.000).
        val streak = dashboard.primaryStreak!!.evaluation
        assertEquals(5_000.0, streak.days.first { it.day == day }.value!!, 0.0)
        assertEquals(DayState.OPEN, streak.todayState)
        assertTrue(port.requests.any { it.zone == berlin && it.today == day })
        assertTrue(port.requests.any { it.zone == newYork && it.today == day })
    }
}
