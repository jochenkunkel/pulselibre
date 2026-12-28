package de.pulselibre.gamification

import android.content.Context
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import androidx.appcompat.app.AlertDialog
import de.pulselibre.R
import java.time.LocalDate

/** Local gamification preferences: feature switches, per-metric streak goals and transparent unavailability. */
object GamificationSettingsDialog {
    /** Test seam for isolated UI tests; production leaves it null. */
    @Volatile internal var controllerFactoryForTest: ((Context) -> GamificationController)? = null

    fun show(context: Context, onSaved: () -> Unit = {}): AlertDialog? {
        val ui = GamificationUi(context)
        val controller = controllerFactoryForTest?.invoke(context.applicationContext)
            ?: GamificationController(context.applicationContext)
        val state = when (val outcome = controller.loadState()) {
            is GamificationOutcome.Error -> {
                val corrupt = AlertDialog.Builder(context)
                    .setTitle(R.string.gm_settings_title)
                    .setMessage(context.getString(R.string.gm_corrupt_state, outcome.message))
                    .setPositiveButton(R.string.action_close, null)
                    .create()
                de.pulselibre.DialogProbe.track(corrupt)
                corrupt.show()
                return corrupt
            }
            is GamificationOutcome.Success -> outcome.value
        }
        val prefs = state.preferences
        val today = LocalDate.now()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(18), ui.dp(8), ui.dp(18), ui.dp(8))
        }

        val gamificationSwitch = ui.switchRow(context.getString(R.string.gm_settings_gamification), prefs.gamificationEnabled, "settings_gm_enabled")
        val challengesSwitch = ui.switchRow(context.getString(R.string.gm_settings_challenges), prefs.challengesEnabled, "settings_gm_challenges")
        val streaksSwitch = ui.switchRow(context.getString(R.string.gm_settings_streaks), prefs.streaksEnabled, "settings_gm_streaks")
        val homeSwitch = ui.switchRow(context.getString(R.string.gm_settings_home), prefs.showOnHome, "settings_gm_home")
        listOf(gamificationSwitch, challengesSwitch, streaksSwitch, homeSwitch).forEach {
            layout.addView(it, LinearLayout.LayoutParams(-1, -2))
        }

        layout.addView(ui.sectionTitle(context.getString(R.string.gm_settings_metrics), "settings_gm_metrics"))
        layout.addView(ui.text(context.getString(R.string.gm_settings_effective_from), 12f, ui.palette.muted), ui.fullWidth(bottom = 6))

        // Steps streak
        val stepsHistory = prefs.histories[StreakMetric.STEPS] ?: StreakPreferences.defaultHistory(StreakMetric.STEPS)
        val stepsCurrent = stepsHistory.resolveForEvaluation(today) ?: StreakGoalSettings.stepsFixed(12_000)
        val stepsSwitch = ui.switchRow(context.getString(R.string.gm_metric_steps), StreakMetric.STEPS in prefs.enabledMetrics, "settings_gm_steps_enabled")
        layout.addView(stepsSwitch, ui.fullWidth(top = 4))
        val modeLabel = ui.text(context.getString(R.string.gm_settings_steps_goal_mode), 12f, ui.palette.muted)
        layout.addView(modeLabel, ui.fullWidth(top = 4))
        val modeOptions = listOf(
            context.getString(R.string.gm_settings_mode_fixed),
            context.getString(R.string.gm_settings_mode_dynamic),
        )
        val modeSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, modeOptions)
            setSelection(if (stepsCurrent.stepRule is StepGoalRule.DynamicEffective) 1 else 0)
            contentDescription = context.getString(R.string.gm_settings_steps_goal_mode)
            tag = "settings_gm_step_mode"
        }
        layout.addView(modeSpinner, ui.fullWidth(top = 2))
        val fixedStepsField = ui.inputField(
            context.getString(R.string.gm_settings_fixed_steps),
            GamificationFormatting.integer(
                context,
                ((stepsCurrent.stepRule as? StepGoalRule.Fixed)?.steps ?: 12_000).toLong(),
            ),
        ).also { it.second.tag = "settings_gm_fixed_steps" }
        val sharedCap = de.pulselibre.StepGoalSettings.dynamicCap(context)
        // The normal dynamic-goal cap is an independent setting; it stays visible and editable even when the
        // streak uses a fixed goal, and never replaces the device-provided goal itself.
        val dynamicCapField = ui.inputField(
            context.getString(R.string.gm_settings_dynamic_cap),
            GamificationFormatting.integer(context, sharedCap.toLong()),
        ).also { it.second.tag = "settings_gm_dynamic_cap" }
        layout.addView(fixedStepsField.first, ui.fullWidth(top = 4))
        layout.addView(dynamicCapField.first, ui.fullWidth(top = 4))
        layout.addView(ui.text(context.getString(R.string.gm_settings_dynamic_cap_note), 12f, ui.palette.muted), ui.fullWidth(top = 2))
        fun updateStepModeVisibility() {
            val dynamic = modeSpinner.selectedItemPosition == 1
            fixedStepsField.first.visibility = if (dynamic) ViewGroup.GONE else ViewGroup.VISIBLE
        }
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) = updateStepModeVisibility()
            override fun onNothingSelected(parent: AdapterView<*>?) = updateStepModeVisibility()
        }
        updateStepModeVisibility()

        // Active calories streak
        val kcalCurrent = prefs.histories[StreakMetric.ACTIVE_CALORIES_KCAL]?.resolveForEvaluation(today)?.fixedTarget ?: 500.0
        val kcalSwitch = ui.switchRow(context.getString(R.string.gm_metric_active_calories), StreakMetric.ACTIVE_CALORIES_KCAL in prefs.enabledMetrics, "settings_gm_kcal_enabled")
        layout.addView(kcalSwitch, ui.fullWidth(top = 8))
        val kcalField = ui.inputField(
            context.getString(R.string.gm_settings_calories_goal),
            GamificationFormatting.editableNumber(context, kcalCurrent),
            decimal = true,
        ).also { it.second.tag = "settings_gm_calories_goal" }
        layout.addView(kcalField.first, ui.fullWidth(top = 4))

        // Active minutes streak
        val minutesCurrent = prefs.histories[StreakMetric.ACTIVE_MINUTES]?.resolveForEvaluation(today)?.fixedTarget ?: 30.0
        val minutesSwitch = ui.switchRow(context.getString(R.string.gm_metric_active_minutes), StreakMetric.ACTIVE_MINUTES in prefs.enabledMetrics, "settings_gm_minutes_enabled")
        layout.addView(minutesSwitch, ui.fullWidth(top = 8))
        val minutesField = ui.inputField(
            context.getString(R.string.gm_settings_minutes_goal),
            GamificationFormatting.editableNumber(context, minutesCurrent),
            decimal = true,
        ).also { it.second.tag = "settings_gm_minutes_goal" }
        layout.addView(minutesField.first, ui.fullWidth(top = 4))

        // Energy level: transparently unavailable (no new formula / no reliable historical evaluation)
        val energySwitch = ui.switchRow(context.getString(R.string.gm_metric_energy), false, "settings_gm_energy_enabled", enabled = false)
        layout.addView(energySwitch, ui.fullWidth(top = 8))
        layout.addView(ui.text(context.getString(R.string.gm_settings_goal_energy_note), 12f, ui.palette.muted), ui.fullWidth(top = 2))

        val resetButton = ui.button(context.getString(R.string.gm_settings_reset), tagName = "settings_gm_reset") {}
        layout.addView(resetButton, ui.fullWidth(top = 12, bottom = 4))

        val scroll = ScrollView(context).apply { addView(layout) }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.gm_settings_title)
            .setView(scroll)
            .setNegativeButton(R.string.gm_cancel, null)
            .setPositiveButton(R.string.gm_save, null)
            .create()
        resetButton.setOnClickListener {
            AlertDialog.Builder(context)
                .setTitle(R.string.gm_settings_reset_title)
                .setMessage(R.string.gm_settings_reset_message)
                .setNegativeButton(R.string.gm_cancel, null)
                .setPositiveButton(R.string.gm_settings_reset) { _, _ ->
                    when (val outcome = controller.resetAll()) {
                        is GamificationOutcome.Success -> {
                            ui.toast(context.getString(R.string.gm_settings_reset_done))
                            onSaved()
                            dialog.dismiss()
                        }
                        is GamificationOutcome.Error -> ui.toast(outcome.message)
                    }
                }.show()
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val fixedSteps = GamificationFormatting.parseInteger(context, fixedStepsField.second.text.toString())
                val dynamicCap = GamificationFormatting.parseInteger(context, dynamicCapField.second.text.toString())
                val kcal = GamificationFormatting.parseNumber(context, kcalField.second.text.toString())
                val minutes = GamificationFormatting.parseNumber(context, minutesField.second.text.toString())
                val dynamicMode = modeSpinner.selectedItemPosition == 1
                if (dynamicCap?.let { it in 100..100_000 } != true) {
                    ui.toast(context.getString(R.string.gm_settings_invalid, context.getString(R.string.gm_settings_dynamic_cap))); return@setOnClickListener
                }
                if (stepsSwitch.isChecked && !dynamicMode && fixedSteps?.let { it in 100..100_000 } != true) {
                    ui.toast(context.getString(R.string.gm_settings_goal_steps_range)); return@setOnClickListener
                }
                if (kcalSwitch.isChecked && kcal?.let { it in 50.0..20_000.0 } != true) {
                    ui.toast(context.getString(R.string.gm_settings_invalid, context.getString(R.string.gm_metric_active_calories))); return@setOnClickListener
                }
                if (minutesSwitch.isChecked && minutes?.let { it in 5.0..1_440.0 } != true) {
                    ui.toast(context.getString(R.string.gm_settings_invalid, context.getString(R.string.gm_metric_active_minutes))); return@setOnClickListener
                }
                val resolvedCap = requireNotNull(dynamicCap)
                val outcome = GamificationStore.withGlobalLock {
                    val previousCap = de.pulselibre.StepGoalSettings.dynamicCap(context)
                    if (!de.pulselibre.StepGoalSettings.saveDynamicCap(context, resolvedCap)) {
                        return@withGlobalLock GamificationOutcome.Error("Dynamische Schrittziel-Obergrenze konnte nicht gespeichert werden")
                    }
                    val updatedOutcome = controller.updatePreferences { old ->
                        var updated = old.copy(
                            gamificationEnabled = gamificationSwitch.isChecked,
                            challengesEnabled = challengesSwitch.isChecked,
                            streaksEnabled = streaksSwitch.isChecked,
                            showOnHome = homeSwitch.isChecked,
                            stepDynamicCap = resolvedCap,
                        )
                        fun applyGoal(metric: StreakMetric, enabled: Boolean, chosen: StreakGoalSettings) {
                            if (!enabled) {
                                updated = updated.disableMetric(metric)
                                return
                            }
                            val wasEnabled = metric in old.enabledMetrics
                            val history = updated.histories[metric]
                            // The dialog shows today's effective goal. Saving it unchanged must not rewrite a goal
                            // already scheduled for tomorrow or a later date: only an actual change creates or
                            // replaces the forward entry.
                            if (wasEnabled && history?.resolveForEvaluation(today) == chosen) {
                                updated = updated.copy(enabledMetrics = updated.enabledMetrics + metric)
                                return
                            }
                            val effectiveFrom = if (wasEnabled) today.plusDays(1) else today
                            val current = history?.resolveForEvaluation(effectiveFrom)
                            val newHistory = when {
                                history == null -> StreakGoalHistory(listOf(GoalHistoryEntry(effectiveFrom, chosen)))
                                current == chosen -> history
                                history.entries.any { it.effectiveFrom == effectiveFrom } ->
                                    StreakGoalHistory(history.entries.map { if (it.effectiveFrom == effectiveFrom) GoalHistoryEntry(effectiveFrom, chosen) else it })
                                else -> StreakGoalHistory(history.entries + GoalHistoryEntry(effectiveFrom, chosen))
                            }
                            updated = updated.copy(histories = updated.histories + (metric to newHistory), enabledMetrics = updated.enabledMetrics + metric)
                        }
                        applyGoal(
                            StreakMetric.STEPS, stepsSwitch.isChecked,
                            if (dynamicMode) StreakGoalSettings.stepsDynamic(resolvedCap) else StreakGoalSettings.stepsFixed(fixedSteps ?: 12_000),
                        )
                        applyGoal(
                            StreakMetric.ACTIVE_CALORIES_KCAL, kcalSwitch.isChecked,
                            StreakGoalSettings.activeCalories(kcal ?: 500.0),
                        )
                        applyGoal(
                            StreakMetric.ACTIVE_MINUTES, minutesSwitch.isChecked,
                            StreakGoalSettings.activeMinutes(minutes ?: 30.0),
                        )
                        // Energy-level streak stays disabled while no reliable historical evaluation exists.
                        updated = updated.disableMetric(StreakMetric.ENERGY_LEVEL)
                        updated
                    }
                    if (updatedOutcome is GamificationOutcome.Error &&
                        !de.pulselibre.StepGoalSettings.saveDynamicCap(context, previousCap)
                    ) {
                        return@withGlobalLock GamificationOutcome.Error(
                            "Gamification-Einstellungen konnten nicht gespeichert und das Schrittziel nicht zurückgesetzt werden"
                        )
                    }
                    updatedOutcome
                }
                when (outcome) {
                    is GamificationOutcome.Success -> {
                        ui.toast(context.getString(R.string.gm_settings_saved))
                        onSaved()
                        dialog.dismiss()
                    }
                    is GamificationOutcome.Error -> {
                        ui.toast(context.getString(R.string.gm_settings_invalid, outcome.message))
                    }
                }
            }
        }
        de.pulselibre.DialogProbe.track(dialog)
        dialog.show()
        return dialog
    }
}
