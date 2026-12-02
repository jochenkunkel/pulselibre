package de.pulselibre

import de.pulselibre.fit.FitReviewCandidateFieldRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FitReviewCandidateFieldRegistryTest {
    @Test fun spo2FieldsKeepTheirProfileNamesTypesSentinelsAndUnits() {
        assertEquals(
            listOf(
                FitReviewCandidateFieldRegistry.Field(0, "reading_spo2", 2, 0xff, "percent"),
                FitReviewCandidateFieldRegistry.Field(1, "reading_confidence", 2, 0xff, "profile_code"),
                FitReviewCandidateFieldRegistry.Field(2, "spo2_measurement_mode", 0, 0xff, "profile_code")
            ),
            FitReviewCandidateFieldRegistry.fieldsFor(269)
        )
    }

    @Test fun stressFieldKeepsItsSignedTypeAndSentinel() {
        assertEquals(
            listOf(FitReviewCandidateFieldRegistry.Field(0, "stress_level_value", 0x83, 0x7fff, "profile_raw")),
            FitReviewCandidateFieldRegistry.fieldsFor(227)
        )
    }

    @Test fun unrelatedMessagesHaveNoReviewCandidateFields() {
        assertTrue(FitReviewCandidateFieldRegistry.fieldsFor(20).isEmpty())
    }
}
