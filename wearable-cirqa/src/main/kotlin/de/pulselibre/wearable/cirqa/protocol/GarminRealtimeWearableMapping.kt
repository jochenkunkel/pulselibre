package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.GenericObservationSourceKind
import de.pulselibre.wearable.cirqa.CirqaWearableProfile
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableValue

/** Converts verified CIRQA realtime values to the neutral wearable event model without losing their typed values. */
fun GarminRealtime.Reading.toWearableObservation(
    service: Int,
    receivedAtEpochMillis: Long,
    deviceId: String = CirqaWearableProfile.IDENTITY_ID,
): WearableObservation {
    require(deviceId.isNotBlank()) { "Wearable observation requires a non-blank device id" }
    return WearableObservation(
    metricId = "cirqa.service.$service",
    value = when (this) {
        is GarminRealtime.Reading.HeartRate -> WearableValue.Pair(bpm.toLong(), restingBpm?.toLong() ?: 0L)
        is GarminRealtime.Reading.Steps -> WearableValue.Pair(count, goal)
        is GarminRealtime.Reading.Calories -> WearableValue.Pair(total, active)
        is GarminRealtime.Reading.Intensity -> WearableValue.Pair(moderate.toLong(), vigorous.toLong())
        is GarminRealtime.Reading.Hrv -> WearableValue.Integer(rrMs.toLong())
        is GarminRealtime.Reading.Stress -> WearableValue.Integer(level.toLong())
        is GarminRealtime.Reading.SpO2 -> WearableValue.Integer(percent.toLong())
        is GarminRealtime.Reading.BodyBattery -> WearableValue.Integer(level.toLong())
        is GarminRealtime.Reading.Respiration -> WearableValue.Integer(breathsPerMinute.toLong())
    },
    unit = when (this) {
        is GarminRealtime.Reading.HeartRate -> "bpm"
        is GarminRealtime.Reading.Steps -> "steps"
        is GarminRealtime.Reading.Calories -> "kcal"
        is GarminRealtime.Reading.Intensity -> "minutes"
        is GarminRealtime.Reading.Hrv -> "ms"
        is GarminRealtime.Reading.Stress -> "level"
        is GarminRealtime.Reading.SpO2 -> "%"
        is GarminRealtime.Reading.BodyBattery -> "%"
        is GarminRealtime.Reading.Respiration -> "breaths/min"
    },
    measuredAtEpochMillis = null,
    receivedAtEpochMillis = receivedAtEpochMillis,
    provenance = WearableProvenance(
        deviceId = deviceId,
        protocolId = "garmin-realtime",
        sourceKind = GenericObservationSourceKind.LIVE,
    ),
)
}

/** Bridges back only the CIRQA metrics currently accepted by the existing local recorder log. */
fun WearableObservation.toGarminRealtimeReading(): Pair<Int, GarminRealtime.Reading>? {
    val service = metricId.substringAfterLast('.').toIntOrNull() ?: return null
    val reading = when (service) {
        GarminRealtime.HEART_RATE_SERVICE -> (value as? WearableValue.Pair)?.let {
            GarminRealtime.Reading.HeartRate(it.first.toInt(), it.second.toInt().takeIf { resting -> resting > 0 })
        }
        GarminRealtime.STEPS_SERVICE -> (value as? WearableValue.Pair)?.let {
            GarminRealtime.Reading.Steps(it.first, it.second)
        }
        GarminRealtime.CALORIES_SERVICE -> (value as? WearableValue.Pair)?.let {
            GarminRealtime.Reading.Calories(it.first, it.second)
        }
        GarminRealtime.INTENSITY_SERVICE -> (value as? WearableValue.Pair)?.let {
            GarminRealtime.Reading.Intensity(it.first.toInt(), it.second.toInt())
        }
        GarminRealtime.HRV_SERVICE -> (value as? WearableValue.Integer)?.let {
            GarminRealtime.Reading.Hrv(it.value.toInt())
        }
        GarminRealtime.STRESS_SERVICE -> (value as? WearableValue.Integer)?.let {
            GarminRealtime.Reading.Stress(it.value.toInt())
        }
        GarminRealtime.SPO2_SERVICE -> (value as? WearableValue.Integer)?.let {
            GarminRealtime.Reading.SpO2(it.value.toInt())
        }
        GarminRealtime.BODY_BATTERY_SERVICE -> (value as? WearableValue.Integer)?.let {
            GarminRealtime.Reading.BodyBattery(it.value.toInt())
        }
        GarminRealtime.RESPIRATION_SERVICE -> (value as? WearableValue.Integer)?.let {
            GarminRealtime.Reading.Respiration(it.value.toInt())
        }
        else -> null
    } ?: return null
    return service to reading
}
