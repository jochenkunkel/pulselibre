package de.pulselibre

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat

/**
 * Shared foldable tiles – one tile per group, a nested tile per sub-group.
 * All look and behaviour lives here (no per-call formatting): background, corner radius, padding, heading size,
 * "+"/"−" marker, 48 dp touch target, TalkBack state and the persisted open/closed state.
 */
internal object FoldTiles {
    enum class Level(val textSp: Float, val cornerDp: Int, val padDp: Int, val gapDp: Int) {
        GROUP(DesignTokens.GROUP_TITLE_SP, DesignTokens.GROUP_CORNER_DP, DesignTokens.GROUP_PAD_DP, DesignTokens.GROUP_GAP_DP),
        SUB(DesignTokens.SUB_TITLE_SP, DesignTokens.SUB_CORNER_DP, DesignTokens.SUB_PAD_DP, DesignTokens.SUB_GAP_DP),
        DETAIL(DesignTokens.DETAIL_TITLE_SP, DesignTokens.DETAIL_CORNER_DP, DesignTokens.DETAIL_PAD_DP, DesignTokens.DETAIL_GAP_DP)
    }

    class Tile(val root: LinearLayout, val header: TextView, val body: LinearLayout) {
        val isOpen get() = body.visibility == View.VISIBLE
    }

    const val PREFS = "device_groups"

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun marker(expanded: Boolean) = if (expanded) "−" else "+"

    /** Layout params for a tile in its parent: full width, the level's gap below (group) or above (sub-group). */
    fun params(context: Context, level: Level) = LinearLayout.LayoutParams(-1, -2).apply {
        val gap = dp(context, level.gapDp)
        if (level == Level.GROUP) bottomMargin = gap else topMargin = gap
    }

    /** Shared tile surface for a direct action or status row that must not turn into a fold. */
    fun style(context: Context, view: View, level: Level) {
        val palette = AppPalette.of(context)
        val pad = dp(context, level.padDp)
        view.setPadding(pad, dp(context, 2), pad, pad / 2)
        view.background = GradientDrawable().apply {
            setColor(if (level == Level.GROUP) palette.card else palette.tinted)
            cornerRadius = dp(context, level.cornerDp).toFloat()
            setStroke(dp(context, 1), palette.track)
        }
    }

    /**
     * Creates a tile; the caller adds [Tile.root] to its parent (with [params]) and its content to [Tile.body].
     * [tag] names the header ("<tag>") and the body ("<tag>_body") for tests and accessibility tools.
     */
    fun create(context: Context, key: String, title: CharSequence, openByDefault: Boolean, level: Level, tag: String,
               prefs: SharedPreferences = prefs(context),
               headerLayout: (TextView) -> View = { it },
               onToggle: (LinearLayout, Boolean) -> Unit = { _, _ -> }): Tile {
        val palette = AppPalette.of(context)
        val open = prefs.getBoolean(key, openByDefault)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; this.tag = "${tag}_body"
            visibility = if (open) View.VISIBLE else View.GONE
        }
        val header = TextView(context).apply {
            DesignTokens.heading(this, level.textSp, palette.ink)
            minHeight = dp(context, 48); gravity = Gravity.CENTER_VERTICAL
            isClickable = true; isFocusable = true; this.tag = tag; contentDescription = title
        }
        fun show(nowOpen: Boolean) {
            header.text = android.text.TextUtils.concat(marker(nowOpen), "  ", title)
            ViewCompat.setStateDescription(header, context.getString(if (nowOpen) R.string.dev_group_open else R.string.dev_group_closed))
        }
        show(open)
        header.setOnClickListener {
            val nowOpen = body.visibility != View.VISIBLE
            body.visibility = if (nowOpen) View.VISIBLE else View.GONE
            show(nowOpen)
            prefs.edit().putBoolean(key, nowOpen).apply()
            onToggle(body, nowOpen)
        }
        val pad = dp(context, level.padDp)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            style(context, this, level)
            addView(headerLayout(header), LinearLayout.LayoutParams(-1, -2))
            addView(body, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = pad / 2 })
        }
        return Tile(root, header, body)
    }

    private fun dp(context: Context, v: Int) = (v * context.resources.displayMetrics.density + 0.5f).toInt()
}
