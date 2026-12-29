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

    @Test fun twoDeviceIdentitiesKeepSeparateProvenanceAndRegistriesDoNotSharePayloads() {
        val first = GarminRealtime.Reading.HeartRate(72, 54)
            .toWearableObservation(GarminRealtime.HEART_RATE_SERVICE, 1000L, deviceId = "garmin-device-a")
        val second = GarminRealtime.Reading.HeartRate(88, null)
            .toWearableObservation(GarminRealtime.HEART_RATE_SERVICE, 1000L, deviceId = "garmin-device-b")
        assertEquals("garmin-device-a", first.provenance.deviceId)
        assertEquals("garmin-device-b", second.provenance.deviceId)
        assertEquals("garmin-realtime", first.provenance.protocolId)

        val registryA = GarminRealtime.Registry()
        val registryB = GarminRealtime.Registry()
        // Same dynamic handle number on two devices may map to different services.
        assertEquals(true, registryA.register(GarminRealtime.HEART_RATE_SERVICE, 1))
        assertEquals(true, registryB.register(GarminRealtime.STEPS_SERVICE, 1))
        val heartPacket = byteArrayOf(1, 0, 72, 54)
        val stepsPacket = byteArrayOf(1, 10, 0, 0, 0, 100, 0, 0, 0)
        assertEquals(GarminRealtime.Reading.HeartRate(72, 54), registryA.receive(heartPacket))
        assertEquals(null, registryA.receive(stepsPacket))
        assertEquals(GarminRealtime.Reading.Steps(10L, 100L), registryB.receive(stepsPacket))
        assertEquals(null, registryB.receive(heartPacket))
    }
}
