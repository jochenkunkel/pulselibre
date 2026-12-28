package de.pulselibre

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.gamification.GamificationState
import de.pulselibre.gamification.GamificationTestContext
import de.pulselibre.gamification.GamificationStore
import de.pulselibre.gamification.ProfileStepGoalEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class StepGoalSettingsInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private val today = LocalDate.of(2026, 12, 25)

    @Before fun setUp() { context = GamificationTestContext(base) }
    @After fun tearDown() { context.clear() }

    @Test fun migrationAppliesCurrentProfileGoalOnlyFromTodayAndKeepsForwardHistory() {
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit()
            .putString("step_goal", "15000").commit()
        assertEquals(ProfileStepGoalEntry(today, 15_000), StepGoalSettings.history(context, today).entries.single())
        assertNull(StepGoalSettings.ownGoal(context, today.minusDays(1), today))
        assertEquals(15_000, StepGoalSettings.ownGoal(context, today, today))

        StepGoalSettings.recordProfileGoal(context, "12000", today.minusDays(2), today)
        StepGoalSettings.recordProfileGoal(context, "13.500", today.plusDays(1), today)
        assertEquals(12_000, StepGoalSettings.ownGoal(context, today.minusDays(2), today))
        assertEquals(15_000, StepGoalSettings.ownGoal(context, today, today))
        assertEquals(13_500, StepGoalSettings.ownGoal(context, today.plusDays(1), today))
        // Clear is forward-only.
        StepGoalSettings.recordProfileGoal(context, "", today.plusDays(2), today)
        assertNull(StepGoalSettings.ownGoal(context, today.plusDays(2), today))
        assertEquals(13_500, StepGoalSettings.ownGoal(context, today.plusDays(1), today))
        // Parsed/encoded history survives store roundtrip.
        assertEquals(StepGoalSettings.history(context, today), StepGoalSettings.history(context, today.plusDays(3)))
    }

    @Test fun corruptedHistoryNeverTriggersRetroactiveMigration() {
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit()
            .putString("step_goal", "15000").commit()
        context.getSharedPreferences(StepGoalSettings.STORE, Context.MODE_PRIVATE).edit()
            .putString(StepGoalSettings.KEY_HISTORY, "not-a-date=15000").commit()
        assertTrue(StepGoalSettings.history(context, today).entries.isEmpty())
        assertNull(StepGoalSettings.ownGoal(context, today, today))
    }

    @Test fun localizedProfileGoalMigrationParsesGroupedValueWithoutRewritingRawPreference() {
        val profile = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)
        assertTrue(profile.edit().putString("step_goal", "13.500").commit())

        assertEquals(
            listOf(ProfileStepGoalEntry(today, 13_500)),
            StepGoalSettings.history(context, today).entries,
        )
        assertEquals("13.500", profile.getString("step_goal", null))
    }

    @Test fun dynamicCapMigratesFromGamificationStateAndRoundTripsThroughBackup() {
        val store = GamificationStore(context)
        assertTrue(store.save(GamificationState(
            preferences = de.pulselibre.gamification.StreakPreferences(stepDynamicCap = 11_000)
        )))
        assertEquals(11_000, StepGoalSettings.dynamicCap(context))
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().putString("step_goal", "14000").commit()
        StepGoalSettings.history(context, today)
        StepGoalSettings.recordProfileGoal(context, "12500", today.minusDays(1), today)
        assertTrue(StepGoalSettings.saveDynamicCap(context, 12_000))
        assertFalse(StepGoalSettings.saveDynamicCap(context, 50))
        assertEquals(12_000, StepGoalSettings.dynamicCap(context))

        val lines = ArrayList<String>()
        AppSettingsBackup.export(context, lines::add)
        assertTrue(lines.any { it.contains("\"store\":\"step_goals\"") && it.contains("history_v1") })
        assertTrue(lines.any { it.contains("\"store\":\"step_goals\"") && it.contains("dynamic_cap") })
        StepGoalSettings.clear(context)
        assertTrue(StepGoalSettings.history(context, today).entries.isEmpty())
        AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(lines.asSequence()))
        assertEquals(12_000, StepGoalSettings.dynamicCap(context))
        assertEquals(12_500, StepGoalSettings.ownGoal(context, today.minusDays(1), today))
        assertEquals(14_000, StepGoalSettings.ownGoal(context, today, today))
        // Restore from an older backup without step_goals clears history and profile; the next migration starts
        // only from the (restored) current profile value at today, never retroactively.
        AppSettingsBackup.restore(context, emptyList())
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit()
            .putString("step_goal", "14000").commit()
        assertEquals(ProfileStepGoalEntry(today, 14_000), StepGoalSettings.history(context, today).entries.single())
        assertNull(StepGoalSettings.ownGoal(context, today.minusDays(1), today))
    }
}
