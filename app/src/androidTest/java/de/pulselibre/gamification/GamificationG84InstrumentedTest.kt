package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.AppSettingsBackup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** G8.4 regression: full-history records, explicit retroactive goals, migration/backup and lost-update safety. */
@RunWith(AndroidJUnit4::class)
class GamificationG84InstrumentedTest {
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

    private fun controller() = GamificationController(
        store = store, readPort = port, zoneProvider = { zone }, nowProvider = { nowMs }
    )

    private fun stepsData(values: Map<LocalDate, Double>): GamificationSourceData = GamificationSourceData(
        dailySteps = values.mapValues { (day, value) ->
            GamificationDailyValue(
                value,
                if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE,
            )
        },
    )

    @Test
    fun multiYear2000DayRecordAndBadgesSurviveProcessRestartAndDataCorrection() {
        val end = LocalDate.of(2015, 6, 30) // far outside the previous six-year query window
        val start = end.minusDays(1999)
        val values = (0 until 2000).associate { offset ->
            start.plusDays(offset.toLong()) to 12_000.0
        }
        port.data = stepsData(values)
        val first = controller()
        first.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = start.minusDays(10)
        )
        var evaluation = (first.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(0, evaluation.currentStreak) // regular end long ago
        assertEquals(2000, evaluation.longestStreak)
        assertTrue(evaluation.milestones.first { it.days == 2000 }.achieved)
        assertEquals(end, evaluation.milestones.first { it.days == 2000 }.firstAchievedOn)
        assertTrue(port.requests.any { !it.from.isAfter(start) })
        assertTrue(port.requests.all { it.from == LocalDate.of(1970, 1, 1) })

        // Simulated process restart / device transfer: a fresh controller reads the persisted history and old record.
        val restarted = controller()
        evaluation = (restarted.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(2000, evaluation.longestStreak)
        assertTrue(evaluation.milestones.first { it.days == 2000 }.achieved)

        // Provably wrong historical data (one day below goal) corrects the badge; full history is still read.
        port.data = stepsData(values + (start.plusDays(1000) to 1_000.0))
        evaluation = (restarted.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(1000, evaluation.longestStreak)
        assertTrue(evaluation.milestones.first { it.days == 1000 }.achieved)
        assertFalse(evaluation.milestones.first { it.days == 2000 }.achieved)
    }

    @Test
    fun explicitRetroactiveFixedGoalPersistsIsMarkedAndNeverRewritesGoalHistory() {
        val values = (0 until 10).associate { offset -> today.minusDays(offset.toLong()) to 10_000.0 }
        port.data = stepsData(values)
        val controller = controller()
        controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(15_000), effectiveFrom = today.minusDays(100)
        )
        val historyBefore = (controller.loadState() as GamificationOutcome.Success).value.preferences.historyFor(StreakMetric.STEPS)
        var evaluation = (controller.loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(0, evaluation.currentStreak)
        assertFalse(evaluation.retroactive)
        assertTrue(evaluation.days.filter { it.goal != null }.all { it.goalSource == StreakGoalSource.HISTORICAL_ACTUAL })

        val invalid = controller.setRetroactiveFixedGoal(StreakMetric.STEPS, 50.0)
        assertTrue(invalid is GamificationOutcome.Error)
        assertTrue((controller.loadState() as GamificationOutcome.Success).value.preferences.retroactiveFixedGoals.isEmpty())

        val saved = controller.setRetroactiveFixedGoal(StreakMetric.STEPS, 10_000.0)
        assertTrue(saved is GamificationOutcome.Success)
        val after = (saved as GamificationOutcome.Success).value
        assertEquals(historyBefore, after.preferences.historyFor(StreakMetric.STEPS))
        assertEquals(mapOf(StreakMetric.STEPS to 10_000.0), after.preferences.retroactiveFixedGoals)

        // Fresh controller (process restart) still computes the explicit retroactive what-if, marked as such.
        evaluation = (controller().loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertTrue(evaluation.retroactive)
        assertEquals(10_000.0, evaluation.retroactiveFixedGoal!!, 0.0)
        assertEquals(10_000.0, evaluation.todayGoal!!, 0.0)
        assertEquals(10, evaluation.currentStreak)
        assertTrue(evaluation.days.filter { it.goal != null }.all { it.goalSource == StreakGoalSource.RETROACTIVE_FIXED })
        assertTrue(evaluation.milestones.all { it.retroactive })
        assertFalse(evaluation.milestones.first { it.days == 7 }.firstAchievedOn == null)
        assertEquals(
            historyBefore,
            (controller().loadState() as GamificationOutcome.Success).value.preferences.historyFor(StreakMetric.STEPS),
        )

        // Clearing the explicit selection restores the real historical evaluation without touching history.
        assertTrue(controller.setRetroactiveFixedGoal(StreakMetric.STEPS, null) is GamificationOutcome.Success)
        evaluation = (controller().loadDashboard() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertFalse(evaluation.retroactive)
        assertNull(evaluation.retroactiveFixedGoal)
        assertEquals(0, evaluation.currentStreak)
        assertTrue(evaluation.days.filter { it.goal != null }.all { it.goalSource == StreakGoalSource.HISTORICAL_ACTUAL })
        assertEquals(
            historyBefore,
            (controller().loadState() as GamificationOutcome.Success).value.preferences.historyFor(StreakMetric.STEPS),
        )
    }

    @Test
    fun legacyV2ChunksAndOldBackupMigrateToV3WithoutLosingGoalsOrAchievements() {
        val rule = ChallengeRule(
            ruleId = "custom-legacy-rule",
            category = "Eigene",
            title = "Legacy-Vorlage",
            description = "Migrationstest",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))),
        )
        val legacyHistory = StreakGoalHistory(listOf(
            GoalHistoryEntry(LocalDate.of(2015, 1, 1), StreakGoalSettings.stepsFixed(12_000)),
            GoalHistoryEntry(LocalDate.of(2025, 1, 1), StreakGoalSettings.stepsFixed(10_000)),
        ))
        val legacyState = GamificationState(
            preferences = StreakPreferences(
                enabledMetrics = setOf(StreakMetric.STEPS),
                histories = mapOf(StreakMetric.STEPS to legacyHistory),
                pauseDates = setOf(today.minusDays(2)),
            ),
            customRules = listOf(rule),
            suggestionNonce = 11L,
        )
        // Encode a true schema-v2 state (no retroactiveFixedGoals field) and store it under the old chunk prefix.
        val legacyJson = GamificationStateCodec.encode(legacyState)
            .replaceFirst("\"schemaVersion\":3", "\"schemaVersion\":2")
            .replace(",\"retroactiveFixedGoals\":{}", "")
        assertFalse(legacyJson.contains("retroactiveFixedGoals"))
        val chunks = GamificationStateChunks.split(legacyJson, chunkSize = 250)
        assertTrue(chunks.size > 1)
        val prefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
        val legacyEdit = prefs.edit().clear()
        chunks.forEachIndexed { index, chunk ->
            legacyEdit.putString("state_v1_" + index.toString().padStart(3, '0'), chunk)
        }
        assertTrue(legacyEdit.commit())

        // Old backup export includes state_v1 chunks (backup allowlist must remain backwards compatible).
        val legacyBackup = ArrayList<String>()
        AppSettingsBackup.export(context, legacyBackup::add)
        assertTrue(legacyBackup.any { it.contains("state_v1_000") })

        val loaded = store.load() as GamificationStore.Load.Loaded
        assertEquals(GamificationState.SCHEMA_VERSION, loaded.state.schemaVersion)
        assertEquals(legacyHistory, loaded.state.preferences.historyFor(StreakMetric.STEPS))
        assertEquals(setOf(today.minusDays(2)), loaded.state.preferences.pauseDates)
        assertTrue(loaded.state.preferences.retroactiveFixedGoals.isEmpty())
        assertEquals(listOf(rule), loaded.state.customRules)
        assertEquals(11L, loaded.state.suggestionNonce)
        val keysAfterMigration = prefs.all.keys
        assertTrue(keysAfterMigration.any { it.startsWith(GamificationStore.KEY_PREFIX) })
        assertTrue(keysAfterMigration.none { it.startsWith("state_v1_") })

        // The migrated goal history still produces the previously earned achievement after restart/backup restore.
        val start = today.minusDays(399)
        port.data = stepsData((0..399).associate { offset -> start.plusDays(offset.toLong()) to 12_000.0 })
        val dashboard = (controller().loadDashboard() as GamificationOutcome.Success).value
        val evaluation = dashboard.primaryStreak!!.evaluation
        assertTrue(evaluation.milestones.first { it.days == 365 }.achieved)
        assertTrue(evaluation.milestones.first { it.days == 365 }.firstAchievedOn != null)

        val migratedBackup = ArrayList<String>()
        AppSettingsBackup.export(context, migratedBackup::add)
        assertTrue(migratedBackup.any { it.contains("state_v3_000") })
        store.clear()
        AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(migratedBackup.asSequence()))
        assertEquals(loaded.state, (store.load() as GamificationStore.Load.Loaded).state)

        // Restoring an old backup with legacy chunks migrates again on load, preserving goals and achievements.
        store.clear()
        AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(legacyBackup.asSequence()))
        val restoredLegacy = (store.load() as GamificationStore.Load.Loaded).state
        assertEquals(legacyHistory, restoredLegacy.preferences.historyFor(StreakMetric.STEPS))
        assertEquals(listOf(rule), restoredLegacy.customRules)
        val restoredDashboard = (controller().loadDashboard() as GamificationOutcome.Success).value
        assertTrue(restoredDashboard.primaryStreak!!.evaluation.milestones.first { it.days == 365 }.achieved)
    }

    @Test
    fun missingChunkIsReportedAsCorruptNeverAsEmptyOrDefault() {
        val prefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
        val state = GamificationState(suggestionNonce = 4L)
        val chunks = GamificationStateChunks.split(GamificationStateCodec.encode(state), chunkSize = 100)
        assertTrue(chunks.size > 2)
        val edit = prefs.edit().clear()
        edit.putString(GamificationStore.key(0), chunks[0])
        // Deliberately skip chunk 1.
        edit.putString(GamificationStore.key(2), chunks[2])
        assertTrue(edit.commit())
        val loaded = store.load()
        assertTrue(loaded is GamificationStore.Load.Corrupt)
        assertTrue(controller().loadState() is GamificationOutcome.Error)
    }

    @Test
    fun concurrentControllersSerializeReadModifyWriteWithoutLostUpdates() {
        val controllers = (0 until 12).map { controller() }
        val rule = ChallengeCatalog.byNumber(91)!!.rule
        val pauseDays = (0 until 5).map { today.minusDays((it + 1).toLong()) }
        val workers = controllers.size + 4 + pauseDays.size
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val futures = ArrayList<java.util.concurrent.Future<*>>()
        try {
            controllers.forEachIndexed { index, c ->
                futures += executor.submit {
                    start.await()
                    val custom = ChallengeRule(
                        ruleId = "custom-concurrent-$index",
                        category = "Eigene",
                        title = "Parallel $index",
                        description = "Lost-Update-Test",
                        period = PeriodSpec.month(),
                        goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))),
                    )
                    val outcome = c.saveCustomRule(custom)
                    if (outcome !is GamificationOutcome.Success) throw AssertionError("saveCustomRule failed: $outcome")
                }
            }
            repeat(4) {
                futures += executor.submit {
                    start.await()
                    val outcome = controller().acceptRule(rule)
                    if (outcome !is GamificationOutcome.Success) throw AssertionError("acceptRule failed: $outcome")
                }
            }
            pauseDays.forEach { day ->
                futures += executor.submit {
                    start.await()
                    val outcome = controller().setPaused(day, true)
                    if (outcome !is GamificationOutcome.Success) throw AssertionError("setPaused failed: $outcome")
                }
            }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
        val finalState = (controller().loadState() as GamificationOutcome.Success).value
        assertEquals((0 until 12).map { "custom-concurrent-$it" }.toSet(), finalState.customRules.map { it.ruleId }.toSet())
        assertEquals(4, finalState.instances.size)
        assertEquals(4, finalState.instances.map { it.snapshot.instanceId }.toSet().size)
        assertEquals(pauseDays.toSet(), finalState.preferences.pauseDates)
        assertTrue(workers == 21) // 12 templates + 4 accepts + 5 pauses were all submitted concurrently
    }
}
