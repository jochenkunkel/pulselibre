package de.pulselibre

import de.pulselibre.datenaggregation.AggregationMetricPolicy
import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class HistoricalObservationSource { FIT, GENERIC, UNATTRIBUTED }
enum class HistoricalObservationTimeBasis { FIT_DIRECT, FIT_RECONSTRUCTED, UNKNOWN }
enum class HistoricalObservationQuality { PROFILE_VALID, MISSING_TIMESTAMP, OUTSIDE_DISPLAY_RANGE, UNKNOWN }
enum class HistoricalObservationUnitKind {
    BEATS_PER_MINUTE,
    MILLISECONDS,
    METERS,
    METERS_PER_SECOND,
    KILOCALORIES,
    PERCENT,
    CELSIUS,
    BREATHS_PER_MINUTE,
    STEPS,
    DEVICE_SCALE,
    UNKNOWN
}
enum class HistoricalObservationValueKind { GAUGE, COUNTER, UNKNOWN }

/**
 * Availability of one metadata field, deliberately distinct from the field's value classification:
 * - PROVEN: this observation explicitly carries a recognized value;
 * - UNKNOWN: the representation could carry it (e.g. FIT provenance is present) but the stored code/name is unrecognized;
 * - UNAVAILABLE: this contract cannot provide the field at all (e.g. no provenance row), so no value is inferred.
 */
enum class ObservationMetadataAvailability { PROVEN, UNKNOWN, UNAVAILABLE }

/** Canonical metric identity lookup for stored keys; raw keys map to one catalog identity across FIT/LIVE. */
private val metricIdentityByStoredKey: Map<String, String> = buildMap {
    for (definition in MetricCatalog.definitions) {
        for (keys in definition.sources.values) {
            for (key in keys) {
                val previous = put(key, definition.key)
                require(previous == null || previous == definition.key) { "ambiguous metric identity for $key" }
            }
        }
    }
}

