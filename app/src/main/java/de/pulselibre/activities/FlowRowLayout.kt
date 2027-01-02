package de.pulselibre.activities

import android.content.Context
import android.view.View
import android.widget.LinearLayout

/**
 * Small wrapping row for #1419 B11: buttons keep their full labels/touch targets on narrow displays and large fonts
 * instead of being cut off at the edge of a horizontal scroll container. Still a [LinearLayout] so existing callers
 * can pass [LinearLayout.LayoutParams] with margins unchanged.
 */
internal class FlowRowLayout(context: Context) : LinearLayout(context) {
    init {
        orientation = HORIZONTAL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val maxWidth = if (widthMode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
        else (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        val childWidthSpec = MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var x = 0
        var rowHeight = 0
        var totalHeight = paddingTop + paddingBottom
        var maxRowWidth = 0
        var currentRowWidth = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val lp = child.layoutParams as? MarginLayoutParams
                ?: generateDefaultLayoutParams().also { child.layoutParams = it }
            child.measure(childWidthSpec, childHeightSpec)
            val cw = child.measuredWidth + lp.leftMargin + lp.rightMargin
            val ch = child.measuredHeight + lp.topMargin + lp.bottomMargin
            if (x > 0 && x + cw > maxWidth) {
                totalHeight += rowHeight
                maxRowWidth = maxOf(maxRowWidth, currentRowWidth)
                x = 0
                currentRowWidth = 0
                rowHeight = 0
            }
            x += cw
            currentRowWidth += cw
            maxRowWidth = maxOf(maxRowWidth, currentRowWidth)
            rowHeight = maxOf(rowHeight, ch)
        }
        totalHeight += rowHeight
        setMeasuredDimension(
            resolveSize(paddingLeft + paddingRight + maxRowWidth, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = 0
        var y = paddingTop
        var rowHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val lp = child.layoutParams as? MarginLayoutParams
                ?: generateDefaultLayoutParams().also { child.layoutParams = it }
            val cw = child.measuredWidth + lp.leftMargin + lp.rightMargin
            val ch = child.measuredHeight + lp.topMargin + lp.bottomMargin
            if (x > 0 && x + cw > available) {
                x = 0
                y += rowHeight
                rowHeight = 0
            }
            val left = paddingLeft + x + lp.leftMargin
            val top = y + lp.topMargin
            child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
            x += cw
            rowHeight = maxOf(rowHeight, ch)
        }
    }
}
