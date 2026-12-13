package de.pulselibre

import android.content.Context
import de.pulselibre.wearable.cirqa.protocol.GarminDeviceStatusProtobuf as CirqaGarminDeviceStatusProtobuf
import org.json.JSONObject
import java.time.Instant

/** Wear state of the band as shown in the header button (#649). Only evidenced states, otherwise [UNKNOWN]. */
internal enum class WearState { WORN, NOT_WORN, OFFLINE, UNKNOWN }

/** Newest live respiration value (service 21) with its reception time; the only wear evidence the app has today. */
internal data class RespirationSample(val receivedAtMs: Long, val value: Double)

/**
 * Pure rules of the combined band status / battery / settings button (#649).
 *
 * Wear evidence: the band itself reports the documented Garmin respiration status code -100 ("off wrist") when it is
 * not worn, and a respiration rate only while it measures on the wrist. Nothing else (no heart-rate guess, no motion
 * heuristic) is used; without a fresh respiration reading the state stays [WearState.UNKNOWN].
 */
internal object WearableStatus {
    const val OFF_WRIST_CODE = -100.0
    /** Same freshness as the connection status: older evidence says nothing about now. */
    const val FRESH_MS = CirqaLinkStatus.FRESH_READING_MS
    /** A band battery value older than this is not shown as a current number. */
    const val BATTERY_MAX_AGE_MS = 12 * 3_600_000L
    const val LOW_BATTERY_PERCENT = 15

    /**
     * Owner 29.11.2026 (the icon kept changing while the band was worn): the respiration code alone is often missing or
     * "-200 large motion" while walking, which showed "?". Now:
     *  - off-wrist code (-100) or [noPulse] (readings without a pulse for over a minute) -> NOT_WORN
     *  - a fresh respiration rate or a fresh pulse ([pulseFresh]) -> WORN
     *  - otherwise UNKNOWN, which [stable] bridges with the last clear state for a few minutes.
     */
    fun state(online: Boolean, respiration: RespirationSample?, nowMs: Long, noPulse: Boolean = false, pulseFresh: Boolean = false): WearState {
        if (!online) return WearState.OFFLINE
        val sample = respiration?.takeIf { it.receivedAtMs in (nowMs - FRESH_MS)..(nowMs + 60_000L) }
        return when {
            sample?.value == OFF_WRIST_CODE -> WearState.NOT_WORN
            noPulse -> WearState.NOT_WORN
            sample != null && sample.value > 0 && sample.value.isFinite() -> WearState.WORN
            pulseFresh -> WearState.WORN
            else -> WearState.UNKNOWN // -200 large motion, -300 invalid, nothing fresh: no statement about wearing
        }
    }

    /** How long a clear state (worn / not worn) is kept when the next check says nothing. */
    const val STICKY_MS = 5 * 60_000L
    /** A pulse younger than this counts as evidence that the band is worn. */
    const val PULSE_FRESH_MS = 90_000L

    /** Bridges short "no statement" phases so the icon does not flicker; real changes (worn <-> not worn) pass at once. */
    fun stable(current: WearState, lastClear: WearState?, lastClearAtMs: Long, nowMs: Long): WearState =
        if (current == WearState.UNKNOWN && lastClear != null && lastClear != WearState.UNKNOWN && lastClear != WearState.OFFLINE &&
            nowMs - lastClearAtMs in 0..STICKY_MS) lastClear else current

    /** What the battery part of the button shows: the newest known value, marked [current] only when it is fresh. */
    /** [charging]: the band itself reported "charging" with a current value (#801 E); never inferred from a rising percentage. */
    data class BatteryShown(val percent: Int, val current: Boolean, val ageMs: Long?, val charging: Boolean = false)

    /**
     * The newest stored band battery value, or null when none exists. It is always shown (the device page shows it too);
     * [BatteryShown.current] is false when the band is offline, the value has no time or is older than
     * [BATTERY_MAX_AGE_MS] – the button then draws it grey as "last known".
     */
    fun battery(online: Boolean, reading: BatteryReading?, nowMs: Long): BatteryShown? {
        val percent = reading?.percent?.takeIf { it in 0..100 } ?: return null
        val observed = reading.observedAtMs?.takeIf { it <= nowMs + 60_000L }
        val age = observed?.let { (nowMs - it).coerceAtLeast(0) }
        val current = online && age != null && age <= BATTERY_MAX_AGE_MS
        val charging = current && (reading.statusLabel.equals(CirqaGarminDeviceStatusProtobuf.STATUS_CHARGING, ignoreCase = true) ||
            DeviceMetadataFormat.chargingFromFitCode(reading.statusCode))
        return BatteryShown(percent, current, age, charging)
    }

