package de.pulselibre

import de.pulselibre.fit.FitFieldValueReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitFieldValueReaderTest {
    @Test fun readsUnsignedValuesWithBothByteOrders() {
        assertEquals(0x1234L, FitFieldValueReader.readSupportedUnsigned(
            byteArrayOf(0x34, 0x12), 0, 0x84, 2, false, 4
        ))
        assertEquals(0x1234L, FitFieldValueReader.readSupportedUnsigned(
            byteArrayOf(0x12, 0x34), 0, 0x84, 2, true, 4
        ))
        assertEquals(0x12345678L, FitFieldValueReader.readU32(
            byteArrayOf(0x12, 0x34, 0x56, 0x78), 0, true
        ))
    }

    @Test fun rejectsUnsupportedUnsignedBaseTypesAndWidths() {
        assertNull(FitFieldValueReader.readSupportedUnsigned(byteArrayOf(1, 0), 0, 0x84, 2, false, 2))
        assertNull(FitFieldValueReader.readSupportedUnsigned(byteArrayOf(1, 0), 0, 0x84, 1, false, 4))
        assertNull(FitFieldValueReader.readSupportedUnsigned(byteArrayOf(1), 0, 0x03, 1, false, 3))
    }

    @Test fun acceptsEquivalentOneByteEnumAndUint8Encoding() {
        assertEquals(7L, FitFieldValueReader.readCandidateValue(byteArrayOf(7), 0, 2, 1, false, 0))
        assertEquals(7L, FitFieldValueReader.readCandidateValue(byteArrayOf(7), 0, 0, 1, false, 2))
        assertNull(FitFieldValueReader.readCandidateValue(byteArrayOf(7, 0), 0, 2, 2, false, 0))
    }

    @Test fun readsSignedCandidateAndEnforcesItsEncoding() {
        assertEquals(-2L, FitFieldValueReader.readCandidateValue(
            byteArrayOf(0xfe.toByte(), 0xff.toByte()), 0, 0x83, 2, false, 3
        ))
        assertEquals(-2, FitFieldValueReader.readSupportedSigned16(
            byteArrayOf(0xfe.toByte(), 0xff.toByte()), 0, 0x83, 2, false
        ))
        assertNull(FitFieldValueReader.readSupportedSigned16(byteArrayOf(1, 0), 0, 4, 2, false))
        assertNull(FitFieldValueReader.readSupportedSigned16(byteArrayOf(1, 0), 0, 3, 1, false))
        assertNull(FitFieldValueReader.readCandidateValue(byteArrayOf(0, 0), 0, 4, 2, false, 3))
    }

    @Test fun readsFloatBitsAndTimestampOnlyWithExpectedTypes() {
        val floatBits = byteArrayOf(0x00, 0x00, 0x80.toByte(), 0x3f)
        assertEquals(0x3f800000L, FitFieldValueReader.readCandidateUnsigned32(floatBits, 0, 8, 4, false))
        assertNull(FitFieldValueReader.readCandidateUnsigned32(floatBits, 0, 6, 4, false))
        assertEquals(1L, FitFieldValueReader.readUnsigned32(byteArrayOf(1, 0, 0, 0), 0, 4, false, 6))
        assertNull(FitFieldValueReader.readUnsigned32(byteArrayOf(1, 0, 0, 0), 0, 4, false, 8))
    }

    @Test fun usesSentinelsByFitBaseType() {
        assertEquals(0xffL, FitFieldValueReader.invalidSentinel(0))
        assertEquals(0xffL, FitFieldValueReader.invalidSentinel(2))
        assertEquals(0xffffL, FitFieldValueReader.invalidSentinel(4))
        assertEquals(0xffff_ffffL, FitFieldValueReader.invalidSentinel(6))
        assertEquals(Long.MIN_VALUE, FitFieldValueReader.invalidSentinel(3))
    }
}
