package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CirqaLegacyDirectoryParserTest {
    @Test
    fun parsesFixedEntryShapeAndKeepsOpaqueHeader() {
        val bytes = ByteArray(32)
        for (i in 0 until 16) bytes[i] = i.toByte()
        bytes[16] = 0x34
        bytes[17] = 0x12
        bytes[18] = 7
        bytes[19] = 1
        bytes[20] = 2
        bytes[21] = 3
        bytes[23] = 0x80.toByte()
        bytes[24] = 0x78
        bytes[25] = 0x56
        val result = CirqaLegacyDirectoryParser.parse(bytes, 64)!!
        assertEquals((0 until 16).map(Int::toByte), result.header.toList())
        assertEquals(0x1234, result.entries.single().fileIndex)
        assertEquals(7, result.entries.single().type)
        assertEquals(listOf(1, 2, 3), result.entries.single().subtypeBytes)
        assertEquals(0x80, result.entries.single().attributes)
        assertEquals(0x5678L, result.entries.single().fieldA)
        assertEquals(true, result.entries.single().readable)
    }

    @Test
    fun rejectsMalformedBoundsAndDownloaderDuplicates() {
        assertNull(CirqaLegacyDirectoryParser.parse(ByteArray(15), 64))
        assertNull(CirqaLegacyDirectoryParser.parse(ByteArray(31), 64))
        assertNull(CirqaLegacyDirectoryParser.parse(ByteArray(48), 32))
        val duplicateRows = ByteArray(48)
        duplicateRows[16] = 1
        duplicateRows[32] = 1
        assertEquals(2, CirqaLegacyDirectoryParser.parse(duplicateRows, 64)?.entries?.size)
        assertNull(CirqaLegacyDirectoryParser.parseForDownload(duplicateRows, 64))
    }
}
