package de.pulselibre

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.widget.SwitchCompat
import android.widget.TextView
import de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataDiagnosticKind
import de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataDiagnostics
import de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataSessionOwnership
import de.pulselibre.wearable.cirqa.android.ble.CirqaSettingsGattSession
import de.pulselibre.wearable.cirqa.protocol.CirqaNotificationSettingsCatalog.Reading
import de.pulselibre.wearable.cirqa.protocol.CirqaNotificationSettingsCatalog.Setting
import de.pulselibre.wearable.cirqa.protocol.CirqaSettingsSession.Outcome
import java.util.Locale

/**
 * Band notification and alert settings (#1168). Every switch shows the value the band itself
 * reported; a change is shown only after the band acknowledged it and a read-back confirmed it.
 * Settings the band did not verify or greys out stay disabled. Nothing is cached as band state.
 */
internal class BandSettingsDialog(private val activity: Activity, private val dp: (Int) -> Int) {
    private var session: CirqaSettingsGattSession? = null
    private val status = TextView(activity)
    private val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val switches = LinkedHashMap<Setting, SwitchCompat>()

    fun show() {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(TextView(activity).apply { text = activity.getString(R.string.band_settings_explainer) })
            addView(status.apply { setPadding(0, dp(8), 0, dp(8)) })
            addView(list)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.band_settings_title)
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton(R.string.band_settings_close, null)
            .setNeutralButton(R.string.band_settings_reload, null)
            .create()
        dialog.setOnDismissListener { session?.close(); session = null }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { run(null) }
        }
        dialog.show()
        run(null)
    }

    private fun run(change: Pair<Setting, Boolean>?) {
        if (session != null) return
        val adapter = activity.getSystemService(BluetoothManager::class.java)?.adapter
        val device = try {
            adapter?.bondedDevices.orEmpty().firstOrNull { it.name?.contains("CIRQA", ignoreCase = true) == true }
        } catch (_: SecurityException) {
            status.setText(R.string.band_settings_permission); return
        }
        if (device == null) { status.setText(R.string.band_settings_no_band); return }
        setBusy(true, if (change == null) R.string.band_settings_reading else R.string.band_settings_writing)
        val current = CirqaSettingsGattSession(activity, device, ownership, diagnostics)
        session = current
        current.start(Locale.getDefault().toLanguageTag().replace('-', '_'), change) { result ->
            if (session !== current) return@start
            session = null
            if (result.readings.isNotEmpty()) render(result.readings)
            setBusy(false, message(result, change != null))
        }
    }

    private fun message(result: CirqaSettingsGattSession.Result, changing: Boolean): Int = when {
        result.failure == CirqaSettingsGattSession.Failure.BUSY -> R.string.band_settings_busy
        result.failure == CirqaSettingsGattSession.Failure.PERMISSION -> R.string.band_settings_permission
        result.failure == CirqaSettingsGattSession.Failure.NO_ML_CHANNEL -> R.string.band_settings_unsupported
        result.failure == CirqaSettingsGattSession.Failure.BOOTSTRAP_PENDING -> R.string.band_settings_bootstrap_pending
        result.failure != null -> if (changing) R.string.band_settings_change_unknown else R.string.band_settings_failed
        result.outcome == Outcome.READ_COMPLETE -> R.string.band_settings_read_ok
        result.outcome == Outcome.CHANGE_CONFIRMED -> R.string.band_settings_change_ok
        result.outcome == Outcome.CHANGE_REJECTED -> R.string.band_settings_change_rejected
        result.outcome == Outcome.CHANGE_NOT_ALLOWED -> R.string.band_settings_change_not_allowed
        else -> R.string.band_settings_failed
    }

    private fun render(readings: List<Reading>) {
        for (reading in readings) {
            val view = switches.getOrPut(reading.setting) {
                SwitchCompat(activity).apply {
                    text = activity.getString(label(reading.setting))
                    setPadding(0, dp(6), 0, dp(6))
                    list.addView(this)
                }
            }
            view.setOnCheckedChangeListener(null)
            view.isChecked = reading.enabled == true
            view.tag = reading
            view.isEnabled = reading.available && !reading.disabledByBand
            view.setOnCheckedChangeListener { button, checked ->
                // Show the band's value until the change is confirmed; the session re-renders it.
                button.setOnCheckedChangeListener(null)
                button.isChecked = !checked
                run(reading.setting to checked)
            }
        }
    }

    private fun setBusy(busy: Boolean, messageRes: Int) {
        status.setText(messageRes)
        switches.values.forEach { switch ->
            val reading = switch.tag as? Reading
            switch.isEnabled = !busy && reading != null && reading.available && !reading.disabledByBand
        }
    }

    private val ownership = object : CirqaMetadataSessionOwnership {
        override fun acquire(candidate: Any): Boolean = CirqaBleSessionGate.acquire(
            candidate, de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.SETTINGS,
        )
        override fun release(candidate: Any) = CirqaBleSessionGate.release(candidate)
    }

    private val diagnostics = object : CirqaMetadataDiagnostics {
        override fun record(kind: CirqaMetadataDiagnosticKind, size: Int, status: Int?, channel: Int?) {
            val captureKind = when (kind) {
                CirqaMetadataDiagnosticKind.CONNECT -> BleCapture.Kind.CONNECT
                CirqaMetadataDiagnosticKind.DISCONNECT -> BleCapture.Kind.DISCONNECT
                CirqaMetadataDiagnosticKind.SERVICE_DISCOVERY -> BleCapture.Kind.SERVICE_DISCOVERY
                CirqaMetadataDiagnosticKind.GATT_READ -> BleCapture.Kind.GATT_READ
                CirqaMetadataDiagnosticKind.NOTIFICATION -> BleCapture.Kind.NOTIFICATION
                CirqaMetadataDiagnosticKind.WRITE -> BleCapture.Kind.WRITE
                CirqaMetadataDiagnosticKind.ERROR -> BleCapture.Kind.ERROR
            }
            BleCapture.record(captureKind, size = size, status = status, channel = channel)
        }
    }

    companion object {
        fun label(setting: Setting): Int = when (setting) {
            Setting.HIGH_STRESS -> R.string.band_setting_high_stress
            Setting.VO2MAX_CHANGE -> R.string.band_setting_vo2max
            Setting.FITNESS_AGE -> R.string.band_setting_fitness_age
            Setting.SLEEP_SCORE_READY -> R.string.band_setting_sleep_score
            Setting.BEDTIME_APPROACHING -> R.string.band_setting_bedtime
            Setting.GOAL_ALERTS -> R.string.band_setting_goal_alerts
            Setting.SMART_NOTIFICATIONS -> R.string.band_setting_smart_notifications
            Setting.CALLS -> R.string.band_setting_calls
            Setting.TEXTS -> R.string.band_setting_texts
            Setting.HOURLY_ALERTS -> R.string.band_setting_hourly
            Setting.HIGH_HEART_RATE_ALERT -> R.string.band_setting_hr_high
            Setting.LOW_HEART_RATE_ALERT -> R.string.band_setting_hr_low
        }
    }
}
