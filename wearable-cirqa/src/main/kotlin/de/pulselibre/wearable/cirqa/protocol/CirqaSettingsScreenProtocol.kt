package de.pulselibre.wearable.cirqa.protocol

/**
 * Pure codec for the band-driven settings screens carried in Smart extension field 42 (#1168).
 *
 * Message shapes are derived from a private, user-authorized S10 Garmin Connect capture
 * (2026-12-15, re-decoded 2026-12-17); only aggregate structure is recorded here:
 *
 *  - 42.1 phone→band  definition request  {1: screenId, 2: 0, 3: locale}
 *  - 42.2 band→phone  definition          {1: status, 2: Screen{1: id, 2, 3, 4: title, 5: Entry*}}
 *  - 42.3 phone→band  state request       {1: screenId}
 *  - 42.4 band→phone  state               {1: status, 2: Screen{1: id, 2, 3, 4: EntryState*}}
 *  - 42.5 phone→band  change request      {1: screenId, 2: entryId, 3: {1: value}}
 *  - 42.6 band→phone  change response     {1: status, 3: Screen{1: id, 2, 3, 4: EntryState (changed)}}
 *
 * Entry definition: {1: id, 2: type, 3: {1: resourceKey, 2: localized title}}. Type 3 is a
 * toggle. EntryState: {1: id, 2: disabled flag, 3: {1: value}}; the band greys out an entry
 * (for example calls/texts while Smart Notifications is off) by setting field 2 to 1.
 *
 * Nothing here opens a transport. Decoders return null for anything outside the observed shape.
 */
object CirqaSettingsScreenProtocol {
    const val SMART_FIELD = 42
    const val ENTRY_TYPE_TOGGLE = 3L
    const val STATUS_OK = 0L

    data class EntryDefinition(val entryId: Long, val type: Long, val resourceKey: String?, val title: String?)
    data class ScreenDefinition(val screenId: Long, val entries: List<EntryDefinition>)

    data class EntryState(val entryId: Long, val disabled: Boolean, val value: Long?)
    data class ScreenState(val screenId: Long, val entries: List<EntryState>) {
        fun entry(entryId: Long): EntryState? = entries.singleOrNull { it.entryId == entryId }
    }

    sealed interface Response {
        data class Definition(val status: Long, val screen: ScreenDefinition) : Response
        data class State(val status: Long, val screen: ScreenState) : Response
        data class ChangeResult(val status: Long, val screen: ScreenState?) : Response
    }

    fun definitionRequest(screenId: Long, locale: String): ByteArray {
        require(screenId >= 0)
        require(locale.isNotEmpty() && locale.length <= 16)
        return wrap(1, Pb.varint(1, screenId) + Pb.varint(2, 0) + Pb.bytes(3, locale.toByteArray(Charsets.UTF_8)))
    }

    fun stateRequest(screenId: Long): ByteArray {
        require(screenId >= 0)
        return wrap(3, Pb.varint(1, screenId))
    }

    /** Toggle change; only the boolean domain 0/1 was observed for toggle entries. */
    fun toggleChangeRequest(screenId: Long, entryId: Long, enabled: Boolean): ByteArray {
        require(screenId >= 0 && entryId >= 0)
        val value = Pb.varint(1, if (enabled) 1 else 0)
        return wrap(5, Pb.varint(1, screenId) + Pb.varint(2, entryId) + Pb.bytes(3, value))
    }

    /** Decodes one Smart message; null when it carries no recognised extension-42 response. */
    fun decode(smart: ByteArray): Response? {
        val outer = Pb.parse(smart) ?: return null
        val service = outer.singleOrNull { it.number == SMART_FIELD && it.wire == 2 }?.bytes ?: return null
        val fields = Pb.parse(service) ?: return null
        val message = fields.singleOrNull() ?: return null
        if (message.wire != 2) return null
        val body = Pb.parse(message.bytes!!) ?: return null
        val status = body.varint(1) ?: STATUS_OK
        return when (message.number) {
            2 -> body.message(2)?.let(::screenDefinition)?.let { Response.Definition(status, it) }
            4 -> body.message(2)?.let(::screenState)?.let { Response.State(status, it) }
            6 -> Response.ChangeResult(status, body.message(3)?.let(::screenState))
            else -> null
        }
    }

