package de.pulselibre

/** Time-bounded sleep-stage query bounds as used by the existing projection read. */
internal data class SleepStageReadRequest(
    val startInclusiveMs: Long,
    val endExclusiveMs: Long
)

/** One raw canonical sleep-stage projection row (measurement time, value, unit). */
internal data class SleepStagePoint(
    val measuredAtMs: Long,
    val value: Double,
    val unit: String
)

/** Pure, Android-free read contract for the sleep-stage projection. */
internal fun interface SleepStageReadPort {
    fun read(request: SleepStageReadRequest): List<SleepStagePoint>
}
