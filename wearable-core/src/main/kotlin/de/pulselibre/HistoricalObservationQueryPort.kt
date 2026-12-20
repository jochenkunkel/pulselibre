package de.pulselibre

import java.time.Instant

enum class HistoricalObservationSource { FIT, UNATTRIBUTED }
enum class HistoricalObservationTimeBasis { FIT_DIRECT, FIT_RECONSTRUCTED, UNKNOWN }
enum class HistoricalObservationQuality { PROFILE_VALID, MISSING_TIMESTAMP, OUTSIDE_DISPLAY_RANGE, UNKNOWN }

/** Stable, schema-independent observation returned to dashboard and analysis consumers. */
data class HistoricalObservation(
    val deviceId: String,
    val metric: String,
    val measuredAt: Instant,
    val value: Double,
    val unit: String,
    val sampleId: String,
    val receivedAt: Instant?,
    val provenance: Provenance?
) {
    val source: HistoricalObservationSource
        get() = if (provenance == null) HistoricalObservationSource.UNATTRIBUTED else HistoricalObservationSource.FIT
    val sourceId: String? get() = provenance?.sourceFileSha256
    val qualityKind: HistoricalObservationQuality
        get() = when (provenance?.quality) {
            "PROFILE_VALID" -> HistoricalObservationQuality.PROFILE_VALID
            "MISSING_TIMESTAMP" -> HistoricalObservationQuality.MISSING_TIMESTAMP
            "OUTSIDE_DISPLAY_RANGE" -> HistoricalObservationQuality.OUTSIDE_DISPLAY_RANGE
            else -> HistoricalObservationQuality.UNKNOWN
        }
    val timeBasis: HistoricalObservationTimeBasis
        get() = when (provenance?.timestampOrigin) {
            "DIRECT" -> HistoricalObservationTimeBasis.FIT_DIRECT
            "RECONSTRUCTED_TS16", "RECONSTRUCTED_COMPRESSED" -> HistoricalObservationTimeBasis.FIT_RECONSTRUCTED
            else -> HistoricalObservationTimeBasis.UNKNOWN
        }

    data class Provenance(
        val sourceFileSha256: String,
        val recordOrdinal: Int,
        val globalMessageNumber: Int,
        val fieldNumber: Int,
        val quality: String,
        val decoderVersion: String,
        val timestampOrigin: String = "UNKNOWN"
    )
}

/** One nonempty half-open window; [after] is a stable lexicographic pagination key. */
data class HistoricalObservationQuery(
    val startInclusive: Instant,
    val endExclusive: Instant,
    val metric: String? = null,
    val deviceId: String? = null,
    val limit: Int = 1_000,
    val after: Cursor? = null
) {
    data class Cursor(
        val measuredAtEpochMillis: Long,
        val deviceId: String,
        val metric: String,
        val sampleId: String
    )

    init {
        require(startInclusive.isBefore(endExclusive)) { "Observation window must be nonempty" }
        require(limit in 1..5_000) { "Page size must be between 1 and 5000" }
        require(metric == null || metric.isNotBlank()) { "Metric must not be blank" }
        require(deviceId == null || deviceId.isNotBlank()) { "Device ID must not be blank" }
    }
}

data class HistoricalObservationPage(
    val observations: List<HistoricalObservation>,
    val next: HistoricalObservationQuery.Cursor?,
    /** Null when the storage adapter cannot pin all pages to a durable projection snapshot. */
    val snapshotVersion: Long? = null
)

/** Latest row for one metric, optionally limited to a device and millisecond cutoff. */
data class LatestHistoricalObservationQuery(
    val metric: String,
    val deviceId: String? = null,
    val beforeEpochMillisExclusive: Long? = null
) {
    init {
        require(metric.isNotBlank()) { "Metric must not be blank" }
        require(deviceId == null || deviceId.isNotBlank()) { "Device ID must not be blank" }
    }
}

/** Pure query port; Android/SQLite implementations live in an adapter module. */
interface HistoricalObservationQueryPort {
    fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation?
    fun read(query: HistoricalObservationQuery): HistoricalObservationPage
}
