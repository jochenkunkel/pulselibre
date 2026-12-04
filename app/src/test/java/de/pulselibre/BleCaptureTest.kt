package de.pulselibre

import org.junit.Assert.*
import org.junit.Test

class BleCaptureTest {
    @Test fun startIsPassiveAndDefaultIsMetadataOnly() {
        val t0 = 1_000L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, nowMs = t0)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, 4, channel = 5, payload = byteArrayOf(1,2,3,4), nowMs = t0 + 1)
        val snapshot = BleCapture.snapshot(t0 + 2)!!
        assertTrue(snapshot.captureId.matches(Regex("[0-9a-f-]{36}")))
        assertEquals(1, snapshot.events.size)
        assertEquals(1L, snapshot.events.single().sequence)
        assertNull(snapshot.events.single().payload)
        assertTrue(BleCapture.format(t0 + 2).contains("keine eigene Verbindung"))
        val jsonl = BleCapture.jsonLines(t0 + 2)
        assertTrue(jsonl.lines().size >= 3)
        assertTrue(jsonl.contains("\"captureId\":\"${snapshot.captureId}\""))
        assertTrue(jsonl.contains("\"sequence\":1"))
        assertTrue(jsonl.contains("\"kind\":\"NOTIFICATION\""))
        assertFalse(jsonl.contains("\"payloadHex\""))
        BleCapture.stop()
        assertEquals(1, BleCapture.snapshot(t0 + 2)!!.events.size)
        assertFalse(BleCapture.isRecording(t0 + 2))
    }

    @Test fun profileFiltersAndPayloadOptInAreExplicit() {
        BleCapture.start(BleCapture.Profile.DEVICE_METADATA, nowMs = 10)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, 2, payload = byteArrayOf(0x11,0x22), nowMs = 11)
        BleCapture.record(BleCapture.Kind.SERVICE_DISCOVERY, nowMs = 12)
        BleCapture.record(BleCapture.Kind.GATT_READ, size = 8, status = 0, payload = byteArrayOf(1,2), nowMs = 13)
        BleCapture.record(BleCapture.Kind.WRITE, size = 3, status = 0, payload = byteArrayOf(3,4,5), nowMs = 14)
        val firstCaptureId = BleCapture.snapshot(15)!!.captureId
        val events = BleCapture.snapshot(15)!!.events
        assertEquals(listOf(BleCapture.Kind.NOTIFICATION, BleCapture.Kind.SERVICE_DISCOVERY, BleCapture.Kind.GATT_READ,
            BleCapture.Kind.WRITE), events.map { it.kind })
        assertEquals(8, events[2].size)
        assertEquals(listOf(null, null, null, null), events.map { it.payload })

        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = 20)
        val secondCapture = BleCapture.snapshot(20)!!.captureId
        assertNotEquals(firstCaptureId, secondCapture)
        val raw = byteArrayOf(0x11, 0x22)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, 2, payload = raw, nowMs = 21)
        raw[0] = 0x55
        assertArrayEquals(byteArrayOf(0x11,0x22), BleCapture.snapshot(22)!!.events.single().payload)
    }

    @Test fun deviceMetadataProfileExportsOnlyAnonymousReadAndWriteMetadata() {
        BleCapture.start(BleCapture.Profile.DEVICE_METADATA, nowMs = 100)
        BleCapture.record(BleCapture.Kind.CONNECT, status = 0, nowMs = 101)
        BleCapture.record(BleCapture.Kind.GATT_READ, size = 12, status = 0, nowMs = 102)
        BleCapture.record(BleCapture.Kind.WRITE, size = 4, nowMs = 103)
        BleCapture.record(BleCapture.Kind.NOTIFICATION, size = 7, channel = 0x39, payload = byteArrayOf(9), nowMs = 104)
        BleCapture.record(BleCapture.Kind.ERROR, status = 5, payload = byteArrayOf(9), nowMs = 105)

        val jsonl = BleCapture.jsonLines(105)
        assertTrue(jsonl.contains("\"kind\":\"GATT_READ\",\"size\":12,\"status\":0"))
        assertTrue(jsonl.contains("\"kind\":\"WRITE\",\"size\":4"))
        assertTrue(jsonl.contains("\"kind\":\"NOTIFICATION\",\"size\":7,\"channel\":57"))
        assertTrue(jsonl.contains("\"kind\":\"ERROR\",\"size\":0,\"status\":5"))
        assertFalse(jsonl.contains("payloadHex"))
        assertFalse(jsonl.contains("uuid"))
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
        assertEquals(listOf(1L, 2L), events.map { it.sequence })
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

    @Test fun historyRangeExportsOnlyAnonymousItemCountForParsedListPage() {
        val t0 = 20_000L
        BleCapture.start(BleCapture.Profile.HISTORY_RANGE, nowMs = t0)
        BleCapture.record(
            BleCapture.Kind.FILE_LIST_PAGE,
            itemCount = 3,
            syncSessionId = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11",
            nowMs = t0 + 1
        )

        val event = BleCapture.snapshot(t0 + 2)!!.events.single()
        assertEquals(BleCapture.Kind.FILE_LIST_PAGE, event.kind)
        assertEquals(3, event.itemCount)
        val jsonl = BleCapture.jsonLines(t0 + 2)
        assertTrue(jsonl.contains("\"kind\":\"FILE_LIST_PAGE\""))
        assertTrue(jsonl.contains("\"itemCount\":3"))
        assertTrue(jsonl.contains("\"syncSessionId\""))
        assertFalse(jsonl.contains("itemUid"))
        assertFalse(jsonl.contains("fileName"))
        assertFalse(jsonl.contains("payloadHex"))
    }

    @Test fun productSyncUuidCorrelatesTransportAndImportEventsWithoutDeviceIdentity() {
        val syncSessionId = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11"
        val transactionId = "c1bcad44-d8b5-4355-9d28-9a7ea956813c"
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, nowMs = 30_000)
        BleCapture.record(
            BleCapture.Kind.CONNECT, status = 0, syncSessionId = syncSessionId,
            transactionId = transactionId, nowMs = 30_001
        )
        BleCapture.recordImportStage(
            BleCapture.ImportStage.SQLITE_COMMIT,
            BleCapture.ImportOutcome.SUCCEEDED,
            syncSessionId = syncSessionId,
            transactionId = transactionId,
            nowMs = 30_002
        )
        BleCapture.record(BleCapture.Kind.ERROR, status = 5, nowMs = 30_003)

        val events = BleCapture.snapshot(30_004)!!.events
        assertEquals(listOf(syncSessionId, syncSessionId, null), events.map { it.syncSessionId })
        assertEquals(listOf(transactionId, transactionId, null), events.map { it.transactionId })
        val jsonl = BleCapture.jsonLines(30_004)
        assertEquals(2, jsonl.lines().count { it.contains("\"syncSessionId\":\"$syncSessionId\"") })
        assertEquals(2, jsonl.lines().count { it.contains("\"transactionId\":\"$transactionId\"") })
        assertFalse(jsonl.contains("deviceAddress"))
        assertFalse(jsonl.contains("serialNumber"))
        assertFalse(jsonl.contains("payloadHex"))
    }
}