/** Stable, schema-independent observation returned to dashboard and analysis consumers. */
data class HistoricalObservation(
    val deviceId: String,
    val metric: String,
    val measuredAt: Instant,
    val value: Double,
    val unit: String,
    val sampleId: String,
    val receivedAt: Instant?,
    val provenance: Provenance?,
    /** Additive generic (non-FIT) provenance; never interpreted as FIT provenance. */
    val genericProvenance: GenericObservationProvenance? = null,
) {
    val source: HistoricalObservationSource
        get() = when {
            provenance != null -> HistoricalObservationSource.FIT
            genericProvenance != null -> HistoricalObservationSource.GENERIC
            else -> HistoricalObservationSource.UNATTRIBUTED
        }
    val sourceId: String? get() = provenance?.sourceFileSha256
    /** FIT-only semantics come from the shared aggregation policy; unattributed rows remain unknown. */
    val valueKind: HistoricalObservationValueKind
        get() {
            if (source != HistoricalObservationSource.FIT) return HistoricalObservationValueKind.UNKNOWN
            return when (AggregationMetricPolicy.fitKind(metric)) {
                MetricKind.GAUGE -> HistoricalObservationValueKind.GAUGE
                MetricKind.COUNTER -> HistoricalObservationValueKind.COUNTER
                null -> HistoricalObservationValueKind.UNKNOWN
            }
        }
    /** Typed classification while retaining the original unit string for unknown/future units. */
    val unitKind: HistoricalObservationUnitKind
        get() = when (unit) {
            "bpm" -> HistoricalObservationUnitKind.BEATS_PER_MINUTE
            "ms" -> HistoricalObservationUnitKind.MILLISECONDS
            "m" -> HistoricalObservationUnitKind.METERS
            "m/s" -> HistoricalObservationUnitKind.METERS_PER_SECOND
            "kcal" -> HistoricalObservationUnitKind.KILOCALORIES
            "%" -> HistoricalObservationUnitKind.PERCENT
            "°C" -> HistoricalObservationUnitKind.CELSIUS
            "breaths/min" -> HistoricalObservationUnitKind.BREATHS_PER_MINUTE
            "steps" -> HistoricalObservationUnitKind.STEPS
            "device_scale" -> HistoricalObservationUnitKind.DEVICE_SCALE
            else -> HistoricalObservationUnitKind.UNKNOWN
        }
    private val storedQualityCode: String?
        get() = provenance?.quality ?: genericProvenance?.qualityCode
    val qualityKind: HistoricalObservationQuality
        get() = when (storedQualityCode) {
            "PROFILE_VALID" -> HistoricalObservationQuality.PROFILE_VALID
            "MISSING_TIMESTAMP" -> HistoricalObservationQuality.MISSING_TIMESTAMP
            "OUTSIDE_DISPLAY_RANGE" -> HistoricalObservationQuality.OUTSIDE_DISPLAY_RANGE
            else -> HistoricalObservationQuality.UNKNOWN
        }
    /** FIT-specific time basis; generic provenance exposes [genericProvenance]?.timeBasis separately. */
    val timeBasis: HistoricalObservationTimeBasis
        get() = when (provenance?.timestampOrigin) {
            "DIRECT" -> HistoricalObservationTimeBasis.FIT_DIRECT
            "RECONSTRUCTED_TS16", "RECONSTRUCTED_COMPRESSED" -> HistoricalObservationTimeBasis.FIT_RECONSTRUCTED
            else -> HistoricalObservationTimeBasis.UNKNOWN
        }

    /** Canonical metric identity from the central catalog; null for an unknown raw metric key. */
    val metricIdentity: String? get() = metricIdentityByStoredKey[metric]
    val metricIdentityAvailability: ObservationMetadataAvailability
        get() = when {
            metric.isBlank() -> ObservationMetadataAvailability.UNAVAILABLE
            metricIdentity != null -> ObservationMetadataAvailability.PROVEN
            else -> ObservationMetadataAvailability.UNKNOWN
        }
    val provenanceAvailability: ObservationMetadataAvailability
        get() = if (provenance == null && genericProvenance == null) ObservationMetadataAvailability.UNAVAILABLE
        else ObservationMetadataAvailability.PROVEN
    val qualityAvailability: ObservationMetadataAvailability
        get() = when {
            provenance == null && genericProvenance == null -> ObservationMetadataAvailability.UNAVAILABLE
            storedQualityCode.isNullOrBlank() -> ObservationMetadataAvailability.UNAVAILABLE
            qualityKind != HistoricalObservationQuality.UNKNOWN -> ObservationMetadataAvailability.PROVEN
            else -> ObservationMetadataAvailability.UNKNOWN
        }
    val timestampBasisAvailability: ObservationMetadataAvailability
        get() = when {
            provenance != null && timeBasis != HistoricalObservationTimeBasis.UNKNOWN ->
                ObservationMetadataAvailability.PROVEN
            provenance != null -> ObservationMetadataAvailability.UNKNOWN
            genericProvenance != null && !genericProvenance.timeBasis.isNullOrBlank() ->
                ObservationMetadataAvailability.PROVEN
            genericProvenance != null -> ObservationMetadataAvailability.UNAVAILABLE
            else -> ObservationMetadataAvailability.UNAVAILABLE
        }
    val deviceIdAvailability: ObservationMetadataAvailability
        get() = if (deviceId.isBlank()) ObservationMetadataAvailability.UNAVAILABLE else ObservationMetadataAvailability.PROVEN
    val sampleIdOrNull: String? get() = sampleId.takeIf { it.isNotBlank() }
    val sampleIdAvailability: ObservationMetadataAvailability
        get() = if (sampleIdOrNull == null) ObservationMetadataAvailability.UNAVAILABLE else ObservationMetadataAvailability.PROVEN
    val receivedAtAvailability: ObservationMetadataAvailability
        get() = if (receivedAt == null) ObservationMetadataAvailability.UNAVAILABLE else ObservationMetadataAvailability.PROVEN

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
    val after: Cursor? = null,
    val source: HistoricalObservationSource? = null,
    val metrics: Set<String>? = null
) {
    companion object {
        fun forLocalDay(
            day: LocalDate,
            zone: ZoneId,
            metric: String? = null,
            deviceId: String? = null,
            limit: Int = 1_000,
            after: Cursor? = null,
            source: HistoricalObservationSource? = null,
            metrics: Set<String>? = null
        ): HistoricalObservationQuery {
            val window = HistoricalObservationLocalDayWindow(day, zone)
            return HistoricalObservationQuery(
                startInclusive = window.startInclusive,
                endExclusive = window.endExclusive,
                metric = metric,
                deviceId = deviceId,
                limit = limit,
                after = after,
                source = source,
                metrics = metrics
            )
        }
    }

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
        require(metric == null || metrics == null) { "Use either one metric or a metric set" }
        require(metrics == null || (metrics.isNotEmpty() && metrics.all { it.isNotBlank() })) {
            "Metric set must not be empty or contain blank metrics"
        }
    }
}

