package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.wearable.cirqa.protocol.CirqaNotificationSettingsCatalog.Setting
import de.pulselibre.wearable.cirqa.protocol.CirqaSettingsScreenProtocol.Response

/**
 * Pure, bounded settings conversation for one registered GFDI handle (#1168). It returns the ML
 * values to write and never touches Bluetooth. Every incoming 5043/5044 chunk is acknowledged like
 * [CirqaLiveActivityChannel] so the band does not retry.
 *
 * Read phase: for each catalog screen, request the definition, then the state (read-only).
 * Optional write phase: at most one toggle change, allowed only when the band's definition
 * verified the entry, the band reported a current value and the entry is not greyed out. The
 * change counts as confirmed only when the change response has status 0 and echoes the requested
 * value for that entry, *and* a subsequent state read-back reports the same value.
 *
 * Band-initiated bootstrap frames (5024 DeviceInformation, 5050) are recognised and counted but
 * deliberately never answered: the only ACK candidates for them are unverified hypotheses, while
 * the production recorder shows the band answering 5043 requests without that bootstrap. If the
 * band announces a bootstrap and then never answers a settings request, [bootstrapPending] lets
 * the caller report that honestly instead of a generic timeout.
 */
class CirqaSettingsSession(
    val handle: Int,
    private val locale: String,
    private val change: Pair<Setting, Boolean>? = null,
) {
    enum class Outcome { RUNNING, READ_COMPLETE, CHANGE_CONFIRMED, CHANGE_REJECTED, CHANGE_NOT_ALLOWED, PROTOCOL_ERROR }

    data class Step(val writes: List<ByteArray>, val outcome: Outcome)

    private val framer = GarminCobsStreamFramer()
    private val answers = GarminProtobufReassembler()
    private val pushes = GarminProtobufReassembler()
    private val definitions = HashMap<Long, CirqaSettingsScreenProtocol.ScreenDefinition>()
    private val states = HashMap<Long, CirqaSettingsScreenProtocol.ScreenState>()
    private val pendingScreens = ArrayDeque(CirqaNotificationSettingsCatalog.screens)
    private var nextRequestId = FIRST_REQUEST_ID
    private var awaiting: Awaiting? = null
    private var changeResponseConfirmed = false

    var outcome: Outcome = Outcome.RUNNING
        private set
    var lastStatus: Long? = null
        private set
    /** Band-initiated 5024/5050 frames seen; never answered (see class comment). */
    var bootstrapFrames: Int = 0
        private set
    /** True once any decodable settings response arrived. */
    var bandAnswered: Boolean = false
        private set
    val bootstrapPending: Boolean get() = bootstrapFrames > 0 && !bandAnswered

    private sealed interface Awaiting {
        data class Definition(val screenId: Long) : Awaiting
        data class State(val screenId: Long, val readback: Boolean) : Awaiting
        data class Change(val setting: Setting, val enabled: Boolean) : Awaiting
    }

    init {
        require(handle in 1..127)
        if (change != null) require(change.first.screenId in CirqaNotificationSettingsCatalog.screens)
    }

    fun readings(): List<CirqaNotificationSettingsCatalog.Reading> = Setting.values().map {
        CirqaNotificationSettingsCatalog.read(it, definitions[it.screenId], states[it.screenId])
    }

    /** First request; call once after GFDI registration. */
    fun start(): List<ByteArray> = listOfNotNull(nextReadRequest())

    /** [payload] is one ML notification without its handle byte. */
    fun accept(payload: ByteArray): Step {
        val writes = ArrayList<ByteArray>()
        for (frame in framer.accept(payload)) {
            val verified = GarminGfdiFrameValidator.inspectVerified(frame) ?: continue
            val type = verified.messageType
            if (type in BOOTSTRAP_TYPES) { bootstrapFrames++; continue }
            if (type != 5043 && type != 5044) continue
            val body = frame.copyOfRange(4, frame.size - 2)
            if (body.size >= 14) {
                val id = (body[0].toInt() and 255) or ((body[1].toInt() and 255) shl 8)
                val offset = (0..3).fold(0L) { n, k -> n or ((body[2 + k].toLong() and 255L) shl (8 * k)) }
                writes += CirqaLegacy5043AckCandidate.mlGattValueCandidate(handle, id, offset, type)
            }
            val message = (if (type == 5044) answers else pushes).acceptMessage(frame) ?: continue
            if (outcome != Outcome.RUNNING) continue
            val response = CirqaSettingsScreenProtocol.decode(message.payload) ?: continue
            bandAnswered = true
            onResponse(response)?.let(writes::add)
        }
        return Step(writes, outcome)
    }

    private fun onResponse(response: Response): ByteArray? {
        val expected = awaiting ?: return null
        when {
            expected is Awaiting.Definition && response is Response.Definition &&
                response.screen.screenId == expected.screenId -> {
                lastStatus = response.status
                // A screen this firmware does not offer stays unavailable; the other screens still load.
                if (response.status != CirqaSettingsScreenProtocol.STATUS_OK) return nextReadRequest() ?: startChangeOrFinish()
                definitions[expected.screenId] = response.screen
                return request(Awaiting.State(expected.screenId, readback = false))
            }
            expected is Awaiting.State && response is Response.State &&
                response.screen.screenId == expected.screenId -> {
                lastStatus = response.status
                if (response.status != CirqaSettingsScreenProtocol.STATUS_OK) {
                    if (expected.readback) return fail(Outcome.CHANGE_REJECTED)
                    definitions.remove(expected.screenId)
                    return nextReadRequest() ?: startChangeOrFinish()
                }
                states[expected.screenId] = response.screen
                if (expected.readback) {
                    val (setting, enabled) = change!!
                    val value = response.screen.entry(setting.entryId)?.value
                    outcome = if (changeResponseConfirmed && value == if (enabled) 1L else 0L)
                        Outcome.CHANGE_CONFIRMED else Outcome.CHANGE_REJECTED
                    awaiting = null
                    return null
                }
                return nextReadRequest() ?: startChangeOrFinish()
            }
            expected is Awaiting.Change && response is Response.ChangeResult -> {
                lastStatus = response.status
                val requested = if (expected.enabled) 1L else 0L
                val echoed = response.screen?.takeIf { it.screenId == expected.setting.screenId }
                    ?.entry(expected.setting.entryId)?.value
                changeResponseConfirmed = response.status == CirqaSettingsScreenProtocol.STATUS_OK && echoed == requested
                // Always read back: even a rejected change must show the band's actual state.
                return request(Awaiting.State(expected.setting.screenId, readback = true))
            }
        }
        return null
    }

    private fun nextReadRequest(): ByteArray? {
        val screen = pendingScreens.removeFirstOrNull() ?: return null
        return request(Awaiting.Definition(screen))
    }

    private fun startChangeOrFinish(): ByteArray? {
        if (states.isEmpty()) return fail(Outcome.PROTOCOL_ERROR)
        val (setting, enabled) = change ?: run { outcome = Outcome.READ_COMPLETE; awaiting = null; return null }
        val reading = CirqaNotificationSettingsCatalog.read(setting, definitions[setting.screenId], states[setting.screenId])
        if (!reading.available || reading.disabledByBand) return fail(Outcome.CHANGE_NOT_ALLOWED)
        return request(Awaiting.Change(setting, enabled))
    }

    private fun request(next: Awaiting): ByteArray {
        awaiting = next
        val smart = when (next) {
            is Awaiting.Definition -> CirqaSettingsScreenProtocol.definitionRequest(next.screenId, locale)
            is Awaiting.State -> CirqaSettingsScreenProtocol.stateRequest(next.screenId)
            is Awaiting.Change -> CirqaSettingsScreenProtocol.toggleChangeRequest(next.setting.screenId, next.setting.entryId, next.enabled)
        }
        val requestId = nextRequestId
        nextRequestId = if (nextRequestId >= 0xfff0) FIRST_REQUEST_ID else nextRequestId + 1
        return byteArrayOf(handle.toByte()) +
            GarminMlCobsCodec.encodeDelimited(CirqaFileAccessListRequest.gfdiFrame(requestId, smart))
    }

    private fun fail(result: Outcome): ByteArray? {
        outcome = result
        awaiting = null
        return null
    }

    private companion object {
        const val FIRST_REQUEST_ID = 40
        val BOOTSTRAP_TYPES = setOf(5024, 5050)
    }
}
