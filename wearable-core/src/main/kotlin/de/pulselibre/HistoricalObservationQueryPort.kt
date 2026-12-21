package de.pulselibre

import de.pulselibre.datenaggregation.AggregationMetricPolicy
import de.pulselibre.datenaggregation.MetricKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class HistoricalObservationSource { FIT, UNATTRIBUTED }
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

data class HistoricalObservationPage(
    val observations: List<HistoricalObservation>,
    val next: HistoricalObservationQuery.Cursor?,
    /** Null when the storage adapter cannot pin all pages to a durable projection snapshot. */
    val snapshotVersion: Long? = null
)

/** All pages consumed for one logical range read; null means the adapter did not pin a snapshot. */
data class HistoricalObservationReadResult(
    val observations: List<HistoricalObservation>,
    val snapshotVersion: Long?
)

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
}
