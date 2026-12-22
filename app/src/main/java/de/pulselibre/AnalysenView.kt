package de.pulselibre

import android.content.Context
import android.graphics.Typeface
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnNextLayout

/**
 * Main tab "Analysen" (#227): five module groups as section header + cards. The only computed content is the existing
 * [TrendCardView] (single instance, no duplicated calculations); every other module is an honest status card.
 */
internal class AnalysenView(
    context: Context,
    private val goHistory: () -> Unit,
    /** Called with the y offset (inside this view) of the trend block so the host can scroll there. */
    private val reveal: (Int) -> Unit
) : LinearLayout(context) {
    private val palette = AppPalette.of(context)
    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private val trendBlock = TrendCardView(context)
    private val foldPrefs = context.getSharedPreferences("analysis_groups", Context.MODE_PRIVATE)
    private lateinit var heartTile: FoldTiles.Tile

    init {
        orientation = VERTICAL; tag = "analysen_view"
        addView(TextView(context).apply { text = context.getString(R.string.an_title); DesignTokens.heading(this, DesignTokens.TAB_TITLE_SP, palette.ink) })
        addView(TextView(context).apply {
            text = context.getString(R.string.an_intro)
            textSize = DesignTokens.DESCRIPTION_SP; setTextColor(palette.muted); setPadding(0, dp(4), 0, dp(8))
        })
        val science = FoldTiles.create(context, "science", context.getString(R.string.sd_title), true,
            FoldTiles.Level.GROUP, "analysis_science_group", foldPrefs)
        val scienceReadPort = HistoricalObservationRepository(context.applicationContext).scienceDashboardReadPort()
        science.body.addView(ScienceDashboardView(context, scienceReadPort, showTitle = false), LayoutParams(-1, -2))
        addView(science.root, FoldTiles.params(context, FoldTiles.Level.GROUP))
        AnalysisCatalog.byCategory().forEach { (category, modules) ->
            val title = "%02d · %s".format(category.number, DomainText.tr(context, category.title))
            val tile = FoldTiles.create(context, "category_${category.name}", title, category == AnalysisCatalog.Category.HEART,
                FoldTiles.Level.GROUP, "analysis_group_${category.number}", foldPrefs)
            tile.header.contentDescription = context.getString(R.string.an_group_cd, category.number.toString(), DomainText.tr(context, category.title), DomainText.tr(context, category.subtitle))
            tile.body.addView(TextView(context).apply { text = DomainText.tr(context, category.subtitle); textSize = 12f; setTextColor(palette.muted); setPadding(0, 0, 0, dp(6)) })
            modules.forEach { tile.body.addView(card(it), FoldTiles.params(context, FoldTiles.Level.SUB)) }
            if (category == AnalysisCatalog.Category.HEART) {
                heartTile = tile
                tile.body.addView(trendBlock, FoldTiles.params(context, FoldTiles.Level.SUB))
            }
            addView(tile.root, FoldTiles.params(context, FoldTiles.Level.GROUP))
        }
    }

    /** An inline link may target a collapsed category; expand it and use the real descendant offset. */
    private fun revealTrend() {
        fun scrollToTrend() {
            val bounds = Rect(0, 0, trendBlock.width, trendBlock.height)
            offsetDescendantRectToMyCoords(trendBlock, bounds)
            reveal(bounds.top)
        }
        if (!heartTile.isOpen) {
            doOnNextLayout { scrollToTrend() }
            heartTile.header.performClick()
        } else scrollToTrend()
    }

    private fun chipColor(a: AnalysisCatalog.Availability) = when (a) {
        AnalysisCatalog.Availability.AVAILABLE -> palette.accent
        AnalysisCatalog.Availability.PARTIAL -> palette.indicator
        AnalysisCatalog.Availability.UNAVAILABLE -> palette.muted
    }

    private fun card(m: AnalysisCatalog.Module): View = LinearLayout(context).apply {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56); tag = "analysis_module_${m.id.name}"
        FoldTiles.style(context, this, FoldTiles.Level.SUB)
        val clickable = m.route != AnalysisCatalog.Route.NONE
        isClickable = clickable; isFocusable = true
        contentDescription = context.getString(R.string.an_module_cd, DomainText.tr(context, m.title), DomainText.tr(context, m.availability.label), DomainText.tr(context, m.note)) + if (clickable) context.getString(R.string.an_tap_open) else ""
        addView(PlIcon.view(context, m.icon, 24, if (clickable) palette.accent else palette.muted), LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        texts.addView(TextView(context).apply { text = DomainText.tr(context, m.title); DesignTokens.heading(this, DesignTokens.SUB_TITLE_SP, if (clickable) palette.ink else palette.muted)
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_FULL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO })
        texts.addView(TextView(context).apply { text = DomainText.tr(context, m.note); textSize = DesignTokens.DESCRIPTION_SP; setTextColor(palette.muted)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO })
        addView(texts, LayoutParams(0, -2, 1f))
        addView(TextView(context).apply {
            text = DomainText.tr(context, m.availability.label); textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(chipColor(m.availability))
            gravity = Gravity.END; setPadding(dp(8), 0, 0, 0); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(92), -2))
        if (clickable) setOnClickListener {
            when (m.route) {
                AnalysisCatalog.Route.INLINE -> revealTrend()
                AnalysisCatalog.Route.HISTORY -> goHistory()
                AnalysisCatalog.Route.METHODS -> DialogProbe.track(AlertDialog.Builder(context)
                    .setTitle(context.getString(R.string.an_methods_title)).setMessage(DomainText.tr(context, AnalysisCatalog.METHODS_TEXT))
                    .setPositiveButton(context.getString(R.string.action_close), null).create()).show()
                AnalysisCatalog.Route.NONE -> Unit
            }
        }
    }
}
