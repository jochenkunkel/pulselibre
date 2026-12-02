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
}