    fun isLow(percent: Int?): Boolean = percent != null && percent <= LOW_BATTERY_PERCENT

    /** Newest of the live (GATT/GDI) and FIT battery values. */
    fun newestBattery(vararg readings: BatteryReading?): BatteryReading? =
        readings.filterNotNull().maxByOrNull { it.observedAtMs ?: Long.MIN_VALUE }

    fun wearText(strings: Strings, state: WearState): String = strings.get(when (state) {
        WearState.WORN -> R.string.wear_worn
        WearState.NOT_WORN -> R.string.wear_not_worn
        WearState.OFFLINE -> R.string.wear_offline
        WearState.UNKNOWN -> R.string.wear_unknown
    })

    fun batteryText(strings: Strings, shown: BatteryShown?): String = when {
        shown == null -> strings.get(R.string.wear_battery_none)
        shown.current -> strings.get(R.string.wear_battery_value, shown.percent, CirqaLinkStatus.ageText(strings, shown.ageMs ?: 0)) +
            (if (isLow(shown.percent)) strings.get(R.string.wear_battery_low) else "") +
            (if (shown.charging) strings.get(R.string.wear_battery_charging) else "")
        shown.ageMs != null -> strings.get(R.string.wear_battery_last, shown.percent, CirqaLinkStatus.ageText(strings, shown.ageMs))
        else -> strings.get(R.string.wear_battery_last_untimed, shown.percent)
    }

    fun statusZoneDescription(strings: Strings, link: CirqaLinkStatus.Result, state: WearState): String =
        strings.get(R.string.wear_zone_status_cd, link.label, wearText(strings, state))

    fun batteryZoneDescription(strings: Strings, shown: BatteryShown?): String =
        strings.get(R.string.wear_zone_battery_cd, batteryText(strings, shown))

    fun statusDetails(strings: Strings, link: CirqaLinkStatus.Result, state: WearState): String =
        strings.get(R.string.wear_status_detail, link.label, wearText(strings, state))

    fun batteryDetails(strings: Strings, reading: BatteryReading?, shown: BatteryShown?): String = buildString {
        if (reading == null || shown == null) { append(strings.get(R.string.wear_battery_detail_none)) } else {
            val source = strings.get(when (reading.source) {
                null -> R.string.wear_src_fit
                "GATT_BATTERY" -> R.string.wear_src_gatt
                "GARMIN_GDI_STATUS" -> R.string.wear_src_gdi
                else -> R.string.wear_src_other
            })
            val age = shown.ageMs?.let { CirqaLinkStatus.ageText(strings, it) } ?: "?"
            append(strings.get(R.string.wear_battery_detail, shown.percent, age, source))
            if (isLow(shown.percent)) append("\n").append(strings.get(R.string.wear_battery_detail_low))
            if (!shown.current) append("\n\n").append(strings.get(R.string.wear_battery_detail_old))
        }
        append("\n\n").append(strings.get(R.string.wear_battery_detail_note))
    }
}

/** Reads the inputs of the header button from local storage only: no BLE access, no sync. Call off the UI thread. */
internal object WearableStatusReader {
    data class Inputs(val respiration: RespirationSample?, val battery: BatteryReading?, val lastPulseMs: Long? = null)

    fun read(context: Context, database: CirqaDatabase): Inputs {
        val respiration = try {
            database.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = 21
                   ORDER BY dashboard_time DESC, id DESC LIMIT 1""", null
            ).use { c ->
                if (!c.moveToFirst()) null else {
                    val item = JSONObject(c.getString(0))
                    val time = Instant.parse(item.getString("received_at_utc")).toEpochMilli()
                    val value = (item.opt("breaths_per_min") as? Number)?.toDouble()
                    value?.let { RespirationSample(time, it) }
                }
            }
        } catch (_: Exception) { null }
        val live = try { DeviceMetadataFormat.batteryReading(database.latestLiveDeviceMetadata()) } catch (_: Exception) { null }
        // newest valid live pulse (service 6), for the "not worn" inference
        val lastPulse = try {
            database.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = 6
                   ORDER BY dashboard_time DESC, id DESC LIMIT 30""", null
            ).use { c ->
                var found: Long? = null
                while (found == null && c.moveToNext()) {
                    val item = JSONObject(c.getString(0))
                    if (item.optLong("bpm", -1) in 1..240) found = Instant.parse(item.getString("received_at_utc")).toEpochMilli()
                }
                found
            }
        } catch (_: Exception) { null }
        return Inputs(respiration, WearableStatus.newestBattery(live, DeviceBatteryReader.read(context)), lastPulse)
    }
}
