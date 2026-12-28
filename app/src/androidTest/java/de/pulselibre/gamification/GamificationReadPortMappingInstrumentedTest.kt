package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.CirqaDatabase
import de.pulselibre.CirqaLocalLog
import de.pulselibre.MonitoringDailyTotals
import de.pulselibre.SpO2DisplaySettings
import de.pulselibre.StepGoalSettings
import de.pulselibre.TrendCardReadPort
import de.pulselibre.TrendCardReadRequest
import de.pulselibre.TrendCardReadResult
import de.pulselibre.activities.ActivitiesReadPort
import de.pulselibre.activities.ActivitiesReadSnapshot
import de.pulselibre.activities.ActivityHiddenStore
import de.pulselibre.activities.ActivityTypeStore
import de.pulselibre.activities.BandSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class GamificationReadPortMappingInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 25)

    @Before fun setUp() { context = GamificationTestContext(base) }
    @After fun tearDown() { context.clear() }

    private fun ms(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    private fun activitiesPort(sessions: List<BandSession>): Pair<ActivitiesReadPort, () -> Boolean> {
        var excludedAll = false
        val port = ActivitiesReadPort { excluded ->
            excludedAll = sessions.all(excluded)
            ActivitiesReadSnapshot(sessions, emptyMap())
        }
        return port to { excludedAll }
    }

    private fun port(
        activitiesPort: ActivitiesReadPort,
        trendPort: TrendCardReadPort,
    ) = DatabaseGamificationReadPort(context, activitiesPort = activitiesPort, trendPort = trendPort)

    @Test fun mapsActivitiesTrendCompletenessAndGoalSources() {
        val normalStart = ms(today, 10)
        val manualStart = ms(today, 11)
        val hiddenStart = ms(today, 12)
        val shortStart = ms(today, 13)
        val outsideStart = ms(today.plusDays(2), 10)
        val sessions = listOf(
            BandSession(normalStart, 1800.0, sport = 1, distanceMeters = 5_000.0, calories = 300.0),
            BandSession(manualStart, 1200.0, sport = 1, distanceMeters = 2_000.0, calories = 100.0),
            BandSession(hiddenStart, 1800.0, sport = 2, distanceMeters = 10_000.0, calories = 600.0),
            BandSession(shortStart, 30.0, sport = 1, distanceMeters = 100.0, calories = 5.0),
            BandSession(outsideStart, 1800.0, sport = 1, distanceMeters = 5_000.0, calories = 300.0),
        )
        ActivityTypeStore.set(context, "band:$manualStart", SportIds.HIKING)
        ActivityHiddenStore.hide(context, "band:$hiddenStart")
        val (activities, excludedAll) = activitiesPort(sessions)
        var capturedRequest: TrendCardReadRequest? = null
        val trendPort = TrendCardReadPort { request ->
            capturedRequest = request
            TrendCardReadResult(
                restingPulseRows = emptyList(),
                stepsRows = listOf(Instant.ofEpochMilli(ms(today.minusDays(1), 10)) to 11_000.0),
                stepsWithTodayRows = listOf(
                    Instant.ofEpochMilli(ms(today.minusDays(1), 10)) to 11_000.0,
                    Instant.ofEpochMilli(ms(today, 10)) to 8_000.0,
                    Instant.ofEpochMilli(ms(today, 11)) to 9_000.0,
                ),
                stressRows = emptyList(),
                activeCalories = listOf(
                    MonitoringDailyTotals.Sample(ms(today.minusDays(1), 0), 0, 0.0),
                    MonitoringDailyTotals.Sample(ms(today.minusDays(1), 12), 0, 300.0),
                    MonitoringDailyTotals.Sample(ms(today, 0), 0, 300.0),
                    MonitoringDailyTotals.Sample(ms(today, 12), 0, 300.0),
                ),
                moderateMinutes = listOf(ms(today.minusDays(1), 12) to 10.0, ms(today, 12) to 10.0),
                vigorousMinutes = listOf(ms(today.minusDays(1), 12) to 5.0, ms(today, 12) to 5.0),
                stepGoals = listOf(
                    Instant.ofEpochMilli(ms(today.minusDays(2), 9)) to 10_000.0,
                    Instant.ofEpochMilli(ms(today.minusDays(1), 9)) to 12_000.0,
                    Instant.ofEpochMilli(ms(today, 8)) to 8_000.0,
                    Instant.ofEpochMilli(ms(today, 9)) to 10_000.0,
                ),
            )
        }
        val data = port(activities, trendPort).read(today.minusDays(2), today, zone, today, today)
        assertTrue("profile queries must be skipped via excluded=true", excludedAll())
        val request = capturedRequest!!
        assertEquals(today.minusDays(2).atStartOfDay(zone).toInstant().toEpochMilli(), request.historyStart.toEpochMilli())
        assertEquals(today.atStartOfDay(zone).toInstant().toEpochMilli(), request.completeDaysEnd.toEpochMilli())
        assertEquals(today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), request.stepsWithTodayEnd.toEpochMilli())

        val ids = data.activities.associate { it.sourceRecordId to it.sportId }
        assertEquals(setOf("band:$normalStart", "band:$manualStart"), ids.keys)
        assertEquals(SportIds.RUNNING, ids["band:$normalStart"])
        assertEquals(SportIds.HIKING, ids["band:$manualStart"])

        assertEquals(11_000.0, data.dailySteps[today.minusDays(1)]!!.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, data.dailySteps[today.minusDays(1)]!!.completeness)
        assertEquals(9_000.0, data.dailySteps[today]!!.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, data.dailySteps[today]!!.completeness)
        assertTrue("day without readings stays missing", today.minusDays(2) !in data.dailySteps)

        assertEquals(300.0, data.dailyActiveCalories[today]!!.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, data.dailyActiveCalories[today]!!.completeness)
        // Yesterday's own start record plus today's 00:00 closing record certify yesterday as COMPLETE.
        assertEquals(300.0, data.dailyActiveCalories[today.minusDays(1)]!!.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, data.dailyActiveCalories[today.minusDays(1)]!!.completeness)
        assertEquals(15.0, data.dailyActiveMinutes[today]!!.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, data.dailyActiveMinutes[today]!!.completeness)
        assertEquals(DayCompleteness.PARTIAL, data.dailyActiveMinutes[today.minusDays(1)]!!.completeness)

        // Device goals are kept per day; the own profile goal is not retroactively applied.
        assertEquals(10_000, data.dailyStepGoals[today.minusDays(2)]!!.deviceDynamicSteps)
        assertEquals(12_000, data.dailyStepGoals[today.minusDays(1)]!!.deviceDynamicSteps)
        assertEquals(10_000, data.dailyStepGoals[today]!!.deviceDynamicSteps)
        assertNull(data.dailyStepGoals[today.minusDays(1)]!!.profileOwnSteps)
    }

    @Test fun classifiesCompletePartialMissingAndConflictingStepDays() {
        val (activities, _) = activitiesPort(emptyList())
        val trendPort = TrendCardReadPort {
            TrendCardReadResult(
                restingPulseRows = emptyList(),
                // Complete-day window for past days; day -2 has conflicting readings at the same instant.
                stepsRows = listOf(
                    Instant.ofEpochMilli(ms(today.minusDays(3), 10)) to 11_000.0,
                    Instant.ofEpochMilli(ms(today.minusDays(2), 10)) to 8_000.0,
                    Instant.ofEpochMilli(ms(today.minusDays(2), 10)) to 9_000.0,
                ),
                stepsWithTodayRows = listOf(
                    Instant.ofEpochMilli(ms(today.minusDays(3), 10)) to 11_000.0,
                    Instant.ofEpochMilli(ms(today.minusDays(2), 10)) to 8_000.0,
                    Instant.ofEpochMilli(ms(today.minusDays(2), 10)) to 9_000.0,
                    // Past day only observed in the running window (no complete-window evidence) -> partial.
                    Instant.ofEpochMilli(ms(today.minusDays(1), 12)) to 5_000.0,
                    Instant.ofEpochMilli(ms(today, 10)) to 6_000.0,
                ),
                stressRows = emptyList(),
                activeCalories = emptyList(),
                moderateMinutes = emptyList(),
                vigorousMinutes = emptyList(),
                stepDayClosures = listOf(Instant.ofEpochMilli(ms(today.minusDays(3), 23))),
            )
        }
        val data = port(activities, trendPort).read(today.minusDays(4), today, zone, today, today)
        assertEquals(11_000.0, data.dailySteps[today.minusDays(3)]!!.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, data.dailySteps[today.minusDays(3)]!!.completeness)
        assertNull(data.dailySteps[today.minusDays(2)]!!.value)
        assertEquals(DayCompleteness.UNKNOWN, data.dailySteps[today.minusDays(2)]!!.completeness)
        assertEquals(5_000.0, data.dailySteps[today.minusDays(1)]!!.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, data.dailySteps[today.minusDays(1)]!!.completeness)
        assertEquals(6_000.0, data.dailySteps[today]!!.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, data.dailySteps[today]!!.completeness)
        assertTrue("day with no readings is missing", today.minusDays(4) !in data.dailySteps)
    }

    @Test fun historicalProfileGoalChangesAreForwardOnlyAndNeverRetroactive() {
        val (activities, _) = activitiesPort(emptyList())
        val trendPort = TrendCardReadPort {
            TrendCardReadResult(
                restingPulseRows = emptyList(),
                stepsRows = emptyList(),
                stepsWithTodayRows = emptyList(),
                stressRows = emptyList(),
                activeCalories = emptyList(),
                moderateMinutes = emptyList(),
                vigorousMinutes = emptyList(),
                stepGoals = listOf(
                    Instant.ofEpochMilli(ms(today.minusDays(2), 9)) to 14_000.0,
                    Instant.ofEpochMilli(ms(today.minusDays(1), 9)) to 14_000.0,
                    Instant.ofEpochMilli(ms(today, 9)) to 20_000.0,
                ),
            )
        }
        // Legacy profile value without history must migrate only from today, never onto yesterday.
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit()
            .putString("step_goal", "15000").commit()
        var data = port(activities, trendPort).read(today.minusDays(2), today, zone, today, today)
        assertNull("today's profile goal must not be applied retroactively", data.dailyStepGoals[today.minusDays(1)]!!.profileOwnSteps)
        assertEquals(14_000, data.dailyStepGoals[today.minusDays(1)]!!.deviceDynamicSteps)
        assertEquals(15_000, data.dailyStepGoals[today]!!.profileOwnSteps)
        assertEquals(20_000, data.dailyStepGoals[today]!!.deviceDynamicSteps)

        // Recorded historical change: 12,000 from day -2, then 15,000 today; earlier value stays preserved.
        StepGoalSettings.recordProfileGoal(context, "12000", today.minusDays(2), today)
        StepGoalSettings.recordProfileGoal(context, "12000", today.minusDays(1), today)
        StepGoalSettings.recordProfileGoal(context, "15000", today, today)
        data = port(activities, trendPort).read(today.minusDays(2), today, zone, today, today)
        assertEquals(12_000, data.dailyStepGoals[today.minusDays(2)]!!.profileOwnSteps)
        assertEquals(12_000, data.dailyStepGoals[today.minusDays(1)]!!.profileOwnSteps)
        assertEquals(15_000, data.dailyStepGoals[today]!!.profileOwnSteps)

        // Explicit clear applies from that date forward; earlier days keep their historical own goal.
        StepGoalSettings.recordProfileGoal(context, "", today.minusDays(1), today)
        data = port(activities, trendPort).read(today.minusDays(2), today, zone, today, today)
        assertEquals(12_000, data.dailyStepGoals[today.minusDays(2)]!!.profileOwnSteps)
        assertNull(data.dailyStepGoals[today.minusDays(1)]!!.profileOwnSteps)
        assertEquals(14_000, data.dailyStepGoals[today.minusDays(1)]!!.deviceDynamicSteps)
        assertEquals(15_000, data.dailyStepGoals[today]!!.profileOwnSteps)
        assertEquals(StepGoalSettings.DEFAULT_DYNAMIC_CAP, StepGoalSettings.dynamicCap(context))
    }

    @Test fun mapsMovingDurationSourceIdentityAndNeverUsesSessionTotalCaloriesAsActive() {
        val start = ms(today, 10)
        val sessions = listOf(
            BandSession(
                start, 1_800.0, sport = 1, distanceMeters = 5_000.0, calories = 300.0,
                timerSeconds = 1_500.0, movingSeconds = 1_200.0,
                sourceDeviceId = "device-a", sourceRecordId = "sha-a:18",
            ),
            BandSession(
                start, 2_400.0, sport = 1, distanceMeters = 6_000.0, calories = 450.0,
                movingSeconds = 2_000.0,
                sourceDeviceId = "device-b", sourceRecordId = "sha-b:18",
            ),
            BandSession(
                start.plus(1_000L), 1_800.0, sport = 2, calories = 250.0,
                sourceDeviceId = "device-c", sourceRecordId = "sha-c:18",
            ),
        )
        val (activitiesPort, _) = activitiesPort(sessions)
        val trendPort = TrendCardReadPort {
            TrendCardReadResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
        val data = port(activitiesPort, trendPort).read(today, today, zone, today, today)
        assertEquals(3, data.activities.size)
        val first = data.activities.first { it.sourceDeviceId == "device-a" }
        val second = data.activities.first { it.sourceDeviceId == "device-b" }
        val elapsedOnly = data.activities.first { it.sourceDeviceId == "device-c" }
        assertEquals("sha-a:18", first.sourceRecordId)
        assertEquals("sha-b:18", second.sourceRecordId)
        // Two activities with identical start and sport stay separate.
        assertEquals(start, first.startedAtMs)
        assertEquals(start, second.startedAtMs)
        assertEquals(1_200.0, first.durationSeconds!!, 0.0)
        assertEquals(1_800.0, first.elapsedSeconds!!, 0.0)
        assertEquals(2_000.0, second.durationSeconds!!, 0.0)
        assertEquals(2_400.0, second.elapsedSeconds!!, 0.0)
        // Missing FIT moving time stays null, never falls back to elapsed time.
        assertNull(elapsedOnly.durationSeconds)
        assertEquals(1_800.0, elapsedOnly.elapsedSeconds!!, 0.0)
        // Session total calories are not exposed as active calories anywhere in ActivityRecord;
        // active calorie challenges use the separate daily active_calories path.
        assertTrue(data.dailyActiveCalories.isEmpty())
    }

    @Test fun streakReadUsesRawSourcesWithoutRefreshingUnusedUnifiedProjection() {
        val day = LocalDate.now(zone)
        assertTrue(CirqaLocalLog(context).append("reading", mapOf(
            "service" to 7,
            "steps" to 1_234,
        )))

        val data = DatabaseGamificationReadPort(context).read(day, day, zone, day, day)

        assertEquals(1_234.0, data.dailySteps[day]!!.value!!, 0.0)
        CirqaDatabase(context).use { helper ->
            val projectionExists = helper.readableDatabase.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='unified_measurements'",
                null,
            ).use { it.moveToFirst() }
            assertFalse("streak source reads do not need the unused derived projection", projectionExists)
        }
    }
}
