package de.pulselibre

import de.pulselibre.fit.FitDefinitionMessageReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitDefinitionMessageReaderTest {
    @Test fun readsLittleAndBigEndianDefinitions() {
        val littleEndian = FitDefinitionMessageReader.read(
            byteArrayOf(0x43, 0, 0, 20, 0, 1, 253.toByte(), 4, 0x86.toByte()), 0, 9
        )
        assertEquals(3, littleEndian?.localType)
        assertEquals(20, littleEndian?.definition?.globalNumber)
        assertEquals(false, littleEndian?.definition?.bigEndian)
        assertEquals(FitDefinitionMessageReader.FieldDefinition(253, 4, 0x86),
            littleEndian?.definition?.fields?.single())
        assertEquals(9, littleEndian?.nextCursor)

        val bigEndian = FitDefinitionMessageReader.read(
            byteArrayOf(0x41, 0, 1, 0, 20, 1, 3, 2, 0x84.toByte()), 0, 9
        )
        assertEquals(20, bigEndian?.definition?.globalNumber)
        assertEquals(true, bigEndian?.definition?.bigEndian)
    }

    @Test fun readsDeveloperFieldDescriptors() {
        val parsed = FitDefinitionMessageReader.read(
            byteArrayOf(0x60, 0, 0, 55, 0, 1, 3, 2, 0x84.toByte(), 1, 4, 2, 7), 0, 13
        )

        assertEquals(listOf(FitDefinitionMessageReader.DeveloperFieldDefinition(4, 2, 7)),
            parsed?.definition?.developerFields)
        assertEquals(13, parsed?.nextCursor)
    }

    @Test fun rejectsReservedBitsArchitectureAndZeroSizedFields() {
        assertNull(parse(byteArrayOf(0x50, 0, 0, 20, 0, 0)))
        assertNull(parse(byteArrayOf(0x40, 1, 0, 20, 0, 0)))
        assertNull(parse(byteArrayOf(0x40, 0, 2, 20, 0, 0)))
        assertNull(parse(byteArrayOf(0x40, 0, 0, 20, 0, 1, 3, 0, 2)))
        assertNull(parse(byteArrayOf(0x60, 0, 0, 20, 0, 0, 1, 4, 0, 0)))
    }

    @Test fun rejectsCompressedOrTruncatedDefinitionMessages() {
        assertNull(parse(byteArrayOf(0x80.toByte())))
        assertNull(parse(byteArrayOf(0x40, 0, 0)))
        assertNull(parse(byteArrayOf(0x40, 0, 0, 20, 0, 1, 3, 2)))
        assertNull(parse(byteArrayOf(0x60, 0, 0, 20, 0, 0)))
        assertNull(FitDefinitionMessageReader.read(byteArrayOf(0x40), 0, 2))
    }

    private fun parse(bytes: ByteArray) = FitDefinitionMessageReader.read(bytes, 0, bytes.size)
}
