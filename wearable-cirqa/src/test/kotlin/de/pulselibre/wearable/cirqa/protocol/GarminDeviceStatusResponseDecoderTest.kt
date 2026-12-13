package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.wearable.core.metadata.DeviceMetadataSources
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GarminDeviceStatusResponseDecoderTest {
    private fun varint(value: Long): ByteArray {
        var remaining = value
        val out = ArrayList<Byte>()
        do {
            val b = (remaining and 127).toInt()
            remaining = remaining ushr 7
            out.add((if (remaining == 0L) b else b or 128).toByte())
        } while (remaining != 0L)
        return out.toByteArray()
    }

    private fun lenField(field: Int, bytes: ByteArray): ByteArray =
        varint((field.toLong() shl 3) or 2L) + varint(bytes.size.toLong()) + bytes

    private fun intField(field: Int, value: Long): ByteArray = varint(field.toLong() shl 3) + varint(value)

    private fun smartResponse(level: Int, status: Int, hours: Int? = null): ByteArray {
        var response = intField(1, 1) + intField(2, level.toLong()) + intField(3, status.toLong())
        if (hours != null) response += intField(4, hours.toLong())
        return lenField(8, lenField(3, response))
    }

    private fun notification(smart: ByteArray, handle: Int = 10): ByteArray {
        val frame = GarminCompactTransport.frame(0x39, 10, 1, smart)
        return byteArrayOf(handle.toByte()) + GarminMlCobsCodec.encodeDelimited(frame)
    }

    @Test
    fun decodesCompactFramedResponseWithHandle() {
        val parsed = GarminDeviceStatusResponseDecoder.decode(listOf(notification(smartResponse(37, 1))))!!
        assertEquals(37, parsed.batteryLevel)
        assertEquals(GarminDeviceStatusProtobuf.STATUS_NORMAL, parsed.statusName)
    }

    @Test
    fun decodesChunksAcrossNotifications() {
        val smart = smartResponse(80, 4, 6)
        val encoded = GarminMlCobsCodec.encodeDelimited(GarminCompactTransport.frame(0x39, 10, 1, smart))
        val chunks = encoded.toList().chunked(7).map { byteArrayOf(10.toByte()) + it.toByteArray() }
        val parsed = GarminDeviceStatusResponseDecoder.decode(chunks)!!
        assertEquals(80, parsed.batteryLevel)
        assertEquals(6, parsed.hoursRemaining)
    }

    @Test
    fun decodesStandardFrameAndBareSmartResponse() {
        val smart = smartResponse(55, 5)
        val standard = GarminGfdiFrameEncoder.encode(5044, smart)
        assertEquals(55, GarminDeviceStatusResponseDecoder.decode(listOf(standard))?.batteryLevel)
        assertEquals(55, GarminDeviceStatusResponseDecoder.decode(listOf(smart))?.batteryLevel)
    }

    @Test
    fun ignoresForeignOrEmptyNotifications() {
        val foreign = notification(lenField(43, ByteArray(0)))
        assertNull(GarminDeviceStatusResponseDecoder.decode(listOf(foreign)))
        assertNull(GarminDeviceStatusResponseDecoder.decode(emptyList()))
    }

    @Test
    fun extractsOnlyBoundedPrintableTextValues() {
        val payload = byteArrayOf(10.toByte()) + GarminMlCobsCodec.encodeDelimited("TEST BAND".toByteArray())
        val values = GarminDeviceStatusMetadataDecoder.extraTextValues(listOf(payload), 1_800_000_000_000L)
        assertEquals("TEST BAND", values.single().valueText)
        assertEquals(DeviceMetadataSources.GARMIN_GDI_OTHER, values.single().source)
        assertEquals("gdi_text_1", values.single().fieldKey)
    }
}
