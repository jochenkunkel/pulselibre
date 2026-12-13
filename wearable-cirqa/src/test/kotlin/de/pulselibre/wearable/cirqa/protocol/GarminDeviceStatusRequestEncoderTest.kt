package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GarminDeviceStatusRequestEncoderTest {
    @Test
    fun encodesTheReadOnlyStatusRequestAndHandlePrefixedChunks() {
        val handle = 7
        val encoded = GarminDeviceStatusRequestEncoder.encode(handle)

        assertContentEquals(
            GarminCompactTransport.frame(0x39, 10, 1, GarminDeviceStatusProtobuf.batteryStatusRequest()),
            encoded.frame
        )
        assertContentEquals(GarminMlCobsCodec.encodeDelimited(encoded.frame), encoded.cobs)
        assertTrue(encoded.chunks.isNotEmpty())
        assertTrue(encoded.chunks.all { it.size <= GarminDeviceStatusRequestEncoder.DEFAULT_ENCODED_CHUNK_SIZE + 1 })
        assertTrue(encoded.chunks.all { (it.first().toInt() and 0xff) == handle })
        assertContentEquals(encoded.cobs, encoded.chunks.flatMap { it.drop(1) }.toByteArray())
    }

    @Test
    fun usesRequestedChunkSizeWithoutChangingTheEncodedStream() {
        val encoded = GarminDeviceStatusRequestEncoder.encode(handle = 12, encodedChunkSize = 3)

        assertEquals(encoded.cobs.size, encoded.chunks.sumOf { it.size - 1 })
        assertTrue(encoded.chunks.all { it.size <= 4 && (it.first().toInt() and 0xff) == 12 })
        assertContentEquals(encoded.cobs, encoded.chunks.flatMap { it.drop(1) }.toByteArray())
    }

    @Test
    fun rejectsInvalidHandlesAndChunkSizes() {
        assertFailsWith<IllegalArgumentException> { GarminDeviceStatusRequestEncoder.encode(0) }
        assertFailsWith<IllegalArgumentException> { GarminDeviceStatusRequestEncoder.encode(128) }
        assertFailsWith<IllegalArgumentException> { GarminDeviceStatusRequestEncoder.encode(1, 0) }
    }
}
