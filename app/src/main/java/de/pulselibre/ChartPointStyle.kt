package de.pulselibre

/** Shared visual sizing for overview measurement dots; touch hit areas stay independent. */
internal object ChartPointStyle {
    /** 10% of the former dot radius (and therefore 10% of the diameter). */
    const val OVERVIEW_DOT_SCALE = 0.1f

    fun overviewRadius(originalRadiusPx: Float): Float = originalRadiusPx * OVERVIEW_DOT_SCALE
}
