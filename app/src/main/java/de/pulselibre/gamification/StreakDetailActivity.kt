package de.pulselibre.gamification

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import de.pulselibre.R
import java.util.concurrent.Executors

/** Detail view for all locally enabled success streaks, badges, pauses and truthful sharing. */
class StreakDetailActivity : AppCompatActivity() {
    private lateinit var ui: GamificationUi
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private val executor = Executors.newSingleThreadExecutor()
    private val controller by lazy { GamificationController(applicationContext) }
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
            val outcome = runCatching { controller.loadDashboard() }.getOrNull()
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
            col.addView(ui.text(number.toString(), 30f, ui.palette.accent, true))
            col.addView(ui.text(label, 12f, ui.palette.muted))
            return col
        }
        numbers.addView(stat(getString(R.string.gm_streak_current), evaluation.currentStreak), LinearLayout.LayoutParams(0, -2, 1f))
        numbers.addView(stat(getString(R.string.gm_streak_longest), evaluation.longestStreak), LinearLayout.LayoutParams(0, -2, 1f))
        numbers.addView(stat(getString(R.string.gm_streak_total), evaluation.totalSuccessfulDays), LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(numbers, ui.fullWidth(top = 8, bottom = 6))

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
            card.addView(ui.text(getString(R.string.gm_streak_retroactive), 12f, ui.palette.muted), ui.fullWidth(top = 2))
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
                    contentDescription = "${GamificationFormatting.formatDate(day.day)}: ${ui.dayStateLabel(state)}"
                    tag = "streak_day_${day.day}"
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            if (rowDays.size < 7) row.addView(View(this), LinearLayout.LayoutParams(0, 1, (7 - rowDays.size).toFloat()))
            grid.addView(row, ui.fullWidth())
        }
        card.addView(grid, ui.fullWidth(top = 2))

        val badges = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        badges.addView(ui.text(getString(R.string.gm_streak_record, evaluation.longestStreak), 13f, ui.palette.ink, true), ui.fullWidth(top = 8))
        evaluation.nextMilestone?.let { next ->
            badges.addView(ui.text(getString(R.string.gm_streak_next_badge, next), 12f, ui.palette.muted), ui.fullWidth(top = 2))
        }
        evaluation.milestones.forEach { milestone ->
            val achievedOn = milestone.firstAchievedOn
            val text = if (milestone.achieved && achievedOn != null) {
                getString(R.string.gm_streak_badge_earned, milestone.days, GamificationFormatting.formatDate(achievedOn))
            } else getString(R.string.gm_streak_badge_open, milestone.days)
            badges.addView(ui.text((if (milestone.achieved) "★ " else "☆ ") + text, 12f,
                if (milestone.achieved) ui.palette.indicator else ui.palette.muted), ui.fullWidth(top = 2))
        }
        card.addView(badges)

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
                contentDescription = "${GamificationFormatting.formatDate(day)}: ${ui.dayStateLabel(state)}"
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
}