/** Explicit completeness/pinning state; `null` snapshotVersion is never treated as a consistent snapshot. */
enum class HistoricalObservationSnapshotState {
    /** More rows exist after this page; `next` is the stable keyset cursor for the following page. */
    TRUNCATED,
    /** Last page, but the adapter did not pin a snapshot version across pages; concurrent writes may be visible. */
    FINAL_UNPINNED,
    /** Last page with a storage-pinned projection version; all pages of this read are mutually consistent. */
    FINAL_PINNED,
}

data class HistoricalObservationPage(
    val observations: List<HistoricalObservation>,
    val next: HistoricalObservationQuery.Cursor?,
    /** Null when the storage adapter cannot pin all pages to a durable projection snapshot. */
    val snapshotVersion: Long? = null
) {
    val isTruncated: Boolean get() = next != null
    val hasPinnedSnapshot: Boolean get() = snapshotVersion != null

    /**
     * `FINAL_UNPINNED` means "no next cursor was returned", not "the whole range is temporally consistent".
     * Callers must not upgrade an unpinned page to a consistent snapshot claim.
     */
    val snapshotState: HistoricalObservationSnapshotState
        get() = when {
            next != null -> HistoricalObservationSnapshotState.TRUNCATED
            snapshotVersion != null -> HistoricalObservationSnapshotState.FINAL_PINNED
            else -> HistoricalObservationSnapshotState.FINAL_UNPINNED
        }
}

/**
 * All pages consumed for one logical range read; null means the adapter did not pin a snapshot and the combined
 * observation list is best-effort across concurrent imports/deletions, not an isolated point-in-time snapshot.
 */
data class HistoricalObservationReadResult(
    val observations: List<HistoricalObservation>,
    val snapshotVersion: Long?
) {
    val isPinnedConsistentSnapshot: Boolean get() = snapshotVersion != null
    val snapshotState: HistoricalObservationSnapshotState
        get() = if (snapshotVersion != null) HistoricalObservationSnapshotState.FINAL_PINNED
        else HistoricalObservationSnapshotState.FINAL_UNPINNED
}

/** Explicit local-calendar-day interval. Its half-open bounds may span 23, 24, or 25 hours. */
data class HistoricalObservationLocalDayWindow(
    val day: LocalDate,
    val zone: ZoneId
) {
    val startInclusive: Instant get() = day.atStartOfDay(zone).toInstant()
    val endExclusive: Instant get() = day.plusDays(1).atStartOfDay(zone).toInstant()
}

/** Count over the same canonical half-open range and optional filters as [HistoricalObservationQuery]. */
data class HistoricalObservationCountQuery(
    val startInclusive: Instant,
    val endExclusive: Instant,
    val metric: String? = null,
    val deviceId: String? = null
) {
    companion object {
        fun forLocalDay(
            day: LocalDate,
            zone: ZoneId,
            metric: String? = null,
            deviceId: String? = null
        ): HistoricalObservationCountQuery {
            val window = HistoricalObservationLocalDayWindow(day, zone)
            return HistoricalObservationCountQuery(
                startInclusive = window.startInclusive,
                endExclusive = window.endExclusive,
                metric = metric,
                deviceId = deviceId
            )
        }
    }

    init {
        require(startInclusive.isBefore(endExclusive)) { "Observation window must be nonempty" }
        require(metric == null || metric.isNotBlank()) { "Metric must not be blank" }
        require(deviceId == null || deviceId.isNotBlank()) { "Device ID must not be blank" }
    }
}

