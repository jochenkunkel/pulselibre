package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.wearable.cirqa.protocol.CirqaNotificationSettingsCatalog.Setting
import de.pulselibre.wearable.cirqa.protocol.CirqaSettingsScreenProtocol.Pb
import de.pulselibre.wearable.cirqa.protocol.CirqaSettingsSession.Outcome
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic band responses in the shape observed in the private S10 capture (no raw capture data). */
class CirqaSettingsSessionTest {
    private val handle = 7
    private val notifications = CirqaNotificationSettingsCatalog.NOTIFICATIONS_SCREEN
    private val heartRate = CirqaNotificationSettingsCatalog.HEART_RATE_ALERTS_SCREEN

    // --- codec -------------------------------------------------------------------------------

    @Test fun encodesObservedRequestShapes() {
        assertContentEquals(
            Pb.bytes(42, Pb.bytes(5, Pb.varint(1, notifications) + Pb.varint(2, 1) + Pb.bytes(3, Pb.varint(1, 0)))),
            CirqaSettingsScreenProtocol.toggleChangeRequest(notifications, 1, enabled = false),
        )
        assertContentEquals(Pb.bytes(42, Pb.bytes(3, Pb.varint(1, 1))), CirqaSettingsScreenProtocol.stateRequest(1))
        assertContentEquals(
            Pb.bytes(42, Pb.bytes(1, Pb.varint(1, 1) + Pb.varint(2, 0) + Pb.bytes(3, "de_DE".toByteArray()))),
            CirqaSettingsScreenProtocol.definitionRequest(1, "de_DE"),
        )
    }

    @Test fun decodesDefinitionStateAndChangeResponses() {
        val definition = assertIs<CirqaSettingsScreenProtocol.Response.Definition>(
            CirqaSettingsScreenProtocol.decode(definition(notifications))
        )
        assertEquals(notifications, definition.screen.screenId)
        assertEquals("a4a4e20d", definition.screen.entries.single { it.entryId == 1L }.resourceKey)

        val state = assertIs<CirqaSettingsScreenProtocol.Response.State>(
            CirqaSettingsScreenProtocol.decode(state(notifications, mapOf(1L to 1L, 8L to 0L), disabled = setOf(8L)))
        )
        assertEquals(1L, state.screen.entry(1)?.value)
        assertTrue(state.screen.entry(8)!!.disabled)

        val change = assertIs<CirqaSettingsScreenProtocol.Response.ChangeResult>(
            CirqaSettingsScreenProtocol.decode(changeResponse(0, notifications, 1, 0))
        )
        assertEquals(0L, change.status)
        assertEquals(0L, change.screen?.entry(1)?.value)
    }

    @Test fun rejectsMalformedAndForeignMessages() {
        assertNull(CirqaSettingsScreenProtocol.decode(byteArrayOf()))
        assertNull(CirqaSettingsScreenProtocol.decode(byteArrayOf(0x0a)))
        assertNull(CirqaSettingsScreenProtocol.decode(Pb.bytes(43, Pb.bytes(2, byteArrayOf()))))
        // Requests (phone→band kinds) are not responses.
        assertNull(CirqaSettingsScreenProtocol.decode(CirqaSettingsScreenProtocol.stateRequest(1)))
        // Duplicate entry ids are ambiguous.
        val duplicate = Pb.bytes(42, Pb.bytes(4, Pb.bytes(2, Pb.varint(1, 1) +
            Pb.bytes(4, Pb.varint(1, 0)) + Pb.bytes(4, Pb.varint(1, 0)))))
        assertNull(CirqaSettingsScreenProtocol.decode(duplicate))
    }

    // --- session -----------------------------------------------------------------------------

