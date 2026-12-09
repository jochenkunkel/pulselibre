package de.pulselibre

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic bytes only; no band data. */
class MoveIqContainerTest {
    /** Minimal valid FIT: 14-byte header with header CRC, [payload], file CRC. */
    private fun fit(payload: ByteArray): ByteArray {
        val header = byteArrayOf(14, 0x10, 0, 0, 0, 0, 0, 0, '.'.code.toByte(), 'F'.code.toByte(),
            'I'.code.toByte(), 'T'.code.toByte(), 0, 0)
        val size = payload.size
        for (i in 0..3) header[4 + i] = (size ushr (8 * i)).toByte()
        val hcrc = FitFileHeader.crc16(header, 0, 12)
        header[12] = hcrc.toByte(); header[13] = (hcrc ushr 8).toByte()
        val body = header + payload
        val crc = FitFileHeader.crc16(body)
        return body + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    private fun container(fit: ByteArray, preamble: Int = 32, trailer: Int = 40): ByteArray =
        "MOVEIQ".toByteArray() + ByteArray(preamble) { 0 } + fit + ByteArray(trailer) { 7 }

    @Test fun extractsEmbeddedFitThatPassesFullVerification() {
        val inner = fit(ByteArray(20) { it.toByte() })
        val out = MoveIqContainer.embeddedFit(container(inner))
        assertNotNull(out)
        assertArrayEquals(inner, out)
        assertNotNull(FitFileHeader.inspectVerified(out!!))
    }

    @Test fun plainFitIsNotAContainer() {
        val inner = fit(ByteArray(8))
        assertFalse(MoveIqContainer.isContainer(inner))
        assertNull(MoveIqContainer.embeddedFit(inner))
    }

    @Test fun otherTagIsIgnored() {
        val bytes = "MOVEIX".toByteArray() + ByteArray(32) + fit(ByteArray(8))
        assertNull(MoveIqContainer.embeddedFit(bytes))
    }

    @Test fun truncatedEnvelopeIsRejected() {
        val full = container(fit(ByteArray(50)), trailer = 0)
        assertNull(MoveIqContainer.embeddedFit(full.copyOf(full.size - 5)))
    }

    @Test fun signatureBeyondPreambleLimitIsIgnored() {
        val bytes = container(fit(ByteArray(8)), preamble = MoveIqContainer.MAX_PREAMBLE_BYTES + 10)
        assertNull(MoveIqContainer.embeddedFit(bytes))
    }

    @Test fun corruptedCrcIsLeftToVerification() {
        val inner = fit(ByteArray(20) { 3 })
        inner[20] = (inner[20] + 1).toByte()
        val out = MoveIqContainer.embeddedFit(container(inner))
        assertNotNull(out)
        assertNull(FitFileHeader.inspectVerified(out!!))
    }

    @Test fun tagOnlyIsNoFit() {
        assertTrue(MoveIqContainer.isContainer("MOVEIQ".toByteArray()))
        assertNull(MoveIqContainer.embeddedFit("MOVEIQ".toByteArray()))
    }
}
