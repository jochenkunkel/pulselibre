package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameEncoder

/**
 * Offline-only Garmin-reference-format 5050 response encoder.
 * Caller must explicitly supply verified host capability bytes.
 * Never wired to BLE; no default/guessed capabilities.
 */
object Cirqa5050OfflineResponse {
    fun frame(explicitCapabilities: ByteArray): ByteArray {
        require(explicitCapabilities.isNotEmpty() && explicitCapabilities.size <= 255)
        val body = byteArrayOf(explicitCapabilities.size.toByte()) + explicitCapabilities
        return GarminGfdiFrameEncoder.encode(5050, body)
    }
}
