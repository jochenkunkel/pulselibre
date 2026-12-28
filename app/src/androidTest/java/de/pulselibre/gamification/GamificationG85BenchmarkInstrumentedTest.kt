package de.pulselibre.gamification

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.CirqaDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * G8.5 synthetic measurements: filled local SQLite data (10 years daily readings, goal, resting pulse and activities),
 * real product read ports, controller, streak domain and home widget refresh. Instrumentation-only so the exact same
 * fixture can be measured before and after optimization on the API-35 emulator; no hardware/energy/UI-frame claim.
 */
@RunWith(AndroidJUnit4::class)
class GamificationG85BenchmarkInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var context: GamificationTestContext
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 25)
    private val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    private val days = 3650 // ten years

    @Before fun setUp() {
        context = GamificationTestContext(base)
        seedFilledDatabase(context)
        val ruleWeek = ChallengeCatalog.byNumber(2)!!.rule
        val ruleRun = ChallengeCatalog.byNumber(16)!!.rule
        val accepted = listOf(ruleWeek, ruleRun).map { rule ->
            val result = ChallengeSnapshots.accept(rule, today, zone, nowMs, rule.ruleId)
            (result as AcceptanceResult.Accepted).snapshot
        }
        val instances = accepted.map { ChallengeInstance(it, ChallengeInstanceState.ACTIVE, nowMs) }
        assertTrue(GamificationStore(context).save(GamificationState(
            preferences = StreakPreferences(
                enabledMetrics = setOf(StreakMetric.STEPS),
                histories = mapOf(StreakMetric.STEPS to StreakGoalHistory.of(
                    StreakGoalSettings.stepsFixed(12_000), today.minusDays((days - 1).toLong()),
                )),
            ),
            instances = instances,
        )))
    }

    @After fun tearDown() { context.clear() }

    private fun seedFilledDatabase(target: GamificationTestContext) {
        val start = today.minusDays((days - 1).toLong())
        CirqaDatabase(target).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                val insertEvent = db.compileStatement(
                    """INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                       VALUES(?, ?, ?, 'reading', ?, ?)"""
                )
                var eventIndex = 0
                for (offset in 0 until days) {
                    val day = start.plusDays(offset.toLong())
                    val instant = day.atTime(12, 0).atZone(zone).toInstant()
                    val at = instant.toString()
                    val dashboardTime = CirqaDatabase.timeKey(instant)
                    fun event(service: Int, payload: String) {
                        insertEvent.clearBindings()
                        insertEvent.bindString(1, "g85-event-${eventIndex++}")
                        insertEvent.bindString(2, at)
                        if (service == 7) insertEvent.bindString(3, dashboardTime) else insertEvent.bindNull(3)
                        insertEvent.bindLong(4, service.toLong())
                        insertEvent.bindString(5, payload)
                        insertEvent.executeInsert()
                    }
                    event(7, """{"schema":1,"type":"reading","received_at_utc":"$at","service":7,"steps":${12_000 + offset % 7}}""")
                    event(7, """{"schema":1,"type":"reading","received_at_utc":"$at","service":7,"goal":12000}""")
                    event(6, """{"schema":1,"type":"reading","received_at_utc":"$at","service":6,"resting_bpm":${55 + offset % 5}}""")
                }
                val insertObservation = db.compileStatement(
                    """INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                       VALUES('g85-band', ?, ?, ?, ?, ?, ?)"""
                )
                for (index in 0 until 365) {
                    val day = start.plusDays((index * 10).toLong())
                    val atMs = day.atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
                    val metrics = listOf(
                        "activity_duration" to (1_800.0 + index % 5),
                        "activity_moving_time" to 1_500.0,
                        "activity_distance" to 5_000.0,
                        "activity_sport" to 1.0,
                        "activity_avg_heart_rate" to 140.0,
                    )
                    for ((metric, value) in metrics) {
                        insertObservation.clearBindings()
                        insertObservation.bindString(1, metric)
                        insertObservation.bindLong(2, atMs)
                        insertObservation.bindDouble(3, value)
                        insertObservation.bindString(4, if (metric == "activity_duration" || metric == "activity_moving_time") "s" else if (metric == "activity_distance") "m" else if (metric == "activity_sport") "code" else "bpm")
                        insertObservation.bindString(5, "g85-session-$index-$metric")
                        insertObservation.bindLong(6, atMs)
                        insertObservation.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun controller() = GamificationController(
        store = GamificationStore(context),
        readPort = de.pulselibre.gamification.DatabaseGamificationReadPort(context),
        zoneProvider = { zone },
        nowProvider = { nowMs },
    )

    private fun median(samplesNs: List<Long>): Double =
        samplesNs.sorted()[samplesNs.size / 2] / 1_000_000.0

    @Test fun measureFilledDatasetBeforeAfterMetrics() {
        val port = DatabaseGamificationReadPort(context)
        // Raw port with the full-history window used by the old UI path (1970..today).
        repeat(1) { port.read(LocalDate.of(1970, 1, 1), today, zone, today, today) }
        val raw = ArrayList<Long>()
        repeat(3) {
            val started = System.nanoTime()
            val data = port.read(LocalDate.of(1970, 1, 1), today, zone, today, today)
            raw += System.nanoTime() - started
            assertEquals(days, data.dailySteps.size)
            assertTrue(data.activities.isNotEmpty())
        }
        Log.i(TAG, "metric=readport_full_1970_today days=$days events=${days * 3} activities=365 samples=3 medianMs=${"%.2f".format(Locale.ROOT, median(raw))}")

        val controller = controller()
        repeat(1) { controller.loadDashboard() }
        val dash = ArrayList<Long>()
        repeat(3) {
            val started = System.nanoTime()
            val outcome = controller.loadDashboard()
            dash += System.nanoTime() - started
            val value = (outcome as GamificationOutcome.Success).value
            assertEquals(days, value.primaryStreak!!.evaluation.currentStreak)
            assertEquals(2, value.activeChallenges().size)
        }
        Log.i(TAG, "metric=controller_loadDashboard_full days=$days activeChallenges=2 samples=3 medianMs=${"%.2f".format(Locale.ROOT, median(dash))}")

        val scopedPort = DatabaseGamificationReadPort(context)
        val homeSpec = GamificationReadSpec(
            from = LocalDate.of(1970, 1, 1), to = today, zone = zone, today = today, deviceToday = today,
            includeActivities = false, includeSteps = true, includeStepGoals = false,
            includeActiveCalories = false, includeActiveMinutes = false,
        )
        repeat(1) { scopedPort.readFor(homeSpec) }
        val scopedRead = ArrayList<Long>()
        repeat(5) {
            val started = System.nanoTime()
            val data = scopedPort.readFor(homeSpec)
            scopedRead += System.nanoTime() - started
            assertEquals(days, data.dailySteps.size)
            assertTrue(data.activities.isEmpty())
        }
        Log.i(TAG, "metric=readport_home_steps_only days=$days samples=5 medianMs=${"%.2f".format(Locale.ROOT, median(scopedRead))}")

        for ((name, loader) in listOf<Pair<String, () -> GamificationOutcome<GamificationDashboard>>>(
            "controller_loadHomeStreak_scoped" to { controller.loadHomeStreak() },
            "controller_loadStreaks_scoped" to { controller.loadStreaks() },
            "controller_loadChallenges_scoped" to { controller.loadChallenges() },
        )) {
            assertTrue(loader() is GamificationOutcome.Success)
            val times = ArrayList<Long>()
            repeat(5) {
                val started = System.nanoTime()
                val outcome = loader()
                times += System.nanoTime() - started
                assertTrue(outcome is GamificationOutcome.Success)
            }
            Log.i(TAG, "metric=$name days=$days activeChallenges=2 samples=5 medianMs=${"%.2f".format(Locale.ROOT, median(times))}")
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val viewRef = java.util.concurrent.atomic.AtomicReference<StreakSummaryView>()
        var buildNs = 0L
        var refreshStarted = 0L
        instrumentation.runOnMainSync {
            val begin = System.nanoTime()
            val view = StreakSummaryView(context, controller)
            buildNs = System.nanoTime() - begin
            viewRef.set(view)
            refreshStarted = System.nanoTime()
            view.refresh()
        }
        var rendered = false
        val expectedNumber = GamificationFormatting.integer(context, days.toLong())
        val deadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < deadline && !rendered) {
            instrumentation.runOnMainSync {
                val text = viewRef.get().findViewWithTag<android.widget.TextView>("streak_summary_number")?.text?.toString()
                rendered = text == expectedNumber
            }
            if (!rendered) Thread.sleep(10)
        }
        val refreshMs = (System.nanoTime() - refreshStarted) / 1_000_000.0
        assertTrue("home streak widget must render $days days, timeout", rendered)
        Log.i(TAG, "metric=home_widget_construct_ms=${"%.2f".format(Locale.ROOT, buildNs / 1_000_000.0)} refreshToRenderMs=${"%.2f".format(Locale.ROOT, refreshMs)} days=$days")
    }

    private companion object {
        const val TAG = "GamificationG85Bench"
    }
}