/** Latest row for one or more metrics, optionally limited to a device, source and millisecond cutoff. */
data class LatestHistoricalObservationQuery(
    val metrics: Set<String>,
    val deviceId: String? = null,
    val beforeEpochMillisExclusive: Long? = null,
    val source: HistoricalObservationSource? = null
) {
    constructor(
        metric: String,
        deviceId: String? = null,
        beforeEpochMillisExclusive: Long? = null,
        source: HistoricalObservationSource? = null
    ) : this(setOf(metric), deviceId, beforeEpochMillisExclusive, source)

    companion object {
        fun forMetrics(
            metrics: Set<String>,
            deviceId: String? = null,
            beforeEpochMillisExclusive: Long? = null,
            source: HistoricalObservationSource? = null
        ): LatestHistoricalObservationQuery = LatestHistoricalObservationQuery(
            metrics, deviceId, beforeEpochMillisExclusive, source
        )
    }

    init {
        require(metrics.isNotEmpty() && metrics.all { it.isNotBlank() }) { "At least one nonblank metric is required" }
        require(deviceId == null || deviceId.isNotBlank()) { "Device ID must not be blank" }
    }
}

/** Pure query port; Android/SQLite implementations live in an adapter module. */
interface HistoricalObservationQueryPort {
    fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation?
    fun read(query: HistoricalObservationQuery): HistoricalObservationPage
    fun count(query: HistoricalObservationCountQuery): Long

    /**
     * Reads a compact, SQLite-aggregated display projection for a band/live series
     * from the current materialized unified projection. Batch consumers refresh
     * that derived projection once before issuing their per-series reads.
     * Implementations must not materialize the complete raw range. This is an
     * additive capability; ports that only serve canonical observation reads may
     * leave it unsupported.
     */
    fun scienceProjection(query: HistoricalObservationProjectionQuery): HistoricalObservationProjection =
        throw UnsupportedOperationException("science projection reads are not supported by this query adapter")
}

/** Query adapters that support the bounded science projection opt into this capability explicitly. */
interface HistoricalObservationProjectionQueryPort : HistoricalObservationQueryPort {
    override fun scienceProjection(query: HistoricalObservationProjectionQuery): HistoricalObservationProjection
}

enum class HistoricalProjectionOrigin { BAND, LIVE }

/** Numeric validity limits for science display; this deliberately cannot carry SQL text. */
data class HistoricalProjectionValueRange(
    val minimum: Double? = null,
    val minimumInclusive: Boolean = true,
    val maximum: Double? = null,
    val maximumInclusive: Boolean = true
) {
    init {
        require(minimum == null || minimum.isFinite())
        require(maximum == null || maximum.isFinite())
        require(minimum != null || maximum != null) { "At least one projection value bound is required" }
        require(minimum == null || maximum == null || minimum < maximum ||
            (minimum == maximum && minimumInclusive && maximumInclusive))
    }
}

/** One range-bounded, bucketed projection query. End time is inclusive to preserve the science chart contract. */
data class HistoricalObservationProjectionQuery(
    val origin: HistoricalProjectionOrigin,
    val metric: String,
    val unit: String,
    val startInclusiveMs: Long,
    val endInclusiveMs: Long,
    val bucketWidthMs: Long,
    val validValues: HistoricalProjectionValueRange,
    /** Exact device status codes stored as values; every other excluded value is invalid. */
    val statusValues: Set<Double> = emptySet(),
    val maxFlaggedRows: Int = 3_000
) {
    init {
        require(metric.isNotBlank())
        require(unit.isNotBlank())
        require(endInclusiveMs >= startInclusiveMs)
        require(bucketWidthMs > 0)
        require(statusValues.all { it.isFinite() })
        require(maxFlaggedRows in 0..3_000)
    }
}

data class HistoricalObservationProjectionBucket(
    val index: Long,
    val count: Long,
    val sum: Double,
    val minimum: Double,
    val maximum: Double
)

data class HistoricalObservationProjectionFlag(
    val measuredAtMs: Long,
    val value: Double,
    val status: Boolean
)

/** Only bounded chart buckets and bounded flagged rows cross the query boundary. */
data class HistoricalObservationProjection(
    val buckets: List<HistoricalObservationProjectionBucket>,
    val flagged: List<HistoricalObservationProjectionFlag>
)
