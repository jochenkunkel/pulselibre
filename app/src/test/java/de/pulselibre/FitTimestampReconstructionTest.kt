package de.pulselibre

import de.pulselibre.fit.FitTimestampReconstruction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitTimestampReconstructionTest {
    @Test fun compressedTimestampAdvancesAndWrapsItsFiveBitClock() {
        assertEquals(1_000L, FitTimestampReconstruction.compressed(1_000L, 8))
        assertEquals(1_024L, FitTimestampReconstruction.compressed(1_023L, 0))
        assertNull(FitTimestampReconstruction.compressed(null, 2))
        assertNull(FitTimestampReconstruction.compressed(1_000L, 32))
    }

    @Test fun compressedTimestampRejectsFitInvalidSentinelOverflow() {
        assertNull(FitTimestampReconstruction.compressed(0xffff_ffe0L, 31))
    }

    @Test fun timestamp16UsesUnsignedDeltaAndWrapsAtSixteenBits() {
        assertEquals(0x1001_0010L, FitTimestampReconstruction.timestamp16(0x1000_fff0L, 0x0010L))
        assertEquals(0x1000_0010L, FitTimestampReconstruction.timestamp16(0x1000_0000L, 0x0010L))
        assertNull(FitTimestampReconstruction.timestamp16(null, 10))
        assertNull(FitTimestampReconstruction.timestamp16(100, 0x1_0000L))
    }

    @Test fun absoluteFitTimeConvertsFromFitEpochAndRejectsInvalidValues() {
        assertNull(FitTimestampReconstruction.toEpochMillis(0))
        assertEquals((0x1000_0000L + 631_065_600L) * 1_000L,
            FitTimestampReconstruction.toEpochMillis(0x1000_0000L))
        assertNull(FitTimestampReconstruction.toEpochMillis(0x0fff_ffffL))
        assertNull(FitTimestampReconstruction.toEpochMillis(0xffff_ffffL))
    }
}
