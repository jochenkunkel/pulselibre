package de.pulselibre

/** Durable projection watermark. Active generations are immutable; changes identify the FIT sources to refresh. */
internal object ProjectionSignature {
    const val STATE_KEY = "historical_signature_v2"

    data class ActiveGeneration(val id: String, val observationCount: Long)
    data class Snapshot(val legacySignature: String, val active: Map<String, ActiveGeneration>)

    fun encode(legacySignature: String, active: Map<String, ActiveGeneration>): String = buildString {
        append("v2|").append(legacySignature).append('|')
        active.toSortedMap().forEach { (source, generation) ->
            append(source).append(':').append(generation.id).append(',').append(generation.observationCount).append(';')
        }
    }

    fun decode(value: String?): Snapshot? {
        if (value == null || !value.startsWith("v2|")) return null
        val split = value.indexOf('|', 3)
        if (split < 0) return null
        val legacy = value.substring(3, split)
        if (!legacy.matches(Regex("[0-9]+"))) return null
        val active = linkedMapOf<String, ActiveGeneration>()
        val entries = value.substring(split + 1)
        if (entries.isNotEmpty()) for (entry in entries.split(';').filter(String::isNotEmpty)) {
            val pair = entry.split(':')
            if (pair.size != 2 || !pair[0].matches(Regex("[A-Za-z0-9._-]{1,128}")) ||
                active.containsKey(pair[0])) return null
            val generation = pair[1].split(',')
            if (generation.size != 2 || !generation[0].matches(Regex("[A-Za-z0-9._-]{1,128}"))) return null
            val count = generation[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            active[pair[0]] = ActiveGeneration(generation[0], count)
        }
        return Snapshot(legacy, active)
    }
}
