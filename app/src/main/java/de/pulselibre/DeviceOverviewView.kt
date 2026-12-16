package de.pulselibre

import de.pulselibre.wearable.core.metadata.DeviceMetadataFields

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Modern device overview: link hero, facts as icon chips, per-source reception, band metadata placeholders (#126). */
internal class DeviceOverviewView(context: Context) : LinearLayout(context) {
    private val palette = AppPalette.of(context)
    private val strings = Strings.of(context)
    private val locale: java.util.Locale = context.resources.configuration.locales[0]
    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d + 0.5f).toInt()
    private var link: CirqaLinkStatus.Result? = null
    private var stats: DeviceStats? = null
    private var recorderRunning = false
    private var battery: BatteryReading? = null
    private var metadata: List<LiveDeviceMetadata> = emptyList()
    private var pairingStatus: String? = null
    private var onPairingRequested: (() -> Unit)? = null
    private var showPairingAction = false

    // Owner 29.11.2026: hero, then the live recording (slot filled by MainActivity, never rebuilt), then foldable cards
    private val heroBox = LinearLayout(context).apply { orientation = VERTICAL }
    /** Holds the live-recording controls directly under the connection hero. */
    val recordingSlot = LinearLayout(context).apply { orientation = VERTICAL; tag = "device_recording_slot" }
    /** #1034: band activity state and "end and save", directly under the live recording; empty when nothing runs. */
    val activitySlot = LinearLayout(context).apply { orientation = VERTICAL; tag = "device_activity_slot" }
    private val details = LinearLayout(context).apply { orientation = VERTICAL }
    private val foldPrefs = context.getSharedPreferences("device_groups", Context.MODE_PRIVATE)

    init {
        orientation = VERTICAL; tag = "device_overview"
        addView(heroBox); addView(recordingSlot, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        addView(activitySlot, LayoutParams(-1, -2)); addView(details)
        render()
    }

    /** A sub-group tile (owner 30.11.: styling in [FoldTiles]); state kept across restarts. Returns the content container. */
    private fun foldCard(key: String, title: String, openByDefault: Boolean, parent: LinearLayout = details): LinearLayout {
        val level = if (parent === details) FoldTiles.Level.SUB else FoldTiles.Level.DETAIL
        val tile = FoldTiles.create(context, key, title, openByDefault, level, "device_fold_$key", foldPrefs)
        parent.addView(tile.root, FoldTiles.params(context, level))
        return tile.body
    }

    /** Stored band battery (#159); null keeps the honest "not available" state. */
    fun showBattery(reading: BatteryReading?) { if (battery != reading) { battery = reading; render() } }

    /**
     * Newest observed live values (#142/#159). Every value supplied by the band is displayed,
     * not only the four known placeholders, and its source/time stay visible with it.
     */
    fun showMetadata(values: List<LiveDeviceMetadata>) {
        if (values == metadata) return
        metadata = values
        DeviceMetadataFormat.batteryReading(values)?.let { battery = it }
        render()
    }

    fun update(link: CirqaLinkStatus.Result, running: Boolean) {
        val changed = this.link?.kind != link.kind || this.link?.online != link.online || recorderRunning != running
        this.link = link; recorderRunning = running
        if (changed) render() else heroSubtitle?.let { if (it.text.toString() != link.label) it.text = link.label }
    }

    /** A guided Android system-bond action; proprietary band initialization remains outside this step. */
    fun setPairingAction(visible: Boolean, status: String?, onRequest: (() -> Unit)?) {
        val changed = showPairingAction != visible || pairingStatus != status
        showPairingAction = visible
        pairingStatus = status
        onPairingRequested = onRequest
        if (changed) render()
    }

    /**
     * Rebuilds only when something visible changed. The device page refreshes every 20 s; a rebuild
     * removes all child views, which resets TalkBack focus and the scroll anchor (audit A6-59).
     */
    fun showStats(stats: DeviceStats) {
        this.stats = stats
        if (renderKey() != renderedKey) render()
    }

    private var renderedKey: String? = null

    /** Everything the stats section displays, including the relative ages, as one comparable string. */
    private fun renderKey(): String {
        val now = Instant.now()
        val ages = DeviceSource.entries.joinToString("|") { DeviceFormat.age(strings, stats?.lastBySource?.get(it), now) }
        return "$stats#$ages"
    }

    private var heroSubtitle: TextView? = null

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        this.text = text; textSize = size; setTextColor(color); includeFontPadding = false
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun card(): LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(14))
        background = GradientDrawable().apply { setColor(palette.card); cornerRadius = dp(20).toFloat(); setStroke(dp(1), palette.track) }
    }

    private fun render() {
        renderedKey = renderKey()
        heroBox.removeAllViews(); details.removeAllViews()
        val l = link
        // --- hero ---
        val online = l?.online == true
        val tone = when { online -> Color.rgb(31, 190, 112); recorderRunning -> Color.rgb(228, 112, 30); else -> palette.muted }
        val hero = card().apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, DesignTokens.heroColors(palette.dark)).apply {
                cornerRadius = dp(24).toFloat(); setStroke(dp(1), DesignTokens.heroStroke(palette.dark))
            }
        }
        val top = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // CIRQA is a fitness band, not a watch: the band icon sits in a ring whose colour is the link state.
        top.addView(FrameLayout(context).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x33000000); setStroke(dp(3), tone) }
            addView(PlIcon.view(context, PlIcon.CIRQA_BAND, 34), FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        }, LayoutParams(dp(62), dp(62)).apply { marginEnd = dp(14) })
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        val heroText = DesignTokens.heroText(palette.dark)
        texts.addView(label("CIRQA", DesignTokens.DETAIL_TITLE_SP, DesignTokens.heroSecondary(palette.dark), true))
        texts.addView(label(when {
            l == null -> context.getString(R.string.dev_hero_reading)
            online -> context.getString(R.string.dev_hero_connected)
            recorderRunning -> context.getString(R.string.dev_hero_reconnecting)
            l.kind == CirqaLinkStatus.Kind.UNAVAILABLE -> context.getString(R.string.dev_hero_not_paired)
            else -> context.getString(R.string.dev_hero_not_connected)
        }, DesignTokens.SUB_TITLE_SP, heroText, true))
        heroSubtitle = label(l?.label ?: "", 12f, DesignTokens.heroSecondary(palette.dark)).apply { setPadding(0, dp(2), 0, 0) }
        texts.addView(heroSubtitle)
        // #1032: after a phone change "not paired" left users without a next step; name it (only for not paired,
        // not for Bluetooth off or a missing permission, which have their own texts)
        if (l?.kind == CirqaLinkStatus.Kind.UNAVAILABLE && l.label == context.getString(R.string.gatt_not_paired))
            texts.addView(label(context.getString(R.string.dev_pair_hint), 12f, heroText).apply {
                tag = "device_pair_hint"; setPadding(0, dp(6), 0, 0)
            })
        top.addView(texts, LayoutParams(0, -2, 1f))
        hero.addView(top)
        hero.contentDescription = context.getString(if (online) R.string.dev_hero_cd_connected else R.string.dev_hero_cd_not_connected, l?.label.orEmpty())
        hero.isFocusable = true
        heroBox.addView(hero, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        if (showPairingAction) {
            val pairing = card()
            pairing.addView(label(context.getString(R.string.dev_pair_title), 15f, palette.ink, true))
            pairing.addView(label(pairingStatus ?: context.getString(R.string.dev_pair_instructions),
                12f, palette.muted).apply { setPadding(0, dp(6), 0, dp(8)) })
            pairing.addView(android.widget.Button(context).apply {
                text = context.getString(R.string.dev_pair_action)
                tag = "device_pair_button"
                setOnClickListener { onPairingRequested?.invoke() }
            })
            heroBox.addView(pairing, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }

        val s = stats
        // --- facts as icon chips (2 per row) ---
        val chips = listOf(
            Triple(PlIcon.SIGNAL, context.getString(R.string.dev_chip_reception),
                s?.let { context.getString(R.string.dev_chip_readings, DeviceFormat.count(it.readingsLastHour.toLong(), locale)) } ?: "…"),
            Triple(PlIcon.STORAGE, context.getString(R.string.dev_chip_storage),
                s?.let { context.getString(R.string.dev_chip_entries, DeviceFormat.count(it.totalEvents, locale), DeviceFormat.bytes(it.databaseBytes, locale)) } ?: "…"),
            Triple(PlIcon.SESSIONS, context.getString(R.string.dev_chip_sessions),
                s?.let { context.getString(R.string.dev_chip_sessions_value, it.sessionsToday, it.reconnectsToday) } ?: "…"),
            Triple(PlIcon.CALENDAR, context.getString(R.string.dev_chip_since),
                s?.firstReading?.let { DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(locale).withZone(ZoneId.systemDefault()).format(it) } ?: "–")
        )
        // owner 29.11.: the four facts in one foldable card
        val statsBody = foldCard("dev_stats", context.getString(R.string.dev_stats_title), false)
        // #812: the four facts as plain table rows (label left, value right)
        chips.forEach { (icon, title, value) ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(34)
                contentDescription = context.getString(R.string.dev_pair_cd, title, value); isFocusable = true }
            row.addView(PlIcon.view(context, icon, 22), LayoutParams(dp(28), dp(22)))
            row.addView(label(title, 13f, palette.ink), LayoutParams(0, -2, 1f))
            row.addView(label(value, 13f, palette.ink, true).apply { gravity = Gravity.END }, LayoutParams(0, -2, 1f))
            statsBody.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }

        // --- reception per source ---
        val reception = foldCard("dev_reception", context.getString(R.string.dev_reception_title), false)
        val now = Instant.now()
        DeviceSource.entries.forEach { src ->
            val last = s?.lastBySource?.get(src)
            val fresh = ReceptionFreshness.of(last, now)
            val col = when (fresh) {
                ReceptionFreshness.FRESH -> Color.rgb(31, 166, 113); ReceptionFreshness.RECENT -> Color.rgb(207, 166, 19)
                ReceptionFreshness.DELAYED -> Color.rgb(228, 112, 30); else -> palette.muted
            }
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(34) }
            row.addView(PlIcon.view(context, src.icon, 22), LayoutParams(dp(28), dp(22)))
            row.addView(label(context.getString(src.titleRes), 13f, palette.ink), LayoutParams(0, -2, 1f))
            row.addView(label(if (s == null) "…" else DeviceFormat.age(strings, last, now), 12f, col, true).apply {
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = GradientDrawable().apply { setColor(palette.tinted); cornerRadius = dp(12).toFloat(); setStroke(dp(1), col) }
            })
            row.contentDescription = context.getString(R.string.dev_pair_cd, context.getString(src.titleRes),
                if (s == null) context.getString(R.string.dev_being_read) else DeviceFormat.age(strings, last, now))
            reception.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }

        // --- band metadata: never infer battery, firmware or band clock from reception statistics ---
        val meta = foldCard("dev_meta", context.getString(R.string.dev_meta_title), true)
        meta.addView(label(context.getString(R.string.dev_meta_note), 11f, palette.muted),
            LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val firmware = DeviceInfoRows.firmware(metadata, strings)
        val identity = DeviceInfoRows.identity(metadata, strings)
        // owner 29.11.: no band clock row – the band does not report its time
        listOf(PlIcon.BATTERY to context.getString(R.string.dev_meta_battery), PlIcon.FIRMWARE to context.getString(R.string.dev_meta_firmware),
            PlIcon.IDENTITY to context.getString(R.string.dev_meta_identity)).forEach { (icon, name) ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(34) }
            val reading = if (icon == PlIcon.BATTERY) battery else null
            val fixed = when (icon) { PlIcon.FIRMWARE -> firmware; PlIcon.IDENTITY -> identity; else -> null }
            row.addView(PlIcon.view(context, icon, 22).apply { alpha = if (reading != null || fixed != null) 1f else 0.55f }, LayoutParams(dp(28), dp(22)))
            row.addView(label(name, 13f, palette.ink), LayoutParams(0, -2, 1f))
            if (reading != null) {
                val view = DeviceBatteryFormat.describe(strings, reading, System.currentTimeMillis())
                val column = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.END }
                column.addView(label(view.valueText, 14f, palette.ink, true))
                column.addView(DeviceBatteryBar(context, reading.percent,
                    DeviceBatteryFormat.levelColor(reading.percent, palette.dark), palette.track), LayoutParams(dp(120), dp(8)).apply { topMargin = dp(4); gravity = Gravity.END })
                column.addView(label(view.freshness, 11f, if (view.stale) palette.muted else palette.ink), LayoutParams(-2, -2).apply { topMargin = dp(3) })
                row.addView(column)
                row.contentDescription = view.description
                row.tag = "device_battery_row"
            } else if (fixed != null) {
                val age = System.currentTimeMillis() - fixed.observedAtMs
                val fresh = age in 0..DeviceBatteryFormat.STALE_AFTER_MS
                val freshness = DeviceInfoRows.freshness(strings, fixed.observedAtMs, System.currentTimeMillis())
                val column = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.END }
                column.addView(label(fixed.text, 13f, palette.ink, true).apply { gravity = Gravity.END })
                column.addView(label(freshness, 11f, if (fresh) palette.muted else palette.ink).apply { gravity = Gravity.END },
                    LayoutParams(-2, -2).apply { topMargin = dp(3) })
                row.addView(column, LayoutParams(0, -2, 1f))
                row.contentDescription = strings.get(R.string.dev_meta_value_cd, name, fixed.text,
                    DeviceBatteryFormat.sourceLabel(strings, fixed.source), freshness)
                row.tag = "device_fixed_${icon.name.lowercase()}"
            } else {
                row.addView(label(context.getString(R.string.dev_unavailable), 12f, palette.muted))
                row.contentDescription = context.getString(R.string.dev_unavailable_cd, name)
            }
            meta.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        // Additional values actually offered by the band. Nothing is invented here: a row exists
        // only for a stored observation, and identifiers are masked by DeviceMetadataFormat.
        val covered = DeviceInfoRows.coveredByFixedRows(metadata, strings)
        val extras = metadata.filterNot { it.fieldKey in DeviceMetadataFields.PROMINENT || it.fieldKey == DeviceMetadataFields.BATTERY_LEVEL || covered(it) }
        // owner 29.11.: everything after name/serial is additional data – its own fold inside the band information
        val more = if (extras.isEmpty()) meta else foldCard("dev_meta_more", context.getString(R.string.dev_meta_more, extras.size), false, meta)
        if (metadata.any { DeviceInfoRows.gdiTextNumber(it.fieldKey) != null })
            more.addView(label(context.getString(R.string.dev_meta_gdi_note), 11f, palette.muted).apply { tag = "device_gdi_note" },
                LayoutParams(-1, -2).apply { topMargin = dp(10) })
        extras
            .sortedBy { DeviceInfoRows.gdiTextNumber(it.fieldKey) ?: 0 }
            .forEach { entry ->
                val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(34) }
                row.addView(PlIcon.view(context, PlIcon.INFO, 22), LayoutParams(dp(28), dp(22)))
                row.addView(label(DeviceMetadataFormat.label(entry, strings), 13f, palette.ink), LayoutParams(0, -2, 1f))
                val column = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.END }
                column.addView(label(DeviceMetadataFormat.displayValue(entry, strings), 13f, palette.ink, true).apply { gravity = Gravity.END })
                val age = System.currentTimeMillis() - entry.observedAtMs
                val freshness = DeviceInfoRows.freshness(strings, entry.observedAtMs, System.currentTimeMillis())
                column.addView(label(freshness, 11f, if (age in 0..DeviceBatteryFormat.STALE_AFTER_MS) palette.muted else palette.ink).apply { gravity = Gravity.END },
                    LayoutParams(-2, -2).apply { topMargin = dp(3) })
                // Label and value share the row (value may wrap) so a long note never squeezes the name to one letter per line.
                row.addView(column, LayoutParams(0, -2, 1f))
                val sourceLabel = DeviceBatteryFormat.sourceLabel(strings, entry.source)
                row.contentDescription = strings.get(R.string.dev_meta_value_cd,
                    DeviceMetadataFormat.label(entry, strings), DeviceMetadataFormat.displayValue(entry, strings), sourceLabel, freshness)
                row.tag = "device_metadata_${entry.fieldKey}"
                more.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(4) })
            }
    }

}
