package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CirqaMonitoringFlushPayloadTest {
    @Test
    fun encodesCapturedRequestAndRecognisesResponseShape() {
        assertContentEquals(
            byteArrayOf(0xFA.toByte(), 0x02, 0x04, 0x1A, 0x02, 0x08, 0x00),
            CirqaMonitoringFlushPayload.smart()
        )
        assertTrue(CirqaMonitoringFlushPayload.isResponse(byteArrayOf(0xFA.toByte(), 0x02, 0x04, 0x22, 0x02, 0x08, 0x00)))
        assertFalse(CirqaMonitoringFlushPayload.isResponse(CirqaMonitoringFlushPayload.smart()))
        assertFalse(CirqaMonitoringFlushPayload.isResponse(byteArrayOf(0x6a, 0x02, 0x0a, 0x00)))
    }
}
