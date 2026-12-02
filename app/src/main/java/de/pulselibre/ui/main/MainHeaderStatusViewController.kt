package de.pulselibre.ui.main

import android.content.Context
import androidx.appcompat.app.AlertDialog
import de.pulselibre.CirqaLinkStatus
import de.pulselibre.DialogProbe
import de.pulselibre.R
import de.pulselibre.Strings
import de.pulselibre.WearState
import de.pulselibre.WearableStatus
import de.pulselibre.WearableStatusControl
import de.pulselibre.WearableStatusReader

/** Owns the header's status/battery/settings hit areas and their accessible details dialogs. */
internal class MainHeaderStatusViewController(
    context: Context,
    private val resolveWearState: (Boolean, WearableStatusReader.Inputs?, Long) -> WearState,
    onSettingsRequested: () -> Unit,
) {
    val view = WearableStatusControl(context)
    private var link = CirqaLinkStatus.Result(CirqaLinkStatus.Kind.UNAVAILABLE, false, "")
    private var inputs: WearableStatusReader.Inputs? = null

    init {
        view.settingsZone.setOnClickListener { onSettingsRequested() }
        view.statusZone.setOnClickListener {
            val now = System.currentTimeMillis()
            val state = resolveWearState(link.online, inputs, now)
            DialogProbe.track(AlertDialog.Builder(context)
                .setTitle(R.string.wear_status_title)
                .setMessage(WearableStatus.statusDetails(Strings.of(context), link, state))
                .setPositiveButton(R.string.action_close, null)
                .create()).show()
        }
        view.batteryZone.setOnClickListener {
            val reading = inputs?.battery
            val shown = WearableStatus.battery(link.online, reading, System.currentTimeMillis())
            DialogProbe.track(AlertDialog.Builder(context)
                .setTitle(R.string.wear_battery_title)
                .setMessage(WearableStatus.batteryDetails(Strings.of(context), reading, shown))
                .setPositiveButton(R.string.action_close, null)
                .create()).show()
        }
    }

    fun render(link: CirqaLinkStatus.Result, inputs: WearableStatusReader.Inputs?, nowMs: Long) {
        this.link = link
        this.inputs = inputs
        val strings = Strings.of(view.context)
        val state = resolveWearState(link.online, inputs, nowMs)
        val battery = WearableStatus.battery(link.online, inputs?.battery, nowMs)
        view.show(
            state,
            battery,
            WearableStatus.statusZoneDescription(strings, link, state),
            WearableStatus.batteryZoneDescription(strings, battery),
            view.context.getString(R.string.wear_zone_settings_cd),
        )
    }

    fun setCompact(compact: Boolean) {
        view.compact = compact
    }
}
