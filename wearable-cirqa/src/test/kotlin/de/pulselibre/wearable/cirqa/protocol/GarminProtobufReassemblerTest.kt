package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GarminProtobufReassemblerTest {
    private fun packet(id: Int, offset: Int, total: Int, chunk: ByteArray, type: Int = 5044): ByteArray {
        fun le16(n: Int) = byteArrayOf(n.toByte(), (n ushr 8).toByte())
        fun le32(n: Int) = byteArrayOf(n.toByte(), (n ushr 8).toByte(), (n ushr 16).toByte(), (n ushr 24).toByte())
        val body = le16(id) + le32(offset) + le32(total) + le32(chunk.size) + chunk
        return GarminGfdiFrameEncoder.encode(type, body)
    }

    @Test
    fun joinsContiguousChunksAndClearsBuffer() {
        val receiver = GarminProtobufReassembler()
        assertNull(receiver.accept(packet(7, 0, 5, byteArrayOf(1, 2))))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), receiver.accept(packet(7, 2, 5, byteArrayOf(3, 4, 5)))!!)
        assertEquals(1, receiver.completed)
        assertEquals(0, receiver.rejected)
    }

    @Test
    fun duplicateFirstChunkDoesNotResetProgress() {
        val receiver = GarminProtobufReassembler()
        val first = packet(7, 0, 5, byteArrayOf(1, 2))
        assertNull(receiver.accept(first))
        assertNull(receiver.accept(first))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), receiver.accept(packet(7, 2, 5, byteArrayOf(3, 4, 5)))!!)
        assertEquals(0, receiver.rejected)
    }

    @Test
    fun duplicateMiddleChunkDoesNotCorruptProgress() {
        val receiver = GarminProtobufReassembler()
        assertNull(receiver.accept(packet(7, 0, 6, byteArrayOf(1, 2))))
        val middle = packet(7, 2, 6, byteArrayOf(3, 4))
        assertNull(receiver.accept(middle))
        assertNull(receiver.accept(middle))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), receiver.accept(packet(7, 4, 6, byteArrayOf(5, 6)))!!)
        assertEquals(0, receiver.rejected)
    }

    @Test
    fun rejectsConflictingRetransmission() {
        val receiver = GarminProtobufReassembler()
        assertNull(receiver.accept(packet(7, 0, 6, byteArrayOf(1, 2))))
        assertNull(receiver.accept(packet(7, 2, 6, byteArrayOf(3, 4))))
        assertNull(receiver.accept(packet(7, 2, 6, byteArrayOf(9, 9))))
        assertEquals(1, receiver.rejected)
    }

    @Test
    fun rejectsGapAndDoesNotReturnPartialData() {
        val receiver = GarminProtobufReassembler()
        assertNull(receiver.accept(packet(7, 0, 5, byteArrayOf(1, 2))))
        assertNull(receiver.accept(packet(7, 3, 5, byteArrayOf(4, 5))))
        assertEquals(1, receiver.rejected)
        assertEquals(0, receiver.completed)
    }

    @Test
    fun rejectsOversizedTransferBeforeAllocation() {
        val receiver = GarminProtobufReassembler(16)
        assertNull(receiver.accept(packet(7, 0, 100000, byteArrayOf(1))))
        assertEquals(1, receiver.rejected)
    }

    @Test
    fun reportsSupersededIncompleteTransfer() {
        val receiver = GarminProtobufReassembler()
        assertNull(receiver.accept(packet(7, 0, 5, byteArrayOf(1, 2))))
        assertContentEquals(byteArrayOf(9), receiver.accept(packet(8, 0, 1, byteArrayOf(9)))!!)
        assertEquals(1, receiver.rejected)
        assertEquals(1, receiver.completed)
    }

    @Test
    fun ignoresCorruptCrc() {
        val receiver = GarminProtobufReassembler()
        val frame = packet(7, 0, 1, byteArrayOf(1))
        frame[14] = (frame[14].toInt() xor 1).toByte()
        assertNull(receiver.accept(frame))
        assertEquals(0, receiver.completed)
    }
}
