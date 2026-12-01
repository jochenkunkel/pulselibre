package de.pulselibre

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.roundToInt

/** Logo and text form a single brand block. Align actual capital glyphs, not Android font padding. */
internal class HeaderBrandView(context: Context, val logo: PulseLogoView) : ViewGroup(context) {
    val title = TextView(context).apply {
        text = "PulseLibre"; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE)
        includeFontPadding = false; setSingleLine(true); tag = "header_brand_title"
    }
    val tagline = TextView(context).apply {
        text = context.getString(R.string.main_tagline); setTextColor(Color.parseColor("#E9E1F7"))
        includeFontPadding = false; setSingleLine(true); tag = "header_brand_tagline"
    }
    private val density get() = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private var logoTop = 0
    private var titleTop = 0
    private var taglineTop = 0
    private var logoSize = 0
    private var textStart = 0
    private val titleGlyph = Rect()
    private val taglineGlyph = Rect()

    init {
        tag = "header_brand"
        clipChildren = false
        logo.tag = "header_brand_logo"
        addView(logo); addView(title); addView(tagline)
    }

    fun onPage(onPage: Boolean, palette: AppPalette) {
        title.setTextColor(if (onPage) palette.ink else Color.WHITE)
        tagline.setTextColor(if (onPage) palette.muted else Color.parseColor("#E9E1F7"))
    }

    private fun fit(view: TextView, maxSp: Float, available: Int) {
        val maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, maxSp, resources.displayMetrics)
        val natural = android.text.TextPaint(view.paint).apply { textSize = maxPx }.measureText(view.text.toString())
        val fitted = if (natural > available - 1) maxPx * (available - 1).coerceAtLeast(1) / natural else maxPx
        if (view.textSize != fitted) view.setTextSize(TypedValue.COMPLEX_UNIT_PX, fitted)
        view.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val minimumLogo = dp(38)
        logoSize = minimumLogo
        // At larger font scales the logo may grow with the text; the status controls retain their independent targets.
        repeat(3) {
            textStart = logoSize + dp(8)
            val textWidth = (width - textStart - dp(4)).coerceAtLeast(1)
            fit(title, 24f, textWidth)
            fit(tagline, 11.5f, textWidth)
            title.paint.getTextBounds("P", 0, 1, titleGlyph)
            val initial = tagline.text.toString().firstOrNull()?.toString() ?: "D"
            tagline.paint.getTextBounds(initial, 0, initial.length, taglineGlyph)
            val required = -titleGlyph.top + taglineGlyph.height() + dp(4)
            logoSize = maxOf(minimumLogo, required).coerceAtMost(maxOf(minimumLogo, (width * .3f).roundToInt()))
        }
        textStart = logoSize + dp(8)
        val textWidth = (width - textStart - dp(4)).coerceAtLeast(1)
        fit(title, 24f, textWidth); fit(tagline, 11.5f, textWidth)
        title.paint.getTextBounds("P", 0, 1, titleGlyph)
        val initial = tagline.text.toString().firstOrNull()?.toString() ?: "D"
        tagline.paint.getTextBounds(initial, 0, initial.length, taglineGlyph)
        // Views include ascent/descent beyond the visible capitals. Leave room for those without moving the glyph edges.
        val titleOffset = -title.baseline - titleGlyph.top
        val taglineOffset = logoSize - tagline.baseline - taglineGlyph.bottom
        logoTop = maxOf(0, -titleOffset, -taglineOffset)
        titleTop = logoTop + titleOffset
        taglineTop = logoTop + taglineOffset
        logo.measure(MeasureSpec.makeMeasureSpec(logoSize, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(logoSize, MeasureSpec.EXACTLY))
        val height = maxOf(logoTop + logoSize, titleTop + title.measuredHeight, taglineTop + tagline.measuredHeight)
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        logo.layout(0, logoTop, logoSize, logoTop + logoSize)
        title.layout(textStart, titleTop, textStart + title.measuredWidth, titleTop + title.measuredHeight)
        tagline.layout(textStart, taglineTop, textStart + tagline.measuredWidth, taglineTop + tagline.measuredHeight)
    }
}
