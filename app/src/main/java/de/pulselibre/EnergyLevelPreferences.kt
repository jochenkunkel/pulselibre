package de.pulselibre

import android.content.Context

/** Durable local configuration for the energy forecast; all values live in the already portable profile store. */
internal object EnergyLevelPreferences {
    const val DISPLAY = "energy_level_enabled"
    const val GOAL = "energy_goal_enabled"
    const val DEFICIT = "energy_target_deficit_kcal"
    const val ACTIVITY = "energy_activity_level"
    const val CALIBRATION = "energy_auto_calibration"
    const val INTAKE = "energy_intake_kcal"
    const val FORMULA = "energy_formula_parameter"

    fun read(context: Context): EnergyLevelForecast.Settings {
        val p = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)
        val activity = p.getString(ACTIVITY, EnergyLevelForecast.ActivityLevel.MODERATE.name)
            ?.let { name -> EnergyLevelForecast.ActivityLevel.entries.firstOrNull { it.name == name } }
            ?: EnergyLevelForecast.ActivityLevel.MODERATE
        val intake = p.getString(INTAKE, "")?.trim()?.toIntOrNull()?.takeIf { it in 800..8_000 }
        return EnergyLevelForecast.Settings(
            enabled = p.getBoolean(DISPLAY, true),
            goalEnabled = p.getBoolean(GOAL, true),
            targetDeficitKcal = p.getInt(DEFICIT, EnergyLevelForecast.DEFAULT_DEFICIT_KCAL)
                .coerceIn(EnergyLevelForecast.MIN_DEFICIT_KCAL, EnergyLevelForecast.MAX_DEFICIT_KCAL),
            activityLevel = activity,
            autoCalibration = p.getBoolean(CALIBRATION, true),
            intakeKcal = intake,
        )
    }

    fun profile(context: Context, today: java.time.LocalDate = java.time.LocalDate.now()): EnergyLevelForecast.Profile {
        val p = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)
        return EnergyLevelForecast.Profile(
            ageYears = AgeCalculator.currentAge(p.getString("birth_date", ""), p.getString("age_years", ""), today),
            heightCm = p.getString("height_cm", "")?.trim()?.replace(',', '.')?.toDoubleOrNull(),
            weightKg = p.getString("weight_kg", "")?.trim()?.replace(',', '.')?.toDoubleOrNull(),
            formulaParameter = p.getString(FORMULA, "UNSET"),
        )
    }
}