    @Test fun readsAllScreensWithoutWriting() {
        val session = CirqaSettingsSession(handle, "de_DE")
        val sent = runReadPhase(session)
        assertEquals(Outcome.READ_COMPLETE, session.outcome)
        assertEquals(4, sent.size, "definition + state per screen, nothing else")
        assertTrue(sent.none { kind(it) == 5 }, "read phase must never send a change")
        val readings = session.readings().associateBy { it.setting }
        assertEquals(true, readings.getValue(Setting.HIGH_STRESS).enabled)
        assertEquals(false, readings.getValue(Setting.FITNESS_AGE).enabled)
        assertTrue(readings.getValue(Setting.CALLS).disabledByBand)
        assertEquals(false, readings.getValue(Setting.HIGH_HEART_RATE_ALERT).enabled)
    }

    @Test fun confirmsChangeOnlyAfterEchoAndReadback() {
        val session = CirqaSettingsSession(handle, "de_DE", Setting.FITNESS_AGE to true)
        val changeRequest = runReadPhase(session).last()
        assertEquals(5, kind(changeRequest))
        val readbackRequest = feed(session, changeResponse(0, notifications, 3, 1)).single { kind(it) == 3 }
        assertEquals(notifications, screenOf(readbackRequest))
        assertEquals(Outcome.RUNNING, session.outcome)
        feed(session, state(notifications, notificationValues + (3L to 1L), disabled = setOf(8L, 9L)))
        assertEquals(Outcome.CHANGE_CONFIRMED, session.outcome)
        assertEquals(true, session.readings().single { it.setting == Setting.FITNESS_AGE }.enabled)
    }

    @Test fun nonZeroStatusOrWrongEchoIsRejectedEvenIfReadbackMatches() {
        for (response in listOf(changeResponse(1, notifications, 3, 1), changeResponse(0, notifications, 3, 0))) {
            val session = CirqaSettingsSession(handle, "de_DE", Setting.FITNESS_AGE to true)
            runReadPhase(session)
            feed(session, response)
            feed(session, state(notifications, notificationValues + (3L to 1L)))
            assertEquals(Outcome.CHANGE_REJECTED, session.outcome)
        }
    }

    @Test fun readbackMismatchIsRejected() {
        val session = CirqaSettingsSession(handle, "de_DE", Setting.FITNESS_AGE to true)
        runReadPhase(session)
        feed(session, changeResponse(0, notifications, 3, 1))
        feed(session, state(notifications, notificationValues))
        assertEquals(Outcome.CHANGE_REJECTED, session.outcome)
        assertEquals(false, session.readings().single { it.setting == Setting.FITNESS_AGE }.enabled)
    }

    @Test fun greyedOutOrUnverifiedEntriesAreNeverWritten() {
        val greyed = CirqaSettingsSession(handle, "de_DE", Setting.CALLS to true)
        assertTrue(runReadPhase(greyed).none { kind(it) == 5 })
        assertEquals(Outcome.CHANGE_NOT_ALLOWED, greyed.outcome)

        // A firmware whose entry 3 carries another resource key must not be written.
        val unverified = CirqaSettingsSession(handle, "de_DE", Setting.FITNESS_AGE to true)
        val sent = runReadPhase(unverified, notificationKeys = keys + (3L to "deadbeef"))
        assertTrue(sent.none { kind(it) == 5 })
        assertEquals(Outcome.CHANGE_NOT_ALLOWED, unverified.outcome)
        assertFalse(unverified.readings().single { it.setting == Setting.FITNESS_AGE }.available)
    }

    @Test fun aScreenTheBandDoesNotOfferIsSkippedButNoScreenAtAllIsAnError() {
        val partial = CirqaSettingsSession(handle, "de_DE")
        partial.start()
        feed(partial, definition(notifications))
        feed(partial, state(notifications, notificationValues))
        val next = requests(feed(partial, definition(heartRate, status = 2)))
        assertTrue(next.isEmpty())
        assertEquals(Outcome.READ_COMPLETE, partial.outcome)
        assertFalse(partial.readings().single { it.setting == Setting.HIGH_HEART_RATE_ALERT }.available)
        assertEquals(true, partial.readings().single { it.setting == Setting.HIGH_STRESS }.enabled)

        val none = CirqaSettingsSession(handle, "de_DE", Setting.FITNESS_AGE to true)
        none.start()
        feed(none, definition(notifications, status = 2))
        assertTrue(requests(feed(none, definition(heartRate, status = 2))).none { kind(it) == 5 })
        assertEquals(Outcome.PROTOCOL_ERROR, none.outcome)
    }

