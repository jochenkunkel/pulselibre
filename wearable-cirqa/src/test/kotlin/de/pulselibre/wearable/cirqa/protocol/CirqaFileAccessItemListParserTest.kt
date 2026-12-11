package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaFileAccessItemListParserTest {
    @Test fun protobufFieldParserRejectsTruncationAndUnsupportedWireTypes() {
        assertNull(CirqaFileAccessItemListParser.fields(byteArrayOf(0x0a, 0x02, 0x01)))
        assertNull(CirqaFileAccessItemListParser.fields(byteArrayOf(0x0b)))
        assertTrue(CirqaFileAccessItemListParser.fields(byteArrayOf(0x08, 0x01)) != null)
    }

    @Test fun parsesPageCursorAndPullResponseWithoutInferringMissingValues() {
        val page = CirqaFileAccessItemListParser.parsePage(
            bytesField(43, bytesField(10, scalarField(1, 0) + scalarField(2, 7) + scalarField(3, 42)))
        )!!
        assertTrue(page.complete)
        assertEquals(7L, page.sessionId)
        assertEquals(42L, page.nextTransactionId)

        val pull = CirqaFileAccessItemListParser.parsePullResult(
            bytesField(43, bytesField(2, scalarField(1, 0)))
        )!!
        assertEquals(0L, pull.resultCode)
        assertEquals(0L, pull.transferHandle)
        assertNull(pull.errorCode)
        assertFalse(pull.hasFilePath)
    }

    @Test fun deduplicationKeyUsesTheExactReferenceAndDoesNotExposeIt() {
        fun item(reference: ByteArray) = CirqaFileAccessItemListParser.Item(
            uid = byteArrayOf(1), dataType = byteArrayOf(8, 1), dataSize = 1, flags = 0,
            referenceBytes = reference
        )

        val key = CirqaFileAccessItemListParser.pushDeduplicationKey(item(byteArrayOf(1, 2, 3)))
        assertEquals(64, key.length)
        assertEquals(
            key,
            CirqaFileAccessItemListParser.pushDeduplicationKey(item(byteArrayOf(1, 2, 3)))
        )
        assertNotEquals(key, CirqaFileAccessItemListParser.pushDeduplicationKey(item(byteArrayOf(1, 2, 4))))
    }

    private fun scalarField(number: Int, value: Long): ByteArray = varint((number shl 3).toLong()) + varint(value)

    private fun bytesField(number: Int, value: ByteArray): ByteArray =
        varint(((number shl 3) or 2).toLong()) + varint(value.size.toLong()) + value

    private fun varint(value: Long): ByteArray {
        var remaining = value
        val bytes = ArrayList<Byte>()
        do {
            val current = (remaining and 0x7f).toInt()
            remaining = remaining ushr 7
            bytes += (if (remaining == 0L) current else current or 0x80).toByte()
        } while (remaining != 0L)
        return bytes.toByteArray()
    }
}
