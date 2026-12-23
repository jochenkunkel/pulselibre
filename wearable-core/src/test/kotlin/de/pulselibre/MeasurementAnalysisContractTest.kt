package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricQuality
import de.pulselibre.datenaggregation.MetricSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasurementAnalysisContractTest {
    @Test fun heartRateRequiresBpmAndKeepsQualityEvidenceExplicit() {
        val cirqa = MeasurementAnalysisContract.assess("heart_rate", "bpm", 72.0, "PROFILE_VALID", MetricSource.FIT)
        assertTrue(cirqa.admitted)
        assertEquals("heart_rate", cirqa.canonicalMetric)
        assertEquals(72.0, cirqa.normalizedValue!!, 0.0)
        assertEquals("bpm", cirqa.normalizedUnit)
        assertEquals(MeasurementUnitResolution.Exact("bpm"), cirqa.unitResolution)
        assertEquals(MeasurementQualityEvidence.PROFILE_VALID, cirqa.qualityEvidence)
        assertEquals(MetricCatalog.HEART_RATE.quality, cirqa.catalogQuality)

        val virtual = MeasurementAnalysisContract.assess("heart_rate", "bpm", 72.0, qualityCode = null)
        assertTrue(virtual.admitted)
        assertEquals("missing provenance is not treated as attested PROFILE_VALID",
            MeasurementQualityEvidence.UNATTESTED, virtual.qualityEvidence)
        val unknownQuality = MeasurementAnalysisContract.assess("heart_rate", "bpm", 72.0, "FUTURE_QUALITY")
        assertEquals(MeasurementQualityEvidence.UNRECOGNIZED, unknownQuality.qualityEvidence)
        assertTrue(unknownQuality.admitted)
    }

    @Test fun speedAcceptsMeterPerSecondAndExplicitlyConvertsKilometersPerHour() {
        val exact = MeasurementAnalysisContract.assess("speed", "m/s", 2.5, "PROFILE_VALID", MetricSource.FIT)
        assertTrue(exact.admitted)
        assertEquals(MeasurementUnitResolution.Exact("m/s"), exact.unitResolution)
        val converted = MeasurementAnalysisContract.assess("speed", "km/h", 36.0)
        assertTrue(converted.admitted)
        assertEquals(10.0, converted.normalizedValue!!, 1e-12)
        assertEquals("m/s", converted.normalizedUnit)
        assertEquals(MeasurementUnitResolution.Converted("km/h", "m/s", 1.0 / 3.6, 3.6), converted.unitResolution)
        assertEquals(MeasurementQualityEvidence.UNATTESTED, converted.qualityEvidence)

        val incompatible = MeasurementAnalysisContract.assess("speed", "bpm", 36.0)
        assertFalse(incompatible.admitted)
        assertEquals(MeasurementAnalysisRejection.INCOMPATIBLE_UNIT, incompatible.rejection)
        val unknown = MeasurementAnalysisContract.assess("speed", "mph", 10.0)
        assertEquals(MeasurementAnalysisRejection.UNKNOWN_UNIT, unknown.rejection)
        assertNull(unknown.normalizedValue)
    }

    @Test fun stepsAcceptCatalogStepsAndDocumentedCountAliasWithoutChangingValue() {
        val live = MeasurementAnalysisContract.assess("steps", "steps", 120.0, "PROFILE_VALID", MetricSource.LIVE)
        assertTrue(live.admitted)
        assertEquals("steps", live.normalizedUnit)
        val virtualOrFixture = MeasurementAnalysisContract.assess("steps", "count", 120.0)
        assertTrue(virtualOrFixture.admitted)
        assertEquals("count", (virtualOrFixture.unitResolution as MeasurementUnitResolution.Alias).declaredUnit)
        assertEquals("steps", virtualOrFixture.normalizedUnit)
        assertEquals(120.0, virtualOrFixture.normalizedValue!!, 0.0)
        assertEquals(MeasurementAnalysisRejection.OUT_OF_RANGE,
            MeasurementAnalysisContract.assess("steps", "steps", -1.0).rejection)
        assertEquals(MeasurementAnalysisRejection.INCOMPATIBLE_UNIT,
            MeasurementAnalysisContract.assess("steps", "bpm", 10.0).rejection)
        assertEquals(MeasurementAnalysisRejection.UNKNOWN_UNIT,
            MeasurementAnalysisContract.assess("steps", "furlong", 10.0).rejection)
    }

    @Test fun spo2PercentAndPercentSignAreEquivalentWithinExplicitCatalogContext() {
        val fitPercent = MeasurementAnalysisContract.assess("spo2", "percent", 97.0, "PROFILE_VALID", MetricSource.FIT)
        assertTrue(fitPercent.admitted)
        assertEquals("percent", fitPercent.normalizedUnit)
        val alias = MeasurementAnalysisContract.assess("spo2", "%", 97.0, qualityCode = null)
        assertTrue(alias.admitted)
        assertEquals(MeasurementUnitResolution.Alias("%", "percent"), alias.unitResolution)
        val live = MeasurementAnalysisContract.assess("spo2_percent", "%", 97.0, null, MetricSource.LIVE)
        assertTrue(live.admitted)
        assertEquals("%", live.normalizedUnit)
        assertEquals("unknown unit is not guessed", MeasurementAnalysisRejection.UNKNOWN_UNIT,
            MeasurementAnalysisContract.assess("spo2", "ratio", 0.97).rejection)
        assertEquals("context-sensitive history range rejects 49%", MeasurementAnalysisRejection.OUT_OF_RANGE,
            MeasurementAnalysisContract.assess("spo2", "percent", 49.0, "PROFILE_VALID", MetricSource.FIT,
                MetricCatalog.Use.HISTORY_DISPLAY).rejection)
        assertTrue("science context accepts 49% in its documented 1..100 rule",
            MeasurementAnalysisContract.assess("spo2", "percent", 49.0, "PROFILE_VALID", MetricSource.FIT,
                MetricCatalog.Use.SCIENCE_ANALYSIS).admitted)
    }

    @Test fun invalidValuesStatusCodesAndUnknownMetricsAreRejectedNotRepaired() {
        assertEquals(MeasurementAnalysisRejection.UNKNOWN_METRIC,
            MeasurementAnalysisContract.assess("unknown_metric", "bpm", 70.0).rejection)
        assertEquals("source key requires explicit source and is not guessed as canonical key",
            MeasurementAnalysisRejection.UNKNOWN_METRIC,
            MeasurementAnalysisContract.assess("bpm", "bpm", 70.0).rejection)
        assertEquals(MeasurementAnalysisRejection.NON_FINITE,
            MeasurementAnalysisContract.assess("heart_rate", "bpm", Double.NaN).rejection)
        assertEquals(MeasurementAnalysisRejection.OUT_OF_RANGE,
            MeasurementAnalysisContract.assess("heart_rate", "bpm", 0.0).rejection)
        assertEquals(MeasurementAnalysisRejection.STATUS_CODE,
            MeasurementAnalysisContract.assess("breaths_per_min", "breaths/min", -200.0, null, MetricSource.LIVE).rejection)
    }

    @Test fun goldenCirqaAndVirtualTrackerRowsRemainExplicitlyClassified() {
        data class Row(val metric: String, val unit: String, val value: Double, val quality: String?, val source: MetricSource?)
        val cirqaRows = listOf(
            Row("heart_rate", "bpm", 70.0, "PROFILE_VALID", MetricSource.FIT),
            Row("bpm", "bpm", 71.0, "PROFILE_VALID", MetricSource.LIVE),
            Row("speed", "m/s", 2.5, "PROFILE_VALID", MetricSource.FIT),
            Row("steps", "steps", 1234.0, "PROFILE_VALID", MetricSource.LIVE),
            Row("steps", "count", 100.0, "PROFILE_VALID", null),
            Row("spo2", "percent", 96.0, "PROFILE_VALID", MetricSource.FIT),
            Row("spo2_percent", "%", 97.0, "PROFILE_VALID", MetricSource.LIVE),
            Row("respiration", "breaths/min", 14.0, "PROFILE_VALID", MetricSource.FIT),
            Row("stress", "device_scale", 42.0, "PROFILE_VALID", MetricSource.FIT),
            Row("sleep_level", "profile_code", 2.0, "PROFILE_VALID", MetricSource.FIT),
        )
        cirqaRows.forEach { row ->
            val result = MeasurementAnalysisContract.assess(row.metric, row.unit, row.value, row.quality, row.source)
            assertTrue("Cirqa golden row must stay admitted: $row -> $result", result.admitted)
            assertEquals(MeasurementQualityEvidence.PROFILE_VALID, result.qualityEvidence)
        }
        val virtualRows = listOf(
            Row("heart_rate", "bpm", 100.0, null, null),
            Row("steps", "count", 100.0, null, null),
            Row("sleep_level", "profile_code", 3.0, null, null),
            Row("speed", "m/s", 2.0, null, null),
            Row("heart_rate", "bpm", 72.0, null, null),
        )
        virtualRows.forEach { row ->
            val result = MeasurementAnalysisContract.assess(row.metric, row.unit, row.value, row.quality, row.source)
            assertTrue("virtual tracker golden row must be admitted: $row -> $result", result.admitted)
            assertEquals("virtual row without provenance stays unattested", MeasurementQualityEvidence.UNATTESTED, result.qualityEvidence)
        }
    }
    @Test fun qualityEvidenceMatrixSeparatesStoredEvidenceTechnicalValidityContextAndAdmission() {
        data class Case(val code: String?, val expected: MeasurementQualityEvidence)
        val cases = listOf(
            Case(null, MeasurementQualityEvidence.UNATTESTED),
            Case("", MeasurementQualityEvidence.UNATTESTED),
            Case("PROFILE_VALID", MeasurementQualityEvidence.PROFILE_VALID),
            Case("MISSING_TIMESTAMP", MeasurementQualityEvidence.MISSING_TIMESTAMP),
            Case("OUTSIDE_DISPLAY_RANGE", MeasurementQualityEvidence.OUTSIDE_DISPLAY_RANGE),
            Case("FUTURE_QUALITY", MeasurementQualityEvidence.UNRECOGNIZED),
        )
        cases.forEach { (code, expected) ->
            val result = MeasurementAnalysisContract.assess("heart_rate", "bpm", 72.0, code)
            assertTrue("valid technical value stays admitted for ${code ?: "missing"} (no new exclusion rule)", result.admitted)
            assertEquals(expected, result.qualityEvidence)
            if (expected != MeasurementQualityEvidence.PROFILE_VALID) {
                assertFalse("quality evidence must not be upgraded to PROFILE_VALID", result.qualityEvidence == MeasurementQualityEvidence.PROFILE_VALID)
            }
            assertNull(result.rejection)
        }
        // Technical invalidity rejects even when stored quality says PROFILE_VALID.
        val invalid = MeasurementAnalysisContract.assess("heart_rate", "bpm", 0.0, "PROFILE_VALID")
        assertFalse(invalid.admitted)
        assertEquals(MeasurementAnalysisRejection.OUT_OF_RANGE, invalid.rejection)
        assertEquals(MeasurementQualityEvidence.PROFILE_VALID, invalid.qualityEvidence)
        val invalidNan = MeasurementAnalysisContract.assess("heart_rate", "bpm", Double.NaN, "PROFILE_VALID")
        assertEquals(MeasurementAnalysisRejection.NON_FINITE, invalidNan.rejection)
        val invalidUnit = MeasurementAnalysisContract.assess("heart_rate", "furlong", 72.0, "PROFILE_VALID")
        assertEquals(MeasurementAnalysisRejection.UNKNOWN_UNIT, invalidUnit.rejection)
        // Context-dependent range differs from stored quality and from catalog metric quality.
        val spo2ProfileValid = MeasurementAnalysisContract.assess(
            "spo2", "percent", 97.0, "PROFILE_VALID", MetricSource.FIT, MetricCatalog.Use.SCIENCE_ANALYSIS
        )
        assertTrue(spo2ProfileValid.admitted)
        assertEquals(MeasurementQualityEvidence.PROFILE_VALID, spo2ProfileValid.qualityEvidence)
        assertEquals(MetricQuality.UNVERIFIED, spo2ProfileValid.catalogQuality)
        val spo2HistoryOut = MeasurementAnalysisContract.assess(
            "spo2", "percent", 49.0, "PROFILE_VALID", MetricSource.FIT, MetricCatalog.Use.HISTORY_DISPLAY
        )
        assertFalse(spo2HistoryOut.admitted)
        assertEquals(MeasurementAnalysisRejection.OUT_OF_RANGE, spo2HistoryOut.rejection)
        val spo2ScienceIn = MeasurementAnalysisContract.assess(
            "spo2", "percent", 49.0, "PROFILE_VALID", MetricSource.FIT, MetricCatalog.Use.SCIENCE_ANALYSIS
        )
        assertTrue(spo2ScienceIn.admitted)
    }

    @Test fun observationTimeIsValidatedSeparatelyFromUnitValueAndQuality() {
        val missing = MeasurementAnalysisContract.assessObservation("heart_rate", "bpm", 72.0, null, "PROFILE_VALID")
        assertFalse(missing.admitted)
        assertEquals(MeasurementAnalysisRejection.INVALID_TIME, missing.rejection)
        assertEquals(MeasurementQualityEvidence.PROFILE_VALID, missing.qualityEvidence)
        val negative = MeasurementAnalysisContract.assessObservation("steps", "count", 10.0, -1L, null)
        assertFalse(negative.admitted)
        assertEquals(MeasurementAnalysisRejection.INVALID_TIME, negative.rejection)
        assertEquals(MeasurementQualityEvidence.UNATTESTED, negative.qualityEvidence)
        val valid = MeasurementAnalysisContract.assessObservation("heart_rate", "bpm", 72.0, 1_000L, "PROFILE_VALID")
        assertTrue(valid.admitted)
        assertEquals("PROFILE_VALID", valid.qualityNameForTest())
    }

    private fun MeasurementAnalysisAssessment.qualityNameForTest(): String =
        if (qualityEvidence == MeasurementQualityEvidence.PROFILE_VALID) "PROFILE_VALID" else qualityEvidence.name

}
