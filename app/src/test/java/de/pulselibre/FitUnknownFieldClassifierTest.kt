package de.pulselibre

import de.pulselibre.fit.FitUnknownFieldClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitUnknownFieldClassifierTest {
    @Test fun timestampDefinitionRequiresUint32WithFourBytes() {
        assertNull(FitUnknownFieldClassifier.classify(20, 253, 0x86, 4, null))
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(20, 253, 0x84, 2, null))
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(20, 253, 0x86, 8, null))
    }

    @Test fun mappedFieldMustMatchProfileBaseTypeAndWidth() {
        assertNull(FitUnknownFieldClassifier.classify(55, 27, 0x02, 1, 2))
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(55, 27, 0x84, 2, 2))
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(55, 27, 0x02, 2, 2))
    }

    @Test fun skinTemperatureAndDeviceInfoFieldsKeepTheirSpecialInventoryRules() {
        assertNull(FitUnknownFieldClassifier.classify(398, 1, 0x88, 4, null))
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(398, 1, 0x86, 4, null))
        assertNull(FitUnknownFieldClassifier.classify(23, 10, 0x02, 1, null))
    }

    @Test fun unknownFieldsAreSeparatedByKnownOrUnknownMessage() {
        assertEquals(FitUnknownFieldClassifier.Kind.UNKNOWN_STANDARD_FIELD,
            FitUnknownFieldClassifier.classify(55, 250, 0x02, 1, null))
        assertEquals(FitUnknownFieldClassifier.Kind.UNKNOWN_MESSAGE,
            FitUnknownFieldClassifier.classify(500, 250, 0x02, 1, null))
    }

    @Test fun fieldsTheDecoderAlreadyReadsAreNotUnknown() {
        assertNull(FitUnknownFieldClassifier.classify(370, 0, 0x84, 2, null)) // hrv weekly average
        assertNull(FitUnknownFieldClassifier.classify(227, 1, 0x86, 4, null)) // stress time reference
        assertNull(FitUnknownFieldClassifier.classify(55, 26, 0x84, 2, null)) // monitoring timestamp_16
        assertNull(FitUnknownFieldClassifier.classify(269, 2, 0x02, 1, null)) // spo2 mode sent as uint8
        assertNull(FitUnknownFieldClassifier.classify(269, 2, 0x00, 1, null)) // or as enum
    }

    @Test fun decoderReadFieldWithOtherEncodingIsIncompatible() {
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(370, 0, 0x86, 4, null))
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(211, 0, 0x02, 2, null))
    }

    @Test fun neighbouringUndecodedFieldsStayUnknown() {
        assertEquals(FitUnknownFieldClassifier.Kind.UNKNOWN_MESSAGE,
            FitUnknownFieldClassifier.classify(370, 7, 0x00, 1, null))
        assertEquals(FitUnknownFieldClassifier.Kind.UNKNOWN_STANDARD_FIELD,
            FitUnknownFieldClassifier.classify(55, 1, 0x86, 4, null))
        assertEquals(FitUnknownFieldClassifier.Kind.UNKNOWN_MESSAGE,
            FitUnknownFieldClassifier.classify(216, 0, 0x84, 2, null)) // structural, not taken over
    }

    // #875 K1–K5
    @Test fun newlyDecodedProfileFieldsAreNotUnknown() {
        assertNull(FitUnknownFieldClassifier.classify(370, 6, 0x00, 1, null))
        assertNull(FitUnknownFieldClassifier.classify(55, 2, 0x86, 4, null))
        assertNull(FitUnknownFieldClassifier.classify(346, 15, 0x84, 2, null))
        assertNull(FitUnknownFieldClassifier.classify(216, 2, 0x86, 28, null)) // 7 zones
        assertNull(FitUnknownFieldClassifier.classify(103, 1, 0x00, 3, null))
    }

    @Test fun arrayFieldWithBrokenWidthIsIncompatible() {
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(216, 2, 0x86, 6, null))
        assertEquals(FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD,
            FitUnknownFieldClassifier.classify(103, 3, 0x86, 4, null))
    }
}
