package de.pulselibre

/**
 * #785 (S10 29.11.2026): taken off the wrist, the band stops sending pulse and SpO₂ but keeps sending its counters about
 * once a minute. So "probably not worn" = recording connected, other readings still arrive, and the last pulse is older
 * than [NO_PULSE_MS]. Derived, shown as an assumption; the band itself reports no wear state.
 */
object WearInference {
    const val NO_PULSE_MS = 60_000L
    /** The counters arrive about once a minute; a newer reading than this still counts as "connected". */
    const val ALIVE_MS = 150_000L

    /** Seconds without pulse while the band is evidently connected, or null when nothing points to "not worn". */
    fun secondsWithoutPulse(recording: Boolean, lastPulseMs: Long?, lastAnyReadingMs: Long?, nowMs: Long): Long? {
        if (!recording || lastPulseMs == null || lastAnyReadingMs == null) return null
        if (nowMs - lastAnyReadingMs > ALIVE_MS) return null           // link quiet: a connection problem, not the wrist
        val gap = nowMs - lastPulseMs
        return if (gap > NO_PULSE_MS && lastAnyReadingMs > lastPulseMs) gap / 1000 else null
    }
}
