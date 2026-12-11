package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessListRequest

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** #171: observed message shapes (HCI capture 30.11.2026, field numbers and wire types only). */
class CirqaFileAccessFlagsTest {
    private val flag = CirqaFileAccessFlags.uuidMessage(UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"))
    private val uid = CirqaFileAccessFlags.uuidMessage(UUID.fromString("0f0e0d0c-0b0a-0908-0706-050403020100"))

    private fun f(bytes: ByteArray) = CirqaFileAccessItemListParser.fields(bytes)!!
    private fun shape(bytes: ByteArray) = f(bytes).map { it.number to it.wire }

    @Test fun uuidIsTwoFixed64() {
        assertEquals(listOf(1 to 1, 2 to 1), shape(flag))
        assertEquals(18, flag.size)
    }

    @Test fun setFlagsRequestMatchesConnect() {
        val smart = CirqaFileAccessFlags.setFlagsSmart(uid, flag)
        val service = f(smart).single { it.number == 43 }.bytes!!
        val request = f(service).single().also { assertEquals(15, it.number) }.bytes!!
        val parts = f(request)
        assertEquals(listOf(1 to 2, 2 to 2), parts.map { it.number to it.wire })
        assertArrayEquals(uid, parts[0].bytes)
        assertArrayEquals(flag, parts[1].bytes)
    }

    @Test fun deltaListCarriesExcludeAndGetFlags() {
        fun listFields(smart: ByteArray) = f(f(f(smart).single().bytes!!).single { it.number == 9 }.bytes!!)
        assertEquals(listOf(4, 5), listFields(CirqaFileAccessListRequest.smartRequest(excludeFlag = flag)).map { it.number })
        assertEquals(listOf(2, 4, 5), listFields(CirqaFileAccessListRequest.smartRequest(transactionId = 7, excludeFlag = flag)).map { it.number })
        // session pages and requests without a flag stay as before
        assertEquals(listOf(1), listFields(CirqaFileAccessListRequest.smartRequest(sessionId = 3, excludeFlag = flag)).map { it.number })
        assertArrayEquals(CirqaFileAccessListRequest.smartRequest(), CirqaFileAccessListRequest.smartRequest(excludeFlag = null))
    }

    @Test fun restoredOriginalsWithoutStoredBandFlagUseFullList() {
        assertFalse(CirqaFileAccessFlags.canUseDeltaList(enabled = true, hasStoredFlag = false, hasVerifiedOriginals = true))
        assertFalse(CirqaFileAccessFlags.canUseDeltaList(enabled = false, hasStoredFlag = true, hasVerifiedOriginals = true))
        assertFalse(CirqaFileAccessFlags.canUseDeltaList(enabled = true, hasStoredFlag = true, hasVerifiedOriginals = false))
        assertTrue(CirqaFileAccessFlags.canUseDeltaList(enabled = true, hasStoredFlag = true, hasVerifiedOriginals = true))
    }

    @Test fun setFlagsResponseParsing() {
        fun response(inner: ByteArray) = CirqaFileAccessFlags.bytesField(43, CirqaFileAccessFlags.bytesField(16, inner))
        assertEquals(0L, CirqaFileAccessFlags.parseSetFlagsResult(response(byteArrayOf())))           // proto3 default
        assertEquals(0L, CirqaFileAccessFlags.parseSetFlagsResult(response(byteArrayOf(0x08, 0x00))))
        assertEquals(3L, CirqaFileAccessFlags.parseSetFlagsResult(response(byteArrayOf(0x08, 0x03))))
        // a pull response (field 2) is not a set_flags response
        assertNull(CirqaFileAccessFlags.parseSetFlagsResult(CirqaFileAccessFlags.bytesField(43, CirqaFileAccessFlags.bytesField(2, byteArrayOf(0x08, 0x00)))))
    }

    @Test fun onlyRecordedVerifiedFilesAreMarked() {
        assertTrue(CirqaFileAccessFlags.shouldMark(true, true))
        assertFalse(CirqaFileAccessFlags.shouldMark(true, false))
        assertFalse(CirqaFileAccessFlags.shouldMark(true, null))
        assertFalse(CirqaFileAccessFlags.shouldMark(false, true))
    }
}
