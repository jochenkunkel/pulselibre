package de.pulselibre

/** Half-open sleep-stage query bounds `[startInclusiveMs, endExclusiveMs)`. */
data class SleepStageReadRequest(
    val startInclusiveMs: Long,
    val endExclusiveMs: Long
)

/** Pure, Android-free read contract for the sleep-stage projection. */
fun interface SleepStageReadPort {
    fun read(request: SleepStageReadRequest): List<ProjectionPoint>
}
