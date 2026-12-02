package de.pulselibre.ui.main

/** Gates header progress updates to the current logical download and its active retry attempt. */
internal class HistoryDownloadHeaderController {
    private var generation = 0
    private var headerGeneration: Int? = null
    private var headerAttempt = 0

    /** A retry belongs to its original logical download; a fresh first attempt invalidates older callbacks. */
    fun beginAttempt(attempt: Int): Int {
        require(attempt > 0)
        if (attempt == 1) generation += 1
        return generation
    }

    fun isCurrent(generation: Int): Boolean = generation == this.generation

    /** Starts displaying this attempt only if no newer logical download has taken ownership. */
    fun beginHeader(generation: Int, attempt: Int): Boolean {
        if (!isCurrent(generation) || attempt < 1) return false
        headerGeneration = generation
        headerAttempt = attempt
        return true
    }

    /** Progress from an obsolete generation or superseded retry must not update the header. */
    fun accepts(generation: Int, attempt: Int): Boolean =
        isCurrent(generation) && headerGeneration == generation && headerAttempt == attempt

    /** Clear ownership only when the matching attempt reaches its terminal progress. */
    fun finishHeader(generation: Int, attempt: Int): Boolean {
        if (!accepts(generation, attempt)) return false
        headerGeneration = null
        return true
    }

    fun resetHeader() {
        headerGeneration = null
    }
}