    @Test fun acknowledgesEveryIncomingChunk() {
        val session = CirqaSettingsSession(handle, "de_DE")
        session.start()
        val writes = feed(session, definition(notifications), requestId = 40, chunkSize = 30)
        val acks = writes.filter { kind(it) == null }
        assertTrue(acks.size >= 2, "a multi-chunk response must be acknowledged chunk by chunk")
    }

    @Test fun bandInitiatedBootstrapFramesAreCountedButNeverAnswered() {
        val session = CirqaSettingsSession(handle, "de_DE")
        session.start()
        // Synthetic shapes only: a 5024 with a short dummy body and a 5050 with an empty body.
        for ((type, body) in listOf(5024 to byteArrayOf(1, 2, 3, 4), 5050 to ByteArray(0), 5024 to byteArrayOf(9))) {
            val step = session.accept(GarminMlCobsCodec.encodeDelimited(GarminGfdiFrameEncoder.encode(type, body)))
            assertTrue(step.writes.isEmpty(), "no ACK or reply may be sent for $type")
            assertEquals(Outcome.RUNNING, step.outcome)
        }
        assertEquals(3, session.bootstrapFrames)
        assertTrue(session.bootstrapPending, "bootstrap seen, no settings answer yet")
    }

    @Test fun settingsStillCompleteAfterAnUnansweredBootstrap() {
        val session = CirqaSettingsSession(handle, "de_DE")
        session.accept(GarminMlCobsCodec.encodeDelimited(GarminGfdiFrameEncoder.encode(5024, byteArrayOf(1))))
        runReadPhase(session)
        assertEquals(Outcome.READ_COMPLETE, session.outcome)
        assertEquals(1, session.bootstrapFrames)
        assertTrue(session.bandAnswered)
        assertFalse(session.bootstrapPending)
    }

    @Test fun withoutBootstrapNothingIsPending() {
        val session = CirqaSettingsSession(handle, "de_DE")
        session.start()
        assertFalse(session.bootstrapPending)
        assertFalse(session.bandAnswered)
    }

    @Test fun ignoresResponsesForAnotherScreen() {
        val session = CirqaSettingsSession(handle, "de_DE")
        session.start()
        val writes = feed(session, definition(heartRate))
        assertTrue(writes.none { kind(it) != null })
        assertEquals(Outcome.RUNNING, session.outcome)
    }

    // --- helpers -----------------------------------------------------------------------------

    private val keys = mapOf(
        1L to "a4a4e20d", 2L to "1b3f8ef7", 3L to "c130a36c", 4L to "632ac87e", 5L to "54808509",
        6L to "3f0d7ed3", 7L to "e54bcfb2", 8L to "cc63ec7d", 9L to "00739da4", 10L to "b0868a00", 11L to "05da3ab1",
    )
    private val hrKeys = mapOf(0L to "ab546351", 2L to "7b18f3db")
    private val notificationValues = mapOf(1L to 1L, 2L to 1L, 3L to 0L, 4L to 0L, 5L to 0L, 6L to 0L, 7L to 0L,
        8L to 1L, 9L to 1L, 10L to 1L, 11L to 0L)

    private fun runReadPhase(session: CirqaSettingsSession, notificationKeys: Map<Long, String> = keys): List<ByteArray> {
        val sent = ArrayList(session.start())
        sent += requests(feed(session, definition(notifications, keys = notificationKeys)))
        sent += requests(feed(session, state(notifications, notificationValues, disabled = setOf(8L, 9L, 10L))))
        sent += requests(feed(session, definition(heartRate)))
        sent += requests(feed(session, state(heartRate, mapOf(0L to 0L, 2L to 0L))))
        return sent
    }

