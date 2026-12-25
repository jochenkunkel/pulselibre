package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.GenericObservationSourceKind
import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaCanonicalMappingTest {
    private fun map(service: Int, reading: GarminRealtime.Reading, at: Long = 1_000L) =
        CirqaCanonicalMapping.map(service, reading, at)

    @Test fun mapsEverySupportedRealtimeReadingTypeToCatalogMetricsAndHonestTimeProvenance() {
        val cases = listOf(
            Triple(GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(72, 54),
                listOf("heart_rate" to 72.0, "resting_heart_rate" to 54.0)),
            Triple(GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(1234, 8000),
                listOf("steps" to 1234.0, "step_goal" to 8000.0)),
            Triple(GarminRealtime.CALORIES_SERVICE, GarminRealtime.Reading.Calories(900, 100),
                listOf("calories_total" to 900.0, "calories_active_live" to 100.0)),
            Triple(GarminRealtime.INTENSITY_SERVICE, GarminRealtime.Reading.Intensity(12, 4),
                listOf("moderate_activity_minutes" to 12.0, "vigorous_activity_minutes" to 4.0)),
            Triple(GarminRealtime.HRV_SERVICE, GarminRealtime.Reading.Hrv(850), listOf("rr_ms" to 850.0)),
            Triple(GarminRealtime.STRESS_SERVICE, GarminRealtime.Reading.Stress(24), listOf("stress" to 24.0)),
            Triple(GarminRealtime.SPO2_SERVICE, GarminRealtime.Reading.SpO2(97), listOf("spo2" to 97.0)),
            Triple(GarminRealtime.BODY_BATTERY_SERVICE, GarminRealtime.Reading.BodyBattery(65),
                listOf("body_battery" to 65.0)),
            Triple(GarminRealtime.RESPIRATION_SERVICE, GarminRealtime.Reading.Respiration(16),
                listOf("respiration" to 16.0)),
        )
        for ((service, reading, expected) in cases) {
            val result = map(service, reading)
            assertEquals(reading.javaClass.simpleName, result.readingType)
            assertEquals(expected.map { it.first }, result.proposals.map { it.metricId })
            assertEquals(expected.map { it.second }, result.proposals.map { it.value })
            assertEquals(CirqaCanonicalMapping.UNRESOLVED, result.unresolvedDecisions)
            for (p in result.proposals) {
                val definition = MetricCatalog.byKey.getValue(p.metricId)
                assertEquals("unit for ${p.metricId}", definition.unit, p.unit)
                assertEquals(definition.kind, p.metricKind)
                assertEquals(CirqaCanonicalTimeBasis.UNKNOWN_DEVICE_MEASUREMENT_TIME, p.timeBasis)
                assertEquals(1_000L, p.receivedAtEpochMillis)
                assertNull("reception time must never be copied into measuredAt", p.measuredAtEpochMillis)
                assertNull(p.provenance.timeBasis)
                assertNull(p.provenance.qualityCode)
                assertEquals(GenericObservationSourceKind.LIVE, p.provenance.sourceKind)
                assertEquals("garmin-realtime", p.provenance.protocolId)
                assertFalse("proposal is not a canonical record writer", p.javaClass.name.contains("Record"))
            }
        }
    }

    @Test fun missingRestingPulseAndZeroOrAbsentStepGoalAreOmittedNeverZeroFilled() {
        val hr = map(GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(72, null))
        assertEquals(listOf("heart_rate"), hr.proposals.map { it.metricId })
        assertEquals(CirqaMappingOmission("resting_bpm", "ABSENT_VALUE_NOT_ZERO"), hr.omissions.single())

        val steps = map(GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(0, 0))
        assertEquals(listOf("steps"), steps.proposals.map { it.metricId })
        assertEquals(0.0, steps.proposals.single().value, 0.0)
        assertEquals(MetricKind.COUNTER, steps.proposals.single().metricKind)
        assertEquals(CirqaMappingOmission("goal", "UNSET_OR_ZERO_TARGET_NOT_EMITTED"), steps.omissions.single())
        assertFalse(steps.proposals.any { it.metricId == "step_goal" })
    }

    @Test fun serviceReadingMismatchNegativeReceptionAndInvalidValuesAreRejectedWithoutProposals() {
        val mismatch = map(GarminRealtime.SPO2_SERVICE, GarminRealtime.Reading.HeartRate(72, null))
        assertTrue(mismatch.proposals.isEmpty())
        assertEquals("SERVICE_READING_MISMATCH", mismatch.omissions.single().reason)

        val negativeTime = map(GarminRealtime.HRV_SERVICE, GarminRealtime.Reading.Hrv(800), at = -1L)
        assertTrue(negativeTime.proposals.isEmpty())
        assertEquals("INVALID_RECEIVED_TIME", negativeTime.omissions.single().reason)

        for ((service, reading) in listOf(
            GarminRealtime.SPO2_SERVICE to GarminRealtime.Reading.SpO2(0),
            GarminRealtime.HRV_SERVICE to GarminRealtime.Reading.Hrv(0),
            GarminRealtime.STRESS_SERVICE to GarminRealtime.Reading.Stress(101),
            GarminRealtime.BODY_BATTERY_SERVICE to GarminRealtime.Reading.BodyBattery(-1),
            GarminRealtime.RESPIRATION_SERVICE to GarminRealtime.Reading.Respiration(0),
        )) {
            val result = map(service, reading)
            assertTrue("invalid $reading must not produce a proposal", result.proposals.isEmpty())
            assertTrue(result.omissions.isNotEmpty())
        }
    }

    @Test fun semanticKindsAndValueRulesStayDistinctForCountersTargetsAndGauges() {
        val cumulative = map(GarminRealtime.CALORIES_SERVICE, GarminRealtime.Reading.Calories(900, 100)).proposals
        assertTrue(cumulative.all {
            it.valueSemantics == CirqaValueSemantics.CUMULATIVE_DAY_COUNTER && it.metricKind == MetricKind.COUNTER
        })
        val target = map(GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(1234, 8000)).proposals
            .single { it.metricId == "step_goal" }
        assertEquals(CirqaValueSemantics.DAILY_TARGET, target.valueSemantics)
        val rr = map(GarminRealtime.HRV_SERVICE, GarminRealtime.Reading.Hrv(850)).proposals.single()
        assertEquals("rr_ms", rr.metricId)
        assertEquals("RR interval is not FIT hrv", MetricCatalog.RR_INTERVAL.key, rr.metricId)
        assertTrue(rr.metricKind == MetricKind.GAUGE)
        assertEquals("device_scale", map(GarminRealtime.STRESS_SERVICE, GarminRealtime.Reading.Stress(24))
            .proposals.single().unit)
        assertEquals("device_scale", map(GarminRealtime.BODY_BATTERY_SERVICE,
            GarminRealtime.Reading.BodyBattery(65)).proposals.single().unit)
    }

    @Test fun restingPulseIsRepeatedDailyValueAndRawValidationIsExplicit() {
        val hr = map(GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(72, 54))
        val resting = hr.proposals.single { it.metricId == "resting_heart_rate" }
        assertEquals(CirqaValueSemantics.REPEATED_DAILY_VALUE, resting.valueSemantics)
        assertTrue(map(GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(72, null))
            .proposals.none { it.metricId == "resting_heart_rate" })

        // All 13 target metrics use an explicit raw-validation context (no implicit SCIENCE_ANALYSIS fallback).
        val mapped = listOf(
            GarminRealtime.HEART_RATE_SERVICE to GarminRealtime.Reading.HeartRate(72, 54),
            GarminRealtime.STEPS_SERVICE to GarminRealtime.Reading.Steps(1234, 8000),
            GarminRealtime.CALORIES_SERVICE to GarminRealtime.Reading.Calories(900, 100),
            GarminRealtime.INTENSITY_SERVICE to GarminRealtime.Reading.Intensity(12, 4),
            GarminRealtime.HRV_SERVICE to GarminRealtime.Reading.Hrv(850),
            GarminRealtime.STRESS_SERVICE to GarminRealtime.Reading.Stress(24),
            GarminRealtime.SPO2_SERVICE to GarminRealtime.Reading.SpO2(97),
            GarminRealtime.BODY_BATTERY_SERVICE to GarminRealtime.Reading.BodyBattery(65),
            GarminRealtime.RESPIRATION_SERVICE to GarminRealtime.Reading.Respiration(16),
        ).flatMap { (service, reading) -> map(service, reading).proposals }
        assertEquals(13, mapped.map { it.metricId }.toSet().size)
        for (p in mapped) {
            val assessment = de.pulselibre.MeasurementAnalysisContract.assess(
                rawMetric = p.metricId, rawUnit = p.unit, rawValue = p.value,
                qualityCode = null, use = MetricCatalog.Use.RAW_VALIDATION,
            )
            assertTrue("raw validation must admit ${p.metricId}", assessment.admitted)
            assertEquals(MetricCatalog.Use.RAW_VALIDATION, assessment.use)
            assertTrue(MetricCatalog.contextRule(p.metricId, MetricCatalog.Use.RAW_VALIDATION)?.range != null)
        }
        val liveCalories = mapped.single { it.metricId == "calories_active_live" }
        val fitKey = de.pulselibre.ActiveCaloriesSourceContract.FIT_METRIC_KEY
        assertFalse(liveCalories.metricId == fitKey)
        assertTrue(MetricCatalog.byKey.containsKey(fitKey))
    }
}
