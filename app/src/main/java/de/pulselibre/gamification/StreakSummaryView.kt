package de.pulselibre.gamification

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import de.pulselibre.DesignTokens
import de.pulselibre.R
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Compact streak card under stress and energy level on the home screen. Loads only when attached/visible, off the
 * main thread, shows unknown days honestly and can be hidden or disabled in the gamification settings.
 */
internal class StreakSummaryView @JvmOverloads constructor(
    context: Context,
    injectedController: GamificationController? = null,
) : LinearLayout(context) {
    private val controller = injectedController ?: GamificationController(context.applicationContext)
    private var executor: ExecutorService? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val loading = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    private val titleRow: LinearLayout
    private val content: LinearLayout
    private val titleText: TextView
    private val bigNumber: TextView
    private val bigUnit: TextView
    private val goalText: TextView
    private val todayText: TextView
    private val daysRow: LinearLayout
    private val recordText: TextView
    private val badgeText: TextView
    private val provisionalText: TextView
    private val actions: LinearLayout
    private val emptyText: TextView
    private val palette = de.pulselibre.AppPalette.of(context)
    private val heroText = DesignTokens.heroText(palette.dark)
    private val heroSecondary = DesignTokens.heroSecondary(palette.dark)
    private val heroAccent = DesignTokens.heroAccent(palette.dark)
    private var dashboard: GamificationDashboard? = null

    init {
        orientation = VERTICAL
        tag = "streak_summary_view"
        setPadding(0, dp(8), 0, 0)

        titleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleText = text(context.getString(R.string.gm_streak_home_title), 15f, heroText, true)
        titleRow.addView(titleText, LayoutParams(0, -2, 1f))
        titleRow.addView(Button(context).apply {
            text = context.getString(R.string.gm_settings)
            isAllCaps = false
            textSize = 12f
            minHeight = dp(48)
            contentDescription = context.getString(R.string.gm_settings_entry_cd)
            setTextColor(heroAccent)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { openSettings() }
        }, LayoutParams(-2, dp(48)))
        addView(titleRow)

        content = LinearLayout(context).apply { orientation = VERTICAL }

        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bigNumber = text("–", 40f, heroText, true).apply { tag = "streak_summary_number" }
        bigUnit = text(context.getString(R.string.gm_streak_days), 16f, heroAccent, true).apply {
            setPadding(dp(8), 0, 0, 0)
        }
        topRow.addView(bigNumber, LayoutParams(-2, -2))
        topRow.addView(bigUnit, LayoutParams(-2, -2))
        val spacer = View(context)
        topRow.addView(spacer, LayoutParams(0, 1, 1f))
        val detailsButton = Button(context).apply {
            text = context.getString(R.string.gm_details)
            isAllCaps = false
            textSize = 12f
            minHeight = dp(48)
            setTextColor(heroAccent)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(10).toFloat()
            }
            contentDescription = context.getString(R.string.gm_streak_detail_title)
            tag = "streak_summary_details"
            setOnClickListener {
                if (dashboard != null) context.startActivity(Intent(context, StreakDetailActivity::class.java))
            }
        }
        topRow.addView(detailsButton, LayoutParams(-2, dp(48)))
        content.addView(topRow)

        goalText = text("", 13f, heroText, true).apply { tag = "streak_summary_goal" }
        content.addView(goalText)
        todayText = text("", 12f, heroSecondary).apply { tag = "streak_summary_today" }
        content.addView(todayText, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        daysRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
        }
        content.addView(daysRow)

        recordText = text("", 12f, heroSecondary).apply { tag = "streak_summary_record" }
        content.addView(recordText, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        badgeText = text("", 12f, heroSecondary).apply { tag = "streak_summary_badge" }
        content.addView(badgeText)
        provisionalText = text("", 12f, heroAccent, true).apply { tag = "streak_summary_provisional" }
        content.addView(provisionalText, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val shareButton = Button(context).apply {
            text = context.getString(R.string.gm_share)
            isAllCaps = false
            textSize = 13f
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(DesignTokens.BRAND_PURPLE)
                cornerRadius = dp(12).toFloat()
            }
            tag = "streak_summary_share"
            setOnClickListener { share() }
        }
        actions.addView(shareButton, LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        val openButton = Button(context).apply {
            text = context.getString(R.string.gm_open)
            isAllCaps = false
            textSize = 13f
            minHeight = dp(48)
            setTextColor(heroText)
            background = GradientDrawable().apply {
                setColor(0x33FFFFFF)
                cornerRadius = dp(12).toFloat()
            }
            contentDescription = context.getString(R.string.gm_streak_detail_title)
            tag = "streak_summary_open"
            setOnClickListener {
                if (dashboard != null) context.startActivity(Intent(context, StreakDetailActivity::class.java))
            }
        }
        actions.addView(openButton, LayoutParams(0, dp(48), 1f))
        content.addView(actions)
        addView(content)

        emptyText = text("", 13f, heroSecondary)
        emptyText.visibility = GONE
        addView(emptyText)

        visibility = GONE
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false): TextView = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
        includeFontPadding = false
    }

    private fun ensureExecutor(): ExecutorService =
        executor ?: Executors.newSingleThreadExecutor().also { executor = it }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refresh()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) refresh()
    }

    override fun onDetachedFromWindow() {
        // The view can be detached temporarily (layout/tab changes) and attached again. Never leave a permanently
        // shut-down executor behind: cancel this generation and create a fresh executor on the next refresh/attach.
        generation.incrementAndGet()
        loading.set(false)
        pending.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        executor?.shutdownNow()
        executor = null
        super.onDetachedFromWindow()
    }

    fun refresh() {
        if (!loading.compareAndSet(false, true)) {
            // Do not drop a data-change refresh while a load is in flight; replay it after the current result.
            pending.set(true)
            return
        }
        scheduleLoad()
    }

    private fun scheduleLoad() {
        val gen = generation.incrementAndGet()
        val target = ensureExecutor()
        try {
            target.execute {
                val result = runCatching { controller.loadHomeStreak() }
                mainHandler.post {
                    if (gen != generation.get()) return@post
                    loading.set(false)
                    result.getOrNull()?.let { outcome ->
                        when (outcome) {
                            is GamificationOutcome.Success -> render(outcome.value)
                            is GamificationOutcome.Error -> renderError(outcome.message)
                        }
                    } ?: renderError(context.getString(R.string.gm_unknown_error))
                    if (pending.getAndSet(false)) refresh()
                }
            }
        } catch (_: RejectedExecutionException) {
            loading.set(false)
        }
    }

    private fun renderError(message: String) {
        dashboard = null
        content.visibility = GONE
        actions.visibility = GONE
        emptyText.text = context.getString(R.string.gm_load_error, message)
        emptyText.visibility = VISIBLE
        titleRow.visibility = VISIBLE
        visibility = VISIBLE
    }

    private fun render(value: GamificationDashboard) {
        dashboard = value
        val prefs = value.state.preferences
        if (!prefs.gamificationEnabled || !prefs.streaksEnabled || !prefs.showOnHome) {
            visibility = GONE
            return
        }
        visibility = VISIBLE
        titleRow.visibility = VISIBLE
        val primary = value.primaryStreak
        if (primary == null) {
            content.visibility = GONE
            emptyText.text = context.getString(R.string.gm_empty_streaks)
            emptyText.visibility = VISIBLE
            return
        }
        emptyText.visibility = GONE
        content.visibility = VISIBLE
        actions.visibility = VISIBLE
        val evaluation = primary.evaluation
        val metric = primary.metric
        val current = evaluation.currentStreak
        val displayDays = if (current > 0) current else evaluation.longestStreak
        bigNumber.text = GamificationFormatting.integer(context, displayDays.toLong())
        bigUnit.text = if (current == 0 && evaluation.longestStreak > 0) {
            context.getString(R.string.gm_streak_headline_record)
        } else {
            context.getString(R.string.gm_streak_days)
        }
        val history = value.state.preferences.historyFor(metric)
        val goalLine = when {
            evaluation.retroactive -> evaluation.todayGoal?.let {
                context.getString(R.string.gm_streak_goal, GamificationFormatting.goalDisplay(context, metric, it))
            } ?: context.getString(R.string.gm_streak_goal, "–")
            metric == StreakMetric.STEPS -> when (val rule = history.resolveForEvaluation(value.today)?.stepRule) {
                is StepGoalRule.Fixed -> context.getString(R.string.gm_streak_goal, GamificationFormatting.integer(context, rule.steps.toLong()))
                is StepGoalRule.DynamicEffective -> evaluation.todayGoal?.let {
                    context.getString(R.string.gm_streak_goal, GamificationFormatting.goalDisplay(context, metric, it))
                } ?: context.getString(R.string.gm_streak_goal, "–")
                null -> context.getString(R.string.gm_streak_goal, "–")
            }
            else -> evaluation.todayGoal?.let {
                context.getString(R.string.gm_streak_goal, GamificationFormatting.goalDisplay(context, metric, it))
            } ?: context.getString(R.string.gm_streak_goal, "–")
        }
        goalText.text = "${GamificationFormatting.metricLabel(context, metric)} · $goalLine"
        todayText.text = when (evaluation.todayState) {
            DayState.REACHED -> context.getString(R.string.gm_streak_today_reached)
            DayState.OPEN -> context.getString(R.string.gm_streak_today_under) + " · " + GamificationFormatting.progressToday(
                context, metric, evaluation.todayValue, evaluation.todayGoal)
            DayState.UNKNOWN -> context.getString(R.string.gm_streak_today_unknown)
            DayState.PAUSED -> context.getString(R.string.gm_streak_today_paused)
            DayState.NOT_REACHED -> context.getString(R.string.gm_streak_missed)
        }
        daysRow.removeAllViews()
        for (offset in 6 downTo 0) {
            val day = value.today.minusDays(offset.toLong())
            val evaluated = evaluation.days.firstOrNull { it.day == day }
            val state = evaluated?.state ?: DayState.UNKNOWN
            val dot = TextView(context).apply {
                text = "●"
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(when (state) {
                    DayState.REACHED -> DesignTokens.MINT
                    DayState.PAUSED -> heroAccent
                    DayState.NOT_REACHED -> palette.pulse
                    else -> heroSecondary
                })
                contentDescription = "${GamificationFormatting.formatDate(context, day)}: ${dayStateLabel(state)}"
                layoutParams = LayoutParams(0, -2, 1f)
            }
            daysRow.addView(dot)
        }
        recordText.text = context.getString(R.string.gm_streak_record, evaluation.longestStreak)
        badgeText.text = evaluation.nextMilestone?.let { context.getString(R.string.gm_streak_next_badge, it) }
            ?: evaluation.milestones.lastOrNull { it.achieved }?.let { milestone ->
                val date = milestone.firstAchievedOn?.let({ day -> GamificationFormatting.formatDate(context, day) }) ?: "–"
                if (milestone.retroactive) context.getString(R.string.gm_streak_badge_retroactive_earned, milestone.days, date)
                else context.getString(R.string.gm_streak_badge_earned, milestone.days, date)
            }
            ?: ""
        provisionalText.text = when {
            evaluation.retroactive && (evaluation.needsSync || evaluation.provisional) ->
                context.getString(R.string.gm_streak_retroactive) + " · " + context.getString(R.string.gm_streak_provisional)
            evaluation.retroactive -> context.getString(R.string.gm_streak_retroactive)
            evaluation.needsSync || evaluation.provisional -> context.getString(R.string.gm_streak_provisional)
            else -> ""
        }
        provisionalText.visibility = if (provisionalText.text.isNullOrBlank()) GONE else VISIBLE
        // Keep the week dots compact on narrow screens; TalkBack reads each day state.
        daysRow.contentDescription = context.getString(R.string.gm_streak_last_seven)
    }

    private fun dayStateLabel(state: DayState): String = context.getString(when (state) {
        DayState.REACHED -> R.string.gm_streak_today_reached
        DayState.PAUSED -> R.string.gm_streak_paused
        DayState.NOT_REACHED -> R.string.gm_streak_missed
        DayState.UNKNOWN -> R.string.gm_streak_unknown
        DayState.OPEN -> R.string.gm_streak_today_open
    })

    private fun share() {
        val value = dashboard ?: return
        val primary = value.primaryStreak ?: return
        val content = GamificationFormatting.streakShareContent(
            context, primary.evaluation, value.state.preferences.historyFor(primary.metric)
        )
        GamificationShareImage.shareStreak(context, content) {
            android.widget.Toast.makeText(context, R.string.gm_share_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun openSettings() {
        GamificationSettingsDialog.show(context) { refresh() }
    }
}
