package de.pulselibre

import org.junit.Assert.*
import org.junit.Test

class BleCaptureTest {
    @Test fun startIsPassiveAndDefaultIsMetadataOnly() {
        val t0 = 1_000L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, nowMs = t0)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, 4, channel = 5, payload = byteArrayOf(1,2,3,4), nowMs = t0 + 1)
        val snapshot = BleCapture.snapshot(t0 + 2)!!
        assertEquals(1, snapshot.events.size)
        assertNull(snapshot.events.single().payload)
        assertTrue(BleCapture.format(t0 + 2).contains("keine eigene Verbindung"))
        val jsonl = BleCapture.jsonLines(t0 + 2)
        assertTrue(jsonl.lines().size >= 3)
        assertTrue(jsonl.contains("\"kind\":\"NOTIFICATION\""))
        assertFalse(jsonl.contains("\"payloadHex\""))
        BleCapture.stop()
        assertEquals(1, BleCapture.snapshot(t0 + 2)!!.events.size)
        assertFalse(BleCapture.isRecording(t0 + 2))
    }

    @Test fun profileFiltersAndPayloadOptInAreExplicit() {
        BleCapture.start(BleCapture.Profile.DEVICE_METADATA, BleCapture.Level.PAYLOAD, nowMs = 10)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, 2, payload = byteArrayOf(0x11,0x22), nowMs = 11)
        BleCapture.record(BleCapture.Kind.SERVICE_DISCOVERY, nowMs = 12)
        val events = BleCapture.snapshot(13)!!.events
        assertEquals(listOf(BleCapture.Kind.SERVICE_DISCOVERY), events.map { it.kind })

        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = 20)
        val raw = byteArrayOf(0x11, 0x22)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, 2, payload = raw, nowMs = 21)
        raw[0] = 0x55
        assertArrayEquals(byteArrayOf(0x11,0x22), BleCapture.snapshot(22)!!.events.single().payload)
    }

    @Test fun boundsAndDurationFailClosed() {
        val t0 = 100L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, nowMs = t0)
        repeat(BleCapture.MAX_EVENTS + 1) { BleCapture.record(BleCapture.Kind.ERROR, nowMs = t0 + it + 1) }
        assertEquals(BleCapture.MAX_EVENTS, BleCapture.snapshot(t0 + 2_000)!!.events.size)
        assertEquals(1, BleCapture.snapshot(t0 + 2_000)!!.dropped)
        assertEquals(BleCapture.MAX_EVENTS, BleCapture.snapshot(t0 + BleCapture.MAX_DURATION_MS)!!.events.size)
        assertFalse(BleCapture.isRecording(t0 + BleCapture.MAX_DURATION_MS))
    }

    @Test fun byteBudgetCountsMetadataAndStoredPayloadAndRejectsNegativeSizes() {
        val t0 = 5_000L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = t0)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, size = BleCapture.MAX_BYTES - 1,
            payload = byteArrayOf(0x5a), nowMs = t0 + 1)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, size = 1, nowMs = t0 + 2)

        val snapshot = BleCapture.snapshot(t0 + 3)!!
        assertEquals(1, snapshot.events.size)
        assertEquals(1, snapshot.events.single().payload!!.size)
        assertEquals(1, snapshot.dropped)

        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = t0 + 10)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, size = -1, payload = byteArrayOf(1), nowMs = t0 + 11)
        val negativeSize = BleCapture.snapshot(t0 + 12)!!.events.single()
        assertEquals(0, negativeSize.size)
        assertEquals(1, negativeSize.payload!!.size)
    }

    @Test fun importStagesExportOnlyTypedStageAndOutcomeMetadata() {
        val t0 = 8_000L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, nowMs = t0)
        BleCapture.recordImportStage(BleCapture.ImportStage.TRANSFER, BleCapture.ImportOutcome.SUCCEEDED, t0 + 1)
        BleCapture.recordImportStage(BleCapture.ImportStage.SQLITE_COMMIT, BleCapture.ImportOutcome.NOT_REACHED, t0 + 2)

        val events = BleCapture.snapshot(t0 + 3)!!.events
        assertEquals(2, events.size)
        assertEquals(BleCapture.Kind.IMPORT_STAGE, events.first().kind)
        assertEquals(BleCapture.ImportStage.TRANSFER, events.first().importStage)
        assertEquals(BleCapture.ImportOutcome.SUCCEEDED, events.first().importOutcome)
        assertEquals(BleCapture.ImportStage.SQLITE_COMMIT, events.last().importStage)
        assertEquals(BleCapture.ImportOutcome.NOT_REACHED, events.last().importOutcome)

        val jsonl = BleCapture.jsonLines(t0 + 3)
        assertTrue(jsonl.contains("\"stage\":\"TRANSFER\""))
        assertTrue(jsonl.contains("\"outcome\":\"SUCCEEDED\""))
        assertTrue(jsonl.contains("\"stage\":\"SQLITE_COMMIT\""))
        assertFalse(jsonl.contains("payloadHex"))
        assertFalse(jsonl.contains("itemUid"))
    }
}