    private fun screenDefinition(fields: List<Pb.Field>): ScreenDefinition? {
        val id = fields.varint(1) ?: return null
        val entries = fields.filter { it.number == 5 && it.wire == 2 }.map { raw ->
            val entry = Pb.parse(raw.bytes!!) ?: return null
            val title = entry.message(3)
            EntryDefinition(
                entryId = entry.varint(1) ?: 0L,
                type = entry.varint(2) ?: return null,
                resourceKey = title?.text(1),
                title = title?.text(2),
            )
        }
        if (entries.map { it.entryId }.toSet().size != entries.size) return null
        return ScreenDefinition(id, entries)
    }

    private fun screenState(fields: List<Pb.Field>): ScreenState? {
        val id = fields.varint(1) ?: return null
        val entries = fields.filter { it.number == 4 && it.wire == 2 }.map { raw ->
            val entry = Pb.parse(raw.bytes!!) ?: return null
            EntryState(
                entryId = entry.varint(1) ?: 0L,
                disabled = (entry.varint(2) ?: 0L) != 0L,
                value = entry.message(3)?.varint(1),
            )
        }
        if (entries.map { it.entryId }.toSet().size != entries.size) return null
        return ScreenState(id, entries)
    }

    private fun wrap(kind: Int, body: ByteArray): ByteArray = Pb.bytes(SMART_FIELD, Pb.bytes(kind, body))

    private fun List<Pb.Field>.varint(number: Int): Long? =
        singleOrNull { it.number == number }?.takeIf { it.wire == 0 }?.value
    private fun List<Pb.Field>.message(number: Int): List<Pb.Field>? =
        singleOrNull { it.number == number }?.takeIf { it.wire == 2 }?.bytes?.let(Pb::parse)
    private fun List<Pb.Field>.text(number: Int): String? =
        singleOrNull { it.number == number }?.takeIf { it.wire == 2 }?.bytes?.toString(Charsets.UTF_8)

    /** Minimal strict protobuf reader/writer (varint and length-delimited only, as observed). */
    internal object Pb {
        class Field(val number: Int, val wire: Int, val value: Long? = null, val bytes: ByteArray? = null)

        fun parse(input: ByteArray): List<Field>? {
            val out = ArrayList<Field>()
            var i = 0
            while (i < input.size) {
                val (key, afterKey) = readVarint(input, i) ?: return null
                i = afterKey
                val number = (key ushr 3).toInt()
                val wire = (key and 7).toInt()
                if (number <= 0) return null
                when (wire) {
                    0 -> { val (v, next) = readVarint(input, i) ?: return null; out += Field(number, 0, value = v); i = next }
                    2 -> {
                        val (len, next) = readVarint(input, i) ?: return null
                        if (len < 0 || len > input.size - next) return null
                        out += Field(number, 2, bytes = input.copyOfRange(next, next + len.toInt()))
                        i = next + len.toInt()
                    }
                    else -> return null
                }
            }
            return out
        }

        fun varint(number: Int, value: Long): ByteArray = raw((number shl 3).toLong()) + raw(value)
        fun bytes(number: Int, value: ByteArray): ByteArray =
            raw(((number shl 3) or 2).toLong()) + raw(value.size.toLong()) + value

        private fun raw(value: Long): ByteArray {
            var rest = value
            val out = ArrayList<Byte>()
            while (rest and 0x7fL.inv() != 0L) {
                out += ((rest and 0x7f) or 0x80).toByte()
                rest = rest ushr 7
            }
            out += rest.toByte()
            return out.toByteArray()
        }

        private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
            var result = 0L
            var shift = 0
            var i = start
            while (i < bytes.size && shift < 64) {
                val b = bytes[i++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result to i
                shift += 7
            }
            return null
        }
    }
}
