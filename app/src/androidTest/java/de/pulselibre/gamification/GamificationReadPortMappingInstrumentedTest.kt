package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.CirqaDatabase
import de.pulselibre.CirqaLocalLog
import de.pulselibre.MonitoringDailyTotals
import de.pulselibre.SpO2DisplaySettings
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

    @Test fun mapsExistingActivityAndTrendPortsWithoutProfilesOrDirectUiSql() {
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
        var excludedAll = false
        val activitiesPort = ActivitiesReadPort { excluded ->
            excludedAll = sessions.all(excluded)
            ActivitiesReadSnapshot(sessions, emptyMap())
        }
        var capturedRequest: TrendCardReadRequest? = null
        val dayStart = ms(today, 10)
        val trendPort = TrendCardReadPort { request ->
            capturedRequest = request
            TrendCardReadResult(
                restingPulseRows = emptyList(),
                stepsRows = emptyList(),
                stepsWithTodayRows = listOf(
                    Instant.ofEpochMilli(ms(today, 10)) to 8_000.0,
                    Instant.ofEpochMilli(ms(today, 11)) to 9_000.0,
                ),
                stressRows = emptyList(),
                activeCalories = listOf(MonitoringDailyTotals.Sample(ms(today, 12), 0, 300.0)),
                moderateMinutes = listOf(ms(today, 12) to 10.0),
                vigorousMinutes = listOf(ms(today, 12) to 5.0),
                stepGoals = listOf(
                    Instant.ofEpochMilli(ms(today, 8)) to 8_000.0,
                    Instant.ofEpochMilli(ms(today, 9)) to 10_000.0,
                    Instant.ofEpochMilli(ms(today.minusDays(1), 9)) to 12_000.0,
                ),
            )
        }
        val port = DatabaseGamificationReadPort(context, activitiesPort = activitiesPort, trendPort = trendPort)
        val data = port.read(today.minusDays(1), today, zone)
        assertTrue("profile queries must be skipped via excluded=true", excludedAll)
        val request = capturedRequest!!
        assertEquals(today.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), request.historyStart.toEpochMilli())
        assertEquals(today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), request.stepsWithTodayEnd.toEpochMilli())

        val ids = data.activities.associate { it.sourceRecordId to it.sportId }
        assertEquals(setOf("band:$normalStart", "band:$manualStart"), ids.keys)
        assertEquals(SportIds.RUNNING, ids["band:$normalStart"])
        assertEquals(SportIds.HIKING, ids["band:$manualStart"])
        assertEquals(9_000.0, data.dailySteps[today]!!, 0.0)
        assertEquals(300.0, data.dailyActiveCalories[today]!!, 0.0)
        assertEquals(15.0, data.dailyActiveMinutes[today]!!, 0.0)
        assertEquals(10_000, data.effectiveDailyStepGoals[today])
        assertEquals(12_000, data.effectiveDailyStepGoals[today.minusDays(1)])
        assertFalse(GamificationStore.portableStoreIncluded().not())
        // Effective own step goal takes precedence for every day in range.
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().putString("step_goal", "15.000").commit()
        val invalid = DatabaseGamificationReadPort(context, activitiesPort = activitiesPort, trendPort = trendPort).read(today.minusDays(1), today, zone)
        assertEquals(12_000, invalid.effectiveDailyStepGoals[today.minusDays(1)]) // invalid own goal ignored
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().putString("step_goal", "15000").commit()
        val own = DatabaseGamificationReadPort(context, activitiesPort = activitiesPort, trendPort = trendPort).read(today.minusDays(1), today, zone)
        assertEquals(15_000, own.effectiveDailyStepGoals[today])
        assertEquals(15_000, own.effectiveDailyStepGoals[today.minusDays(1)])
        assertTrue(dayStart > 0)
    }

    @Test fun streakReadUsesRawSourcesWithoutRefreshingUnusedUnifiedProjection() {
        val day = LocalDate.now(zone)
        assertTrue(CirqaLocalLog(context).append("reading", mapOf(
            "service" to 7,
            "steps" to 1_234,
        )))

        val data = DatabaseGamificationReadPort(context).read(day, day, zone)

        assertEquals(1_234.0, data.dailySteps[day]!!, 0.0)
        CirqaDatabase(context).use { helper ->
            val projectionExists = helper.readableDatabase.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='unified_measurements'",
                null,
            ).use { it.moveToFirst() }
            assertFalse("streak source reads do not need the unused derived projection", projectionExists)
        }
    }
}
