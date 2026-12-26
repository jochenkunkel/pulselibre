package de.pulselibre.gamification

import android.app.DatePickerDialog
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.appcompat.app.AppCompatActivity
import de.pulselibre.R
import de.pulselibre.activities.SportCatalog
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

/**
 * Standalone local challenge area: overview, suggestions, catalogue, own configurator and medal overview.
 * All reads/evaluations run off the main thread through [GamificationController]; no direct database access.
 */
class ChallengesActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(de.pulselibre.AppLanguageSettings.wrap(newBase))

    internal companion object {
        /** Test seam for synthetic screenshot/UI fixtures; production leaves it null. */
        @Volatile internal var controllerFactoryForTest: ((Context) -> GamificationController)? = null
    }

    private enum class Tab(val label: Int) {
        OVERVIEW(R.string.gm_tab_overview),
        SUGGESTIONS(R.string.gm_tab_suggestions),
        CATALOG(R.string.gm_tab_catalog),
        CUSTOM(R.string.gm_tab_custom),
        MEDALS(R.string.gm_tab_medals),
    }

    private lateinit var ui: GamificationUi
    private lateinit var content: LinearLayout
    private lateinit var tabsRow: LinearLayout
    private val executor = Executors.newSingleThreadExecutor()
    private val controller by lazy {
        controllerFactoryForTest?.invoke(applicationContext) ?: GamificationController(applicationContext)
    }
    private val validator = ChallengeRuleValidator()
    private var dashboard: GamificationDashboard? = null
    private var loading = false
    private var error: String? = null
    private var tab: Tab = Tab.OVERVIEW
    private var suggestions: List<SuggestedChallenge>? = null
    private var suggestionsLoading = false
    private var catalogCategory: String? = null
    private var customTitle: String = ""
    private var customPeriod: PeriodKind = PeriodKind.MONTH
    private var customStart: LocalDate = LocalDate.now()
    private var customEnd: LocalDate = LocalDate.now().plusDays(1)
    private val customGoals = ArrayList<GoalSpec>()
    private var customGoalCounter = 0
    private var customRepeat = false
    private var goalDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = GamificationUi(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.palette.background)
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), 0)
        }
        val header = ui.horizontal()
        header.addView(ui.button(getString(R.string.gm_action_back), tagName = "challenges_back") { finish() }, LinearLayout.LayoutParams(-2, -2))
        header.addView(ui.text(getString(R.string.gm_title), 21f, ui.palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = ui.dp(12); rightMargin = ui.dp(8)
        })
        header.addView(ui.button(getString(R.string.gm_settings), tagName = "challenges_settings") {
            GamificationSettingsDialog.show(this) { reload() }
        }, LinearLayout.LayoutParams(-2, -2))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))
        tabsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ui.dp(8), 0, ui.dp(4)) }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabsRow, LinearLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, -2))
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, ui.dp(4), 0, ui.dp(28)) }
        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(content, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        rebuildTabs()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        goalDialog?.dismiss()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun rebuildTabs() {
        tabsRow.removeAllViews()
        for (candidate in Tab.entries) {
            val selected = candidate == tab
            tabsRow.addView(ui.button(getString(candidate.label), primary = selected, tagName = "challenge_tab_${candidate.name.lowercase()}") {
                if (tab == candidate) return@button
                tab = candidate
                rebuildTabs()
                render()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ui.dp(112), ui.dp(48)).apply { marginEnd = ui.dp(6) }
            })
        }
    }

    private fun reload() {
        if (executor.isShutdown || loading) return
        loading = true
        if (dashboard == null) render()
        executor.execute {
            val outcome = runCatching { controller.loadChallenges() }.getOrNull()
            runOnUiThread {
                loading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    null -> error = getString(R.string.gm_unknown_error)
                    is GamificationOutcome.Error -> error = outcome.message
                    is GamificationOutcome.Success -> {
                        error = null
                        dashboard = outcome.value
                    }
                }
                render()
            }
        }
    }

    private fun render() {
        content.removeAllViews()
        val value = dashboard
        if (error != null) {
            content.addView(ui.text(getString(R.string.gm_load_error, error), 15f, ui.palette.pulse), ui.fullWidth())
            content.addView(ui.button(getString(R.string.gm_refresh), primary = true) { reload() }, ui.fullWidth(top = 8))
            return
        }
        if (value == null) {
            content.addView(ui.text(getString(R.string.gm_loading), 15f, ui.palette.muted), ui.fullWidth())
            return
        }
        val prefs = value.state.preferences
        if (!prefs.gamificationEnabled || !prefs.challengesEnabled) {
            content.addView(ui.text(getString(R.string.gm_challenges_disabled), 15f, ui.palette.muted), ui.fullWidth())
            content.addView(ui.button(getString(R.string.gm_open_settings), primary = true, tagName = "challenges_disabled_settings") {
                GamificationSettingsDialog.show(this) { reload() }
            }, ui.fullWidth(top = 8))
            return
        }
        when (tab) {
            Tab.OVERVIEW -> renderOverview(value)
            Tab.SUGGESTIONS -> renderSuggestions(value)
            Tab.CATALOG -> renderCatalog(value)
            Tab.CUSTOM -> renderCustom(value)
            Tab.MEDALS -> renderMedals(value)
        }
    }

    private fun renderOverview(value: GamificationDashboard) {
        if (!value.state.preferences.challengesEnabled) {
            content.addView(ui.text(getString(R.string.gm_empty_running), 15f, ui.palette.muted), ui.fullWidth(bottom = 8))
        }
        val running = value.runningChallenges().sortedByDescending { it.instance.snapshot.window.start }
        val completed = value.completedChallenges().sortedByDescending { it.instance.snapshot.acceptedAtEpochMs }
        val expired = value.expiredChallenges().sortedByDescending { it.instance.snapshot.window.start }
        val cancelled = value.cancelledChallenges().sortedByDescending { it.instance.cancelledAtEpochMs ?: 0L }
        val unavailable = value.unavailableChallenges().sortedByDescending { it.instance.snapshot.window.start }
        content.addView(ui.sectionTitle(getString(R.string.gm_section_running), "challenge_section_running"))
        if (running.isEmpty()) content.addView(ui.text(getString(R.string.gm_empty_running), 14f, ui.palette.muted), ui.fullWidth(bottom = 6))
        running.forEach { content.addView(challengeCard(value, it), ui.fullWidth(bottom = 10)) }

        content.addView(ui.sectionTitle(getString(R.string.gm_section_completed), "challenge_section_completed"))
        if (completed.isEmpty()) content.addView(ui.text(getString(R.string.gm_empty_completed), 14f, ui.palette.muted), ui.fullWidth(bottom = 6))
        completed.forEach { content.addView(challengeCard(value, it), ui.fullWidth(bottom = 10)) }

        content.addView(ui.sectionTitle(getString(R.string.gm_section_expired), "challenge_section_expired"))
        if (expired.isEmpty()) content.addView(ui.text(getString(R.string.gm_empty_expired), 14f, ui.palette.muted), ui.fullWidth(bottom = 6))
        expired.forEach { content.addView(challengeCard(value, it), ui.fullWidth(bottom = 10)) }

        content.addView(ui.sectionTitle(getString(R.string.gm_section_cancelled), "challenge_section_cancelled"))
        if (cancelled.isEmpty()) content.addView(ui.text(getString(R.string.gm_empty_cancelled), 14f, ui.palette.muted), ui.fullWidth(bottom = 6))
        cancelled.forEach { content.addView(challengeCard(value, it), ui.fullWidth(bottom = 10)) }

        if (unavailable.isNotEmpty()) {
            content.addView(ui.sectionTitle(getString(R.string.gm_section_unavailable), "challenge_section_unavailable"))
            unavailable.forEach { content.addView(challengeCard(value, it), ui.fullWidth(bottom = 10)) }
        }
    }

    private fun challengeCard(value: GamificationDashboard, view: ChallengeView): View {
        val card = ui.card()
        val snapshot = view.instance.snapshot
        val evaluation = view.evaluation
        val unavailable = view.unavailableReasons
        card.tag = "challenge_card_${snapshot.instanceId}"
        val row = ui.horizontal()
        if (evaluation != null) {
            val medal = ChallengeMedalView(this).apply {
                setMedal(evaluation.medal)
                contentDescription = GamificationFormatting.tierLabel(this@ChallengesActivity, evaluation.medal)
                    ?: getString(R.string.gm_challenge_medal_none)
            }
            row.addView(medal, LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)).apply { marginEnd = ui.dp(10) })
        }
        val titleColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val localizedTitle = GamificationFormatting.challengeTitle(this, snapshot.rule)
        titleColumn.addView(ui.text(localizedTitle, 16f, ui.palette.ink, true))
        val status = when {
            view.instance.state == ChallengeInstanceState.CANCELLED -> getString(R.string.gm_status_cancelled)
            evaluation != null -> {
                val base = GamificationFormatting.statusLabel(this, evaluation)
                val tier = evaluation.medal.takeIf { it != MedalTier.NONE }?.let { GamificationFormatting.tierLabel(this, it) }
                if (tier != null) "$base · $tier" else base
            }
            unavailable.isNotEmpty() -> getString(R.string.gm_status_unavailable)
            else -> getString(R.string.gm_status_cancelled)
        }
        titleColumn.addView(ui.text("${GamificationFormatting.sportLabel(this, snapshot)} · $status", 12f,
            if (evaluation?.status == ChallengeStatus.REACHED) ui.palette.indicator else ui.palette.muted))
        row.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(row)
        if (evaluation != null) {
            card.addView(ui.text(GamificationFormatting.periodText(this, evaluation), 12f, ui.palette.muted), ui.fullWidth(top = 4))
            GamificationFormatting.remainingText(this, evaluation)?.let {
                card.addView(ui.text(it, 12f, ui.palette.muted))
            }
            card.addView(ui.text(getString(R.string.gm_section_goal_progress), 13f, ui.palette.ink, true), ui.fullWidth(top = 6))
            val goals = snapshot.rule.goals
            evaluation.goals.forEachIndexed { index, progress ->
                val goal = goals.firstOrNull { it.id == progress.goalId } ?: goals.getOrElse(index) { goals.first() }
                val label = GamificationFormatting.progressLine(this, goal, progress, index)
                card.addView(ui.text(label, 13f, if (progress.satisfied) ui.palette.indicator else ui.palette.ink), ui.fullWidth(top = 4))
                card.addView(ui.goalProgressBar(progress.current, progress.target, progress.satisfied), ui.fullWidth(top = 2))
            }
            if (evaluation.goals.isEmpty()) {
                card.addView(ui.text(getString(R.string.gm_challenge_no_goal_data), 12f, ui.palette.muted), ui.fullWidth(top = 4))
            }
            card.addView(ui.text(GamificationFormatting.medalTierRuleText(this, snapshot.rule.medals),
                11f, ui.palette.muted), ui.fullWidth(top = 4))
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ui.dp(8), 0, 0) }
            if (evaluation.status == ChallengeStatus.REACHED) {
                actions.addView(ui.button(getString(R.string.gm_share), primary = true, tagName = "challenge_share_${snapshot.instanceId}") {
                    shareChallenge(evaluation)
                }, LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginEnd = ui.dp(8) })
            }
            if (evaluation.status == ChallengeStatus.IN_PROGRESS || evaluation.status == ChallengeStatus.NOT_STARTED) {
                actions.addView(ui.button(getString(R.string.gm_cancel_challenge), tagName = "challenge_cancel_${snapshot.instanceId}") {
                    confirmCancel(snapshot.instanceId, localizedTitle)
                }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            }
            if (evaluation.status == ChallengeStatus.REACHED || evaluation.status == ChallengeStatus.EXPIRED) {
                actions.addView(ui.button(getString(R.string.gm_restart), tagName = "challenge_restart_${snapshot.instanceId}") {
                    confirmAccept(snapshot.rule)
                }, LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { if (actions.childCount > 0) leftMargin = ui.dp(8) })
            }
            if (actions.childCount > 0) card.addView(actions)
        } else if (unavailable.isNotEmpty()) {
            card.addView(ui.text(getString(R.string.gm_unavailable_note), 12f, ui.palette.muted), ui.fullWidth(top = 6))
            unavailable.forEach { reason ->
                card.addView(ui.text(getString(R.string.gm_unavailable_reason, reason), 11f, ui.palette.muted), ui.fullWidth(top = 4))
            }
            if (view.instance.state == ChallengeInstanceState.ACTIVE) {
                val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ui.dp(8), 0, 0) }
                actions.addView(ui.button(getString(R.string.gm_cancel_challenge), tagName = "challenge_cancel_${snapshot.instanceId}") {
                    confirmCancel(snapshot.instanceId, localizedTitle)
                }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
                card.addView(actions)
            }
        } else {
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ui.dp(8), 0, 0) }
            actions.addView(ui.button(getString(R.string.gm_restart), tagName = "challenge_restart_${snapshot.instanceId}") {
                confirmAccept(snapshot.rule)
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            card.addView(actions)
        }
        return card
    }

    private fun renderSuggestions(value: GamificationDashboard) {
        if (!value.state.preferences.challengesEnabled) {
            content.addView(ui.text(getString(R.string.gm_empty_suggestions), 14f, ui.palette.muted), ui.fullWidth(bottom = 8))
        }
        content.addView(ui.text(getString(R.string.gm_suggestion_history_note), 12f, ui.palette.muted), ui.fullWidth(bottom = 4))
        if (!value.history.hasEnoughHistory) {
            content.addView(ui.text(getString(R.string.gm_suggestion_insufficient_note), 12f, ui.palette.accent), ui.fullWidth(bottom = 6))
        }
        content.addView(ui.button(getString(R.string.gm_generate_suggestions), primary = true, tagName = "suggestions_generate") {
            generateSuggestions()
        }, ui.fullWidth(bottom = 8))
        if (suggestionsLoading) {
            content.addView(ui.text(getString(R.string.gm_generating), 14f, ui.palette.muted), ui.fullWidth())
            return
        }
        val list = suggestions
        if (list == null) {
            content.addView(ui.text(getString(R.string.gm_empty_suggestions), 14f, ui.palette.muted), ui.fullWidth())
            return
        }
        if (list.isEmpty()) {
            content.addView(ui.text(getString(R.string.gm_empty_suggestions), 14f, ui.palette.muted), ui.fullWidth())
            return
        }
        list.forEach { suggestion ->
            val card = ui.card()
            card.tag = "suggestion_${suggestion.rule.ruleId}"
            card.addView(ui.text(GamificationFormatting.challengeTitle(this, suggestion.rule), 16f, ui.palette.ink, true))
            val suggestionSnapshot = snapshotForPreview(suggestion.rule)
            val suggestionWindow = resolveWindow(suggestion.rule.period, LocalDate.now())
            card.addView(ui.text("${GamificationFormatting.difficultyLabel(this, suggestion.rule.difficulty)} · " +
                GamificationFormatting.goalsSummary(this, suggestionSnapshot), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            card.addView(ui.text(GamificationFormatting.challengeWindowText(this, suggestionWindow, ZoneId.systemDefault()), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            card.addView(ui.text(GamificationFormatting.challengeMedalThresholdLines(this, suggestion.rule).joinToString("\n"), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            card.addView(ui.text(
                getString(if (suggestion.historySufficient) R.string.gm_suggestion_personalized else R.string.gm_suggestion_conservative) +
                    (if (suggestion.matchesRecentSports) " · " + getString(R.string.gm_suggestion_matches_sport) else ""),
                12f, ui.palette.accent), ui.fullWidth(top = 4))
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ui.dp(8), 0, 0) }
            actions.addView(ui.button(getString(R.string.gm_accept), primary = true, tagName = "suggestion_accept_${suggestion.rule.ruleId}") {
                confirmAccept(suggestion.rule)
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginEnd = ui.dp(8) })
            actions.addView(ui.button(getString(R.string.gm_accept_template), tagName = "suggestion_save_${suggestion.rule.ruleId}") {
                if (executor.isShutdown || loading) return@button
                loading = true
                executor.execute {
                    val outcome = controller.saveCustomRule(suggestion.rule)
                    runOnUiThread {
                        loading = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (outcome) {
                            is GamificationOutcome.Success -> {
                                ui.toast(getString(R.string.gm_custom_saved))
                                reload()
                            }
                            is GamificationOutcome.Error -> ui.toast(outcome.message)
                        }
                    }
                }
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            card.addView(actions)
            content.addView(card, ui.fullWidth(bottom = 10))
        }
    }

    private fun generateSuggestions() {
        if (executor.isShutdown || suggestionsLoading) return
        suggestionsLoading = true
        render()
        executor.execute {
            val outcome = runCatching { controller.requestSuggestions() }.getOrNull()
            runOnUiThread {
                suggestionsLoading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    null -> ui.toast(getString(R.string.gm_unknown_error))
                    is GamificationOutcome.Error -> {
                        ui.toast(outcome.message)
                        render()
                    }
                    is GamificationOutcome.Success -> {
                        suggestions = outcome.value
                        render()
                    }
                }
            }
        }
    }

    private fun renderCatalog(value: GamificationDashboard) {
        val categories = listOf<String?>(null) + ChallengeCatalog.TEMPLATES.map { it.category }.distinct()
        val categoryLabels = categories.map { it?.let { raw -> GamificationFormatting.challengeCategory(this, raw) } ?: getString(R.string.gm_catalog_category_all) }
        val selectedIndex = categories.indexOf(catalogCategory).coerceAtLeast(0)
        content.addView(ui.text(getString(R.string.gm_catalog_filter, categoryLabels[selectedIndex]), 12f, ui.palette.muted))
        val spinner = Spinner(this).apply {
            minimumHeight = ui.dp(48)
            adapter = ArrayAdapter(this@ChallengesActivity, android.R.layout.simple_spinner_dropdown_item, categoryLabels)
            setSelection(selectedIndex)
            contentDescription = getString(R.string.gm_catalog_filter, categoryLabels[selectedIndex])
            tag = "catalog_category"
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val chosen = categories[position]
                    if (chosen != catalogCategory) {
                        catalogCategory = chosen
                        render()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        content.addView(spinner, ui.fullWidth(top = 2, bottom = 4))
        val supported = ChallengeCatalog.supported(validator).size
        content.addView(ui.text(getString(R.string.gm_catalog_supported_count, supported, ChallengeCatalog.TEMPLATES.size), 12f, ui.palette.muted), ui.fullWidth(bottom = 6))
        content.addView(ui.text(getString(R.string.gm_medal_no_placement), 12f, ui.palette.muted), ui.fullWidth(bottom = 8))
        val templates = ChallengeCatalog.TEMPLATES.filter { catalogCategory == null || it.category == catalogCategory }
        for (template in templates) {
            val card = ui.card()
            card.tag = "catalog_${template.catalogNumber}"
            val localizedTitle = GamificationFormatting.templateTitle(this, template)
            card.addView(ui.text("#${template.catalogNumber} · $localizedTitle", 15f, ui.palette.ink, true))
            card.addView(ui.text("${GamificationFormatting.challengeCategory(this, template.category)} · ${GamificationFormatting.difficultyLabel(this, template.rule.difficulty)}", 12f, ui.palette.muted))
            val localizedDescription = GamificationFormatting.templateDescription(this, template)
            if (localizedDescription.isNotBlank() && localizedDescription != localizedTitle) {
                card.addView(ui.text(localizedDescription, 12f, ui.palette.muted), ui.fullWidth(top = 2))
            }
            card.addView(ui.text(GamificationFormatting.goalsSummary(this, snapshotForPreview(template.rule)), 12f, ui.palette.ink), ui.fullWidth(top = 2))
            val window = resolveWindow(template.rule.period, value.today)
            card.addView(ui.text(GamificationFormatting.challengeWindowText(this, window, value.zone), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            card.addView(ui.text(GamificationFormatting.challengeMedalThresholdLines(this, template.rule).joinToString("\n"), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            val capability = template.capability(validator)
            if (!capability.supported) {
                card.addView(ui.text(getString(R.string.gm_capability_unsupported,
                    getString(R.string.gm_catalog_unsupported_reason) + " " + capability.reasons.joinToString("; ")),
                    12f, ui.palette.accent), ui.fullWidth(top = 4))
            } else {
                card.addView(ui.button(getString(R.string.gm_accept), primary = true, tagName = "catalog_accept_${template.catalogNumber}") {
                    confirmAccept(template.rule)
                }, ui.fullWidth(top = 6))
            }
            content.addView(card, ui.fullWidth(bottom = 8))
        }
    }

    private fun renderCustom(value: GamificationDashboard) {
        if (!value.state.preferences.challengesEnabled) {
            content.addView(ui.text(getString(R.string.gm_empty_custom), 14f, ui.palette.muted), ui.fullWidth(bottom = 8))
        }
        content.addView(ui.sectionTitle(getString(R.string.gm_custom_title), "custom_builder"))
        val card = ui.card()
        val titleField = ui.inputField(getString(R.string.gm_custom_name), customTitle.ifBlank { getString(R.string.gm_custom_name_default) }, numeric = false)
        titleField.second.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        titleField.second.doAfterTextChanged { editable ->
            customTitle = editable?.toString().orEmpty()
        }
        card.addView(titleField.first, ui.fullWidth())
        card.addView(ui.text(getString(R.string.gm_custom_period), 12f, ui.palette.muted), ui.fullWidth(top = 6))
        val periodKinds = listOf(PeriodKind.DAY, PeriodKind.WEEKEND, PeriodKind.WEEK, PeriodKind.MONTH, PeriodKind.QUARTER, PeriodKind.YEAR, PeriodKind.CUSTOM)
        val periodLabels = listOf(R.string.gm_custom_period_day, R.string.gm_custom_period_weekend, R.string.gm_custom_period_week,
            R.string.gm_custom_period_month, R.string.gm_custom_period_quarter, R.string.gm_custom_period_year, R.string.gm_custom_period_custom)
            .map { getString(it) }
        val periodSpinner = Spinner(this).apply {
            minimumHeight = ui.dp(48)
            adapter = ArrayAdapter(this@ChallengesActivity, android.R.layout.simple_spinner_dropdown_item, periodLabels)
            setSelection(periodKinds.indexOf(customPeriod).coerceAtLeast(0))
            contentDescription = getString(R.string.gm_custom_period)
            tag = "custom_period"
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (customPeriod != periodKinds[position]) {
                        customPeriod = periodKinds[position]
                        render()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        card.addView(periodSpinner, ui.fullWidth(top = 2))
        if (customPeriod == PeriodKind.CUSTOM) {
            val dates = ui.horizontal()
            dates.addView(ui.button("${getString(R.string.gm_custom_start)}: ${GamificationFormatting.formatDate(this, customStart)}", tagName = "custom_start_date") {
                pickDate(customStart) { chosen -> customStart = chosen; if (!customEnd.isAfter(customStart)) customEnd = customStart.plusDays(1); renderCustom(value) }
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginEnd = ui.dp(6) })
            dates.addView(ui.button("${getString(R.string.gm_custom_end)}: ${GamificationFormatting.formatDate(this, customEnd)}", tagName = "custom_end_date") {
                pickDate(customEnd) { chosen -> customEnd = chosen; renderCustom(value) }
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            card.addView(dates, ui.fullWidth(top = 6))
        }
        card.addView(ui.text(getString(R.string.gm_custom_goals), 13f, ui.palette.ink, true), ui.fullWidth(top = 8))
        if (customGoals.isEmpty()) {
            card.addView(ui.text(getString(R.string.gm_custom_no_goals), 12f, ui.palette.muted), ui.fullWidth(top = 2))
        }
        customGoals.forEachIndexed { index, goal ->
            val row = ui.horizontal()
            row.addView(ui.text(GamificationFormatting.progressLine(this, goal,
                GoalProgress(goal.id, goal.kind, 0.0, goal.target, false, 0.0, false), index), 12f, ui.palette.ink),
                LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ui.button(getString(R.string.gm_custom_remove), tagName = "custom_goal_remove_$index") {
                customGoals.removeAt(index)
                renderCustom(value)
            }, LinearLayout.LayoutParams(-2, ui.dp(48)))
            card.addView(row, ui.fullWidth(top = 4))
        }
        card.addView(ui.button(getString(R.string.gm_custom_add_goal), tagName = "custom_add_goal") {
            showGoalDialog(value)
        }, ui.fullWidth(top = 6))
        val repeatSwitch = ui.switchRow(getString(R.string.gm_custom_repeat), customRepeat, "custom_repeat")
        repeatSwitch.setOnCheckedChangeListener { _, checked ->
            if (customRepeat != checked) {
                customRepeat = checked
                render()
            }
        }
        card.addView(repeatSwitch, ui.fullWidth(top = 6))
        card.addView(ui.text(getString(R.string.gm_custom_repeat_note), 11f, ui.palette.muted), ui.fullWidth())

        val preview = buildCustomRule(titleField.second.text.toString(), report = false)
        val previewCard = ui.card()
        previewCard.addView(ui.text(getString(R.string.gm_custom_preview), 13f, ui.palette.ink, true))
        if (preview.errors.isNotEmpty()) {
            previewCard.addView(ui.text(getString(R.string.gm_custom_validation_failed, preview.errors.joinToString("; ")), 12f, ui.palette.pulse), ui.fullWidth(top = 4))
        } else if (preview.rule != null) {
            val rule = preview.rule
            previewCard.addView(ui.text(rule.title, 14f, ui.palette.ink, true), ui.fullWidth(top = 2))
            previewCard.addView(ui.text(GamificationFormatting.goalsSummary(this, snapshotForPreview(rule)), 12f, ui.palette.ink), ui.fullWidth(top = 2))
            previewCard.addView(ui.text(GamificationFormatting.challengeWindowText(this, resolveWindow(rule.period, value.today), value.zone), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            previewCard.addView(ui.text(GamificationFormatting.challengeMedalThresholdLines(this, rule).joinToString("\n"), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ui.dp(8), 0, 0) }
            actions.addView(ui.button(getString(R.string.gm_custom_start_action), primary = true, tagName = "custom_start") {
                confirmAccept(rule)
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginEnd = ui.dp(8) })
            actions.addView(ui.button(getString(R.string.gm_custom_save_template), tagName = "custom_save_template") {
                saveCustomRule(rule)
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            previewCard.addView(actions)
        }
        card.addView(previewCard, ui.fullWidth(top = 8))
        content.addView(card, ui.fullWidth(bottom = 10))

        content.addView(ui.sectionTitle(getString(R.string.gm_section_saved_rules), "custom_saved_rules"))
        if (value.state.customRules.isEmpty()) {
            content.addView(ui.text(getString(R.string.gm_empty_custom), 14f, ui.palette.muted), ui.fullWidth())
        }
        value.state.customRules.forEach { rule ->
            val saved = ui.card()
            val unavailable = rule.unavailableReasons
            if (unavailable.isNotEmpty()) saved.tag = "custom_rule_unavailable_${rule.ruleId}"
            saved.addView(ui.text(rule.title, 15f, ui.palette.ink, true))
            saved.addView(ui.text(GamificationFormatting.goalsSummary(this, snapshotForPreview(rule)), 12f, ui.palette.muted), ui.fullWidth(top = 2))
            if (unavailable.isNotEmpty()) {
                saved.addView(ui.text(getString(R.string.gm_status_unavailable), 12f, ui.palette.muted, true), ui.fullWidth(top = 4))
                saved.addView(ui.text(getString(R.string.gm_unavailable_note), 12f, ui.palette.muted), ui.fullWidth(top = 2))
                unavailable.forEach { reason ->
                    saved.addView(ui.text(getString(R.string.gm_unavailable_reason, reason), 11f, ui.palette.muted), ui.fullWidth(top = 2))
                }
            }
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ui.dp(8), 0, 0) }
            if (unavailable.isEmpty()) {
                actions.addView(ui.button(getString(R.string.gm_accept), primary = true) { confirmAccept(rule) },
                    LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginEnd = ui.dp(8) })
            }
            actions.addView(ui.button(getString(R.string.gm_custom_delete)) {
                if (executor.isShutdown || loading) return@button
                loading = true
                executor.execute {
                    val outcome = controller.removeCustomRule(rule.ruleId)
                    runOnUiThread {
                        loading = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (outcome) {
                            is GamificationOutcome.Success -> { ui.toast(getString(R.string.gm_custom_deleted)); reload() }
                            is GamificationOutcome.Error -> ui.toast(outcome.message)
                        }
                    }
                }
            }, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
            saved.addView(actions)
            content.addView(saved, ui.fullWidth(bottom = 8))
        }
    }

    private fun renderMedals(value: GamificationDashboard) {
        val reached = value.activeChallenges().mapNotNull { view -> view.evaluation?.takeIf { it.status == ChallengeStatus.REACHED }?.let { view to it } }
        val gold = reached.count { it.second.medal == MedalTier.GOLD }
        val silver = reached.count { it.second.medal == MedalTier.SILVER }
        val bronze = reached.count { it.second.medal == MedalTier.BRONZE }
        val legend = ui.card()
        val medalRow = ui.horizontal()
        listOf(MedalTier.GOLD to gold, MedalTier.SILVER to silver, MedalTier.BRONZE to bronze).forEach { (tier, count) ->
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            column.addView(ChallengeMedalView(this).apply {
                setMedal(tier)
                contentDescription = getString(R.string.gm_challenge_medal_label) + " " + GamificationFormatting.tierLabel(this@ChallengesActivity, tier)
            }, LinearLayout.LayoutParams(ui.dp(72), ui.dp(72)))
            column.addView(ui.text("${GamificationFormatting.tierLabel(this, tier)}: $count", 13f, ui.palette.ink, true))
            medalRow.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
        }
        legend.addView(medalRow)
        legend.addView(ui.text(getString(R.string.gm_medal_no_placement), 12f, ui.palette.muted), ui.fullWidth(top = 6))
        content.addView(legend, ui.fullWidth(bottom = 10))
        if (reached.isEmpty()) {
            content.addView(ui.text(getString(R.string.gm_empty_medals), 14f, ui.palette.muted), ui.fullWidth())
            return
        }
        reached.forEach { (view, evaluation) ->
            val item = ui.card()
            val row = ui.horizontal()
            row.addView(ChallengeMedalView(this).apply {
                setMedal(evaluation.medal)
                contentDescription = GamificationFormatting.tierLabel(this@ChallengesActivity, evaluation.medal)
            }, LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)).apply { marginEnd = ui.dp(10) })
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(ui.text(GamificationFormatting.challengeTitle(this, evaluation.snapshot.rule), 15f, ui.palette.ink, true))
            column.addView(ui.text(GamificationFormatting.tierLabel(this, evaluation.medal) + " · " +
                GamificationFormatting.periodText(this, evaluation), 12f, ui.palette.muted))
            row.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
            item.addView(row)
            item.addView(ui.button(getString(R.string.gm_share), primary = true) { shareChallenge(evaluation) }, ui.fullWidth(top = 6))
            content.addView(item, ui.fullWidth(bottom = 8))
        }
    }

    private fun shareChallenge(evaluation: ChallengeEvaluation) {
        val content = GamificationFormatting.challengeShareContent(this, evaluation)
        GamificationShareImage.shareChallenge(this, content) {
            ui.toast(getString(R.string.gm_share_failed))
        }
    }

    private fun confirmAccept(rule: ChallengeRule) {
        if (rule.unavailableReasons.isNotEmpty()) {
            ui.toast(getString(R.string.gm_unavailable_note))
            return
        }
        val errors = validator.validate(rule)
        if (errors.isNotEmpty()) {
            ui.toast(getString(R.string.gm_custom_validation_failed, errors.joinToString("; ")))
            return
        }
        val capability = validator.capability(rule)
        if (!capability.supported) {
            ui.toast(getString(R.string.gm_capability_unsupported, capability.reasons.joinToString("; ")))
            return
        }
        val window = resolveWindow(rule.period, LocalDate.now())
        val message = GamificationFormatting.challengePreviewText(this, rule, window, ZoneId.systemDefault())
        val messageView = TextView(this).apply {
            text = message
            textSize = 14f
            setTextColor(ui.palette.ink)
            setLineSpacing(ui.dp(2).toFloat(), 1f)
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8))
            tag = "accept_preview_details"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.gm_accept_confirm_title)
            .setView(ScrollView(this).apply { addView(messageView) })
            .setNegativeButton(R.string.gm_cancel, null)
            .setNeutralButton(R.string.gm_accept_template, null)
            .setPositiveButton(R.string.gm_accept, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                accept(rule, saveTemplate = false)
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                accept(rule, saveTemplate = true)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun accept(rule: ChallengeRule, saveTemplate: Boolean) {
        if (executor.isShutdown || loading) return
        loading = true
        executor.execute {
            val outcome = controller.acceptRule(rule, saveTemplate)
            runOnUiThread {
                loading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    is GamificationOutcome.Success -> {
                        ui.toast(getString(R.string.gm_accept_done))
                        tab = Tab.OVERVIEW
                        rebuildTabs()
                        reload()
                    }
                    is GamificationOutcome.Error -> ui.toast(getString(R.string.gm_accept_failed, outcome.message))
                }
            }
        }
    }

    private fun confirmCancel(instanceId: String, title: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.gm_cancel_confirm_title)
            .setMessage(getString(R.string.gm_cancel_confirm_message) + "\n\n" + title)
            .setNegativeButton(R.string.gm_cancel, null)
            .setPositiveButton(R.string.gm_cancel_challenge) { _, _ ->
                if (executor.isShutdown || loading) return@setPositiveButton
                loading = true
                executor.execute {
                    val outcome = controller.cancelInstance(instanceId)
                    runOnUiThread {
                        loading = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (outcome) {
                            is GamificationOutcome.Success -> { ui.toast(getString(R.string.gm_cancel_done)); reload() }
                            is GamificationOutcome.Error -> ui.toast(outcome.message)
                        }
                    }
                }
            }.show()
    }

    private fun saveCustomRule(rule: ChallengeRule) {
        if (executor.isShutdown || loading) return
        loading = true
        executor.execute {
            val outcome = controller.saveCustomRule(rule)
            runOnUiThread {
                loading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    is GamificationOutcome.Success -> { ui.toast(getString(R.string.gm_custom_saved)); reload() }
                    is GamificationOutcome.Error -> ui.toast(outcome.message)
                }
            }
        }
    }

    private fun showGoalDialog(value: GamificationDashboard) {
        val dialogUi = GamificationUi(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dialogUi.dp(18), dialogUi.dp(8), dialogUi.dp(18), dialogUi.dp(8))
        }
        val kinds = listOf(
            GoalKind.ACTIVITY_COUNT, GoalKind.TOTAL_DISTANCE_METERS, GoalKind.TOTAL_DURATION_SECONDS,
            GoalKind.ACTIVE_CALORIES_KCAL, GoalKind.STEPS, GoalKind.DISTINCT_SPORTS,
            GoalKind.DISTINCT_ACTIVE_DAYS, GoalKind.SPORTS_WITH_MIN_ACTIVITIES, GoalKind.SINGLE_ACTIVITY_THRESHOLD,
        )
        val kindLabels = kinds.map { getString(when (it) {
            GoalKind.ACTIVITY_COUNT -> R.string.gm_goal_activity_count
            GoalKind.TOTAL_DISTANCE_METERS -> R.string.gm_goal_distance
            GoalKind.TOTAL_DURATION_SECONDS -> R.string.gm_goal_duration
            GoalKind.ACTIVE_CALORIES_KCAL -> R.string.gm_goal_calories
            GoalKind.STEPS -> R.string.gm_goal_steps
            GoalKind.DISTINCT_SPORTS -> R.string.gm_goal_distinct_sports
            GoalKind.DISTINCT_ACTIVE_DAYS -> R.string.gm_goal_active_days
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> R.string.gm_goal_sports_each
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> R.string.gm_goal_single_activity
        }) }
        layout.addView(ui.text(getString(R.string.gm_custom_goal_kind), 12f, ui.palette.muted))
        val kindSpinner = Spinner(this).apply {
            minimumHeight = ui.dp(48)
            adapter = ArrayAdapter(this@ChallengesActivity, android.R.layout.simple_spinner_dropdown_item, kindLabels)
            contentDescription = getString(R.string.gm_custom_goal_kind)
        }
        layout.addView(kindSpinner, ui.fullWidth(top = 2))
        layout.addView(ui.text(getString(R.string.gm_custom_goal_sport), 12f, ui.palette.muted), ui.fullWidth(top = 6))
        val sports = listOf<Int?>(null) + CapabilityCatalog.SUPPORTED_SPORTS.sortedBy { SportCatalog.label(this@ChallengesActivity, it) }
        val sportLabels = sports.map { if (it == null) getString(R.string.gm_custom_goal_sport_any) else SportCatalog.label(this@ChallengesActivity, it) }
        val sportSpinner = Spinner(this).apply {
            minimumHeight = ui.dp(48)
            adapter = ArrayAdapter(this@ChallengesActivity, android.R.layout.simple_spinner_dropdown_item, sportLabels)
            contentDescription = getString(R.string.gm_custom_goal_sport)
        }
        layout.addView(sportSpinner, ui.fullWidth(top = 2))
        val targetField = ui.inputField(getString(R.string.gm_custom_goal_target), "")
        targetField.second.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        layout.addView(targetField.first, ui.fullWidth(top = 6))
        val perSportField = ui.inputField(getString(R.string.gm_custom_goal_per_sport), "2")
        layout.addView(perSportField.first, ui.fullWidth(top = 6))
        layout.addView(ui.text(getString(R.string.gm_custom_goal_single_metric), 12f, ui.palette.muted), ui.fullWidth(top = 6))
        val singleMetrics = listOf(SingleActivityMetric.DISTANCE_METERS, SingleActivityMetric.DURATION_SECONDS)
        val singleMetricSpinner = Spinner(this).apply {
            minimumHeight = ui.dp(48)
            adapter = ArrayAdapter(this@ChallengesActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf(getString(R.string.gm_custom_single_distance), getString(R.string.gm_custom_single_duration)))
            contentDescription = getString(R.string.gm_custom_goal_single_metric)
        }
        layout.addView(singleMetricSpinner, ui.fullWidth(top = 2))
        val minDurationField = ui.inputField(getString(R.string.gm_custom_goal_min_duration), "")
        minDurationField.second.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        layout.addView(minDurationField.first, ui.fullWidth(top = 6))
        val minDistanceField = ui.inputField(getString(R.string.gm_custom_goal_min_distance), "")
        minDistanceField.second.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        layout.addView(minDistanceField.first, ui.fullWidth(top = 6))

        fun refreshTargetLabel() {
            val kind = kinds[kindSpinner.selectedItemPosition]
            val metric = singleMetrics[singleMetricSpinner.selectedItemPosition]
            val label = when (kind) {
                GoalKind.TOTAL_DISTANCE_METERS -> getString(R.string.gm_custom_goal_target_km)
                GoalKind.TOTAL_DURATION_SECONDS -> getString(R.string.gm_custom_goal_target_min)
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> if (metric == SingleActivityMetric.DISTANCE_METERS) {
                    getString(R.string.gm_custom_goal_target_km)
                } else getString(R.string.gm_custom_goal_target_min)
                GoalKind.ACTIVITY_COUNT, GoalKind.DISTINCT_SPORTS, GoalKind.DISTINCT_ACTIVE_DAYS,
                GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> getString(R.string.gm_custom_goal_target_count)
                else -> getString(R.string.gm_custom_goal_target)
            }
            (targetField.first.getChildAt(0) as? TextView)?.text = label
            targetField.second.contentDescription = label
        }
        val labelListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = refreshTargetLabel()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        kindSpinner.onItemSelectedListener = labelListener
        singleMetricSpinner.onItemSelectedListener = labelListener
        refreshTargetLabel()

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.gm_custom_add_goal)
            .setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton(R.string.gm_cancel, null)
            .setPositiveButton(R.string.gm_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val kind = kinds[kindSpinner.selectedItemPosition]
                val sport = sports[sportSpinner.selectedItemPosition]
                val rawTarget = targetField.second.text.toString().trim().replace(',', '.').toDoubleOrNull()
                val perSport = perSportField.second.text.toString().trim().toIntOrNull()
                if (rawTarget == null || rawTarget <= 0.0 || !rawTarget.isFinite()) {
                    ui.toast(getString(R.string.gm_custom_goal_invalid)); return@setOnClickListener
                }
                var optionalInvalid = false
                fun optionalPositive(field: EditText): Double? {
                    val raw = field.text.toString().trim().replace(',', '.')
                    if (raw.isEmpty()) return null
                    val parsed = raw.toDoubleOrNull()
                    if (parsed == null || !parsed.isFinite() || parsed <= 0.0) {
                        optionalInvalid = true
                        return null
                    }
                    return parsed
                }
                val minDurationMinutes = optionalPositive(minDurationField.second)
                val minDistanceKm = optionalPositive(minDistanceField.second)
                if (optionalInvalid) {
                    ui.toast(getString(R.string.gm_custom_goal_invalid)); return@setOnClickListener
                }
                var singleMetric: SingleActivityMetric? = null
                if (kind == GoalKind.SINGLE_ACTIVITY_THRESHOLD) {
                    if (sport == null) { ui.toast(getString(R.string.gm_custom_goal_invalid)); return@setOnClickListener }
                    singleMetric = singleMetrics[singleMetricSpinner.selectedItemPosition]
                }
                if (kind == GoalKind.SPORTS_WITH_MIN_ACTIVITIES && (perSport == null || perSport < 1)) {
                    ui.toast(getString(R.string.gm_custom_goal_invalid)); return@setOnClickListener
                }
                val transformedTarget = ChallengeInputUnits.targetValue(kind, rawTarget, singleMetric)
                var nextCounter = customGoalCounter + 1
                while (customGoals.any { it.id == "g$nextCounter" }) nextCounter++
                customGoalCounter = nextCounter
                val goal = GoalSpec(
                    id = "g$nextCounter",
                    kind = kind,
                    target = transformedTarget,
                    sports = sport?.let { setOf(it) } ?: emptySet(),
                    singleActivityMetric = singleMetric,
                    perSportMinActivities = if (kind == GoalKind.SPORTS_WITH_MIN_ACTIVITIES) perSport else null,
                    minActivityDurationSeconds = ChallengeInputUnits.minimumDurationSeconds(minDurationMinutes),
                    minActivityDistanceMeters = ChallengeInputUnits.minimumDistanceMeters(minDistanceKm),
                )
                val probe = ChallengeRule(
                    ruleId = "custom-pending",
                    category = "Eigene",
                    title = customTitle.ifBlank { getString(R.string.gm_custom_name_default) },
                    description = "Vorschau",
                    period = periodSpecFor(customPeriod, customStart, customEnd),
                    goals = customGoals + goal,
                )
                if (validator.validate(probe).isNotEmpty()) {
                    ui.toast(getString(R.string.gm_custom_goal_invalid)); return@setOnClickListener
                }
                customGoals.add(goal)
                dialog.dismiss()
                renderCustom(value)
            }
        }
        goalDialog = dialog
        dialog.show()
    }

    private data class CustomBuild(val rule: ChallengeRule?, val errors: List<String>)

    private fun buildCustomRule(rawTitle: String, report: Boolean): CustomBuild {
        val title = rawTitle.trim().ifBlank { getString(R.string.gm_custom_name_default) }
        val errors = ArrayList<String>()
        if (customGoals.isEmpty()) errors += getString(R.string.gm_custom_goal_empty)
        val period = periodSpecFor(customPeriod, customStart, customEnd)
        if (customRepeat && customPeriod == PeriodKind.CUSTOM) errors += getString(R.string.gm_custom_repeat_error)
        val repetition = if (customRepeat) {
            RepetitionSpec(enabled = true, interval = if (customPeriod == PeriodKind.CUSTOM) PeriodKind.MONTH else customPeriod, maxInstances = 3)
        } else RepetitionSpec()
        val base = ChallengeRule(
            schemaVersion = ChallengeRule.SCHEMA_VERSION,
            ruleId = "custom-pending",
            templateId = null,
            catalogNumber = null,
            category = getString(R.string.gm_custom_title),
            title = title,
            description = title,
            period = period,
            goals = customGoals.toList(),
            medals = ChallengeMedalPolicy.feasibleMedals(
                goals = customGoals.toList(),
                windowDays = ChallengeFeasibility.windowDays(period),
                capabilities = CapabilityCatalog.PRODUCTION,
            ),
            difficulty = Difficulty.NORMAL,
            repetition = repetition,
        )
        val id = ChallengeGenerator.customRuleId(title, base)
        val rule = base.copy(ruleId = id, description = "${title} (${getString(R.string.gm_custom_title)})")
        val structural = validator.validate(rule)
        errors += structural
        if (structural.isEmpty()) {
            val capability = validator.capability(rule)
            if (!capability.supported) errors += capability.reasons
        }
        if (report && errors.isNotEmpty()) ui.toast(getString(R.string.gm_custom_validation_failed, errors.joinToString("; ")))
        return CustomBuild(if (errors.isEmpty()) rule else null, errors)
    }

    private fun periodSpecFor(kind: PeriodKind, start: LocalDate, endInclusive: LocalDate): PeriodSpec =
        if (kind == PeriodKind.CUSTOM) PeriodSpec.custom(start, if (endInclusive.isAfter(start)) endInclusive else start.plusDays(1))
        else PeriodSpec(kind)

    private fun snapshotForPreview(rule: ChallengeRule): ChallengeSnapshot = ChallengeSnapshot(
        instanceId = if (ChallengeRule.isValidId(rule.ruleId)) rule.ruleId else "custom-preview",
        schemaVersion = rule.schemaVersion,
        rule = rule,
        window = resolveWindow(rule.period, LocalDate.now()),
        zoneId = java.time.ZoneId.systemDefault().id,
        acceptedAtEpochMs = 0L,
    )

    private fun resolveWindow(period: PeriodSpec, today: LocalDate): CalendarWindow =
        CalendarWindows.resolve(period, today)

    private fun pickDate(initial: LocalDate, onPicked: (LocalDate) -> Unit) {
        DatePickerDialog(this, { _, year, month, day -> onPicked(LocalDate.of(year, month + 1, day)) },
            initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
    }
}
