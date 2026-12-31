package de.pulselibre.ui.main

import de.pulselibre.TabAwareVisibility
import android.content.SharedPreferences
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView

/** Owns tab visibility and tab-entry refreshes for the main screen. */
internal class MainTabController(
    private val navigation: MainNavigationView,
    private val overviewViews: List<View>,
    private val historyViews: List<View>,
    private val analysisViews: List<View>,
    private val activityViews: List<View>,
    private val deviceViews: List<View>,
    private val debugDeviceViews: List<View>,
    private val deviceGroupBodies: List<LinearLayout>,
    private val groupPreferences: SharedPreferences,
    private val isDebugDevicesVisible: () -> Boolean,
    private val scroll: ScrollView,
    private val updateTitleBar: (Int) -> Unit,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onTabSelected(index: Int)
        fun onActivitiesShown()
        fun onActivitiesHidden()
        fun onHistoryShown()
        fun onDevicesShown()
        fun onConnectionIndicatorsRefresh()
        fun applyVisibleConnectionMode()
    }

    fun select(index: Int) {
        navigation.select(index)
        callbacks.onTabSelected(index)

        applyTabVisibility(overviewViews, index == OVERVIEW)
        applyTabVisibility(historyViews, index == HISTORY)
        applyTabVisibility(analysisViews, index == MainNavigationView.ANALYSEN)
        applyTabVisibility(activityViews, index == MainNavigationView.ACTIVITIES)

        if (index == MainNavigationView.ACTIVITIES) callbacks.onActivitiesShown()
        else callbacks.onActivitiesHidden()

        deviceGroupBodies.forEach { body ->
            val key = (body.tag as String).removePrefix(DEVICE_GROUP_BODY_PREFIX)
            val open = groupPreferences.getBoolean(key, key in DEFAULT_OPEN_GROUPS)
            body.visibility = visibility(index == DEVICE && open)
        }
        deviceViews.forEach { view ->
            val shown = index == DEVICE && (isDebugDevicesVisible() || view !in debugDeviceViews)
            applyTabVisibility(view, shown)
        }

        when (index) {
            HISTORY -> callbacks.onHistoryShown()
            DEVICE -> callbacks.onDevicesShown()
        }
        callbacks.onConnectionIndicatorsRefresh()
        callbacks.applyVisibleConnectionMode()
        scroll.scrollTo(0, 0)
        updateTitleBar(0)
    }

    private fun applyTabVisibility(views: List<View>, shown: Boolean) {
        views.forEach { applyTabVisibility(it, shown) }
    }

    private fun applyTabVisibility(view: View, shown: Boolean) {
        if (view is TabAwareVisibility) view.tabShown = shown
        else view.visibility = visibility(shown)
    }

    private fun visibility(shown: Boolean) = if (shown) View.VISIBLE else View.GONE

    private companion object {
        const val OVERVIEW = 0
        const val HISTORY = 1
        const val DEVICE = 2
        const val DEVICE_GROUP_BODY_PREFIX = "device_group_body_"
        val DEFAULT_OPEN_GROUPS = setOf("band", "history", "recording")
    }
}
