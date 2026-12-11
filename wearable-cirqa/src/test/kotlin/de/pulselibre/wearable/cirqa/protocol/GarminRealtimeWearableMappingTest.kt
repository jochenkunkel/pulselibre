package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class GarminRealtimeWearableMappingTest {
    @Test fun realtimeReadingsRoundTripWithoutChangingTypedValues() {
        val readings = listOf(
            GarminRealtime.HEART_RATE_SERVICE to GarminRealtime.Reading.HeartRate(72, null),
            GarminRealtime.HEART_RATE_SERVICE to GarminRealtime.Reading.HeartRate(72, 54),
            GarminRealtime.STEPS_SERVICE to GarminRealtime.Reading.Steps(1234L, 8000L),
            GarminRealtime.CALORIES_SERVICE to GarminRealtime.Reading.Calories(900L, 100L),
            GarminRealtime.INTENSITY_SERVICE to GarminRealtime.Reading.Intensity(12, 4),
            GarminRealtime.HRV_SERVICE to GarminRealtime.Reading.Hrv(850),
            GarminRealtime.STRESS_SERVICE to GarminRealtime.Reading.Stress(24),
            GarminRealtime.SPO2_SERVICE to GarminRealtime.Reading.SpO2(97),
            GarminRealtime.BODY_BATTERY_SERVICE to GarminRealtime.Reading.BodyBattery(65),
            GarminRealtime.RESPIRATION_SERVICE to GarminRealtime.Reading.Respiration(16),
        )

        readings.forEach { (service, reading) ->
            val observation = reading.toWearableObservation(service, receivedAtEpochMillis = 1234L)

            assertEquals("cirqa.service.$service", observation.metricId)
            assertEquals(1234L, observation.receivedAtEpochMillis)
            assertEquals(service to reading, observation.toGarminRealtimeReading())
        }
    }

    @Test fun unknownMetricDoesNotConvertToCirqasReading() {
        val observation = GarminRealtime.Reading.HeartRate(72, null)
            .toWearableObservation(GarminRealtime.HEART_RATE_SERVICE, receivedAtEpochMillis = 1234L)
            .copy(metricId = "other.metric")

        assertEquals(null, observation.toGarminRealtimeReading())
    }
}
