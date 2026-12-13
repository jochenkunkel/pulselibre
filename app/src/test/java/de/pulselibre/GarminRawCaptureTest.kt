package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

import org.junit.Assert.*
import org.junit.Test

class GarminRawCaptureTest {
    @Test fun captureDisabledByDefault() {
        val probe = GarminFileListProbe()
        probe.observeMlPayload(GarminMlCobsCodec.encodeDelimited(GarminDeviceInformationAckCandidate.frame()))
        assertTrue(probe.rawCaptureReport().contains("Frames=0"))
    }

    @Test fun capturesOnlyVerifiedFramesWhenEnabled() {
        val probe = GarminFileListProbe()
        probe.captureRawFrames = true
        val frame = GarminDeviceInformationAckCandidate.frame()
        probe.observeMlPayload(GarminMlCobsCodec.encodeDelimited(frame))
        val report = probe.rawCaptureReport()
        assertTrue(report.contains("Frames=1"))
        assertTrue(report.contains(frame.joinToString("") { "%02x".format(it.toInt() and 255) }))
    }
}
