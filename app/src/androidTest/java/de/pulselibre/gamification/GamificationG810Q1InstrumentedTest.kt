package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/** G8.10 Q1 durable installation-anchor and reset probes; all source data is synthetic. */
@RunWith(AndroidJUnit4::class)
class GamificationG810Q1InstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var port: FakeGamificationReadPort
    private val zone = ZoneId.of("UTC")
    private val installDay = LocalDate.of(2026, 12, 27)

    @Before
    fun setUp() {
        context = GamificationTestContext(base)
        port = FakeGamificationReadPort()
    }

    @After
    fun tearDown() {
        context.clear()
    }

    private fun controller(day: LocalDate, store: GamificationStore = GamificationStore(context)) =
        GamificationController(
            store = store,
            readPort = port,
            zoneProvider = { zone },
            nowProvider = { day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli() },
        )

    private fun installAnchor(state: GamificationState): LocalDate =
        state.preferences.historyFor(StreakMetric.STEPS).entries
            .single { it.origin == GoalHistoryOrigin.INSTALLATION_DEFAULT }
            .effectiveFrom

    @Test
    fun firstInitializationPersistsAcrossDaysAndControllerStoreRecreation() {
        val first = controller(installDay).loadState() as GamificationOutcome.Success
        assertEquals(installDay, installAnchor(first.value))
        assertTrue(GamificationStore(context).load() is GamificationStore.Load.Loaded)

        val nextDay = controller(installDay.plusDays(1), GamificationStore(context)).loadState()
            as GamificationOutcome.Success
        val eightDaysLater = controller(installDay.plusDays(8), GamificationStore(context)).loadState()
            as GamificationOutcome.Success

        assertEquals(installDay, installAnchor(nextDay.value))
        assertEquals(installDay, installAnchor(eightDaysLater.value))
    }

    @Test
    fun resetAtomicallyStartsANewDurableInstallationAnchor() {
        controller(installDay).loadState()
        val resetDay = installDay.plusDays(9)
        val reset = controller(resetDay).resetAll() as GamificationOutcome.Success

        assertEquals(resetDay, installAnchor(reset.value))
        assertEquals(reset.value, (GamificationStore(context).load() as GamificationStore.Load.Loaded).state)
        val afterRestart = controller(resetDay.plusDays(1), GamificationStore(context)).loadState()
            as GamificationOutcome.Success
        assertEquals(resetDay, installAnchor(afterRestart.value))
    }

    @Test
    fun legacySynthetic1970HistoryIsPreservedAndFutureGoalCanStart() {
        val oldEntry = GoalHistoryEntry(
            effectiveFrom = StreakPreferences.LEGACY_DEFAULT_EFFECTIVE,
            settings = StreakPreferences.defaultSettings(StreakMetric.STEPS),
            origin = GoalHistoryOrigin.LEGACY_DEFAULT_1970,
        )
        val legacy = GamificationState(
            preferences = StreakPreferences(
                enabledMetrics = setOf(StreakMetric.STEPS),
                histories = mapOf(StreakMetric.STEPS to StreakGoalHistory(listOf(oldEntry))),
            ),
        )
        assertTrue(GamificationStore(context).save(legacy))

        val futureDay = installDay.plusDays(20)
        val loaded = controller(futureDay).loadState() as GamificationOutcome.Success
        assertEquals(listOf(oldEntry), loaded.value.preferences.historyFor(StreakMetric.STEPS).entries)

        val configured = controller(futureDay).configureStreakGoal(
            StreakMetric.STEPS,
            enabled = true,
            settings = StreakGoalSettings.stepsFixed(12_000),
            effectiveFrom = futureDay,
        ) as GamificationOutcome.Success
        val entries = configured.value.preferences.historyFor(StreakMetric.STEPS).entries
        assertEquals(oldEntry, entries.first())
        assertEquals(futureDay, entries.last().effectiveFrom)
        assertEquals(GoalHistoryOrigin.RECORDED, entries.last().origin)
    }
}
