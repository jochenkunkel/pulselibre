package de.pulselibre

/**
 * Canonical Android-free projection row shared by typed read contracts and their storage adapters.
 *
 * The first three fields are the existing projection columns (measurement time, value and unit). Optional
 * [origin], [qualityCode] and [originDetail] carry only stored provenance information when a read path has it;
 * consumers must treat absent provenance as unknown and never invent FIT/BAND/LIVE attribution.
 */
enum class ProjectionOrigin {
    /** Stored band history (FIT-derived) projection. */
    BAND_FIT,
    /** Generic non-FIT canonically imported observations. */
    GENERIC_IMPORT,
    /** Imported observations with no stored attribution. */
    UNATTRIBUTED_IMPORT,
    /** Live device readings. */
    LIVE,
    /** Provenance not provided or not known. */
    UNKNOWN,
}

data class ProjectionPoint(
    val measuredAtMs: Long,
    val value: Double,
    val unit: String,
    val origin: ProjectionOrigin = ProjectionOrigin.UNKNOWN,
    val qualityCode: String? = null,
    /** Stored origin detail (e.g. vendor/protocol/source kind); null when not stored. */
    val originDetail: String? = null,
)
