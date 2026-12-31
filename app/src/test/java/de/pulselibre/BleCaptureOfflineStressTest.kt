package de.pulselibre

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Offline-only audit tests for #175. Synthetic in-memory events only; no Bluetooth/device,
 * no production/private data and no RF/HCI capture claim. Existing prod limits are
 * MAX_EVENTS=1024, MAX_BYTES=256 KiB, MAX_DURATION_MS=15 min and payload copy<=64 bytes.
 */
class BleCaptureOfflineStressTest {
    @After fun stopCapture() {
        BleCapture.stop()
    }

    private fun profileAccepts(profile: BleCapture.Profile, kind: BleCapture.Kind): Boolean = when (profile) {
        BleCapture.Profile.LIVE_ONLY ->
            kind in setOf(BleCapture.Kind.SCAN_RESULT, BleCapture.Kind.CONNECT, BleCapture.Kind.DISCONNECT,
                BleCapture.Kind.NOTIFICATION, BleCapture.Kind.ERROR)
        BleCapture.Profile.HISTORY_ALL -> true
        BleCapture.Profile.HISTORY_RANGE ->
            kind in setOf(BleCapture.Kind.CONNECT, BleCapture.Kind.DISCONNECT, BleCapture.Kind.SERVICE_DISCOVERY,
                BleCapture.Kind.NOTIFICATION, BleCapture.Kind.WRITE, BleCapture.Kind.FILE_LIST_PAGE,
                BleCapture.Kind.IMPORT_STAGE, BleCapture.Kind.ERROR)
        BleCapture.Profile.DEVICE_METADATA ->
            kind in setOf(BleCapture.Kind.CONNECT, BleCapture.Kind.DISCONNECT, BleCapture.Kind.SERVICE_DISCOVERY,
                BleCapture.Kind.GATT_READ, BleCapture.Kind.NOTIFICATION, BleCapture.Kind.WRITE, BleCapture.Kind.ERROR)
        BleCapture.Profile.TRANSACTION_DIAGNOSTICS ->
            kind in setOf(BleCapture.Kind.CONNECT, BleCapture.Kind.DISCONNECT, BleCapture.Kind.SERVICE_DISCOVERY,
                BleCapture.Kind.WRITE, BleCapture.Kind.ERROR)
    }

    @Test fun profileAcceptanceMatrixMatchesOfflineTraceCoverageContract() {
        var base = 1_000_000L
        for (profile in BleCapture.Profile.values()) {
            BleCapture.start(profile, BleCapture.Level.METADATA, nowMs = base)
            BleCapture.Kind.values().forEachIndexed { index, kind ->
                BleCapture.record(kind, nowMs = base + index + 1L)
            }
            val recorded = BleCapture.snapshot(base + 100L)!!.events.map { it.kind }
            val expected = BleCapture.Kind.values().filter { profileAccepts(profile, it) }
            assertEquals("trace profile $profile", expected, recorded)
            // A stopped capture keeps the last snapshot readable but adds no new events.
            BleCapture.stop()
            BleCapture.record(BleCapture.Kind.ERROR, nowMs = base + 101L)
            assertEquals(expected, BleCapture.snapshot(base + 102L)!!.events.map { it.kind })
            base += 1_000L
        }
        BleCapture.stop()
    }

    @Test fun worstCasePayloadRingBufferAndJsonlExportStayWithinFixedBudgets() {
        val t0 = 2_000_000L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = t0)
        val raw = ByteArray(512) { (it % 251).toByte() }
        repeat(BleCapture.MAX_EVENTS) { index ->
            BleCapture.record(
                kind = BleCapture.Kind.NOTIFICATION,
                size = 32,
                status = 0,
                channel = index % 256,
                payload = raw,
                nowMs = t0 + index + 1L,
            )
        }
        val snapshot = BleCapture.snapshot(t0 + BleCapture.MAX_EVENTS + 2L)!!
        assertEquals(BleCapture.MAX_EVENTS, snapshot.events.size)
        assertEquals(0L, snapshot.dropped)
        assertTrue(snapshot.events.all { it.payload?.size == BleSafetyPolicy.maximumDiagnosticBytes })
        assertTrue(snapshot.events.all { it.payload!!.contentEquals(raw.copyOfRange(0, 64)) })
        assertEquals((0 until BleCapture.MAX_EVENTS).map { it.toLong() + 1L }, snapshot.events.map { it.sequence })
        val storedBytes = snapshot.events.sumOf { it.size + (it.payload?.size ?: 0) }
        assertEquals((BleCapture.MAX_EVENTS * (32 + 64)).toLong(), storedBytes.toLong())
        assertTrue(storedBytes <= BleCapture.MAX_BYTES)

