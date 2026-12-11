package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotNull

class CirqaDeviceInformationParserTest {
    private val fixed = byteArrayOf(
        0x34, 0x12, 0x78, 0x56, 0x04, 0x03, 0x02, 0x01,
        0xBC.toByte(), 0x9A.toByte(), 0xF0.toByte(), 0x00,
        1, 65, 1, 66, 1, 67
    )

    @Test
    fun parsesLittleEndianAndStrings() {
        val result = CirqaDeviceInformationParser.parse(fixed)!!
        assertEquals(0x1234, result.protocolVersion)
        assertEquals(0x5678, result.productNumber)
        assertEquals(0x01020304L, result.unitId)
        assertEquals(0x9ABC, result.softwareVersion)
        assertEquals(0xF0, result.maxPacketSize)
        assertEquals(listOf("A", "B", "C"), result.strings)
        assertEquals(0, result.optionalTrailingBytes)
    }

    @Test
    fun rejectsTruncatedAndInvalidValuesAndReportsTrailingExtension() {
        for (length in 0 until fixed.size) assertNull(CirqaDeviceInformationParser.parse(fixed.copyOf(length)))
        val badLength = fixed.clone().also { it[12] = 100 }
        assertNull(CirqaDeviceInformationParser.parse(badLength))
        val badUtf8 = fixed.clone().also { it[13] = 0xff.toByte() }
        assertNull(CirqaDeviceInformationParser.parse(badUtf8))
        assertEquals(3, CirqaDeviceInformationParser.parse(fixed + byteArrayOf(1, 2, 3))?.optionalTrailingBytes)
        assertNotNull(CirqaDeviceInformationParser.parse(fixed))
    }
}
