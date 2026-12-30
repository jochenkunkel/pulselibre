package de.pulselibre.gamification

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import de.pulselibre.R
import java.util.concurrent.Executors

/** Detail view for all locally enabled success streaks, badges, pauses and truthful sharing. */
class StreakDetailActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(de.pulselibre.AppLanguageSettings.wrap(newBase))

    internal companion object {
        /** Test seam for synthetic screenshot/UI fixtures; production leaves it null. */
        @Volatile internal var controllerFactoryForTest: ((Context) -> GamificationController)? = null
    }

    private lateinit var ui: GamificationUi
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private val executor = Executors.newSingleThreadExecutor()
    private val controller by lazy {
        controllerFactoryForTest?.invoke(applicationContext) ?: GamificationController(applicationContext)
    }
    private var dashboard: GamificationDashboard? = null
    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = GamificationUi(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.palette.background)
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(24))
        }
        val header = ui.horizontal()
        header.addView(ui.button(getString(R.string.gm_action_back), tagName = "streak_back") { finish() }, LinearLayout.LayoutParams(-2, -2))
        header.addView(ui.text(getString(R.string.gm_streak_detail_title), 20f, ui.palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = ui.dp(12); rightMargin = ui.dp(12)
        })
        header.addView(ui.button(getString(R.string.gm_settings), tagName = "streak_settings") {
            GamificationSettingsDialog.show(this) { reload() }
        }, LinearLayout.LayoutParams(-2, -2))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(10) })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root, FrameLayout.LayoutParams(-1, -2))
        })
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun reload() {
        if (executor.isShutdown || loading) return
        loading = true
        executor.execute {
            val outcome = runCatching { controller.loadStreaks() }.getOrNull()
            runOnUiThread {
                loading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    null -> renderError(getString(R.string.gm_unknown_error))
                    is GamificationOutcome.Error -> renderError(outcome.message)
                    is GamificationOutcome.Success -> {
                        dashboard = outcome.value
                        render(outcome.value)
                    }
                }
            }
        }
    }

    private fun renderError(message: String) {
        content.removeAllViews()
        content.addView(ui.text(getString(R.string.gm_load_error, message), 15f, ui.palette.pulse), ui.fullWidth())
    }

    private fun render(value: GamificationDashboard) {
        content.removeAllViews()
        val prefs = value.state.preferences
        if (!prefs.gamificationEnabled || !prefs.streaksEnabled) {
            content.addView(ui.text(getString(R.string.gm_empty_streaks), 15f, ui.palette.muted), ui.fullWidth())
            content.addView(ui.button(getString(R.string.gm_open_settings), primary = true, tagName = "streak_open_settings") {
                GamificationSettingsDialog.show(this) { reload() }
            }, ui.fullWidth(top = 10))
            return
        }
        content.addView(ui.text(getString(R.string.gm_suggestion_history_note), 12f, ui.palette.muted), ui.fullWidth(bottom = 8))
        if (value.streaks.isEmpty()) {
            content.addView(ui.text(getString(R.string.gm_empty_streaks), 15f, ui.palette.muted), ui.fullWidth())
            content.addView(ui.button(getString(R.string.gm_settings), primary = true) {
                GamificationSettingsDialog.show(this) { reload() }
            }, ui.fullWidth(top = 8))
            return
        }
        for (view in value.streaks) renderMetric(value, view)
    }

    private fun renderMetric(value: GamificationDashboard, view: StreakView) {
        val evaluation = view.evaluation
        val metric = view.metric
        val history = value.state.preferences.historyFor(metric)
        val card = ui.card()
        card.tag = "streak_card_${metric.name.lowercase()}"
        val titleRow = ui.horizontal()
        titleRow.addView(ui.text(GamificationFormatting.metricLabel(this, metric), 18f, ui.palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        val share = ui.button(getString(R.string.gm_share), primary = true, tagName = "streak_share_${metric.name.lowercase()}") { share(value, view) }
        titleRow.addView(share, LinearLayout.LayoutParams(-2, ui.dp(48)))
        card.addView(titleRow)

        val numbers = ui.horizontal()
        fun stat(label: String, number: Int): View {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(ui.text(GamificationFormatting.integer(this, number.toLong()), 30f, ui.palette.accent, true))
            col.addView(ui.text(label, 12f, ui.palette.muted))
            return col
        }
        numbers.addView(stat(getString(R.string.gm_streak_current), evaluation.currentStreak), LinearLayout.LayoutParams(0, -2, 1f))
        numbers.addView(stat(getString(R.string.gm_streak_longest), evaluation.longestStreak), LinearLayout.LayoutParams(0, -2, 1f))
        numbers.addView(stat(getString(R.string.gm_streak_total), evaluation.totalSuccessfulDays), LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(numbers, ui.fullWidth(top = 8, bottom = 6))
        val currentRange = evaluation.currentRun?.let {
            GamificationFormatting.formatDate(this@StreakDetailActivity, it.start) + " – " + GamificationFormatting.formatDate(this@StreakDetailActivity, it.endInclusive)
        } ?: getString(R.string.gm_streak_no_range)
        val longestRange = evaluation.longestRun?.let {
            GamificationFormatting.formatDate(this@StreakDetailActivity, it.start) + " – " + GamificationFormatting.formatDate(this@StreakDetailActivity, it.endInclusive)
        } ?: getString(R.string.gm_streak_no_range)
        card.addView(ui.text(getString(R.string.gm_streak_current_range, currentRange), 12f, ui.palette.muted), ui.fullWidth(top = 2))
        card.addView(ui.text(getString(R.string.gm_streak_longest_range, longestRange), 12f, ui.palette.muted), ui.fullWidth(top = 2))

        val goalLine = GamificationFormatting.goalLine(this, metric, evaluation.todayGoal)
        if (goalLine != null) card.addView(ui.text(goalLine, 13f, ui.palette.ink, true))
        val todayStateText = when (evaluation.todayState) {
            DayState.REACHED -> getString(R.string.gm_streak_today_reached)
            DayState.OPEN -> getString(R.string.gm_streak_today_under) + " · " +
                GamificationFormatting.progressToday(this, metric, evaluation.todayValue, evaluation.todayGoal)
            DayState.UNKNOWN -> getString(R.string.gm_streak_today_unknown)
            DayState.PAUSED -> getString(R.string.gm_streak_today_paused)
            DayState.NOT_REACHED -> getString(R.string.gm_streak_missed)
        }
        card.addView(ui.text(todayStateText, 13f, ui.colorForState(evaluation.todayState)), ui.fullWidth(top = 4))

        if (metric == StreakMetric.ENERGY_LEVEL) {
            card.addView(ui.text(getString(R.string.gm_metric_energy_unavailable), 12f, ui.palette.muted), ui.fullWidth(top = 4))
        }
        if (evaluation.needsSync || evaluation.provisional) {
            card.addView(ui.text(getString(R.string.gm_streak_provisional), 12f, ui.palette.accent, true), ui.fullWidth(top = 4))
        }
        if (evaluation.retroactive) {
            card.addView(ui.text(getString(R.string.gm_streak_retroactive), 12f, ui.palette.accent, true), ui.fullWidth(top = 4))
            val retroGoal = evaluation.retroactiveFixedGoal ?: evaluation.todayGoal
            if (retroGoal != null) {
                card.addView(ui.text(
                    getString(R.string.gm_streak_retroactive_goal,
                        GamificationFormatting.goalDisplay(this, metric, retroGoal)),
                    12f, ui.palette.muted,
                ), ui.fullWidth(top = 2))
            }
            card.addView(ui.text(getString(R.string.gm_streak_retroactive_note), 11f, ui.palette.muted), ui.fullWidth(top = 2))
        }

        card.addView(ui.text(getString(R.string.gm_streak_last_seven), 13f, ui.palette.ink, true), ui.fullWidth(top = 8))
        val lastDays = (6 downTo 0).map { offset -> value.today.minusDays(offset.toLong()) }
        card.addView(renderWeekRow(evaluation, lastDays))

        // Last 28 days as compact grid (7 columns) with talkback state per day.
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val padded = evaluation.days.takeLast(28)
        padded.chunked(7).forEach { rowDays ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowDays.forEach { day ->
                val state = day.state
                row.addView(TextView(this).apply {
                    text = "${day.day.dayOfMonth}\n${symbol(state)}"
                    gravity = Gravity.CENTER
                    textSize = 11f
                    setTextColor(ui.colorForState(state))
                    setPadding(ui.dp(2), ui.dp(4), ui.dp(2), ui.dp(4))
                    contentDescription = "${GamificationFormatting.formatDate(this@StreakDetailActivity, day.day)}: ${ui.dayStateLabel(state)}"
                    tag = "streak_day_${day.day}"
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            if (rowDays.size < 7) row.addView(View(this), LinearLayout.LayoutParams(0, 1, (7 - rowDays.size).toFloat()))
            grid.addView(row, ui.fullWidth())
        }
        card.addView(grid, ui.fullWidth(top = 2))

        val badges = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        badges.addView(ui.text(resources.getQuantityString(
            R.plurals.gm_streak_record, evaluation.longestStreak, evaluation.longestStreak,
        ), 13f, ui.palette.ink, true), ui.fullWidth(top = 8))
        evaluation.nextMilestone?.let { next ->
            badges.addView(ui.text(getString(R.string.gm_streak_next_badge, next), 12f, ui.palette.muted), ui.fullWidth(top = 2))
        }
        evaluation.milestones.forEach { milestone ->
            val achievedOn = milestone.firstAchievedOn
            val text = if (milestone.achieved && achievedOn != null) {
                val date = GamificationFormatting.formatDate(this@StreakDetailActivity, achievedOn)
                if (milestone.retroactive) getString(R.string.gm_streak_badge_retroactive_earned, milestone.days, date)
                else getString(R.string.gm_streak_badge_earned, milestone.days, date)
            } else getString(R.string.gm_streak_badge_open, milestone.days)
            val label = (if (milestone.achieved) "★ " else "☆ ") + text
            if (milestone.achieved && achievedOn != null) {
                val row = ui.horizontal()
                row.addView(ui.text(label, 12f, ui.palette.indicator), LinearLayout.LayoutParams(0, -2, 1f))
                val badgeShare = ui.button(getString(R.string.gm_streak_share_badge), tagName = "streak_badge_share_${metric.name.lowercase()}_${milestone.days}") {
                    shareMilestone(value, view, milestone)
                }
                badgeShare.contentDescription = getString(R.string.gm_streak_share_badge_cd, milestone.days)
                row.addView(badgeShare, LinearLayout.LayoutParams(-2, ui.dp(48)))
                badges.addView(row, ui.fullWidth(top = 2))
            } else {
                badges.addView(ui.text(label, 12f, ui.palette.muted), ui.fullWidth(top = 2))
            }
        }
        if (evaluation.longestStreak > 0) {
            val recordButton = ui.button(getString(R.string.gm_streak_share_record), tagName = "streak_record_share_${metric.name.lowercase()}") {
                shareRecord(value, view)
            }
            recordButton.contentDescription = getString(R.string.gm_streak_share_record_cd, evaluation.longestStreak)
            badges.addView(recordButton, ui.fullWidth(top = 6))
        }
        card.addView(badges)

        val historyContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "streak_history_${metric.name.lowercase()}" }
        historyContainer.addView(ui.text(getString(R.string.gm_streak_history_title), 13f, ui.palette.ink, true), ui.fullWidth(top = 8))
        if (evaluation.runs.isEmpty()) {
            historyContainer.addView(ui.text(getString(R.string.gm_streak_history_empty), 12f, ui.palette.muted), ui.fullWidth(top = 2))
        } else {
            val currentRun = evaluation.currentRun
            val longestRun = evaluation.longestRun
            evaluation.runs.sortedByDescending { it.start }.forEach { run ->
                val tags = buildList {
                    if (currentRun != null && run.start == currentRun.start && run.endInclusive == currentRun.endInclusive && run.length == currentRun.length) {
                        add(getString(R.string.gm_streak_history_current_tag))
                    }
                    if (longestRun != null && run.start == longestRun.start && run.endInclusive == longestRun.endInclusive && run.length == longestRun.length) {
                        add(getString(R.string.gm_streak_history_longest_tag))
                    }
                    if (run.containsPause) add(getString(R.string.gm_streak_history_paused_tag))
                }
                val base = getString(
                    R.string.gm_streak_history_row,
                    GamificationFormatting.formatDate(this@StreakDetailActivity, run.start),
                    GamificationFormatting.formatDate(this@StreakDetailActivity, run.endInclusive),
                    run.length,
                )
                val line = if (tags.isEmpty()) base else "$base · " + tags.joinToString(" · ")
                historyContainer.addView(ui.text(line, 12f, ui.palette.ink).apply {
                    tag = "streak_history_row_${metric.name.lowercase()}_${run.start}"
                    contentDescription = line
                }, ui.fullWidth(top = 2))
            }
        }
        card.addView(historyContainer)

        if (metric != StreakMetric.ENERGY_LEVEL) {
            val fixed = value.state.preferences.retroactiveFixedGoals[metric]
            val label = getString(if (fixed != null) R.string.gm_streak_retroactive_edit else R.string.gm_streak_retroactive_action)
            card.addView(ui.button(label, tagName = "streak_retroactive_${metric.name.lowercase()}") {
                showRetroactiveDialog(metric, fixed)
            }, ui.fullWidth(top = 10))
        }

        val pausedToday = value.today in value.state.preferences.pauseDates
        val pauseButton = ui.button(
            getString(if (pausedToday) R.string.gm_streak_pause_today_off else R.string.gm_streak_pause_today_on),
            tagName = "streak_pause_${metric.name.lowercase()}",
        ) { togglePause(value.today, !pausedToday) }
        card.addView(pauseButton, ui.fullWidth(top = 10))
        content.addView(card, ui.fullWidth(bottom = 12))
    }

    private fun symbol(state: DayState): String = when (state) {
        DayState.REACHED -> "●"
        DayState.PAUSED -> "Ⅱ"
        DayState.NOT_REACHED -> "×"
        DayState.UNKNOWN -> "?"
        DayState.OPEN -> "○"
    }

    private fun renderWeekRow(evaluation: StreakEvaluation, days: List<java.time.LocalDate>): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for (day in days) {
            val state = evaluation.days.firstOrNull { it.day == day }?.state ?: DayState.UNKNOWN
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                contentDescription = "${GamificationFormatting.formatDate(this@StreakDetailActivity, day)}: ${ui.dayStateLabel(state)}"
            }
            cell.addView(TextView(this).apply {
                text = symbol(state)
                textSize = 18f
                setTextColor(ui.colorForState(state))
                gravity = Gravity.CENTER
            })
            cell.addView(ui.text(day.dayOfMonth.toString(), 10f, ui.palette.muted))
            row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return row
    }

    private fun showRetroactiveDialog(metric: StreakMetric, current: Double?) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(18), ui.dp(8), ui.dp(18), ui.dp(8))
        }
        layout.addView(ui.text(getString(R.string.gm_streak_retroactive_note), 12f, ui.palette.muted))
        val input = EditText(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            minimumHeight = ui.dp(48)
            hint = getString(R.string.gm_streak_retroactive_input)
            contentDescription = getString(R.string.gm_streak_retroactive_input)
            setText(current?.let { GamificationFormatting.goalDisplay(this@StreakDetailActivity, metric, it) } ?: "")
            tag = "streak_retroactive_input_${metric.name.lowercase()}"
        }
        layout.addView(input, ui.fullWidth(top = 8))
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.gm_streak_retroactive_dialog_title)
            .setView(layout)
            .setNegativeButton(R.string.gm_cancel, null)
            .setPositiveButton(R.string.gm_save, null)
            .create()
        dialog.setOnShowListener {
            if (current != null) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text = getString(R.string.gm_streak_retroactive_remove)
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    dialog.dismiss()
                    applyRetroactiveGoal(metric, null)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text?.toString()?.trim()?.replace(',', '.')
                val target = raw?.toDoubleOrNull()
                if (target == null || !RetroactiveGoalPolicy.isValid(metric, target)) {
                    ui.toast(getString(R.string.gm_streak_retroactive_invalid))
                    return@setOnClickListener
                }
                dialog.dismiss()
                applyRetroactiveGoal(metric, target)
            }
        }
        if (current != null) dialog.setButton(AlertDialog.BUTTON_NEUTRAL, getString(R.string.gm_streak_retroactive_remove), null as android.content.DialogInterface.OnClickListener?)
        dialog.show()
    }

    private fun applyRetroactiveGoal(metric: StreakMetric, target: Double?) {
        if (executor.isShutdown || loading) return
        loading = true
        executor.execute {
            val outcome = controller.setRetroactiveFixedGoal(metric, target)
            runOnUiThread {
                loading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    is GamificationOutcome.Error -> ui.toast(getString(R.string.gm_streak_retroactive_invalid) + " " + outcome.message)
                    is GamificationOutcome.Success -> {
                        ui.toast(getString(if (target == null) R.string.gm_streak_retroactive_cleared else R.string.gm_streak_retroactive_saved))
                        reload()
                    }
                }
            }
        }
    }

    private fun togglePause(day: java.time.LocalDate, pause: Boolean) {
        if (executor.isShutdown || loading) return
        loading = true
        executor.execute {
            val outcome = controller.setPaused(day, pause)
            runOnUiThread {
                loading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (outcome is GamificationOutcome.Error) ui.toast(outcome.message)
                else {
                    ui.toast(getString(R.string.gm_streak_pause_done))
                    reload()
                }
            }
        }
    }

    private fun share(value: GamificationDashboard, view: StreakView) {
        val content = GamificationFormatting.streakShareContent(
            this, view.evaluation, value.state.preferences.historyFor(view.metric)
        )
        GamificationShareImage.shareStreak(this, content) {
            ui.toast(getString(R.string.gm_share_failed))
        }
    }

    private fun shareRecord(value: GamificationDashboard, view: StreakView) {
        val content = GamificationFormatting.streakShareContent(
            this, view.evaluation, value.state.preferences.historyFor(view.metric), forceHistoricalRecord = true
        )
        GamificationShareImage.shareStreak(this, content) {
            ui.toast(getString(R.string.gm_share_failed))
        }
    }

    private fun shareMilestone(value: GamificationDashboard, view: StreakView, milestone: StreakMilestone) {
        val content = GamificationFormatting.milestoneShareContent(
            this, view.evaluation, value.state.preferences.historyFor(view.metric), milestone
        )
        if (content == null) {
            ui.toast(getString(R.string.gm_share_failed))
            return
        }
        GamificationShareImage.shareStreak(this, content) {
            ui.toast(getString(R.string.gm_share_failed))
        }
    }
}
