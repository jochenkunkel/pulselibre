package de.pulselibre

import android.content.Context
import de.pulselibre.gamification.EffectiveDailyStepGoal
import de.pulselibre.gamification.GamificationStore
import de.pulselibre.gamification.ProfileStepGoalEntry
import de.pulselibre.gamification.ProfileStepGoalHistory
import de.pulselibre.gamification.StepGoalPolicy
import java.time.LocalDate

/**
 * Durable app-side step goal policy shared by the normal dashboard/chart path and gamification:
 * - [history]: own profile step-goal changes with effective dates. Migration records the currently stored profile
 *   value only from the migration day forward; it is never projected onto earlier days.
 * - [dynamicCap]: upper bound for the device-provided dynamic daily goal (never alters hardware or device goal data).
 *
 * The store is portable (AppSettingsBackup) and contains no device/session state.
 */
internal object StepGoalSettings {
    const val STORE = "step_goals"
    const val KEY_HISTORY = "history_v1"
    const val KEY_CAP = "dynamic_cap"
    const val DEFAULT_DYNAMIC_CAP = 10_000
    const val MIN_STEPS = 100
    const val MAX_STEPS = 100_000

    private fun prefs(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    private fun profileRaw(context: Context): String? =
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).getString("step_goal", null)

    fun history(context: Context, today: LocalDate): ProfileStepGoalHistory {
        return GamificationStore.withGlobalLock {
            val preferences = prefs(context)
            if (preferences.contains(KEY_HISTORY)) {
                val stored = preferences.getString(KEY_HISTORY, "").orEmpty()
                return@withGlobalLock try {
                    ProfileStepGoalHistory.decode(stored)
                } catch (_: IllegalArgumentException) {
                    // A corrupt history never triggers a retroactive migration of the current profile value.
                    ProfileStepGoalHistory.EMPTY
                }
            }
            val current = localStepGoal(profileRaw(context))
            val migrated = if (current != null) {
                ProfileStepGoalHistory(listOf(ProfileStepGoalEntry(today, current)))
            } else ProfileStepGoalHistory.EMPTY
            check(preferences.edit().putString(KEY_HISTORY, migrated.encode()).commit()) {
                "Schrittziel-Historie konnte nicht initialisiert werden"
            }
            migrated
        }
    }

    /** Records a forward-only profile step-goal change (null/blank/invalid clears the own goal from that date). */
    fun recordProfileGoal(
        context: Context,
        raw: String?,
        effectiveFrom: LocalDate,
        today: LocalDate = LocalDate.now(),
    ): ProfileStepGoalHistory = GamificationStore.withGlobalLock {
        val base = history(context, today)
        val updated = base.withChange(effectiveFrom, localStepGoal(raw))
        check(prefs(context).edit().putString(KEY_HISTORY, updated.encode()).commit()) {
            "Schrittziel-Historie konnte nicht gespeichert werden"
        }
        updated
    }

    fun ownGoal(context: Context, day: LocalDate, today: LocalDate): Int? = history(context, today).resolve(day)

    /** Upper bound for the dynamic device goal. Migrates a previously saved gamification cap once. */
    fun dynamicCap(context: Context): Int = GamificationStore.withGlobalLock {
        val preferences = prefs(context)
        if (preferences.contains(KEY_CAP)) {
            return@withGlobalLock preferences.getInt(KEY_CAP, DEFAULT_DYNAMIC_CAP)
                .takeIf { it in MIN_STEPS..MAX_STEPS } ?: DEFAULT_DYNAMIC_CAP
        }
        val fromGamification = ((GamificationStore(context).load() as? GamificationStore.Load.Loaded)
            ?.state?.preferences?.stepDynamicCap)?.takeIf { it in MIN_STEPS..MAX_STEPS }
        val cap = fromGamification ?: DEFAULT_DYNAMIC_CAP
        check(preferences.edit().putInt(KEY_CAP, cap).commit()) {
            "Dynamische Schrittziel-Obergrenze konnte nicht initialisiert werden"
        }
        cap
    }

    fun saveDynamicCap(context: Context, cap: Int): Boolean = GamificationStore.withGlobalLock {
        if (cap !in MIN_STEPS..MAX_STEPS) return@withGlobalLock false
        prefs(context).edit().putInt(KEY_CAP, cap).commit()
    }

    /**
     * Clears the historical goals and cap, but records the explicit "migrated, empty" history marker so a still
     * present profile value is not retroactively migrated again until a new forward goal is recorded.
     */
    fun clear(context: Context): Boolean = GamificationStore.withGlobalLock {
        prefs(context).edit().clear()
            .putString(KEY_HISTORY, ProfileStepGoalHistory.EMPTY.encode())
            .commit()
    }

    /**
     * Effective daily goal for a local [day]: historical own profile goal if one applied that day, else the historical
     * device dynamic goal bounded by [dynamicCap]. A fixed streak goal does not use this function.
     */
    fun effectiveStepGoal(
        context: Context,
        day: LocalDate,
        deviceGoal: Long?,
        today: LocalDate = LocalDate.now(),
    ): EffectiveDailyStepGoal? = GamificationStore.withGlobalLock {
        StepGoalPolicy.effectiveDailyStepGoal(
            profileOwnSteps = ownGoal(context, day, today),
            deviceDynamicSteps = deviceGoal?.takeIf { it > 0 }?.let { if (it > Int.MAX_VALUE) Int.MAX_VALUE else it.toInt() },
            capSteps = dynamicCap(context),
        )
    }
}
