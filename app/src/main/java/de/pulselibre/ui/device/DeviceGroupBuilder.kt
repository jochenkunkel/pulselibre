package de.pulselibre.ui.device

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.widget.LinearLayout
import de.pulselibre.FoldTiles

/** Builds the device tab's foldable groups while exposing their views to the main-tab visibility controller. */
internal class DeviceGroupBuilder(
    private val context: Context,
    private val root: LinearLayout,
    private val deviceViews: MutableList<View>,
    private val topLevelBodies: MutableList<LinearLayout>,
    private val groupPreferences: SharedPreferences,
) {
    private var currentBody: LinearLayout? = null

    fun add(view: View, marginDp: Int = 12) {
        (currentBody ?: root).addView(view, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(marginDp)
        })
        registerHidden(view)
    }

    /** A null [host] places a top-level group in the tab; a host places a subgroup in another section. */
    fun beginGroup(key: String, title: String, openByDefault: Boolean, host: LinearLayout? = null) {
        currentBody = null
        val level = if (host == null) FoldTiles.Level.GROUP else FoldTiles.Level.SUB
        val tile = FoldTiles.create(context, key, title, openByDefault, level, "device_group_$key", groupPreferences)
        tile.body.tag = "device_group_body_$key"
        if (host == null) {
            add(tile.root, 12)
            topLevelBodies.add(tile.body)
        } else {
            host.addView(tile.root, FoldTiles.params(context, level))
            registerHidden(tile.root)
        }
        currentBody = tile.body
    }

    /** Adds a nested tile to the current section; subsequent [add] calls go into its body. */
    fun beginSubgroup(key: String, title: String, openByDefault: Boolean) {
        val parent = currentBody ?: return
        val tile = FoldTiles.create(
            context, key, title, openByDefault, FoldTiles.Level.SUB, "device_group_$key", groupPreferences,
        )
        parent.addView(tile.root, FoldTiles.params(context, FoldTiles.Level.SUB))
        registerHidden(tile.root)
        currentBody = tile.body
    }

    fun endGroup() {
        currentBody = null
    }

    private fun registerHidden(view: View) {
        deviceViews.add(view)
        view.visibility = View.GONE
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()
}
