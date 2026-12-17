package de.pulselibre.wearable.cirqa.protocol

/**
 * Offline evidence-backed protobuf shape for CIRQA notification setting transitions.
 *
 * The capture establishes observed field shape and state codes, but not a successful
 * device acknowledgement or persistence. Callers must never treat an encoded request
 * or a correlated response-family message as the device's current state.
 */
object CirqaNotificationSettingsCodec {
    data class Setting(val key: String, val label: String, val optionId: Int)

    // These IDs are interpreted only within this observed notification-setting message context.
    val observedSettings = listOf(
        Setting("high_stress", "High stress level", 1),
        Setting("vo2max_change", "VO₂max change", 2),
        Setting("fitness_age", "Fitness age", 3),
        Setting("sleep_score_ready", "Sleep Score ready", 4),
        Setting("bedtime_approaching", "Bedtime approaching", 5),
        Setting("goal_alarms", "Goal alarms", 6),
        Setting("smart_notifications", "Smart Notifications", 7),
        Setting("phone_calls", "Phone calls", 8),
        Setting("sms", "SMS", 9),
        Setting("hourly_alerts", "Hourly alerts", 11),
    )

    /** Encode extension 42 -> nested field 5 -> { field 2: option, field 3: { field 1: state } }. */
    fun encodeObservedTransition(settingKey: String, enabled: Boolean): ByteArray {
        val setting = observedSettings.singleOrNull { it.key == settingKey }
            ?: throw IllegalArgumentException("Unsupported notification setting")
        val state = if (enabled) 1 else 0
        val stateMessage = fieldVarint(1, state)
        val settingMessage = fieldVarint(2, setting.optionId) + fieldBytes(3, stateMessage)
        val extension = fieldBytes(5, settingMessage)
        return fieldBytes(42, extension)
    }

    /** Decode only the observed setting shape. Null means malformed, unknown, or ambiguous. */
    fun decodeObservedTransition(message: ByteArray): Pair<Setting, Boolean>? {
        val outer = fields(message) ?: return null
        val extension = outer.singleOrNull { it.number == 42 && it.wire == 2 }?.bytes ?: return null
        val settings = fields(extension) ?: return null
        val settingBody = settings.singleOrNull { it.number == 5 && it.wire == 2 }?.bytes ?: return null
        val settingFields = fields(settingBody) ?: return null
        val option = settingFields.singleOrNull { it.number == 2 && it.wire == 0 }?.integer?.toInt() ?: return null
        val stateBody = settingFields.singleOrNull { it.number == 3 && it.wire == 2 }?.bytes ?: return null
        val state = fields(stateBody)?.singleOrNull { it.number == 1 && it.wire == 0 }?.integer?.toInt() ?: return null
        if (state !in 0..1) return null
        val candidates = observedSettings.filter { it.optionId == option }
        val setting = candidates.singleOrNull() ?: return null
        return setting to (state == 1)
    }

    private data class Field(val number: Int, val wire: Int, val integer: Long? = null, val bytes: ByteArray? = null)

    private fun fields(input: ByteArray): List<Field>? {
        val result = mutableListOf<Field>()
        var index = 0
        while (index < input.size) {
            val key = readVarint(input, index) ?: return null
            index = key.second
            val number = (key.first ushr 3).toInt()
            val wire = (key.first and 7).toInt()
            if (number == 0) return null
            when (wire) {
                0 -> {
                    val value = readVarint(input, index) ?: return null
                    index = value.second
                    result += Field(number, wire, integer = value.first)
                }
                2 -> {
                    val length = readVarint(input, index) ?: return null
                    index = length.second
                    if (length.first < 0 || length.first > Int.MAX_VALUE || index + length.first.toInt() > input.size) return null
                    val end = index + length.first.toInt()
                    result += Field(number, wire, bytes = input.copyOfRange(index, end))
                    index = end
                }
                else -> return null
            }
        }
        return result
    }

    private fun fieldVarint(number: Int, value: Int): ByteArray = varint((number shl 3).toLong()) + varint(value.toLong())
    private fun fieldBytes(number: Int, value: ByteArray): ByteArray =
        varint(((number shl 3) or 2).toLong()) + varint(value.size.toLong()) + value

    private fun varint(value: Long): ByteArray {
        var remaining = value
        val output = ArrayList<Byte>()
        while (remaining and -128L != 0L) {
            output += ((remaining.toInt() and 0x7f) or 0x80).toByte()
            remaining = remaining ushr 7
        }
        output += remaining.toByte()
        return output.toByteArray()
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
        var value = 0L
        var shift = 0
        var i = start
        while (i < bytes.size && shift < 64) {
            val byte = bytes[i++].toInt() and 0xff
            value = value or ((byte and 0x7f).toLong() shl shift)
            if (byte and 0x80 == 0) return value to i
            shift += 7
        }
        return null
    }
}
