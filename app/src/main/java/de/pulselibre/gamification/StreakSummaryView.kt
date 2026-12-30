package de.pulselibre.gamification

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import de.pulselibre.DesignTokens
import de.pulselibre.PlIcon
import de.pulselibre.R
import de.pulselibre.TabAwareVisibility
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone #1438 success-streak card below the body/stress/energy card. It keeps the existing asynchronous data
 * path exactly (one controller.loadHomeStreak() per refresh; all rendering comes from the supplied dashboard), adds
 * the reusable trail illustration, progress ring, labelled week tiles and compact icon actions, and never performs
 * additional database reads from presentation code.
 */
internal class StreakSummaryView @JvmOverloads constructor(
    context: Context,
    injectedController: GamificationController? = null,
) : LinearLayout(context), TabAwareVisibility {
    private val controller = injectedController ?: GamificationController(context.applicationContext)
    private var executor: ExecutorService? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val loading = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)
    private val completedLoads = java.util.concurrent.atomic.AtomicInteger(0)
    private val finishedLoads = java.util.concurrent.atomic.AtomicInteger(0)

    /** Deterministic lifecycle/load-completion observation for UI tests (no timing-based sleeps). */
    internal val completedLoadsForTest: Int get() = completedLoads.get()
    /** Includes stale callbacks discarded after tab/configuration invalidation. */
    internal val finishedLoadsForTest: Int get() = finishedLoads.get()
    internal val isLoadIdleForTest: Boolean get() = !loading.get() && !pending.get()

    private val palette = de.pulselibre.AppPalette.of(context)
    private val heroText = DesignTokens.heroText(palette.dark)
    private val heroSecondary = DesignTokens.heroSecondary(palette.dark)
    private val heroAccent = DesignTokens.heroAccent(palette.dark)
    private val heroStroke = DesignTokens.heroStroke(palette.dark)
    private val positive = if (palette.dark) DesignTokens.MINT else palette.indicator
    private var compactLayout: Boolean? = null

    private val headerRow: LinearLayout
    private val titleIcon: ImageView
    private val titleText: TextView
    private val subtitleText: TextView
    private val shareButton: Button
    private val settingsButton: Button
    private val content: LinearLayout
    private val mainRow: LinearLayout
    private val illustration: FrameLayout
    private val statusColumn: LinearLayout
    private val bigNumberRow: LinearLayout
    private val bigNumber: TextView
    private val bigUnit: TextView
    private val phraseText: TextView
    private val todayText: TextView
    private val goalText: TextView
    private val ringColumn: LinearLayout
    private val ringContainer: FrameLayout
    private val ringView: StreakProgressRingView
    private val ringValueText: TextView
    private val ringUnitText: TextView
    private val ringGoalText: TextView
    private val daysRow: LinearLayout
    private val legendText: TextView
    private val recordRow: LinearLayout
    private val recordText: TextView
    private val badgeText: TextView
    private val provisionalText: TextView
    private val bottomRow: LinearLayout
    private val detailsButton: Button
    private val emptyText: TextView
    private var dashboard: GamificationDashboard? = null

    /** Standalone views (tests/previews) are allowed to show; MainActivity binds this through MainTabController. */
    override var tabShown: Boolean = true
        set(value) {
            field = value
            if (!value) {
                // Leaving the overview invalidates every in-flight generation: a late success/error from before
                // the tab switch must never become the current visible result after returning.
                generation.incrementAndGet()
                loading.set(false)
                pending.set(false)
                cardContentShown = false
            }
            applyTabAwareVisibility()
        }
    private var cardContentShown = false
    override val hasContent: Boolean get() = cardContentShown

    private fun applyTabAwareVisibility() {
        visibility = TabAwareVisibility.visibility(tabShown, hasContent)
    }

    private fun setCardContentShown(shown: Boolean) {
        // Results arriving off-tab must not make the card stale-visible when the tab returns; the overview
        // refresh renders the current state first.
        cardContentShown = shown && tabShown
        applyTabAwareVisibility()
    }

    init {
        orientation = VERTICAL
        tag = "streak_summary_view"
        setPadding(dp(14), dp(14), dp(14), dp(10))
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            DesignTokens.heroColors(palette.dark),
        ).apply {
            cornerRadius = dp(26).toFloat()
            setStroke(dp(1), heroStroke)
        }
        elevation = dp(2).toFloat()

        headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleIcon = ImageView(context).apply {
            setImageDrawable(PlIcon.drawable(context, PlIcon.STEPS, 20, heroAccent))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        headerRow.addView(titleIcon, LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
        val titleColumn = LinearLayout(context).apply { orientation = VERTICAL }
        titleText = text(context.getString(R.string.gm_streak_home_title), 15f, heroText, true).apply {
            DesignTokens.heading(this, 15f, heroText)
        }
        subtitleText = text("", 12f, heroSecondary)
        titleColumn.addView(titleText)
        titleColumn.addView(subtitleText, LayoutParams(-1, -2).apply { topMargin = dp(1) })
        headerRow.addView(titleColumn, LayoutParams(0, -2, 1f))
        shareButton = iconButton(R.drawable.ic_pl_share, heroAccent, context.getString(R.string.gm_share), "streak_summary_share") { share() }
        settingsButton = iconButton(R.drawable.ic_streak_settings, heroAccent, context.getString(R.string.gm_settings_entry_cd), "streak_summary_settings") { openSettings() }
        headerRow.addView(shareButton, LayoutParams(dp(48), dp(48)))
        headerRow.addView(settingsButton, LayoutParams(dp(48), dp(48)))
        addView(headerRow, LayoutParams(-1, -2))

        content = LinearLayout(context).apply { orientation = VERTICAL }
        addView(content, LayoutParams(-1, -2))

        illustration = FrameLayout(context).apply {
            background = ContextCompat.getDrawable(context, R.drawable.streak_trail)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            contentDescription = null
            clipToOutline = true
        }
        illustration.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_streak_shoe)
            setColorFilter(heroText)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))

        statusColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bigNumberRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.START
        }
        bigNumber = text("–", 38f, heroText, true).apply { tag = "streak_summary_number" }
        bigUnit = text(context.resources.getQuantityString(R.plurals.gm_streak_day_unit, 0), 15f, heroAccent, true).apply {
            tag = "streak_summary_unit"
            setPadding(dp(6), 0, 0, dp(6))
        }
        bigNumberRow.addView(bigNumber, LayoutParams(-2, -2))
        bigNumberRow.addView(bigUnit, LayoutParams(-2, -2))
        statusColumn.addView(bigNumberRow)
        phraseText = text("", 13f, heroSecondary, true).apply { tag = "streak_summary_phrase" }
        statusColumn.addView(phraseText, LayoutParams(-1, -2))
        todayText = text("", 12f, heroText).apply { tag = "streak_summary_today" }
        statusColumn.addView(todayText, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        goalText = text("", 12f, heroSecondary).apply { tag = "streak_summary_goal" }
        statusColumn.addView(goalText, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        ringColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        ringContainer = FrameLayout(context).apply {
            tag = "streak_summary_ring"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
        }
        ringView = StreakProgressRingView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        ringContainer.addView(ringView, FrameLayout.LayoutParams(dp(82), dp(82), Gravity.CENTER))
        val ringCenter = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        ringValueText = text("–", 16f, heroText, true).apply { gravity = Gravity.CENTER; tag = "streak_summary_ring_value" }
        ringUnitText = text("", 9.5f, heroSecondary).apply { gravity = Gravity.CENTER; tag = "streak_summary_ring_unit" }
        ringCenter.addView(ringValueText)
        ringCenter.addView(ringUnitText)
        ringContainer.addView(ringCenter, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        ringColumn.addView(ringContainer, LayoutParams(dp(82), dp(82)))
        ringGoalText = text("", 11f, heroSecondary).apply {
            gravity = Gravity.CENTER
            tag = "streak_summary_ring_goal"
        }
        ringColumn.addView(ringGoalText, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        mainRow = LinearLayout(context).apply {
            setPadding(0, dp(10), 0, dp(6))
        }
        configureMainLayout(useCompactLayout(resources.configuration.screenWidthDp.toFloat()))
        content.addView(mainRow, LayoutParams(-1, -2))

        daysRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        content.addView(daysRow, LayoutParams(-1, -2))
        legendText = text(context.getString(R.string.gm_streak_legend), 9.5f, heroSecondary).apply {
            tag = "streak_summary_legend"
            setPadding(0, dp(2), 0, 0)
        }
        content.addView(legendText, LayoutParams(-1, -2))

        recordRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val recordCell = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recordCell.addView(iconImage(R.drawable.ic_streak_trophy, heroAccent, 16), LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(5) })
        recordText = text("", 11.5f, heroSecondary).apply { tag = "streak_summary_record" }
        recordCell.addView(recordText, LayoutParams(0, -2, 1f))
        val badgeCell = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        badgeCell.addView(iconImage(R.drawable.ic_streak_badge, heroAccent, 16), LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(5) })
        badgeText = text("", 11.5f, heroSecondary).apply { tag = "streak_summary_badge" }
        badgeCell.addView(badgeText, LayoutParams(0, -2, 1f))
        recordRow.addView(recordCell, LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        recordRow.addView(badgeCell, LayoutParams(0, -2, 1f))
        content.addView(recordRow, LayoutParams(-1, -2))

        provisionalText = text("", 12f, heroAccent, true).apply { tag = "streak_summary_provisional" }
        content.addView(provisionalText, LayoutParams(-1, -2).apply { topMargin = dp(3) })

        bottomRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(2), 0, 0)
        }
        detailsButton = Button(context).apply {
            text = context.getString(R.string.gm_details) + " ›"
            isAllCaps = false
            textSize = 12.5f
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(8), 0, dp(8), 0)
            setTextColor(heroAccent)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(12).toFloat()
            }
            contentDescription = context.getString(R.string.gm_streak_detail_title)
            tag = "streak_summary_details"
            setOnClickListener {
                if (dashboard != null) context.startActivity(Intent(context, StreakDetailActivity::class.java))
            }
        }
        bottomRow.addView(detailsButton, LayoutParams(-2, dp(48)))
        content.addView(bottomRow, LayoutParams(-1, -2))

        emptyText = text("", 13f, heroSecondary)
        emptyText.visibility = GONE
        addView(emptyText, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        visibility = GONE
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    /** Chooses the stacked layout from the card's real width, not only the device configuration. */
    private fun useCompactLayout(widthDp: Float): Boolean =
        widthDp < 340f || resources.configuration.fontScale >= 1.3f

    private fun configureMainLayout(compact: Boolean) {
        if (compactLayout == compact) return
        compactLayout = compact
        // A previous compact layout keeps illustration/status inside a nested row; detach them before re-adding.
        listOf(illustration, statusColumn, ringColumn).forEach { child ->
            (child.parent as? android.view.ViewGroup)?.removeView(child)
        }
        mainRow.removeAllViews()
        mainRow.orientation = if (compact) VERTICAL else HORIZONTAL
        mainRow.gravity = if (compact) Gravity.START else Gravity.CENTER_VERTICAL
        if (compact) {
            val top = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(illustration, LayoutParams(dp(62), dp(42)).apply { marginEnd = dp(10) })
            top.addView(statusColumn, LayoutParams(0, -2, 1f))
            mainRow.addView(top, LayoutParams(-1, -2))
            mainRow.addView(ringColumn, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        } else {
            mainRow.addView(illustration, LayoutParams(dp(76), dp(52)).apply { marginEnd = dp(10) })
            mainRow.addView(statusColumn, LayoutParams(0, -2, 1f))
            mainRow.addView(ringColumn, LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            val compact = useCompactLayout(w / resources.displayMetrics.density)
            if (compact != compactLayout) configureMainLayout(compact)
        }
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false): TextView = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
        includeFontPadding = false
    }

    private fun iconImage(res: Int, tint: Int, sizeDp: Int): ImageView = ImageView(context).apply {
        setImageDrawable(tintedDrawable(res, tint, sizeDp))
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun tintedDrawable(res: Int, tint: Int, sizeDp: Int = 22): Drawable {
        val drawable = ContextCompat.getDrawable(context, res)!!.mutate()
        drawable.setTint(tint)
        drawable.setBounds(0, 0, dp(sizeDp), dp(sizeDp))
        return drawable
    }

    private fun iconButton(res: Int, tint: Int, description: String, tagName: String, onClick: () -> Unit): Button =
        Button(context).apply {
            text = ""
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            setCompoundDrawablesRelative(tintedDrawable(res, tint), null, null, null)
            contentDescription = description
            androidx.core.view.ViewCompat.setTooltipText(this, description)
            val tv = android.util.TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true) && tv.resourceId != 0) {
                background = ContextCompat.getDrawable(context, tv.resourceId)
            } else {
                background = GradientDrawable().apply { setColor(Color.TRANSPARENT); cornerRadius = dp(14).toFloat() }
            }
            tag = tagName
            setOnClickListener { onClick() }
        }

    private fun ensureExecutor(): ExecutorService =
        executor ?: Executors.newSingleThreadExecutor().also { executor = it }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (tabShown) refresh()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && tabShown) refresh()
    }

    override fun onDetachedFromWindow() {
        // Temporary detach must not leave a shut-down executor behind; reattach creates a fresh one.
        generation.incrementAndGet()
        loading.set(false)
        pending.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        executor?.shutdownNow()
        executor = null
        super.onDetachedFromWindow()
    }

    fun refresh() {
        if (!tabShown) {
            pending.set(false)
            return
        }
        if (!loading.compareAndSet(false, true)) {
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
                    if (gen != generation.get()) {
                        finishedLoads.incrementAndGet()
                        return@post
                    }
                    loading.set(false)
                    result.getOrNull()?.let { outcome ->
                        when (outcome) {
                            is GamificationOutcome.Success -> render(outcome.value)
                            is GamificationOutcome.Error -> renderError(outcome.message)
                        }
                    } ?: renderError(context.getString(R.string.gm_unknown_error))
                    completedLoads.incrementAndGet()
                    finishedLoads.incrementAndGet()
                    if (pending.getAndSet(false)) refresh()
                }
            }
        } catch (_: RejectedExecutionException) {
            loading.set(false)
        }
    }

    private fun resetHeader() {
        titleIcon.setImageDrawable(PlIcon.drawable(context, PlIcon.STEPS, 20, heroAccent))
        subtitleText.text = ""
    }

    private fun renderError(message: String) {
        dashboard = null
        resetHeader()
        content.visibility = GONE
        shareButton.visibility = GONE
        emptyText.text = context.getString(R.string.gm_load_error, message)
        emptyText.visibility = VISIBLE
        setCardContentShown(true)
    }

    private fun render(value: GamificationDashboard) {
        dashboard = value
        val prefs = value.state.preferences
        if (!prefs.gamificationEnabled || !prefs.streaksEnabled || !prefs.showOnHome) {
            setCardContentShown(false)
            return
        }
        setCardContentShown(true)
        val primary = value.primaryStreak
        if (primary == null) {
            resetHeader()
            content.visibility = GONE
            shareButton.visibility = GONE
            emptyText.text = context.getString(R.string.gm_empty_streaks)
            emptyText.visibility = VISIBLE
            return
        }
        emptyText.visibility = GONE
        content.visibility = VISIBLE
        shareButton.visibility = VISIBLE
        val evaluation = primary.evaluation
        val metric = primary.metric
        val history = value.state.preferences.historyFor(metric)
        val plan = GamificationSharePlanner.planStreak(evaluation, history)
        titleIcon.setImageDrawable(PlIcon.drawable(context, when (metric) {
            StreakMetric.STEPS -> PlIcon.STEPS
            StreakMetric.ACTIVE_CALORIES_KCAL -> PlIcon.CALORIES
            StreakMetric.ACTIVE_MINUTES -> PlIcon.INTENSITY
            StreakMetric.ENERGY_LEVEL -> PlIcon.BODY_BATTERY
        }, 20, heroAccent))
        subtitleText.text = StreakCardModel.metricSubtitle(context, metric)
        val displayDays = StreakCardModel.displayDays(evaluation)
        bigNumber.text = GamificationFormatting.integer(context, displayDays.toLong())
        bigUnit.text = context.resources.getQuantityString(R.plurals.gm_streak_day_unit, displayDays)
        phraseText.text = StreakCardModel.phrase(context, evaluation, plan)
        phraseText.visibility = if (phraseText.text.isNullOrBlank()) GONE else VISIBLE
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
            DayState.OPEN -> context.getString(R.string.gm_streak_today_open) + " · " +
                GamificationFormatting.progressToday(context, metric, evaluation.todayValue, evaluation.todayGoal)
            DayState.UNKNOWN -> context.getString(R.string.gm_streak_today_unknown)
            DayState.PAUSED -> context.getString(R.string.gm_streak_today_paused)
            DayState.NOT_REACHED -> context.getString(R.string.gm_streak_missed)
        }
        // Ring: real available progress only; unknown/paused renders an empty track and explicit "–" text.
        val fraction = StreakCardModel.progressFraction(evaluation)
        val ringColor = when (evaluation.todayState) {
            DayState.REACHED -> positive
            DayState.OPEN -> heroAccent
            DayState.NOT_REACHED -> palette.pulse
            DayState.UNKNOWN, DayState.PAUSED -> heroSecondary
        }
        ringView.setState(
            fraction,
            ringColor,
            if (palette.dark) 0x44FFFFFF else 0x335127C9,
        )
        ringValueText.text = StreakCardModel.valueText(context, metric, evaluation.todayValue)
        ringUnitText.text = StreakCardModel.unitLabel(context, metric)
        ringGoalText.text = evaluation.todayGoal?.let {
            context.getString(R.string.gm_streak_ring_goal, GamificationFormatting.goalDisplay(context, metric, it))
        } ?: context.getString(R.string.gm_streak_ring_goal, "–")
        ringContainer.contentDescription = buildString {
            append(ringValueText.text)
            if (ringUnitText.text.isNotBlank()) append(" ").append(ringUnitText.text)
            append(" · ").append(ringGoalText.text)
            append(" · ").append(todayText.text)
        }

        // Seven rolling local days, oldest left, today right; symbol + colour + TalkBack per cell.
        daysRow.removeAllViews()
        val today = value.today
        for (offset in 6 downTo 0) {
            val day = today.minusDays(offset.toLong())
            val evaluated = evaluation.days.firstOrNull { it.day == day }
            val state = evaluated?.state ?: DayState.UNKNOWN
            val isToday = day == today
            val tile = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(1), dp(3), dp(1), dp(3))
                minimumHeight = dp(48)
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(
                        if (isToday) Color.argb(if (palette.dark) 52 else 30, Color.red(heroAccent), Color.green(heroAccent), Color.blue(heroAccent))
                        else Color.argb(if (palette.dark) 18 else 12, Color.red(heroText), Color.green(heroText), Color.blue(heroText)),
                    )
                    if (isToday) setStroke(dp(1), heroAccent)
                }
                contentDescription = buildString {
                    if (isToday) append(context.getString(R.string.ov_today_word)).append(" – ")
                    append(GamificationFormatting.formatDate(context, day))
                    append(": ")
                    append(StreakCardModel.dayStatusLabel(context, state, isToday))
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                isFocusable = true
                tag = "streak_day_$day"
            }
            tile.addView(text(StreakCardModel.weekdayLabel(context, day), 10f, if (isToday) heroText else heroSecondary, isToday).apply {
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(-1, -2))
            tile.addView(text(StreakCardModel.daySymbol(state), 14f, StreakCardModel.dayColor(state, palette.dark, positive, heroAccent, palette.pulse, heroSecondary), true).apply {
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(-1, -2))
            daysRow.addView(tile, LayoutParams(0, -2, 1f).apply { if (offset > 0) marginEnd = dp(2) })
        }

        recordText.text = context.resources.getQuantityString(
            R.plurals.gm_streak_record, evaluation.longestStreak, evaluation.longestStreak,
        )
        badgeText.text = evaluation.nextMilestone?.let { context.getString(R.string.gm_streak_next_badge, it) }
            ?: evaluation.milestones.lastOrNull { it.achieved }?.let { milestone ->
                val date = milestone.firstAchievedOn?.let { day -> GamificationFormatting.formatDate(context, day) } ?: "–"
                if (milestone.retroactive) context.getString(R.string.gm_streak_badge_retroactive_earned, milestone.days, date)
                else context.getString(R.string.gm_streak_badge_earned, milestone.days, date)
            }
            ?: context.getString(R.string.gm_streak_no_next_badge)
        provisionalText.text = when {
            evaluation.retroactive && (evaluation.needsSync || evaluation.provisional) ->
                context.getString(R.string.gm_streak_retroactive) + " · " + context.getString(R.string.gm_streak_provisional)
            evaluation.retroactive -> context.getString(R.string.gm_streak_retroactive)
            evaluation.needsSync || evaluation.provisional -> context.getString(R.string.gm_streak_provisional)
            else -> ""
        }
        provisionalText.visibility = if (provisionalText.text.isNullOrBlank()) GONE else VISIBLE
    }

    private fun share() {
        val value = dashboard ?: return
        val primary = value.primaryStreak ?: return
        val content = GamificationFormatting.streakShareContent(
            context, primary.evaluation, value.state.preferences.historyFor(primary.metric),
        )
        GamificationShareImage.shareStreak(context, content) {
            android.widget.Toast.makeText(context, R.string.gm_share_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun openSettings() {
        GamificationSettingsDialog.show(context) { refresh() }
    }
}
