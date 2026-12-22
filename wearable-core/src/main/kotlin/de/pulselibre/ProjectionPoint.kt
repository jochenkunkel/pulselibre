package de.pulselibre

/**
 * Canonical Android-free projection row shared by typed read contracts and their storage adapters.
 *
 * It carries exactly the information the existing projection queries return: measurement time, value and unit.
 * Quality, sample IDs, origin and provenance are intentionally absent; callers must treat them as unavailable
 * rather than inventing values.
 */
data class ProjectionPoint(
    val measuredAtMs: Long,
    val value: Double,
    val unit: String
)
