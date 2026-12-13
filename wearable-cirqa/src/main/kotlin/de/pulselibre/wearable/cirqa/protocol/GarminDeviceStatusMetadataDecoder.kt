package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.wearable.core.metadata.DeviceMetadataSources
import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

/** Extracts bounded, printable GDI text values accompanying a device-status response. */
object GarminDeviceStatusMetadataDecoder {
    fun extraTextValues(payloads: List<ByteArray>, nowMs: Long, limit: Int = 8): List<LiveDeviceMetadata> {
        val found = LinkedHashSet<String>()
        for (payload in payloads) {
            val candidate = GarminDeviceStatusResponseDecoder.stripHandle(payload)
            val frames = GarminDeviceStatusResponseDecoder.cobsFrames(candidate)
            for (source in frames + listOf(candidate)) {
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
