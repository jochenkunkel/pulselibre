package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyStoreRetirementTest {
    @Test fun onlyRetiredCopiesCarryATimestamp() {
        assertEquals(1234L, LegacyStoreRetirement.retiredAt("pulselibre_readings.db.retired-1234"))
        assertNull(LegacyStoreRetirement.retiredAt("pulselibre_readings.db"))
        assertNull(LegacyStoreRetirement.retiredAt("cirqa_measurements.db.retired-1234"))
    }
}
