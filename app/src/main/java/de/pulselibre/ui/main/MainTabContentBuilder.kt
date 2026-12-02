package de.pulselibre.ui.main

import android.view.View
import android.widget.LinearLayout

/** Registers tab content under the shared scroll root and exposes the lists consumed by [MainTabController]. */
internal class MainTabContentBuilder(
    private val root: LinearLayout,
    private val dp: (Int) -> Int,
) {
    val overviewViews = mutableListOf<View>()
    val historyViews = mutableListOf<View>()
    val analysisViews = mutableListOf<View>()
    val activityViews = mutableListOf<View>()
    val deviceViews = mutableListOf<View>()
    val debugDeviceViews = mutableListOf<View>()
    val deviceGroupBodies = mutableListOf<LinearLayout>()

    fun addOverview(view: View, marginDp: Int = 12) = add(view, marginDp, overviewViews, initiallyVisible = true)

    fun addHistory(view: View, marginDp: Int = 12) = add(view, marginDp, historyViews, initiallyVisible = false)

    fun addAnalysis(view: View, marginDp: Int = 12) = add(view, marginDp, analysisViews, initiallyVisible = false)

    fun addActivity(view: View, marginDp: Int = 12) = add(view, marginDp, activityViews, initiallyVisible = false)

    private fun add(view: View, marginDp: Int, views: MutableList<View>, initiallyVisible: Boolean) {
        root.addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(marginDp) })
        views.add(view)
        if (!initiallyVisible) view.visibility = View.GONE
    }
}
