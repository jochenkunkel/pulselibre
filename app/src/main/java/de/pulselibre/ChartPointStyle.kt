package de.pulselibre

/** Shared visual sizing for overview measurement dots; touch hit areas stay independent. */
internal object ChartPointStyle {
    /** 10% of the former dot radius (and therefore 10% of the diameter). */
    const val OVERVIEW_DOT_SCALE = 0.1f

    /** Filled median marker used by the overview history chart. */
    fun historyMedianRadius(density: Float): Float = 2f * density * OVERVIEW_DOT_SCALE

    /** Outlined mean marker; keep its original 3.4:2 proportion to the median marker. */
    fun historyMeanRadius(density: Float): Float = 3.4f * density * OVERVIEW_DOT_SCALE

    /** Discrete point marker used by the day timeline. */
    fun timelineRadius(density: Float): Float = 1.6f * density * OVERVIEW_DOT_SCALE
}
