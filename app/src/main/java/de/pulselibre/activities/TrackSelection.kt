package de.pulselibre.activities

/** Optional selected time window overlay for existing TrackView/MapTrackView (#1419 AP5). */
data class TrackSelection(
    val startMs: Long,
    val endMs: Long,
    val originalStartMs: Long,
    val originalEndMs: Long,
    val selectedTimeMs: Long? = null,
)
