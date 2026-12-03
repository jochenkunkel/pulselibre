package de.pulselibre.fit

/** Reconstructs FIT timestamps from full, compressed, and 16-bit relative clocks. */
internal object FitTimestampReconstruction {
    const val FIT_EPOCH_UNIX_SECONDS = 631_065_600L
    const val MIN_ABSOLUTE_FIT_TIME = 0x1000_0000L
    const val INVALID_FIT_TIME = 0xffff_ffffL

    fun compressed(previous: Long?, delta: Int): Long? {
        val previousTimestamp = previous ?: return null
        if (delta !in 0..31) return null
        var reconstructed = (previousTimestamp and -32L) + delta
        if (reconstructed < previousTimestamp) reconstructed += 32
        return reconstructed.takeIf { it < INVALID_FIT_TIME }
    }

    fun timestamp16(previous: Long?, raw: Long): Long? {
        val previousTimestamp = previous ?: return null
        if (raw !in 0..0xffffL) return null
        return (previousTimestamp + ((raw - (previousTimestamp and 0xffffL)) and 0xffffL))
            .takeIf { it < INVALID_FIT_TIME }
    }

    fun isAbsolute(seconds: Long): Boolean = seconds in MIN_ABSOLUTE_FIT_TIME until INVALID_FIT_TIME

    fun toEpochMillis(seconds: Long): Long? =
        seconds.takeIf(::isAbsolute)?.let { (it + FIT_EPOCH_UNIX_SECONDS) * 1_000L }
}
