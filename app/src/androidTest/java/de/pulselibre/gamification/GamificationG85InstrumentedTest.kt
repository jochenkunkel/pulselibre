package de.pulselibre.gamification

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.CirqaDatabase
import de.pulselibre.TrendCardReadPort
import de.pulselibre.TrendCardReadRequest
import de.pulselibre.TrendCardReadResult
import de.pulselibre.activities.ActivitiesReadPort
import de.pulselibre.activities.ActivitiesReadSnapshot
import de.pulselibre.activities.BandSession
import de.pulselibre.activities.DatabaseActivitiesReadPort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** G8.5 regression: widget lifecycle/refresh, scoped bounded reads and SQLite range/flag boundaries. */
@RunWith(AndroidJUnit4::class)
class GamificationG85InstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var store: GamificationStore
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 25)
    private val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() {
        context = GamificationTestContext(base)
        store = GamificationStore(context)
    }

    @After fun tearDown() { context.clear() }

    private fun stepsData(days: Int): GamificationSourceData = GamificationSourceData(
        dailySteps = (0 until days).associate { offset ->
            val day = today.minusDays(offset.toLong())
            day to GamificationDailyValue(12_000.0, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
        },
        dailyStepGoals = (0 until days).associate { offset ->
            val day = today.minusDays(offset.toLong())
            day to DailyStepGoalInfo(deviceDynamicSteps = 12_000)
        },
    )

    private fun controller(port: GamificationReadPort) = GamificationController(store, port, { zone }, { nowMs })

    private fun waitForNumber(view: AtomicReference<StreakSummaryView>, expected: String, timeoutMs: Long = 10_000): Boolean {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var text = ""
            instrumentation.runOnMainSync {
                text = view.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString().orEmpty()
            }
            if (text == expected) return true
            Thread.sleep(20)
        }
        return false
    }

    @Test
    fun homeWidgetUpdatesAfterDetachReattachAndLateDataChange() {
        val port = FakeGamificationReadPort(data = stepsData(5))
        assertTrue(controller(port).configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val viewRef = AtomicReference<StreakSummaryView>()
        val containerRef = AtomicReference<FrameLayout>()
        val scenario = ActivityScenario.launch(StreakDetailActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val container = FrameLayout(activity)
                containerRef.set(container)
                activity.setContentView(container)
                val view = StreakSummaryView(activity, controller(port))
                viewRef.set(view)
                container.addView(view, FrameLayout.LayoutParams(-1, -2))
            }
            assertTrue("initial render must show 5 days", waitForNumber(viewRef, "5"))

            // Temporary detach shuts the executor down; reattach must create a fresh one and refresh again.
            scenario.onActivity { containerRef.get().removeView(viewRef.get()) }
            port.data = stepsData(7)
            scenario.onActivity { containerRef.get().addView(viewRef.get(), FrameLayout.LayoutParams(-1, -2)) }
            assertTrue("reattach must render late data (7 days)", waitForNumber(viewRef, "7"))

            // Late data change while attached is reflected by an explicit refresh as well.
            port.data = stepsData(9)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { viewRef.get().refresh() }
            assertTrue("refresh must render late data (9 days)", waitForNumber(viewRef, "9"))
        } finally {
            scenario.close()
        }
    }

    @Test
    fun refreshDuringInFlightLoadIsReplayedInsteadOfDropped() {
        val calls = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val port = object : GamificationReadPort {
            override fun read(
                from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate,
            ): GamificationSourceData = readForSimple()
            override fun readFor(spec: GamificationReadSpec): GamificationSourceData {
                val call = calls.incrementAndGet()
                if (call == 1) {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return stepsData(5)
                }
                return stepsData(7)
            }
            private fun readForSimple(): GamificationSourceData = stepsData(5)
        }
        assertTrue(controller(port).configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val viewRef = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = StreakSummaryView(base, controller(port))
            viewRef.set(view)
            view.refresh()
        }
        assertTrue("first load must start", started.await(5, TimeUnit.SECONDS))
        // Data changes while the first load is still running; this refresh must not be silently dropped.
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewRef.get().refresh() }
        release.countDown()
        assertTrue("replayed refresh must show newer 7 days", waitForNumber(viewRef, "7"))
        assertTrue(calls.get() >= 2)
    }

    @Test
    fun scopedLoadsUseBoundedSpecsAndSkipUnneededSources() {
        val allHistories = StreakMetric.entries.associateWith {
            StreakGoalHistory.of(StreakPreferences.defaultSettings(it), LocalDate.of(2026, 1, 1))
        }
        val prefs = StreakPreferences(
            enabledMetrics = setOf(StreakMetric.STEPS, StreakMetric.ACTIVE_CALORIES_KCAL, StreakMetric.ACTIVE_MINUTES),
            histories = allHistories,
        )
        val stepsRule = ChallengeCatalog.byNumber(2)!!.rule
        val kcalRule = ChallengeCatalog.byNumber(76)!!.rule
        val stepsSnapshot = (ChallengeSnapshots.accept(stepsRule, today, zone, nowMs, stepsRule.ruleId) as AcceptanceResult.Accepted).snapshot
        val kcalSnapshot = (ChallengeSnapshots.accept(kcalRule, today, ZoneId.of("Europe/Berlin"), nowMs, kcalRule.ruleId) as AcceptanceResult.Accepted).snapshot
        assertTrue(store.save(GamificationState(
            preferences = prefs,
            instances = listOf(
                ChallengeInstance(stepsSnapshot, ChallengeInstanceState.ACTIVE, nowMs),
                ChallengeInstance(kcalSnapshot, ChallengeInstanceState.ACTIVE, nowMs),
            ),
        )))

        val activities = (0 until 28).map { offset ->
            val day = today.minusDays(offset.toLong())
            ActivityRecord("band", "a$offset", SportIds.RUNNING, day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli(), 1_800.0, 5_000.0, 2_000.0)
        }
        val source = GamificationSourceData(
            activities = activities,
            dailySteps = stepsData(40).dailySteps,
            dailyActiveCalories = (0 until 40).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(600.0, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
            },
            dailyActiveMinutes = (0 until 40).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(35.0, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
            },
            dailyStepGoals = stepsData(40).dailyStepGoals,
        )
        val specs = ArrayList<GamificationReadSpec>()
        val port = object : GamificationReadPort {
            override fun read(
                from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate,
            ): GamificationSourceData = source
            override fun readFor(spec: GamificationReadSpec): GamificationSourceData {
                specs += spec
                return source
            }
        }
        val controller = controller(port)

        // Home card: only the primary metric (steps), no activities, no challenge/history work, full history kept.
        var outcome = controller.loadHomeStreak() as GamificationOutcome.Success
        assertEquals(listOf(StreakMetric.STEPS), outcome.value.streaks.map { it.metric })
        assertTrue(outcome.value.challenges.isEmpty())
        var spec = specs.single()
        assertEquals(LocalDate.of(1970, 1, 1), spec.from)
        assertEquals(today, spec.to)
        assertFalse(spec.includeActivities)
        assertTrue(spec.includeSteps)
        assertFalse("fixed step goal needs no historical goal readings", spec.includeStepGoals)
        assertFalse(spec.includeActiveCalories)
        assertFalse(spec.includeActiveMinutes)

        // Streak detail: all enabled streak metrics, still no activities or challenge evaluation.
        specs.clear()
        outcome = controller.loadStreaks() as GamificationOutcome.Success
        assertEquals(
            listOf(StreakMetric.STEPS, StreakMetric.ACTIVE_CALORIES_KCAL, StreakMetric.ACTIVE_MINUTES),
            outcome.value.streaks.map { it.metric },
        )
        spec = specs.single()
        assertFalse(spec.includeActivities)
        assertTrue(spec.includeSteps)
        assertFalse(spec.includeStepGoals)
        assertTrue(spec.includeActiveCalories && spec.includeActiveMinutes)
        assertEquals(LocalDate.of(1970, 1, 1), spec.from)

        // Dynamic step goals do need device/profile goal readings; only then is the goal query included.
        val dynamicState = (controller.loadState() as GamificationOutcome.Success).value
        assertTrue(store.save(dynamicState.copy(preferences = dynamicState.preferences.copy(
            histories = dynamicState.preferences.histories + (StreakMetric.STEPS to StreakGoalHistory.of(
                StreakGoalSettings.stepsDynamic(12_000), LocalDate.of(2026, 1, 1),
            )),
        ))))
        specs.clear()
        outcome = controller.loadHomeStreak() as GamificationOutcome.Success
        assertTrue(specs.single().includeStepGoals)
        assertTrue(store.save(dynamicState))

        // Challenges: bounded per-zone windows plus 28-day activity history; no streak history/goals/minutes.
        specs.clear()
        outcome = controller.loadChallenges() as GamificationOutcome.Success
        assertTrue(outcome.value.streaks.isEmpty())
        assertEquals(2, outcome.value.activeChallenges().size)
        assertEquals(2, specs.size)
        val utc = specs.first { it.zone == zone }
        val berlin = specs.first { it.zone == ZoneId.of("Europe/Berlin") }
        assertEquals(today.minusDays(27), utc.from)
        assertTrue(utc.from > LocalDate.of(1970, 1, 1))
        assertTrue(utc.to <= today.plusDays(7))
        assertTrue(utc.includeActivities && utc.includeSteps)
        assertTrue(!utc.includeActiveCalories && !utc.includeStepGoals && !utc.includeActiveMinutes)
        assertNotNull(utc.activitiesFrom)
        assertNotNull(utc.activitiesTo)
        assertTrue(berlin.from >= LocalDate.of(2026, 12, 1))
        assertTrue(berlin.to <= LocalDate.of(2026, 12, 31))
        assertTrue(berlin.includeActivities && berlin.includeActiveCalories)
        assertTrue(!berlin.includeSteps && !berlin.includeStepGoals && !berlin.includeActiveMinutes)
        assertEquals(LocalDate.of(2026, 12, 1), berlin.activitiesFrom)
        assertEquals(LocalDate.of(2026, 12, 31), berlin.activitiesTo)
        assertTrue(outcome.value.history.activeDaysLast28 > 0)
    }

    @Test
    fun gamificationReadPortSkipsTrendQueryForActivityOnlyAndBoundsActivityRange() {
        val requested = AtomicReference<Pair<Long, Long>>()
        val activitiesPort = object : ActivitiesReadPort {
            override fun read(excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot = ActivitiesReadSnapshot(emptyList(), emptyMap(), emptyMap())
            override fun readRange(startMs: Long, endMs: Long, excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot {
                requested.set(startMs to endMs)
                return ActivitiesReadSnapshot(emptyList(), emptyMap(), emptyMap())
            }
        }
        val trend = TrendCardReadPort { error("trend must not be queried for activity-only read") }
        val port = DatabaseGamificationReadPort(context, activitiesPort, trend)
        val spec = GamificationReadSpec(
            from = today.minusDays(10), to = today, zone = zone, today = today, deviceToday = today,
            includeActivities = true, includeSteps = false, includeStepGoals = false,
            includeActiveCalories = false, includeActiveMinutes = false,
            activitiesFrom = today.minusDays(2), activitiesTo = today,
        )
        val result = port.readFor(spec)
        assertTrue(result.activities.isEmpty())
        assertTrue(result.dailySteps.isEmpty())
        assertTrue(result.dailyStepGoals.isEmpty())
        val (start, end) = requested.get()
        assertEquals(today.minusDays(2).atStartOfDay(zone).toInstant().toEpochMilli(), start)
        assertEquals(today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), end)
    }

    @Test
    fun trendReadFlagsSkipUnrequestedMetricsAndDatabaseActivitiesHonorRange() {
        val raw = CirqaDatabase(context)
        raw.use { helper ->
            val db = helper.writableDatabase
            val at = today.atTime(10, 0).atZone(zone).toInstant().toString()
            assertTrue(helper.insertLine("""{"schema":1,"type":"reading","received_at_utc":"$at","service":7,"steps":12000}"""))
            assertTrue(helper.insertLine("""{"schema":1,"type":"reading","received_at_utc":"$at","service":7,"goal":12000}"""))
            assertTrue(helper.insertLine("""{"schema":1,"type":"reading","received_at_utc":"$at","service":6,"resting_bpm":55}"""))
            db.beginTransaction()
            try {
                for ((dayOffset, session) in listOf(-20L to "old", -1L to "recent")) {
                    val day = today.plusDays(dayOffset)
                    val ms = day.atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
                    val statement = db.compileStatement(
                        """INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                           VALUES('g85-band', ?, ?, ?, ?, ?, ?)"""
                    )
                    for ((metric, value) in listOf("activity_duration" to 1800.0, "activity_sport" to 1.0, "activity_distance" to 5000.0)) {
                        statement.clearBindings()
                        statement.bindString(1, metric)
                        statement.bindLong(2, ms)
                        statement.bindDouble(3, value)
                        statement.bindString(4, if (metric == "activity_distance") "m" else if (metric == "activity_sport") "code" else "s")
                        statement.bindString(5, "g85-$session-$metric")
                        statement.bindLong(6, ms)
                        statement.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        val request = TrendCardReadRequest(
            historyStart = today.minusDays(2).atStartOfDay(zone).toInstant(),
            completeDaysEnd = today.atStartOfDay(zone).toInstant(),
            stepsWithTodayEnd = today.plusDays(1).atStartOfDay(zone).toInstant(),
            bandWeekStartMs = today.minusDays(2).atStartOfDay(zone).toInstant().toEpochMilli(),
            bandWeekEndMs = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
            includeRestingPulse = false,
            includeStress = false,
            includeSteps = true,
            includeActiveCalories = false,
            includeActiveMinutes = false,
            includeStepGoals = false,
        )
        val trend = de.pulselibre.DatabaseTrendCardReadPort(context).read(request)
        assertTrue(trend.restingPulseRows.isEmpty())
        assertTrue(trend.stressRows.isEmpty())
        assertTrue(trend.stepGoals.isEmpty())
        assertTrue(trend.activeCalories.isEmpty())
        assertTrue(trend.moderateMinutes.isEmpty() && trend.vigorousMinutes.isEmpty())
        assertTrue(trend.stepsWithTodayRows.isNotEmpty())
        assertNull(trend.stepGoals.firstOrNull())

        val activities = DatabaseActivitiesReadPort(context, refreshProjection = {})
        val rangeFrom = today.minusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
        val rangeTo = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val ranged = activities.readRange(rangeFrom, rangeTo) { false }
        assertEquals(1, ranged.sessions.size)
        assertEquals(today.minusDays(1).atTime(18, 0).atZone(zone).toInstant().toEpochMilli(), ranged.sessions.single().startMs)
        assertEquals(2, activities.read { false }.sessions.size)
    }

    @Test
    fun suggestionsLoadOnlyActivitiesOutsideStoreLockAndKeepOlderInstancesBounded() {
        val specs = java.util.Collections.synchronizedList(ArrayList<GamificationReadSpec>())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = GamificationSourceData(
            activities = (0 until 28).map { offset ->
                val day = today.minusDays(offset.toLong())
                ActivityRecord("band", "s$offset", SportIds.RUNNING,
                    day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli(), 1_800.0, 5_000.0, 2_000.0)
            },
            dailySteps = mapOf(today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL)),
        )
        val port = object : GamificationReadPort {
            override fun read(
                from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate,
            ): GamificationSourceData = error("suggestions must use readFor with scoped spec")
            override fun readFor(spec: GamificationReadSpec): GamificationSourceData {
                specs += spec
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                return source
            }
        }
        val controller = controller(port)
        val outcome = AtomicReference<GamificationOutcome<List<SuggestedChallenge>>>()
        val worker = Thread { outcome.set(controller.requestSuggestions()) }
        worker.start()
        assertTrue("suggestion read must start", entered.await(5, TimeUnit.SECONDS))
        // The database read is blocked; unrelated state writes must complete without waiting for the long query.
        val writeStarted = System.nanoTime()
        val updateOutcome = controller.updatePreferences { it.copy(showOnHome = false) }
        val writeMs = (System.nanoTime() - writeStarted) / 1_000_000.0
        assertTrue("state write blocked on suggestion read: $writeMs ms", updateOutcome is GamificationOutcome.Success && writeMs < 1_500.0)
        release.countDown()
        worker.join(10_000)
        assertTrue(outcome.get() is GamificationOutcome.Success)
        val spec = specs.single()
        assertEquals(today.minusDays(27), spec.from)
        assertEquals(today, spec.to)
        assertTrue(spec.includeActivities)
        assertFalse(spec.includeSteps || spec.includeStepGoals || spec.includeActiveCalories || spec.includeActiveMinutes)
        assertEquals(nowMs, spec.nowEpochMs)
        assertEquals(zone, spec.deviceZone)

        // Many older challenge instances across historical windows still evaluate deterministically and bounded.
        val oldInstances = (0 until 240).map { index ->
            val template = ChallengeCatalog.byNumber(listOf(91, 92, 94, 95, 96, 98, 99, 100)[index % 8])!!.rule
            val anchor = today.minusDays(30L + index * 5L)
            val accepted = ChallengeSnapshots.accept(template, anchor, zone, nowMs, "${template.ruleId}-old-$index")
            val snapshot = (accepted as AcceptanceResult.Accepted).snapshot
            ChallengeInstance(
                snapshot.copy(rule = snapshot.rule.copy(ruleId = "${snapshot.rule.ruleId}-$index")),
                ChallengeInstanceState.ACTIVE,
                createdAtEpochMs = nowMs,
            )
        }
        val state = (controller.loadState() as GamificationOutcome.Success).value
        assertTrue(store.save(state.copy(
            instances = oldInstances,
            preferences = state.preferences.copy(showOnHome = true, histories = state.preferences.histories),
        )))
        val manyPort = object : GamificationReadPort {
            override fun read(
                from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate,
            ): GamificationSourceData = source
            override fun readFor(spec: GamificationReadSpec): GamificationSourceData = source
        }
        val measuring = controller(manyPort)
        repeat(1) { measuring.loadChallenges() }
        val started = System.nanoTime()
        val many = measuring.loadChallenges()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        val dashboard = (many as GamificationOutcome.Success).value
        assertEquals(240, dashboard.challenges.size)
        assertTrue("240 older instances must stay bounded, was $elapsedMs ms", elapsedMs < 10_000.0)
    }
}