    private fun requests(writes: List<ByteArray>) = writes.filter { kind(it) != null }

    private fun definition(screen: Long, status: Long = 0, keys: Map<Long, String> = if (screen == heartRate) hrKeys else this.keys): ByteArray {
        var body = Pb.varint(1, screen) + Pb.varint(2, 0) + Pb.varint(3, 420000)
        if (screen == notifications) body += Pb.bytes(5, Pb.varint(1, 0) + Pb.varint(2, 4))
        keys.forEach { (id, key) ->
            body += Pb.bytes(5, Pb.varint(1, id) + Pb.varint(2, 3) +
                Pb.bytes(3, Pb.bytes(1, key.toByteArray()) + Pb.bytes(2, "Title $id".toByteArray())))
        }
        return Pb.bytes(42, Pb.bytes(2, Pb.varint(1, status) + Pb.bytes(2, body)))
    }

    private fun state(screen: Long, values: Map<Long, Long>, disabled: Set<Long> = emptySet()): ByteArray {
        var body = Pb.varint(1, screen) + Pb.varint(2, 0) + Pb.varint(3, 420000)
        values.forEach { (id, value) ->
            body += Pb.bytes(4, Pb.varint(1, id) + (if (id in disabled) Pb.varint(2, 1) else byteArrayOf()) +
                Pb.bytes(3, Pb.varint(1, value)))
        }
        return Pb.bytes(42, Pb.bytes(4, Pb.varint(1, 0) + Pb.bytes(2, body)))
    }

    private fun changeResponse(status: Long, screen: Long, entry: Long, value: Long): ByteArray {
        val screenState = Pb.varint(1, screen) + Pb.varint(2, 0) + Pb.varint(3, 420000) +
            Pb.bytes(4, Pb.varint(1, entry) + Pb.bytes(3, Pb.varint(1, value)))
        return Pb.bytes(42, Pb.bytes(6, Pb.varint(1, status) + Pb.bytes(3, screenState)))
    }

    /** Band sends a 5044 answer, possibly in several protobuf chunks, COBS-framed in one notification. */
    private fun feed(session: CirqaSettingsSession, smart: ByteArray, requestId: Int = 40, chunkSize: Int = 4096): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var offset = 0
        for (part in smart.toList().chunked(chunkSize)) {
            val chunk = part.toByteArray()
            val body = u16(requestId) + u32(offset) + u32(smart.size) + u32(chunk.size) + chunk
            val frame = GarminGfdiFrameEncoder.encode(5044, body)
            out += session.accept(GarminMlCobsCodec.encodeDelimited(frame)).writes
            offset += chunk.size
        }
        return out
    }

    /** Ext-42 request kind of an ML write, or null for transport ACKs and non-settings writes. */
    private fun kind(write: ByteArray): Int? = settingsBody(write)?.first
    private fun screenOf(write: ByteArray): Long? =
        settingsBody(write)?.second?.let { Pb.parse(it) }?.firstOrNull { it.number == 1 }?.value

    private fun settingsBody(write: ByteArray): Pair<Int, ByteArray>? {
        val frame = GarminCobsStreamFramer().accept(write.copyOfRange(1, write.size)).singleOrNull() ?: return null
        val type = (frame[2].toInt() and 255) or ((frame[3].toInt() and 255) shl 8)
        if (type != 5043) return null
        val smart = frame.copyOfRange(4 + 14, frame.size - 2)
        val ext = Pb.parse(smart)?.singleOrNull { it.number == 42 }?.bytes ?: return null
        val msg = Pb.parse(ext)?.singleOrNull() ?: return null
        return msg.number to msg.bytes!!
    }

    private fun u16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
    private fun u32(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
}