        val jsonl = BleCapture.jsonLines(t0 + BleCapture.MAX_EVENTS + 2L)
        assertEquals(BleCapture.MAX_EVENTS + 2, jsonl.count { it == '\n' })
        assertTrue(jsonl.startsWith("{\"type\":\"capture\""))
        assertTrue(jsonl.contains("\"payloadOptIn\":true"))
        assertTrue(jsonl.trimEnd().endsWith("{\"type\":\"summary\",\"events\":1024,\"dropped\":0}"))
        assertTrue("payload jsonl must stay bounded, was ${jsonl.length} chars", jsonl.length <= 512 * 1024)
        val format = BleCapture.format(t0 + BleCapture.MAX_EVENTS + 2L)
        assertEquals(BleCapture.MAX_EVENTS + 2, format.count { it == '\n' })
        assertTrue(format.contains("Payload Opt-in"))
        assertTrue("format must stay bounded, was ${format.length} chars", format.length <= 512 * 1024)

        // Overflow is counted, never replaces or corrupts accepted events.
        repeat(10) { BleCapture.record(BleCapture.Kind.ERROR, size = 1, nowMs = t0 + 2_000_000L + it) }
        val overflow = BleCapture.snapshot(t0 + 3_000_000L)!!
        assertEquals(BleCapture.MAX_EVENTS, overflow.events.size)
        assertEquals(10L, overflow.dropped)
        assertEquals(snapshot.captureId, overflow.captureId)
        assertEquals(snapshot.events.last().sequence, overflow.events.last().sequence)
        // Returned payloads are copies and cannot mutate the ring buffer.
        overflow.events.first().payload!![0] = 0x7f
        assertEquals(raw[0], BleCapture.snapshot(t0 + 3_000_000L)!!.events.first().payload!![0])
        // Expired captures fail closed for new events without leaking more memory.
        repeat(20) { BleCapture.record(BleCapture.Kind.ERROR, nowMs = t0 + BleCapture.MAX_DURATION_MS + it) }
        assertFalse(BleCapture.isRecording(t0 + BleCapture.MAX_DURATION_MS + 1L))
        assertEquals(10L, BleCapture.snapshot(t0 + BleCapture.MAX_DURATION_MS + 30L)!!.dropped)
    }

    @Test fun metadataOnlyModeStoresNoPayloadBytesAndStaysInsideEventAndByteCaps() {
        val t0 = 4_000_000L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.METADATA, nowMs = t0)
        val payload = ByteArray(256) { 0x5a }
        // 1024 * 256 bytes hits MAX_BYTES exactly; metadata bytes count although payload is dropped.
        repeat(BleCapture.MAX_EVENTS) { index ->
            BleCapture.record(BleCapture.Kind.NOTIFICATION, size = 256, channel = 1, payload = payload, nowMs = t0 + index + 1L)
        }
        val full = BleCapture.snapshot(t0 + BleCapture.MAX_EVENTS + 2L)!!
        assertEquals(BleCapture.MAX_EVENTS, full.events.size)
        assertEquals(0L, full.dropped)
        assertTrue(full.events.all { it.payload == null })
        BleCapture.record(BleCapture.Kind.ERROR, size = 0, payload = payload, nowMs = t0 + 2_000L)
        val overflow = BleCapture.snapshot(t0 + 2_001L)!!
        assertEquals(1L, overflow.dropped)
        val jsonl = BleCapture.jsonLines(t0 + 2_001L)
        assertEquals(BleCapture.MAX_EVENTS + 2, jsonl.count { it == '\n' })
        assertTrue(jsonl.contains("\"payloadOptIn\":false"))
        assertFalse(jsonl.contains("payloadHex"))
        assertTrue("metadata-only export must stay bounded, was ${jsonl.length} chars", jsonl.length <= 256 * 1024)
        val format = BleCapture.format(t0 + 2_001L)
        assertTrue(format.contains("Metadaten"))
        assertFalse(format.contains("payload="))
        assertFalse(format.contains("5A 5A"))
    }

    @Test fun payloadByteBudgetRejectsOverflowAtomicallyAndTruncatesPayloadCopy() {
        val t0 = 6_000_000L
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = t0)
        val payload = ByteArray(128) { (it + 1).toByte() }
        // 200 metadata + 64 stored payload = 264 bytes/event; floor(262144/264) = 992.
        repeat(BleCapture.MAX_EVENTS) { index ->
            BleCapture.record(BleCapture.Kind.NOTIFICATION, size = 200, payload = payload, nowMs = t0 + index + 1L)
        }
        val snapshot = BleCapture.snapshot(t0 + BleCapture.MAX_EVENTS + 2L)!!
        val expectedEvents = BleCapture.MAX_BYTES / (200 + BleSafetyPolicy.maximumDiagnosticBytes)
        assertEquals(992, expectedEvents)
        assertEquals(expectedEvents, snapshot.events.size)
        assertEquals((BleCapture.MAX_EVENTS - expectedEvents).toLong(), snapshot.dropped)
        assertTrue(snapshot.events.all { it.payload!!.size == BleSafetyPolicy.maximumDiagnosticBytes })
        val storedBytes = snapshot.events.sumOf { it.size + (it.payload?.size ?: 0) }
        assertEquals((expectedEvents * (200 + BleSafetyPolicy.maximumDiagnosticBytes)).toLong(), storedBytes.toLong())
        assertTrue(storedBytes <= BleCapture.MAX_BYTES)
        assertTrue(snapshot.events.last().sequence == expectedEvents.toLong())

        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = t0 + 10_000L)
        val oversized = ByteArray(4_096) { (it % 127).toByte() }
        BleCapture.record(BleCapture.Kind.NOTIFICATION, size = -5, payload = oversized, nowMs = t0 + 10_001L)
        val single = BleCapture.snapshot(t0 + 10_002L)!!.events.single()
        assertEquals(0, single.size)
        assertEquals(BleSafetyPolicy.maximumDiagnosticBytes, single.payload!!.size)
        assertTrue(single.payload!!.contentEquals(oversized.copyOfRange(0, BleSafetyPolicy.maximumDiagnosticBytes)))
        val jsonl = BleCapture.jsonLines(t0 + 10_002L)
        assertTrue(jsonl.contains("\"payloadHex\":\"01 02"))
        assertFalse(jsonl.contains(" (4096 Bytes)"))
        assertTrue(jsonl.length < 2_000)
    }

    @Test fun syntheticWorstCaseLoopAndExportOverheadStayBoundedWithoutHardware() {
        val t0 = 8_000_000L
        val payload = ByteArray(64) { (it * 3).toByte() }
        BleCapture.start(BleCapture.Profile.HISTORY_ALL, BleCapture.Level.PAYLOAD, nowMs = t0)
        repeat(BleCapture.MAX_EVENTS) { index ->
            BleCapture.record(BleCapture.Kind.NOTIFICATION, size = 64, status = 0, channel = index % 256,
                payload = payload, nowMs = t0 + index + 1L)
        }
        val attempts = 100_000
        val recordStart = System.nanoTime()
        repeat(attempts) { BleCapture.record(BleCapture.Kind.ERROR, size = 1, nowMs = t0 + 2_000L) }
        val recordNs = System.nanoTime() - recordStart
        val drained = BleCapture.snapshot(t0 + 3_000L)!!
        assertEquals(BleCapture.MAX_EVENTS, drained.events.size)
        assertEquals(attempts.toLong(), drained.dropped)
        assertTrue("100k bounded rejections must stay sub-5s, took ${ms(recordNs)} ms",
            recordNs < TimeUnit.SECONDS.toNanos(5))

        val exportCycles = 20
        var lastJsonLength = 0
        var lastFormatLength = 0
        val exportStart = System.nanoTime()
        repeat(exportCycles) {
            val json = BleCapture.jsonLines(t0 + 4_000L)
            val text = BleCapture.format(t0 + 4_000L)
            lastJsonLength = json.length
            lastFormatLength = text.length
            assertEquals(BleCapture.MAX_EVENTS + 2, json.count { ch -> ch == '\n' })
            assertEquals(BleCapture.MAX_EVENTS + 2, text.count { ch -> ch == '\n' })
        }
        val exportNs = System.nanoTime() - exportStart
        assertTrue("20 worst-case exports must stay sub-10s, took ${ms(exportNs)} ms",
            exportNs < TimeUnit.SECONDS.toNanos(10))
        assertTrue(lastJsonLength in 1..(512 * 1024))
        assertTrue(lastFormatLength in 1..(512 * 1024))
        assertTrue("format export should be smaller than JSONL", lastFormatLength < lastJsonLength)
        println(
            "BLE_CAPTURE_OFFLINE_PROFILE events=${drained.events.size} dropped=${drained.dropped} " +
                "recordAttempts=$attempts recordNsPerAttempt=${"%.1f".format(Locale.ROOT, recordNs.toDouble() / attempts)} " +
                "exportCycles=$exportCycles jsonBytes=$lastJsonLength formatBytes=$lastFormatLength " +
                "exportMsPerCycle=${"%.2f".format(Locale.ROOT, ms(exportNs) / exportCycles)} " +
                "limits=1024events/262144bytes/15min scope=synthetic_in_memory_no_hardware_no_hci",
        )
    }

    private fun ms(ns: Long): Double = ns / 1_000_000.0
}
