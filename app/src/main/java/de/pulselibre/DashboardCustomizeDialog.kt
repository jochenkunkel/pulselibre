package de.pulselibre

import android.content.Context
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * "Startseite anpassen" (#267, #1418): visibility, order, favourites and per-tile display options.
 * Every control has a text label; hidden tiles/options never stop recording.
 */
internal fun showDashboardCustomize(
    context: Context,
    initial: List<DashboardLayout.Entry>,
    onSave: (List<DashboardLayout.Entry>) -> Unit,
    onReset: () -> Unit,
    title: Int = R.string.cust_title,
    note: String? = null,
    favorites: Boolean = true,
    nameOf: ((String) -> String)? = null,
    initialConfigs: Map<String, Set<DashboardTileFeature>> = emptyMap(),
    onSaveConfigs: ((Map<String, Set<DashboardTileFeature>>) -> Unit)? = null,
): AlertDialog {
    val palette = AppPalette.of(context)
    val density = context.resources.displayMetrics.density
    fun dp(v: Int) = (v * density + 0.5f).toInt()
    var entries = initial.map(DashboardTileCatalog::stableEntry)
    val hiddenFeatures = if (MeasurementDeviceSelectionStore.read(context) is CanonicalDeviceSelection.Device) {
        CANONICAL_DEVICE_UNSUPPORTED_FEATURES
    } else emptySet()
    fun supportedFeatures(id: String): Set<DashboardTileFeature> =
        DashboardTileCatalog.supportedFeatures(id) - hiddenFeatures
    fun defaultFeatures(id: String): Set<DashboardTileFeature> =
        DashboardTileCatalog.defaultFeatures(id) - hiddenFeatures
    val configs = LinkedHashMap<String, Set<DashboardTileFeature>>()
    entries.forEach { entry ->
        val descriptor = DashboardTileCatalog.descriptor(entry.key) ?: return@forEach
        // Keep stored FIT-only features untouched while they are not offered in canonical device mode; render()
        // already filters them in that mode, and switching back to the default device restores the user's choice.
        configs[entry.key] = initialConfigs[entry.key]?.let(descriptor::sanitize) ?: descriptor.defaultFeatures
    }
    val expanded = LinkedHashSet<String>()
    var applySource: String? = null
    val applyTargets = LinkedHashSet<String>()
    val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)) }
    list.addView(TextView(context).apply {
        text = note ?: context.getString(R.string.cust_note, context.getString(R.string.ov_in_focus))
        textSize = 12f; setTextColor(palette.muted)
        tag = "customize_note"
    })
    fun small(label: String, description: String, enabled: Boolean = true, tagName: String? = null, action: () -> Unit) =
        Button(context).apply {
            text = label; contentDescription = description; isAllCaps = false; minWidth = 0; minimumWidth = 0
            isEnabled = enabled; textSize = 12f; setTextColor(palette.accent)
            if (tagName != null) tag = tagName
            setOnClickListener { action() }
        }
    lateinit var render: () -> Unit
    render = {
        while (list.childCount > 1) list.removeViewAt(1)
        val configurable = entries.filter { DashboardTileCatalog.descriptor(it.key) != null }
        if (configurable.any { supportedFeatures(it.key).isNotEmpty() }) {
            list.addView(TextView(context).apply {
                text = context.getString(R.string.dash_config_presets_label); textSize = 12f; setTextColor(palette.muted)
                setPadding(0, dp(6), 0, dp(2)); tag = "customize_presets_label"
            })
            val presets = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; tag = "customize_presets"
                // Keep controls usable on narrow screens by allowing the row to wrap via two rows when needed.
            }
            fun presetButton(labelRes: Int, preset: DashboardTilePreset, showAllTiles: Boolean = false) =
                small(context.getString(labelRes), context.getString(R.string.dash_config_presets_label) + ": " + context.getString(labelRes),
                    tagName = "customize_preset_${preset.name.lowercase()}") {
                    if (showAllTiles) entries = entries.map { it.copy(visible = true) }
                    configurable.forEach { entry ->
                        if (supportedFeatures(entry.key).isNotEmpty()) {
                            val hiddenKept = configs[entry.key]?.intersect(hiddenFeatures) ?: emptySet()
                            configs[entry.key] = (DashboardTileCatalog.preset(preset, entry.key) - hiddenFeatures) + hiddenKept
                        }
                    }
                    render()
                }
            val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row1.addView(presetButton(R.string.dash_config_compact, DashboardTilePreset.COMPACT), LinearLayout.LayoutParams(0, -2, 1f))
            row1.addView(presetButton(R.string.dash_config_standard, DashboardTilePreset.STANDARD), LinearLayout.LayoutParams(0, -2, 1f))
            row1.addView(presetButton(R.string.dash_config_detail, DashboardTilePreset.DETAIL), LinearLayout.LayoutParams(0, -2, 1f))
            presets.addView(row1, LinearLayout.LayoutParams(-1, -2))
            val row2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row2.addView(presetButton(R.string.dash_config_show_all, DashboardTilePreset.ALL, showAllTiles = true), LinearLayout.LayoutParams(0, -2, 1f))
            row2.addView(presetButton(R.string.dash_config_hide_optional, DashboardTilePreset.OPTIONAL_HIDDEN), LinearLayout.LayoutParams(0, -2, 1f))
            presets.addView(row2, LinearLayout.LayoutParams(-1, -2))
            list.addView(presets, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }

        entries.forEachIndexed { index, e ->
            val name = nameOf?.invoke(e.key) ?: DashboardTileCatalog.displayTitle(context, e.key)
            val row = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(4)); tag = "customize_row_${e.key}" }
            row.addView(CheckBox(context).apply {
                text = name; isChecked = e.visible; textSize = 15f; setTextColor(palette.ink); tag = "customize_visible_${e.key}"
                contentDescription = context.getString(R.string.cust_show_cd, name)
                setOnCheckedChangeListener { _, _ -> entries = DashboardLayout.toggleVisible(entries, e.key); render() }
            })
            val controls = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            if (favorites) controls.addView(small(context.getString(if (e.favorite) R.string.cust_fav_on else R.string.cust_fav_off),
                context.getString(if (e.favorite) R.string.cust_fav_remove_cd else R.string.cust_fav_add_cd, name, context.getString(R.string.ov_in_focus))) {
                entries = DashboardLayout.toggleFavorite(entries, e.key); render()
            })
            controls.addView(small(context.getString(R.string.cust_up), context.getString(R.string.cust_up_cd, name), index > 0) {
                entries = DashboardLayout.moveUp(entries, e.key); render()
            })
            controls.addView(small(context.getString(R.string.cust_down), context.getString(R.string.cust_down_cd, name), index < entries.lastIndex) {
                entries = DashboardLayout.moveDown(entries, e.key); render()
            })
            row.addView(controls)

            val descriptor = DashboardTileCatalog.descriptor(e.key)
            if (descriptor != null && onSaveConfigs != null) {
                val isExpanded = e.key in expanded
                row.addView(small(
                    context.getString(if (isExpanded) R.string.dash_config_collapse else R.string.dash_config_expand),
                    context.getString(R.string.dash_config_toggle_cd, name),
                    tagName = "customize_toggle_${e.key}",
                ) {
                    if (!expanded.add(e.key)) expanded.remove(e.key)
                    render()
                }.apply { gravity = Gravity.START }, LinearLayout.LayoutParams(-1, -2))
                if (isExpanded) {
                    val section = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(8), dp(2), dp(8), dp(6)); tag = "customize_section_${e.key}"
                    }
                    if (supportedFeatures(e.key).isEmpty()) {
                        section.addView(TextView(context).apply {
                            text = context.getString(R.string.dash_config_no_options); textSize = 12f; setTextColor(palette.muted)
                            tag = "customize_no_options_${e.key}"
                        })
                    } else {
                        val selected = configs[e.key] ?: defaultFeatures(e.key)
                        supportedFeatures(e.key).sortedBy { it.ordinal }.forEach { feature ->
                            val label = DashboardTileCatalog.featureLabel(context, feature)
                            section.addView(CheckBox(context).apply {
                                text = label
                                isChecked = feature in selected
                                textSize = 13f; setTextColor(palette.ink)
                                tag = "customize_feature_${e.key}_${feature.key}"
                                contentDescription = context.getString(R.string.dash_config_feature_cd, label, name)
                                setOnCheckedChangeListener { _, checked ->
                                    val next = (configs[e.key] ?: defaultFeatures(e.key)).toMutableSet()
                                    if (checked) next += feature else next -= feature
                                    configs[e.key] = descriptor.sanitize(next)
                                    render()
                                }
                            })
                        }
                        val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
                        actions.addView(small(context.getString(R.string.dash_config_reset_tile),
                            context.getString(R.string.dash_config_reset_tile_cd, name),
                            tagName = "customize_reset_${e.key}") {
                            configs[e.key] = descriptor.defaultFeatures
                            render()
                        })
                        actions.addView(small(context.getString(R.string.dash_config_apply_compatible),
                            context.getString(R.string.dash_config_apply_cd, name),
                            tagName = "customize_apply_${e.key}") {
                            val candidates = entries.filter {
                                it.key != e.key && supportedFeatures(it.key).isNotEmpty()
                            }.map { it.key }
                            if (applySource == e.key) {
                                applySource = null
                                applyTargets.clear()
                            } else {
                                applySource = e.key
                                applyTargets.clear()
                                applyTargets.addAll(candidates)
                            }
                            render()
                        })
                        section.addView(actions)
                        if (applySource == e.key) {
                            // B10: explicit target selection + confirmation; target-only options are preserved.
                            val confirmBox = LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(8), dp(4), dp(8), dp(6))
                                tag = "customize_apply_box_${e.key}"
                            }
                            confirmBox.addView(TextView(context).apply {
                                text = context.getString(R.string.dash_config_apply_note)
                                textSize = 11f; setTextColor(palette.muted)
                            })
                            val candidates = entries.filter {
                                it.key != e.key && supportedFeatures(it.key).isNotEmpty()
                            }
                            candidates.forEach { target ->
                                confirmBox.addView(CheckBox(context).apply {
                                    text = DashboardTileCatalog.displayTitle(context, target.key)
                                    isChecked = target.key in applyTargets
                                    textSize = 13f; setTextColor(palette.ink)
                                    tag = "customize_apply_target_${e.key}_${target.key}"
                                    setOnCheckedChangeListener { _, checked ->
                                        if (checked) applyTargets += target.key else applyTargets -= target.key
                                    }
                                })
                            }
                            confirmBox.addView(small(context.getString(R.string.dash_config_apply_confirm),
                                context.getString(R.string.dash_config_apply_confirm_cd, name),
                                enabled = applyTargets.isNotEmpty(),
                                tagName = "customize_apply_confirm_${e.key}") {
                                val source = configs[e.key] ?: defaultFeatures(e.key)
                                applyTargets.toList().forEach { targetId ->
                                    if (targetId == e.key) return@forEach
                                    if (DashboardTileCatalog.descriptor(targetId) == null) return@forEach
                                    val existing = configs[targetId] ?: DashboardTileCatalog.defaultFeatures(targetId)
                                    val hiddenKept = existing.intersect(hiddenFeatures)
                                    configs[targetId] = (DashboardTileCatalog.applyCompatible(e.key, source, targetId, existing) - hiddenFeatures) + hiddenKept
                                }
                                applySource = null
                                applyTargets.clear()
                                render()
                            })
                            section.addView(confirmBox)
                        }
                    }
                    row.addView(section, LinearLayout.LayoutParams(-1, -2))
                }
            }
            list.addView(row)
        }
    }
    render()
    val dialog = AlertDialog.Builder(context).setTitle(title)
        .setView(ScrollView(context).apply { addView(list) })
        .setPositiveButton(R.string.action_save) { _, _ ->
            onSave(entries)
            if (onSaveConfigs != null) {
                val known = configs.filterKeys { DashboardTileCatalog.descriptor(it) != null }
                onSaveConfigs(known)
            }
        }
        .setNeutralButton(R.string.cust_reset) { _, _ -> onReset() }
        .setNegativeButton(R.string.action_cancel, null).create()
    DialogProbe.track(dialog)
    dialog.show()
    return dialog
}
