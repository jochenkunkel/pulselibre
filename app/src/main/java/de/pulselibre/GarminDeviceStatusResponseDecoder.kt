package de.pulselibre

import de.pulselibre.wearable.core.metadata.DeviceMetadataSources

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

import de.pulselibre.wearable.cirqa.protocol.GarminDeviceStatusResponseDecoder as ProtocolGarminDeviceStatusResponseDecoder

/** App adapter for pure notification decoding plus app-specific metadata extraction. */
internal object GarminDeviceStatusResponseDecoder {
    fun cobsFrames(stream: ByteArray): List<ByteArray> = ProtocolGarminDeviceStatusResponseDecoder.cobsFrames(stream)

    fun stripHandle(payload: ByteArray): ByteArray = ProtocolGarminDeviceStatusResponseDecoder.stripHandle(payload)

    fun decode(payloads: List<ByteArray>): GarminDeviceStatusProtobuf.BatteryResponse? =
        ProtocolGarminDeviceStatusResponseDecoder.decode(payloads)?.let {
            GarminDeviceStatusProtobuf.BatteryResponse(it.responseStatus, it.batteryLevel, it.batteryStatus, it.hoursRemaining)
        }

    /** App-only discovery of printable metadata offered alongside device status. */
    fun extraValues(payloads: List<ByteArray>, nowMs: Long, limit: Int = 8): List<LiveDeviceMetadata> {
        val found = LinkedHashSet<String>()
        for (payload in payloads) {
            val candidate = stripHandle(payload)
            val frames = cobsFrames(candidate)
            for (source in (frames + listOf(candidate))) {
                val current = StringBuilder()
                fun flush() {
                    val text = current.toString().trim()
                    current.setLength(0)
                    if (text.length in 3..256 && text.any { it.isLetter() } &&
                        text.all { it == ' ' || it.isLetterOrDigit() || it in ".-_+" }) found.add(text)
                }
                for (byte in source) {
                    val value = byte.toInt() and 0xff
                    if (value in 32..126) current.append(value.toChar()) else flush()
                }
                flush()
            }
            if (found.size >= limit) break
        }
        return found.take(limit).mapIndexed { index, text ->
            LiveDeviceMetadata("gdi_text_${index + 1}", text, null,
                DeviceMetadataSources.GARMIN_GDI_OTHER, nowMs)
        }
    }
}
