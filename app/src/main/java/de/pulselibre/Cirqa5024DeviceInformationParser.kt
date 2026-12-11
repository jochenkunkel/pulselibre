package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaDeviceInformationParser

/** App-facing adapter for the pure 5024 response-body parser. */
object Cirqa5024DeviceInformationParser {
    fun parse(body: ByteArray): CirqaDeviceInformationParser.DeviceInformation? =
        CirqaDeviceInformationParser.parse(body)
}
