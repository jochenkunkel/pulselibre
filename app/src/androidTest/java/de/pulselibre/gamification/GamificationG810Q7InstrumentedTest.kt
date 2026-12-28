package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.CirqaDatabase
import de.pulselibre.DatabaseTrendCardReadPort
import de.pulselibre.activities.ActivitiesReadPort
import de.pulselibre.activities.ActivitiesReadSnapshot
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

/** Controller-level regression for the source-completeness contract; all readings are synthetic. */
@RunWith(AndroidJUnit4::class)
class GamificationG810Q7InstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var port: FakeGamificationReadPort
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 27)
    private val now = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        context = GamificationTestContext(base)
        port = FakeGamificationReadPort()
    }

    @After
    fun tearDown() {
        context.clear()
    }

    private fun controller() = GamificationController(
        store = GamificationStore(context),
        readPort = port,
        zoneProvider = { zone },
        nowProvider = { now },
    )

    private fun rule(id: String, kind: GoalKind, target: Double) = ChallengeRule(
        ruleId = id,
        category = "G8.10 completeness",
        title = "Synthetic daily target",
        description = "ReadPort-to-ChallengeData contract",
        period = PeriodSpec.day(),
        goals = listOf(GoalSpec("target", kind, target)),
    )

    private fun evaluation(controller: GamificationController, ruleId: String) =
        ((controller.loadDashboard() as GamificationOutcome.Success).value.activeChallenges()
            .single { it.instance.snapshot.rule.ruleId == ruleId }.evaluation!!)

    @Test
    fun controllerPreservesPartialLowerBoundAndCorrectsHistoricalOracle() {
        val controller = controller()
        assertTrue(controller.acceptRule(rule("q7-partial-success", GoalKind.STEPS, 10_000.0)) is GamificationOutcome.Success)
        port.data = GamificationSourceData(
            dailySteps = mapOf(today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL)),
        )

        val reached = evaluation(controller, "q7-partial-success")
        assertEquals(ChallengeStatus.REACHED, reached.status)
        assertTrue(reached.goals.single().satisfied)
        assertEquals(MedalTier.BRONZE, reached.medal)
        assertFalse(reached.hasUnknownData)
    }

    @Test
    fun partialBelowCompleteBelowAndUnknownDoNotShareSuccessSemantics() {
        val controller = controller()
        assertTrue(controller.acceptRule(rule("q7-partial-open", GoalKind.STEPS, 10_000.0)) is GamificationOutcome.Success)
        port.data = GamificationSourceData(
            dailySteps = mapOf(today to GamificationDailyValue(9_999.0, DayCompleteness.PARTIAL)),
        )
        val partial = evaluation(controller, "q7-partial-open")
        assertEquals(ChallengeStatus.IN_PROGRESS, partial.status)
        assertTrue(partial.goals.single().hasUnknownData)
        assertFalse(partial.goals.single().satisfied)
        assertEquals(MedalTier.NONE, partial.medal)

        val completeController = GamificationController(GamificationStore(context), port, { zone }, { now })
        assertTrue(completeController.acceptRule(rule("q7-complete-open", GoalKind.STEPS, 10_000.0)) is GamificationOutcome.Success)
        port.data = GamificationSourceData(
            dailySteps = mapOf(today to GamificationDailyValue(9_999.0, DayCompleteness.COMPLETE)),
        )
        val complete = evaluation(completeController, "q7-complete-open")
        assertFalse(complete.goals.single().satisfied)
        assertFalse(complete.goals.single().hasUnknownData)

        val unknownController = GamificationController(GamificationStore(context), port, { zone }, { now })
        assertTrue(unknownController.acceptRule(rule("q7-unknown", GoalKind.STEPS, 10_000.0)) is GamificationOutcome.Success)
        port.data = GamificationSourceData(
            dailySteps = mapOf(today to GamificationDailyValue(20_000.0, DayCompleteness.UNKNOWN)),
        )
        val unknown = evaluation(unknownController, "q7-unknown")
        assertFalse(unknown.goals.single().satisfied)
        assertTrue(unknown.goals.single().hasUnknownData)
        assertEquals(0.0, unknown.goals.single().current, 0.0)
        assertEquals(MedalTier.NONE, unknown.medal)
    }

    @Test
    fun controllerPreservesPartialActiveCaloriesAndMultiDayAggregates() {
        val controller = controller()
        val weekly = ChallengeRule(
            ruleId = "q7-week-kcal",
            category = "G8.10 completeness",
            title = "Weekly active kcal",
            description = "Synthetic daily-counter lower bound",
            period = PeriodSpec.custom(today.minusDays(1), today.plusDays(2)),
            goals = listOf(GoalSpec("kcal", GoalKind.ACTIVE_CALORIES_KCAL, 500.0)),
        )
        assertTrue(controller.acceptRule(weekly) is GamificationOutcome.Success)
        port.data = GamificationSourceData(
            dailyActiveCalories = mapOf(
                today.minusDays(1) to GamificationDailyValue(100.0, DayCompleteness.COMPLETE),
                today to GamificationDailyValue(450.0, DayCompleteness.PARTIAL),
            ),
        )
        val reached = evaluation(controller, "q7-week-kcal")
        assertEquals(ChallengeStatus.REACHED, reached.status)
        assertEquals(550.0, reached.goals.single().current, 0.0)
        assertEquals(MedalTier.BRONZE, reached.medal)
    }

    @Test
    fun realSqliteReadPortPartialStepsCanProveAChallengeLowerBound() {
        val measuredAt = today.minusDays(1).atTime(20, 0).atZone(zone).toInstant().toString()
        CirqaDatabase(context).use { db ->
            assertTrue(
                db.insertLine(
                    """{"schema":1,"type":"reading","received_at_utc":"$measuredAt","service":7,"steps":12000}""",
                ),
            )
        }
        val emptyActivities = ActivitiesReadPort { _ ->
            ActivitiesReadSnapshot(emptyList(), emptyMap(), emptyMap())
        }
        val realPort = DatabaseGamificationReadPort(
            context,
            activitiesPort = emptyActivities,
            trendPort = DatabaseTrendCardReadPort(context),
        )
        val sqliteController = GamificationController(
            store = GamificationStore(context),
            readPort = realPort,
            zoneProvider = { zone },
            nowProvider = { now },
        )
        val multiDay = ChallengeRule(
            ruleId = "q7-sqlite-partial-proof",
            category = "G8.10 completeness",
            title = "SQLite partial steps",
            description = "Synthetic SQLite-to-ReadPort-to-Controller path",
            period = PeriodSpec.custom(today.minusDays(1), today.plusDays(1)),
            goals = listOf(GoalSpec("steps", GoalKind.STEPS, 10_000.0)),
        )
        assertTrue(sqliteController.acceptRule(multiDay) is GamificationOutcome.Success)

        val result = ((sqliteController.loadDashboard() as GamificationOutcome.Success).value.activeChallenges()
            .single { it.instance.snapshot.rule.ruleId == multiDay.ruleId }.evaluation!!)
        assertEquals(ChallengeStatus.REACHED, result.status)
        assertEquals(12_000.0, result.goals.single().current, 0.0)
        assertEquals(MedalTier.BRONZE, result.medal)
    }

    private fun insertObservation(metric: String, atMs: Long, value: Double, sampleId: String) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.compileStatement(
                """INSERT OR REPLACE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES('g811f-band', ?, ?, ?, 'min', ?, ?)"""
            ).apply {
                bindString(1, metric)
                bindLong(2, atMs)
                bindDouble(3, value)
                bindString(4, sampleId)
                bindLong(5, atMs)
                executeInsert()
            }
        }
    }

    @Test
    fun realSqliteConflictingMidnightMinutesMakePreviousDayUnknown() {
        val yesterday = today.minusDays(1)
        val modAt = yesterday.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val vigAt = yesterday.atTime(11, 0).atZone(zone).toInstant().toEpochMilli()
        val close = today.atStartOfDay(zone).toInstant().toEpochMilli()
        insertObservation("moderate_activity_minutes", modAt, 30.0, "mod-day")
        insertObservation("vigorous_activity_minutes", vigAt, 20.0, "vig-day")
        insertObservation("moderate_activity_minutes", close, 0.0, "mod-close-a")
        insertObservation("moderate_activity_minutes", close, 45.0, "mod-close-b")
        insertObservation("vigorous_activity_minutes", close, 0.0, "vig-close")
        val emptyActivities = ActivitiesReadPort { _ ->
            ActivitiesReadSnapshot(emptyList(), emptyMap(), emptyMap())
        }
        val realPort = DatabaseGamificationReadPort(
            context,
            activitiesPort = emptyActivities,
            trendPort = DatabaseTrendCardReadPort(context),
        )
        val data = realPort.readFor(GamificationReadSpec(
            from = yesterday, to = today, zone = zone, today = today, deviceToday = today,
            includeActivities = false, includeSteps = false, includeStepGoals = false,
            includeActiveCalories = false, includeActiveMinutes = true, nowEpochMs = now,
        ))
        val day = data.dailyActiveMinutes.getValue(yesterday)
        assertNull(day.value)
        assertEquals(DayCompleteness.UNKNOWN, day.completeness)
    }
}
