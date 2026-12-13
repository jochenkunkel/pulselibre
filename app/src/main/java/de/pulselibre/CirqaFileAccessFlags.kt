package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessPullRequest

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * #171 (owner decision 30.11.2026): mark pulled files on the band as transferred.
 *
 * Observed in a Connect HCI capture (30.11.2026, S10): after every pull Connect sends
 * `FileAccess.set_flags_request` (Service field 15) = { item_uid (1), flag_uuid (2) } and the band answers
 * `set_flags_response` (field 16) { result (1) = 0 }, then field 17. Connect lists with
 * `ItemListRequest { exclude_all_flags (4) = flag, get_flags (5) = flag }`, so already marked files no longer appear,
 * and the band releases its short-lived daily files once they carry a flag.
 *
 * PulseLibre uses its OWN flag (a random UUID created once per installation), never Connect's: Connect's delta stays
 * untouched by this marker. A file is marked only after it is verified, imported, committed to SQLite and recorded in
 * the pull manifest with its SHA-256 (`manifestRecorded == true`); nothing is marked on any failure.
 *
 * The owner can switch it off in the settings (default on). With the switch off nothing is sent and the full list is
 * requested.
 */
object CirqaFileAccessFlags {
    private const val PREFS = "cirqa_file_flags"
    private const val KEY_UUID = "flag_uuid"
    private const val KEY_ENABLED = "release_enabled"
    private const val FIELD_SET_FLAGS_REQUEST = 15
    private const val FIELD_SET_FLAGS_RESPONSE = 16
    const val RESULT_OK = 0L

    fun enabled(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()

    /** PulseLibre's flag as protobuf UUID message { msb fixed64 (1), lsb fixed64 (2) }; stable per installation. */
    fun flag(context: Context): ByteArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uuid = existingUuid(prefs.getString(KEY_UUID, null))
            ?: UUID.randomUUID().also { prefs.edit().putString(KEY_UUID, it.toString()).apply() }
        return uuidMessage(uuid)
    }

    /** Existing marker only; delta listing must not create a new band marker before the first full list. */
    fun deltaFlag(context: Context): ByteArray? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val isEnabled = enabled(context)
        val uuid = existingUuid(prefs.getString(KEY_UUID, null))
        val hasVerifiedOriginals =
            File(context.filesDir, "verified_fit").listFiles { f -> f.name.endsWith(".fit") }?.isNotEmpty() == true
        if (!canUseDeltaList(isEnabled, uuid != null, hasVerifiedOriginals)) return null
        return uuidMessage(requireNotNull(uuid))
    }

    internal fun canUseDeltaList(enabled: Boolean, hasStoredFlag: Boolean, hasVerifiedOriginals: Boolean): Boolean =
        enabled && hasStoredFlag && hasVerifiedOriginals

    private fun existingUuid(value: String?): UUID? =
        value?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    fun uuidMessage(uuid: UUID): ByteArray = fixed64Field(1, uuid.mostSignificantBits) + fixed64Field(2, uuid.leastSignificantBits)

    /**
     * Delta listing is used only when the local originals exist: after a database reset the full list is requested,
     * so long-lived files (activities) that the band keeps despite the flag can be downloaded again.
     */
    /** Smart { file_access_service (43) = Service { set_flags_request (15) = { uid (1), flag (2) } } }. */
    fun setFlagsSmart(itemUid: ByteArray, flag: ByteArray): ByteArray =
        bytesField(43, bytesField(FIELD_SET_FLAGS_REQUEST, bytesField(1, itemUid) + bytesField(2, flag)))

    fun mlValue(handle: Int, requestId: Int, itemUid: ByteArray, flag: ByteArray): ByteArray {
        require(handle in 1..127)
        return byteArrayOf(handle.toByte()) +
            GarminMlCobsCodec.encodeDelimited(CirqaFileAccessPullRequest.gfdiFrame(requestId, setFlagsSmart(itemUid, flag)))
    }

    /** Result of a set_flags_response, or null when the message is not one (proto3: a missing result means 0). */
    fun parseSetFlagsResult(smart: ByteArray): Long? {
        val service = CirqaFileAccessItemListParser.fields(smart)?.firstOrNull { it.number == 43 && it.wire == 2 }?.bytes ?: return null
        val response = CirqaFileAccessItemListParser.fields(service)
            ?.firstOrNull { it.number == FIELD_SET_FLAGS_RESPONSE && it.wire == 2 }?.bytes ?: return null
        val f = CirqaFileAccessItemListParser.fields(response) ?: return null
        return f.firstOrNull { it.number == 1 && it.wire == 0 }?.varint ?: RESULT_OK
    }

    /** Only a file whose verified local copy is recorded is ever marked. */
    fun shouldMark(enabled: Boolean, manifestRecorded: Boolean?): Boolean = enabled && manifestRecorded == true

    private fun fixed64Field(number: Int, value: Long): ByteArray =
        varint((number.toLong() shl 3) or 1) + ByteArray(8) { i -> (value ushr (8 * i)).toByte() }

    internal fun bytesField(number: Int, bytes: ByteArray): ByteArray =
        varint((number.toLong() shl 3) or 2) + varint(bytes.size.toLong()) + bytes

    private fun varint(value: Long): ByteArray {
        var remaining = value
        val out = ArrayList<Byte>()
        do {
            val b = (remaining and 127).toInt()
            remaining = remaining ushr 7
            out.add((if (remaining == 0L) b else b or 128).toByte())
        } while (remaining != 0L)
        return out.toByteArray()
    }
}
