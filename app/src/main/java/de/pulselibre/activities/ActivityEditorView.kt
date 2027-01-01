package de.pulselibre.activities

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import de.pulselibre.AppPalette
import de.pulselibre.DesignTokens
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Non-destructive activity time editor (#1419). Own view hosted by [ActivityEditorActivity]; all preview work is
 * computed from bounded in-memory data off the UI thread and stale results are discarded. Saving only writes a
 * correction record; raw FIT/observation/track rows never change.
 */
class ActivityEditorView(context: Context) : LinearLayout(context) {
    private val appContext: Context = context.applicationContext ?: context
    private val palette = AppPalette.of(context)
    private val density = resources.displayMetrics.density
    private val zone: ZoneId = ZoneId.systemDefault()
    private val dateTimeFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(zone)
    private val previewFormat = DateTimeFormatter.ofPattern("dd.MM. HH:mm:ss").withZone(zone)
    private val inputFormat = ActivityEditorTimeInput.FORMAT
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private var generation = 0
    private var previewGeneration = 0
    private var activityKey: String = ""
    private var editContext: ActivityEditContext? = null
    private var dataset: ActivityEditDataset? = null
    private var originalPreview: ActivityEditPreview? = null
    private var lastPreview: ActivityEditPreview? = null
    private var availableStartMs = 0L
    private var availableEndMs = 0L
    private var selectionStartMs = 0L
    private var selectionEndMs = 0L
    private var selectedTimeMs: Long? = null
    private var visibleMetrics: Set<String> = emptySet()
    private var routeView: TrackView? = null
    private var inlineMap: MapTrackView? = null

    private val titleView = TextView(context)
    private val statusView = TextView(context)
    private val content = LinearLayout(context)
    private val startField: Button
    private val endField: Button
    private val deltaView: TextView
    private val errorView: TextView
    private val timeline: ActivityEditorTimelineView
    private val readoutView: TextView
    private val metricButtonsRow = LinearLayout(context)
    private val metricsEmptyView: TextView
    private val routeHolder = LinearLayout(context)
    private val mapButton: Button
    private val comparisonHolder = LinearLayout(context)
    private val previewStatus: TextView
    private val suggestionsHolder = LinearLayout(context)
    private val suggestionsHeading: TextView
    private val overlapView: TextView
    private val extendButton: Button
    private val saveButton: Button
    private val restoreButton: Button

    init {
        orientation = VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(24))
        setBackgroundColor(palette.background)

        titleView.text = context.getString(R.string.act_edit_title)
        titleView.textSize = 20f
        titleView.setTypeface(null, Typeface.BOLD)
        titleView.setTextColor(palette.ink)
        titleView.tag = "editor_title"
        addView(titleView, LinearLayout.LayoutParams(-1, -2))

        statusView.textSize = 14f
        statusView.setTextColor(palette.muted)
        statusView.tag = "editor_status"
        addView(statusView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        content.orientation = VERTICAL
        content.tag = "editor_content"
        addView(content, LinearLayout.LayoutParams(-1, -2))
        content.visibility = GONE

        // Prominent second-precision time fields: green start, violet end.
        val timeRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun timeColumn(label: String, tag: String, color: Int, onClick: () -> Unit): Button {
            val col = LinearLayout(context).apply { orientation = VERTICAL }
            col.addView(TextView(context).apply {
                text = label
                textSize = 12f
                setTextColor(palette.muted)
            })
            val field = Button(context).apply {
                this.tag = tag
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.ink)
                minHeight = dp(56)
                minWidth = dp(140)
                isAllCaps = false
                background = GradientDrawable().apply {
                    setColor(palette.card)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(2), color)
                }
                setOnClickListener { onClick() }
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            col.addView(field, LinearLayout.LayoutParams(-1, -2))
            timeRow.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (tag == "editor_end_field") marginStart = dp(8)
            })
            return field
        }
        startField = timeColumn(context.getString(R.string.act_edit_start), "editor_start_field", startColor) {
            showDateTimeDialog(true)
        }
        endField = timeColumn(context.getString(R.string.act_edit_end), "editor_end_field", endColor) {
            showDateTimeDialog(false)
        }
        content.addView(timeRow, LinearLayout.LayoutParams(-1, -2))

        deltaView = TextView(context).apply {
            tag = "editor_delta"
            textSize = 12f
            setTextColor(palette.muted)
            setPadding(0, dp(6), 0, 0)
        }
        content.addView(deltaView, LinearLayout.LayoutParams(-1, -2))

        errorView = TextView(context).apply {
            tag = "editor_error"
            textSize = 13f
            setTextColor(palette.pulse)
            setPadding(0, dp(6), 0, 0)
            visibility = GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        }
        content.addView(errorView, LinearLayout.LayoutParams(-1, -2))

        // Accessible fine adjustment without dragging.
        content.addView(precisionRow(
            context.getString(R.string.act_edit_start_minus, 1),
            "editor_start_minus",
            context.getString(R.string.act_edit_start_plus, 1),
            "editor_start_plus",
        ) { delta -> nudgeStart(delta) })
        content.addView(precisionRow(
            context.getString(R.string.act_edit_end_minus, 1),
            "editor_end_minus",
            context.getString(R.string.act_edit_end_plus, 1),
            "editor_end_plus",
        ) { delta -> nudgeEnd(delta) })

        // Timeline with zoom, pan and range extension controls.
        timeline = ActivityEditorTimelineView(context).apply {
            tag = "editor_timeline"
            onRangeChanged = { start, end -> if (start != selectionStartMs || end != selectionEndMs) applyDraftRange(start, end, fromTimeline = true) }
            onTimeSelected = { time -> onTimelineTimeSelected(time) }
        }
        content.addView(timeline, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        content.addView(zoomRow(), LinearLayout.LayoutParams(-1, -2))
        extendButton = Button(context).apply {
            tag = "editor_extend_range"
            text = context.getString(R.string.act_edit_extend_range)
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener { extendLoadedRange() }
        }
        content.addView(extendButton, LinearLayout.LayoutParams(-1, -2))

        readoutView = TextView(context).apply {
            tag = "editor_readout"
            textSize = 12f
            setTextColor(palette.ink)
            setPadding(0, dp(6), 0, dp(4))
            text = context.getString(R.string.act_edit_readout_none)
        }
        content.addView(readoutView, LinearLayout.LayoutParams(-1, -2))

        content.addView(sectionHeading(context.getString(R.string.act_edit_metrics_heading)))
        metricsEmptyView = TextView(context).apply {
            tag = "editor_no_metrics"
            textSize = 13f
            setTextColor(palette.muted)
            text = context.getString(R.string.act_edit_no_metrics)
            visibility = GONE
        }
        content.addView(metricsEmptyView, LinearLayout.LayoutParams(-1, -2))
        metricButtonsRow.orientation = HORIZONTAL
        content.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(metricButtonsRow)
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(sectionHeading(context.getString(R.string.act_edit_track_heading)))
        routeHolder.orientation = VERTICAL
        routeHolder.tag = "editor_route_preview"
        content.addView(routeHolder, LinearLayout.LayoutParams(-1, -2))
        mapButton = Button(context).apply {
            tag = "editor_map_button"
            text = context.getString(R.string.act_edit_open_map)
            minHeight = dp(48)
            isAllCaps = false
            visibility = GONE
            setOnClickListener { openMapPreview() }
        }
        content.addView(mapButton, LinearLayout.LayoutParams(-1, -2))
        content.addView(TextView(context).apply {
            tag = "editor_export_original_note"
            text = context.getString(R.string.act_edit_export_original_note)
            textSize = 12f
            setTextColor(palette.muted)
            setPadding(0, dp(4), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(sectionHeading(context.getString(R.string.act_edit_compare_heading)))
        previewStatus = TextView(context).apply {
            tag = "editor_preview_status"
            textSize = 12f
            setTextColor(palette.muted)
            visibility = GONE
            text = context.getString(R.string.act_edit_preview_pending)
        }
        content.addView(previewStatus, LinearLayout.LayoutParams(-1, -2))
        comparisonHolder.orientation = VERTICAL
        comparisonHolder.tag = "editor_comparison"
        content.addView(comparisonHolder, LinearLayout.LayoutParams(-1, -2))

        suggestionsHeading = sectionHeading(context.getString(R.string.act_edit_suggestions_heading))
        content.addView(suggestionsHeading)
        suggestionsHolder.orientation = VERTICAL
        suggestionsHolder.tag = "editor_suggestions"
        content.addView(suggestionsHolder, LinearLayout.LayoutParams(-1, -2))

        overlapView = TextView(context).apply {
            tag = "editor_overlap_warning"
            textSize = 13f
            setTextColor(palette.pulse)
            setPadding(0, dp(8), 0, 0)
        }
        content.addView(overlapView, LinearLayout.LayoutParams(-1, -2))

        saveButton = Button(context).apply {
            tag = "editor_save"
            text = context.getString(R.string.act_edit_save)
            minHeight = dp(52)
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { confirmAndSave() }
        }
        content.addView(saveButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        restoreButton = Button(context).apply {
            tag = "editor_restore_original"
            text = context.getString(R.string.act_edit_restore_original)
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener { restoreOriginal() }
        }
        content.addView(restoreButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val cancel = Button(context).apply {
            tag = "editor_cancel"
            text = context.getString(R.string.act_edit_cancel)
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener { finishEditor() }
        }
        content.addView(cancel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    private val startColor get() = if (palette.dark) 0xFF52DD7A.toInt() else 0xFF15803D.toInt()
    private val endColor get() = if (palette.dark) 0xFFBB86FC.toInt() else 0xFF6D28D9.toInt()

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private fun sectionHeading(text: String) = TextView(context).apply {
        this.text = text
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        setTextColor(palette.ink)
        setPadding(0, dp(14), 0, dp(4))
        DesignTokens.heading(this, 15f, palette.ink)
    }

    private fun precisionRow(minusLabel: String, minusTag: String, plusLabel: String, plusTag: String, onDelta: (Long) -> Unit) =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(6), 0, 0)
            fun button(label: String, tag: String, delta: Long) = Button(context).apply {
                this.tag = tag
                text = label
                minHeight = dp(48)
                isAllCaps = false
                setOnClickListener { onDelta(delta) }
            }
            addView(button(minusLabel, minusTag, -1000L), LinearLayout.LayoutParams(0, -2, 1f))
            addView(button(plusLabel, plusTag, 1000L), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        }

    private fun zoomRow() = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            fun small(label: String, tag: String, onClick: () -> Unit) = Button(context).apply {
                this.tag = tag
                text = label
                minHeight = dp(48)
                isAllCaps = false
                setOnClickListener { onClick() }
            }
            addView(small(context.getString(R.string.act_edit_zoom_in), "editor_zoom_in") { timeline.zoomBy(1.5) })
            addView(small(context.getString(R.string.act_edit_zoom_out), "editor_zoom_out") { timeline.zoomBy(1 / 1.5) })
            addView(small(context.getString(R.string.act_edit_pan_left), "editor_pan_left") { timeline.panBy(-(timeline.visibleSpanMs() / 4)) })
            addView(small(context.getString(R.string.act_edit_pan_right), "editor_pan_right") { timeline.panBy(timeline.visibleSpanMs() / 4) })
            addView(small(context.getString(R.string.act_edit_fit), "editor_fit") { timeline.fitViewToOriginal() })
        })
    }

    internal fun load(key: String) {
        activityKey = key
        val gen = ++generation
        showStatus(context.getString(R.string.act_edit_loading), error = false)
        content.visibility = GONE
        executor.execute {
            val loaded = runCatching { ActivityRepository.loadForEditor(appContext, key) }.getOrNull()
            if (loaded == null) {
                main.post { if (gen == generation) showStatus(context.getString(R.string.act_edit_not_found), error = true) }
                return@execute
            }
            val original = loaded.originalEntry
            val originalEnd = original.endMs
            if (originalEnd == null || originalEnd <= original.startMs) {
                main.post { if (gen == generation) showStatus(context.getString(R.string.act_edit_not_editable), error = true) }
                return@execute
            }
            val occurrences = loaded.effectiveEntries.count { it.key == key }
            if (occurrences != 1) {
                main.post { if (gen == generation) showStatus(context.getString(R.string.act_edit_ambiguous), error = true) }
                return@execute
            }
            val matchingCorrection = loaded.correction?.takeIf {
                it.originalStartMs == original.startMs && it.endMs > it.startMs
            }
            val initialStart = matchingCorrection?.startMs ?: original.startMs
            val initialEnd = matchingCorrection?.endMs ?: originalEnd
            val margin = 60 * 60_000L
            val windowStart = maxOf(0L, minOf(original.startMs - margin, initialStart))
            val windowEnd = maxOf(originalEnd + margin, initialEnd)
            val loadedDataset = runCatching {
                ActivityEditDataLoader.load(appContext, original, loaded.rawPoints, windowStart, windowEnd)
            }.getOrNull()
            if (loadedDataset == null) {
                main.post { if (gen == generation) showStatus(context.getString(R.string.act_edit_data_error), error = true) }
                return@execute
            }
            val origPreview = runCatching { ActivityEditEngine.preview(loadedDataset, original.startMs, originalEnd) }.getOrNull()
            if (origPreview == null) {
                main.post { if (gen == generation) showStatus(context.getString(R.string.act_edit_data_error), error = true) }
                return@execute
            }
            main.post {
                if (gen != generation) return@post
                editContext = loaded
                dataset = loadedDataset
                originalPreview = origPreview
                availableStartMs = windowStart
                availableEndMs = windowEnd
                selectionStartMs = initialStart.coerceIn(availableStartMs, availableEndMs - 1000L)
                selectionEndMs = initialEnd.coerceIn(selectionStartMs + 1000L, availableEndMs)
                selectedTimeMs = null
                statusView.visibility = GONE
                content.visibility = VISIBLE
                bindDataset()
            }
        }
    }

    private fun showStatus(message: String, error: Boolean) {
        statusView.visibility = VISIBLE
        statusView.text = message
        statusView.setTextColor(if (error) palette.pulse else palette.muted)
    }

    private fun bindDataset() {
        val loadedDataset = dataset ?: return
        val loadedContext = editContext ?: return
        val original = loadedContext.originalEntry
        val origEnd = original.endMs ?: return

        // Metric toggles for all available metrics (synced charts).
        metricButtonsRow.removeAllViews()
        val available = ActivityEditEngine.METRIC_KEYS.filter { loadedDataset.series[it].orEmpty().isNotEmpty() }
        if (available.isEmpty()) {
            metricsEmptyView.visibility = VISIBLE
            visibleMetrics = emptySet()
        } else {
            metricsEmptyView.visibility = GONE
            visibleMetrics = if (visibleMetrics.isEmpty()) available.toSet() else visibleMetrics.filter { it in available }.toSet().ifEmpty { available.toSet() }
            for (key in available) {
                val button = Button(context).apply {
                    tag = "editor_metric_$key"
                    text = metricLabel(key)
                    minHeight = dp(48)
                    minWidth = dp(64)
                    isAllCaps = false
                    isSelected = key in visibleMetrics
                    contentDescription = context.getString(
                        if (key in visibleMetrics) R.string.act_edit_metric_hide else R.string.act_edit_metric_show,
                        metricLabel(key),
                    )
                    setOnClickListener {
                        val next = if (key in visibleMetrics) visibleMetrics - key else visibleMetrics + key
                        if (next.isNotEmpty()) {
                            visibleMetrics = next
                            bindMetricButtons(available)
                            timeline.setVisibleMetrics(next)
                        }
                    }
                }
                metricButtonsRow.addView(button, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            }
            bindMetricButtons(available)
        }

        // Route preview via existing offline TrackView, synced with both handles; optional inline MapLibre view
        // updates live from the same selection without blocking the editor controls.
        inlineMap?.release()
        inlineMap = null
        routeHolder.removeAllViews()
        routeView = if (loadedDataset.points.size >= 2) {
            TrackView(context, loadedDataset.points, currentSelectionOverlay()).also {
                it.tag = "editor_route"
                routeHolder.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            }
        } else {
            routeHolder.addView(TextView(context).apply {
                tag = "editor_no_gps"
                text = context.getString(R.string.act_edit_no_gps)
                textSize = 13f
                setTextColor(palette.muted)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            null
        }
        mapButton.visibility = if (loadedDataset.points.size >= 2) VISIBLE else GONE

        // Optional deterministic boundary suggestions; manual editing always works and nothing is auto-applied.
        renderSuggestions(ActivityEditEngine.suggestions(loadedDataset))

        timeline.setData(loadedDataset, selectionStartMs, selectionEndMs, availableStartMs, availableEndMs, visibleMetrics)
        timeline.setSelectedTime(null)
        updateSelectionViews()
        schedulePreview()
    }

    private fun bindMetricButtons(available: List<String>) {
        for (key in available) {
            val button = metricButtonsRow.findViewWithTag<Button>("editor_metric_$key") ?: continue
            button.isSelected = key in visibleMetrics
            button.alpha = if (key in visibleMetrics) 1f else 0.55f
            button.contentDescription = context.getString(
                if (key in visibleMetrics) R.string.act_edit_metric_hide else R.string.act_edit_metric_show,
                metricLabel(key),
            )
        }
    }

    private fun metricLabel(key: String): String = context.getString(when (key) {
        "heart_rate" -> R.string.act_edit_metric_heart_rate
        "speed" -> R.string.act_edit_metric_speed
        "altitude" -> R.string.act_edit_metric_altitude
        "cadence" -> R.string.act_edit_metric_cadence
        "distance" -> R.string.act_edit_metric_distance
        "respiration" -> R.string.act_edit_metric_respiration
        "spo2" -> R.string.act_edit_metric_spo2
        "steps" -> R.string.act_edit_metric_steps
        "power" -> R.string.act_edit_metric_power
        "rr_ms" -> R.string.act_edit_metric_rr
        else -> R.string.act_edit_metric_other
    })

    private fun currentSelectionOverlay(t: Long? = selectedTimeMs): TrackSelection? {
        val ctx = editContext ?: return null
        val end = ctx.originalEntry.endMs ?: return null
        return TrackSelection(selectionStartMs, selectionEndMs, ctx.originalEntry.startMs, end, t)
    }

    private fun renderSuggestions(suggestions: List<ActivityEditSuggestion>) {
        suggestionsHolder.removeAllViews()
        suggestionsHeading.visibility = if (suggestions.isEmpty()) GONE else VISIBLE
        suggestions.forEachIndexed { index, suggestion ->
            val row = LinearLayout(context).apply {
                orientation = VERTICAL
                tag = "editor_suggestion_$index"
                setPadding(0, dp(4), 0, dp(6))
            }
            val reason = context.getString(when (suggestion.reason) {
                SuggestionReason.LOW_SPEED_TAIL -> R.string.act_edit_suggestion_low_speed_tail
                SuggestionReason.LOW_SPEED_HEAD -> R.string.act_edit_suggestion_low_speed_head
            })
            row.addView(TextView(context).apply {
                text = context.getString(
                    R.string.act_edit_suggestion_text,
                    reason,
                    previewFormat.format(Instant.ofEpochMilli(suggestion.proposedStartMs)),
                    previewFormat.format(Instant.ofEpochMilli(suggestion.proposedEndMs)),
                )
                textSize = 13f
                setTextColor(palette.ink)
            })
            val buttons = LinearLayout(context).apply { orientation = HORIZONTAL }
            buttons.addView(Button(context).apply {
                tag = "editor_suggestion_apply_$index"
                text = context.getString(R.string.act_edit_suggestion_apply)
                minHeight = dp(48)
                isAllCaps = false
                setOnClickListener {
                    if (applyDraftRange(suggestion.proposedStartMs, suggestion.proposedEndMs)) {
                        suggestionsHolder.removeView(row)
                        if (suggestionsHolder.childCount == 0) suggestionsHeading.visibility = GONE
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            buttons.addView(Button(context).apply {
                tag = "editor_suggestion_dismiss_$index"
                text = context.getString(R.string.act_edit_suggestion_dismiss)
                minHeight = dp(48)
                isAllCaps = false
                setOnClickListener {
                    suggestionsHolder.removeView(row)
                    if (suggestionsHolder.childCount == 0) suggestionsHeading.visibility = GONE
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
            row.addView(buttons)
            row.addView(TextView(context).apply {
                text = context.getString(R.string.act_edit_suggestion_note)
                textSize = 11f
                setTextColor(palette.muted)
            })
            suggestionsHolder.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun updateSelectionViews() {
        val ctx = editContext ?: return
        val original = ctx.originalEntry
        val origEnd = original.endMs ?: return
        startField.text = dateTimeFormat.format(Instant.ofEpochMilli(selectionStartMs))
        endField.text = dateTimeFormat.format(Instant.ofEpochMilli(selectionEndMs))
        startField.contentDescription = context.getString(R.string.act_edit_start_field_cd, startField.text)
        endField.contentDescription = context.getString(R.string.act_edit_end_field_cd, endField.text)
        val startDiff = (selectionStartMs - original.startMs) / 1000L
        val endDiff = (selectionEndMs - origEnd) / 1000L
        val durationDiff = (selectionEndMs - selectionStartMs) / 1000L - (origEnd - original.startMs) / 1000L
        deltaView.text = context.getString(
            R.string.act_edit_delta,
            signedSeconds(startDiff), signedSeconds(endDiff), signedSeconds(durationDiff),
        )
        timeline.setSelection(selectionStartMs, selectionEndMs)
        timeline.setSelectedTime(selectedTimeMs)
        routeView?.updateSelection(currentSelectionOverlay())
        inlineMap?.updateSelection(currentSelectionOverlay())
        restoreButton.text = if (ActivityEditStore.get(appContext, original.key) != null)
            context.getString(R.string.act_edit_restore_original_saved) else context.getString(R.string.act_edit_restore_original)
        extendButton.text = context.getString(R.string.act_edit_extend_range)
        val maxWindowStart = maxOf(0L, original.startMs - MAX_EXTENSION_MS)
        val maxWindowEnd = (original.endMs ?: original.startMs) + MAX_EXTENSION_MS
        val canExtend = availableStartMs > maxWindowStart || availableEndMs < maxWindowEnd
        extendButton.isEnabled = canExtend
        extendButton.alpha = if (canExtend) 1f else 0.5f
    }

    private fun signedSeconds(value: Long): String =
        if (value >= 0) "+${value} s" else "$value s"

    private fun nudgeStart(delta: Long) {
        applyDraftRange(selectionStartMs + delta, selectionEndMs)
    }

    private fun nudgeEnd(delta: Long) {
        applyDraftRange(selectionStartMs, selectionEndMs + delta)
    }

    internal fun applyDraftRange(startMs: Long, endMs: Long, fromTimeline: Boolean = false): Boolean {
        if (editContext == null || dataset == null) return false
        if (startMs < 0L || endMs <= startMs) {
            showEditorError(context.getString(R.string.act_edit_invalid_range))
            return false
        }
        if (startMs < availableStartMs || endMs > availableEndMs) {
            showEditorError(context.getString(R.string.act_edit_outside_loaded))
            return false
        }
        clearEditorError()
        selectionStartMs = startMs
        selectionEndMs = endMs
        if (!fromTimeline) timeline.setSelection(selectionStartMs, selectionEndMs)
        updateSelectionViews()
        schedulePreview()
        return true
    }

    private fun showEditorError(message: String) {
        errorView.text = message
        errorView.visibility = VISIBLE
    }

    private fun clearEditorError() {
        errorView.visibility = GONE
        errorView.text = ""
    }

    private fun schedulePreview() {
        val ds = dataset ?: return
        val ctx = editContext ?: return
        val origEnd = ctx.originalEntry.endMs ?: return
        val gen = ++previewGeneration
        val start = selectionStartMs
        val end = selectionEndMs
        previewStatus.visibility = VISIBLE
        previewStatus.text = context.getString(R.string.act_edit_preview_pending)
        executor.execute {
            val preview = runCatching { ActivityEditEngine.preview(ds, start, end) }.getOrNull()
            val orig = originalPreview
            val ranges = ctx.effectiveEntries.mapNotNull { entry ->
                if (entry.key == ctx.originalEntry.key) null else entry.endMs?.let { ActivityEditRange(entry.key, entry.startMs, it) }
            }
            val overlap = ActivityEditEngine.overlaps(start, end, ranges)
            main.post {
                if (gen != previewGeneration) return@post
                if (preview == null || orig == null) {
                    previewStatus.visibility = VISIBLE
                    previewStatus.text = context.getString(R.string.act_edit_data_error)
                    return@post
                }
                lastPreview = preview
                renderPreview(preview, orig, ctx.originalEntry, origEnd)
                renderOverlap(overlap)
                previewStatus.visibility = GONE
            }
        }
    }

    private fun renderPreview(preview: ActivityEditPreview, original: ActivityEditPreview, entry: ActivityEntry, origEnd: Long) {
        comparisonHolder.removeAllViews()
        val s = preview.summary
        val o = original.summary
        val band = entry.band
        fun row(key: String, label: String, old: String?, new: String?) {
            val line = TextView(context).apply {
                tag = "editor_compare_$key"
                text = context.getString(R.string.act_edit_compare_row, label, old ?: na(), new ?: na())
                textSize = 13f
                setTextColor(palette.ink)
                setPadding(0, dp(3), 0, dp(3))
            }
            comparisonHolder.addView(line, LinearLayout.LayoutParams(-1, -2))
        }
        row("duration", context.getString(R.string.act_edit_duration),
            durationText((origEnd - entry.startMs) / 1000.0), durationText(preview.durationSeconds))
        row("start", context.getString(R.string.act_edit_start),
            dateTimeFormat.format(Instant.ofEpochMilli(entry.startMs)),
            dateTimeFormat.format(Instant.ofEpochMilli(preview.startMs)))
        row("end", context.getString(R.string.act_edit_end),
            dateTimeFormat.format(Instant.ofEpochMilli(origEnd)),
            dateTimeFormat.format(Instant.ofEpochMilli(preview.endMs)))
        row("distance", context.getString(R.string.act_edit_distance),
            distanceText(band?.distanceMeters ?: o.distanceMeters), distanceText(s.distanceMeters))
        row("moving", context.getString(R.string.act_edit_moving_time),
            durationTextOrNull(o.movingSeconds), durationTextOrNull(s.movingSeconds))
        row("pause", context.getString(R.string.act_edit_pause_time),
            durationTextOrNull(o.pauseSeconds), durationTextOrNull(s.pauseSeconds))
        row("avg_speed", context.getString(R.string.act_edit_avg_speed),
            speedText(o.avgSpeedMps), speedText(s.avgSpeedMps))
        row("max_speed", context.getString(R.string.act_edit_max_speed),
            speedText(band?.extras?.get("activity_max_speed") ?: o.maxSpeedMps), speedText(s.maxSpeedMps))
        row("pace", context.getString(R.string.act_edit_pace),
            paceText(o.avgSpeedMps), paceText(s.avgSpeedMps))
        row("hr", context.getString(R.string.act_edit_hr),
            hrText(band?.avgHeartRate ?: o.avgHeartRate, o.minHeartRate, band?.maxHeartRate ?: o.maxHeartRate),
            hrText(s.avgHeartRate, s.minHeartRate, s.maxHeartRate))
        row("ascent", context.getString(R.string.act_edit_ascent),
            elevationText(band?.extras?.get("activity_total_ascent") ?: o.ascentMeters),
            elevationText(s.ascentMeters))
        row("descent", context.getString(R.string.act_edit_descent),
            elevationText(band?.extras?.get("activity_total_descent") ?: o.descentMeters),
            elevationText(s.descentMeters))
        row("altitude", context.getString(R.string.act_edit_altitude),
            altitudeRange(band?.extras?.get("activity_min_altitude") ?: o.minAltitudeMeters,
                band?.extras?.get("activity_max_altitude") ?: o.maxAltitudeMeters),
            altitudeRange(s.minAltitudeMeters, s.maxAltitudeMeters))
        row("steps", context.getString(R.string.act_edit_steps), null, stepsText(s.steps))
        row("spo2", context.getString(R.string.act_edit_spo2), null, percentText(s.avgSpo2))
        row("respiration", context.getString(R.string.act_edit_respiration), null, respirationText(s.avgRespiration))

        // Proprietary/session-only values are explicitly not presented as recomputed results.
        val caloriesOld = band?.calories
        comparisonHolder.addView(TextView(context).apply {
            tag = "editor_compare_calories"
            text = if (caloriesOld != null) context.getString(R.string.act_edit_original_only_row,
                context.getString(R.string.act_edit_calories), caloriesText(caloriesOld))
            else context.getString(R.string.act_edit_compare_row, context.getString(R.string.act_edit_calories), na(), na())
            textSize = 13f
            setTextColor(palette.muted)
            setPadding(0, dp(3), 0, 0)
        })
        comparisonHolder.addView(TextView(context).apply {
            tag = "editor_compare_training_effect"
            text = if (band?.trainingEffect != null) context.getString(R.string.act_edit_original_only_row,
                context.getString(R.string.act_edit_training_effect), String.format(Locale.getDefault(), "%.1f", band.trainingEffect))
            else context.getString(R.string.act_edit_compare_row, context.getString(R.string.act_edit_training_effect), na(), na())
            textSize = 13f
            setTextColor(palette.muted)
            setPadding(0, dp(3), 0, 0)
        })
        comparisonHolder.addView(TextView(context).apply {
            tag = "editor_compare_hr_zones"
            text = context.getString(R.string.act_edit_hr_zones_original)
            textSize = 12f
            setTextColor(palette.muted)
            setPadding(0, dp(3), 0, 0)
        })
        comparisonHolder.addView(TextView(context).apply {
            tag = "editor_compare_note"
            text = context.getString(R.string.act_edit_original_only_note)
            textSize = 11f
            setTextColor(palette.muted)
            setPadding(0, dp(6), 0, 0)
        })
    }

    private fun renderOverlap(overlaps: List<ActivityEditRange>) {
        if (overlaps.isEmpty()) {
            overlapView.text = ""
            overlapView.visibility = GONE
            return
        }
        val names = overlaps.take(3).joinToString("; ") {
            previewFormat.format(Instant.ofEpochMilli(it.startMs)) + "–" + previewFormat.format(Instant.ofEpochMilli(it.endMs))
        }
        overlapView.text = context.getString(R.string.act_edit_overlap_warning, overlaps.size, names)
        overlapView.visibility = VISIBLE
        overlapView.contentDescription = overlapView.text
    }

    private fun onTimelineTimeSelected(timeMs: Long?) {
        selectedTimeMs = timeMs
        timeline.setSelectedTime(timeMs)
        routeView?.updateSelection(currentSelectionOverlay())
        inlineMap?.updateSelection(currentSelectionOverlay())
        val ds = dataset
        if (timeMs == null || ds == null) {
            readoutView.text = context.getString(R.string.act_edit_readout_none)
            return
        }
        val parts = ArrayList<String>()
        for (key in ActivityEditEngine.METRIC_KEYS) {
            val samples = ds.series[key].orEmpty()
            val nearest = samples.minByOrNull { kotlin.math.abs(it.timeMs - timeMs) } ?: continue
            if (kotlin.math.abs(nearest.timeMs - timeMs) <= 10_000L) {
                parts += metricLabel(key) + " " + metricValueText(key, nearest.value)
            }
        }
        readoutView.text = if (parts.isEmpty()) context.getString(R.string.act_edit_readout_empty, dateTimeFormat.format(Instant.ofEpochMilli(timeMs)))
        else context.getString(R.string.act_edit_readout, dateTimeFormat.format(Instant.ofEpochMilli(timeMs)), parts.joinToString(" · "))
    }

    private fun metricValueText(key: String, value: Double): String = when (key) {
        "heart_rate" -> "${String.format(Locale.getDefault(), "%.0f", value)} bpm"
        "speed" -> String.format(Locale.getDefault(), "%.1f km/h", value * 3.6)
        "altitude" -> "${String.format(Locale.getDefault(), "%.0f", value)} m"
        "cadence" -> String.format(Locale.getDefault(), "%.0f rpm", value)
        "distance" -> String.format(Locale.getDefault(), "%.0f m", value)
        "respiration" -> String.format(Locale.getDefault(), "%.1f /min", value)
        "spo2" -> String.format(Locale.getDefault(), "%.0f %%", value)
        "steps" -> String.format(Locale.getDefault(), "%.0f", value)
        "power" -> String.format(Locale.getDefault(), "%.0f W", value)
        "rr_ms" -> String.format(Locale.getDefault(), "%.0f ms", value)
        else -> String.format(Locale.getDefault(), "%.1f", value)
    }

    private fun showDateTimeDialog(isStart: Boolean) {
        if (editContext == null) return
        val current = if (isStart) selectionStartMs else selectionEndMs
        val input = EditText(context).apply {
            tag = "editor_datetime_input"
            setText(LocalDateTime.ofInstant(Instant.ofEpochMilli(current), zone).format(inputFormat))
            hint = context.getString(R.string.act_edit_datetime_hint)
            isSingleLine = true
            minHeight = dp(48)
        }
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(input)
            addView(TextView(context).apply {
                tag = "editor_datetime_ambiguous_hint"
                text = context.getString(R.string.act_edit_datetime_ambiguous_hint)
                textSize = 12f
                setTextColor(palette.muted)
                setPadding(0, dp(6), 0, 0)
            })
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (isStart) R.string.act_edit_dialog_start else R.string.act_edit_dialog_end)
            .setView(ScrollView(context).apply { addView(container) })
            .setPositiveButton(R.string.action_apply, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = parseDateTime(input.text?.toString().orEmpty())
                if (parsed == null) {
                    input.error = context.getString(R.string.act_edit_datetime_invalid)
                    return@setOnClickListener
                }
                val ok = if (isStart) applyDraftRange(parsed, selectionEndMs)
                else applyDraftRange(selectionStartMs, parsed)
                if (ok) dialog.dismiss()
                else input.error = errorView.text
            }
        }
        dialog.show()
    }

    private fun parseDateTime(text: String): Long? = ActivityEditorTimeInput.parse(text, zone)

    private fun extendLoadedRange() {
        val ctx = editContext ?: return
        val original = ctx.originalEntry
        val ext = 60 * 60_000L
        val origEnd = original.endMs ?: availableEndMs
        val newStart = maxOf(0L, maxOf(original.startMs - MAX_EXTENSION_MS, availableStartMs - ext))
        val newEnd = minOf(origEnd + MAX_EXTENSION_MS, maxOf(availableEndMs + ext, origEnd + ext))
        if (newStart >= availableStartMs && newEnd <= availableEndMs) return
        val actualStart = minOf(newStart, availableStartMs)
        val actualEnd = maxOf(newEnd, availableEndMs)
        if (actualStart == availableStartMs && actualEnd == availableEndMs) return
        val gen = ++generation
        statusView.visibility = GONE
        previewStatus.visibility = VISIBLE
        previewStatus.text = context.getString(R.string.act_edit_loading)
        executor.execute {
            val loaded = runCatching {
                ActivityEditDataLoader.load(appContext, original, ctx.rawPoints, actualStart, actualEnd)
            }.getOrNull()
            main.post {
                if (gen != generation || loaded == null) return@post
                dataset = loaded
                availableStartMs = actualStart
                availableEndMs = actualEnd
                selectionStartMs = selectionStartMs.coerceIn(availableStartMs, availableEndMs - 1000L)
                selectionEndMs = selectionEndMs.coerceIn(selectionStartMs + 1000L, availableEndMs)
                timeline.setData(loaded, selectionStartMs, selectionEndMs, availableStartMs, availableEndMs, visibleMetrics)
                timeline.expandViewToAvailable()
                bindDataset()
            }
        }
    }

    private fun openMapPreview() {
        val ds = dataset ?: return
        if (ds.points.size < 2) return
        val existing = inlineMap
        if (existing != null) {
            routeHolder.removeView(existing)
            existing.release()
            inlineMap = null
            mapButton.text = context.getString(R.string.act_edit_open_map)
            return
        }
        val map = MapTrackView(context, ds.points, currentSelectionOverlay()).also {
            it.tag = "editor_inline_map"
            inlineMap = it
        }
        routeHolder.addView(map, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        mapButton.text = context.getString(R.string.act_edit_close_map)
    }

    private fun computeOverlaps(): List<ActivityEditRange> {
        val ctx = editContext ?: return emptyList()
        val ranges = ctx.effectiveEntries.mapNotNull { entry ->
            if (entry.key == ctx.originalEntry.key) null else entry.endMs?.let { ActivityEditRange(entry.key, entry.startMs, it) }
        }
        return ActivityEditEngine.overlaps(selectionStartMs, selectionEndMs, ranges)
    }

    private fun confirmAndSave() {
        val ctx = editContext ?: return
        val original = ctx.originalEntry
        val origEnd = original.endMs ?: return
        if (selectionEndMs <= selectionStartMs) {
            showEditorError(context.getString(R.string.act_edit_invalid_range)); return
        }
        val unchanged = selectionStartMs == original.startMs && selectionEndMs == origEnd
        if (unchanged) {
            persistWindow(null)
            return
        }
        val overlaps = computeOverlaps()
        if (overlaps.isNotEmpty()) {
            AlertDialog.Builder(context)
                .setTitle(R.string.act_edit_overlap_confirm_title)
                .setMessage(context.getString(R.string.act_edit_overlap_confirm_message, overlaps.size, overlapSummary(overlaps)))
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.act_edit_save_anyway) { _, _ -> persistWindow(null) }
                .show()
        } else {
            persistWindow(null)
        }
    }

    private fun overlapSummary(overlaps: List<ActivityEditRange>): String =
        overlaps.take(3).joinToString("; ") {
            previewFormat.format(Instant.ofEpochMilli(it.startMs)) + "–" + previewFormat.format(Instant.ofEpochMilli(it.endMs))
        }

    internal fun saveForTest(bypassOverlapConfirmation: Boolean = false) {
        if (bypassOverlapConfirmation) persistWindow(null) else confirmAndSave()
    }

    private fun persistWindow(@Suppress("UNUSED_PARAMETER") guard: String?) {
        val ctx = editContext ?: return
        val original = ctx.originalEntry
        val origEnd = original.endMs ?: return
        val ds = dataset ?: return
        val start = selectionStartMs
        val end = selectionEndMs
        if (start == original.startMs && end == origEnd) {
            executor.execute {
                val ok = ActivityEditStore.restoreOriginal(appContext, original.key)
                main.post { onSaved(ok, null) }
            }
            return
        }
        val gen = previewGeneration
        executor.execute {
            val summary = runCatching { ActivityEditEngine.preview(ds, start, end).summary }.getOrNull()
            val existing = ActivityEditStore.get(appContext, original.key)
            val window = ActivityEditWindow(
                activityKey = original.key,
                originalStartMs = original.startMs,
                originalEndMs = origEnd,
                startMs = start,
                endMs = end,
                updatedAtMs = System.currentTimeMillis(),
                revision = (existing?.revision ?: 0) + 1,
                summary = summary,
            )
            val ok = ActivityEditStore.save(appContext, window)
            main.post {
                if (gen != previewGeneration) return@post
                onSaved(ok, window)
            }
        }
    }

    private fun onSaved(ok: Boolean, window: ActivityEditWindow?) {
        if (!ok) {
            showEditorError(context.getString(R.string.act_edit_save_error))
            return
        }
        val ctx = editContext ?: return
        editContext = ctx.copy(correction = window, correctionsByKey = if (window == null) ctx.correctionsByKey - ctx.originalEntry.key else ctx.correctionsByKey + (ctx.originalEntry.key to window))
        if (window != null) {
            selectionStartMs = window.startMs
            selectionEndMs = window.endMs
            updateSelectionViews()
        }
        android.widget.Toast.makeText(
            context,
            context.getString(if (window == null) R.string.act_edit_restored else R.string.act_edit_saved),
            android.widget.Toast.LENGTH_SHORT,
        ).show()
        finishEditor()
    }

    private fun restoreOriginal() {
        val ctx = editContext ?: return
        val original = ctx.originalEntry
        val origEnd = original.endMs ?: return
        val exists = ActivityEditStore.get(appContext, original.key) != null
        if (!exists) {
            applyDraftRange(original.startMs, origEnd)
            return
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.act_edit_restore_confirm_title)
            .setMessage(R.string.act_edit_restore_confirm_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.act_edit_restore_original) { _, _ ->
                executor.execute {
                    val ok = ActivityEditStore.restoreOriginal(appContext, original.key)
                    main.post {
                        if (!ok) { showEditorError(context.getString(R.string.act_edit_save_error)); return@post }
                        val current = editContext
                        if (current != null) editContext = current.copy(
                            correction = null,
                            correctionsByKey = current.correctionsByKey - original.key,
                        )
                        applyDraftRange(original.startMs, origEnd)
                        updateSelectionViews()
                        android.widget.Toast.makeText(context, context.getString(R.string.act_edit_restored), android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun finishEditor() {
        (context as? Activity)?.finish()
    }

    private fun na(): String = context.getString(R.string.act_edit_not_available)

    private fun durationText(seconds: Double): String {
        val total = Math.round(seconds).coerceAtLeast(0L)
        return String.format(Locale.ROOT, "%02d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
    }

    private fun durationTextOrNull(seconds: Double?): String? = seconds?.let(::durationText)

    private fun distanceText(value: Double?): String? =
        value?.takeIf { it.isFinite() && it >= 0 }?.let { String.format(Locale.getDefault(), "%.2f km", it / 1000.0) }

    private fun speedText(value: Double?): String? =
        value?.takeIf { it.isFinite() && it >= 0 }?.let { String.format(Locale.getDefault(), "%.1f km/h", it * 3.6) }

    private fun paceText(speedMps: Double?): String? {
        val s = speedMps?.takeIf { it.isFinite() && it > 0 } ?: return null
        val secPerKm = Math.round(1000.0 / s)
        return String.format(Locale.ROOT, "%d:%02d /km", secPerKm / 60, secPerKm % 60)
    }

    private fun hrText(avg: Double?, min: Double?, max: Double?): String? {
        if (avg == null && min == null && max == null) return null
        fun f(v: Double?) = v?.let { String.format(Locale.getDefault(), "%.0f", it) } ?: "–"
        return String.format(Locale.getDefault(), "%s/%s–%s bpm", f(avg), f(min), f(max))
    }

    private fun elevationText(value: Double?): String? =
        value?.takeIf { it.isFinite() }?.let { String.format(Locale.getDefault(), "%.0f m", it) }

    private fun altitudeRange(min: Double?, max: Double?): String? =
        if (min == null && max == null) null else "${min?.let { String.format(Locale.getDefault(), "%.0f", it) } ?: "–"}–${max?.let { String.format(Locale.getDefault(), "%.0f", it) } ?: "–"} m"

    private fun stepsText(value: Double?): String? =
        value?.takeIf { it.isFinite() && it >= 0 }?.let { String.format(Locale.getDefault(), "%.0f", it) }

    private fun percentText(value: Double?): String? =
        value?.takeIf { it.isFinite() }?.let { String.format(Locale.getDefault(), "%.0f %%", it) }

    private fun respirationText(value: Double?): String? =
        value?.takeIf { it.isFinite() }?.let { String.format(Locale.getDefault(), "%.1f /min", it) }

    private fun caloriesText(value: Double): String =
        String.format(Locale.getDefault(), "%.0f kcal", value)

    /** Stops background work when the hosting activity is destroyed. */
    fun release() {
        generation++
        previewGeneration++
        executor.shutdownNow()
        inlineMap?.release()
        inlineMap = null
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    private companion object {
        /** QA can extend up to one week on each side of the original range in bounded 60-minute steps. */
        const val MAX_EXTENSION_MS = 7L * 24L * 3600_000L
    }
}
