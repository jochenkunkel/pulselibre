package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricDefinition
import de.pulselibre.datenaggregation.MetricQuality
import de.pulselibre.datenaggregation.MetricSource

/** Which stored series feeds one dashboard card and how its stored values are classified. */
data class ScienceSeriesSpec(
    val key: String,
    val origin: MeasurementOrigin,
    val metric: String,
    val unit: String,
    val seriesOrigin: SeriesOrigin,
    val timeBasis: SeriesTimeBasis,
    /** Typed numeric bounds for values that count as measurements; SQL remains inside the storage adapter. */
    val validValues: HistoricalProjectionValueRange,
    /** Quality given to values matching [validValues] (SpO2 stays UNVERIFIED). */
    val validQuality: SeriesQuality,
    /** Exact device status codes; excluded values not in this set remain invalid. */
    val statusValues: Set<Double> = emptySet()
)

/** Reads compact bucket aggregates and flagged samples through the historical query contract. */
object ScienceSeriesLoader {
    const val TARGET_BUCKETS = 1000L
    private const val MAX_FLAGGED = 3000

    internal data class VerifiedFitSource(val metric: ScienceFitSeriesAdapter.Metric, val kind: BandRecordKind)

    /** FIT-only activity/all-day cards read verified provenance instead of the display projection. */
    internal fun verifiedFitSource(spec: ScienceSeriesSpec): VerifiedFitSource? = when (spec.key) {
        HEART_RATE_BAND.key -> VerifiedFitSource(ScienceFitSeriesAdapter.Metric.HEART_RATE, BandRecordKind.MONITORING)
        HEART_RATE_BAND_ACTIVITY.key -> VerifiedFitSource(ScienceFitSeriesAdapter.Metric.HEART_RATE, BandRecordKind.ACTIVITY)
        DISTANCE_BAND.key -> VerifiedFitSource(ScienceFitSeriesAdapter.Metric.DISTANCE, BandRecordKind.ACTIVITY)
        SPEED_BAND.key -> VerifiedFitSource(ScienceFitSeriesAdapter.Metric.SPEED, BandRecordKind.ACTIVITY)
        else -> null
    }

    private data class ScienceSeriesSource(
        val key: String,
        val origin: MeasurementOrigin,
        val definition: MetricDefinition,
        val source: MetricSource,
        val seriesOrigin: SeriesOrigin,
        val timeBasis: SeriesTimeBasis
    )

    private fun scienceSeries(source: ScienceSeriesSource): ScienceSeriesSpec {
        val rule = requireNotNull(
            MetricCatalog.contextRule(source.definition.key, MetricCatalog.Use.SCIENCE_ANALYSIS, source.source)
        ) { "missing SCIENCE_ANALYSIS rule for ${source.definition.key}/${source.source}" }
        val range = requireNotNull(rule.range)
        val quality = when (requireNotNull(rule.quality)) {
            MetricQuality.PROFILE_VALID -> SeriesQuality.VALID
            MetricQuality.UNVERIFIED -> SeriesQuality.UNVERIFIED
        }
        return ScienceSeriesSpec(
            key = source.key,
            origin = source.origin,
            metric = source.definition.sourceKeys(source.source).single(),
            unit = requireNotNull(rule.unit),
            seriesOrigin = source.seriesOrigin,
            timeBasis = source.timeBasis,
            validValues = HistoricalProjectionValueRange(
                minimum = range.min,
                minimumInclusive = range.minInclusive,
                maximum = range.max,
                maximumInclusive = range.maxInclusive
            ),
            validQuality = quality,
            statusValues = rule.statusCodes
        )
    }

    val HEART_RATE_BAND = scienceSeries(ScienceSeriesSource(
        "hr_band", MeasurementOrigin.BAND, MetricCatalog.HEART_RATE, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    /** Band heart rate from FIT `record` messages, i.e. recorded activities; [HEART_RATE_BAND] is the all-day history. */
    val HEART_RATE_BAND_ACTIVITY = scienceSeries(ScienceSeriesSource(
        "hr_band_activity", MeasurementOrigin.BAND, MetricCatalog.HEART_RATE, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    /** FIT-only (verified via [ScienceFitSeriesAdapter]); never read from unified_measurements. */
    val DISTANCE_BAND = scienceSeries(ScienceSeriesSource(
        "distance_band", MeasurementOrigin.BAND, MetricCatalog.DISTANCE, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    val SPEED_BAND = scienceSeries(ScienceSeriesSource(
        "speed_band", MeasurementOrigin.BAND, MetricCatalog.SPEED, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    // #696: canonical FIT values (Garmin profile 21.222.0); SpO2 remains UNVERIFIED.
    val SPO2_BAND = scienceSeries(ScienceSeriesSource(
        "spo2_band", MeasurementOrigin.BAND, MetricCatalog.SPO2, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    val RESPIRATION_BAND = scienceSeries(ScienceSeriesSource(
        "resp_band", MeasurementOrigin.BAND, MetricCatalog.RESPIRATION, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    val STRESS_BAND = scienceSeries(ScienceSeriesSource(
        "stress_band", MeasurementOrigin.BAND, MetricCatalog.STRESS, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    // Device values from FIT hrv_value (371) and monitoring_hr_data (211); shown as written by the band.
    val HRV_BAND = scienceSeries(ScienceSeriesSource(
        "hrv_band", MeasurementOrigin.BAND, MetricCatalog.HRV, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    // 211/1 is the day value; 211/0 is the band's 7-day average and must not be shown as a day value.
    val RESTING_HR_BAND = scienceSeries(ScienceSeriesSource(
        "rhr_band", MeasurementOrigin.BAND, MetricCatalog.RESTING_HEART_RATE_DAY, MetricSource.FIT, SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK
    ))
    val HEART_RATE_LIVE = scienceSeries(ScienceSeriesSource(
        "hr_live", MeasurementOrigin.LIVE, MetricCatalog.HEART_RATE, MetricSource.LIVE, SeriesOrigin.LIVE, SeriesTimeBasis.PHONE_RECEPTION
    ))
    val SPO2_LIVE = scienceSeries(ScienceSeriesSource(
        "spo2_live", MeasurementOrigin.LIVE, MetricCatalog.SPO2, MetricSource.LIVE, SeriesOrigin.LIVE, SeriesTimeBasis.PHONE_RECEPTION
    ))
    val RESPIRATION_LIVE = scienceSeries(ScienceSeriesSource(
        "resp_live", MeasurementOrigin.LIVE, MetricCatalog.RESPIRATION, MetricSource.LIVE, SeriesOrigin.LIVE, SeriesTimeBasis.PHONE_RECEPTION
    ))
    val STRESS_LIVE = scienceSeries(ScienceSeriesSource(
        "stress_live", MeasurementOrigin.LIVE, MetricCatalog.STRESS, MetricSource.LIVE, SeriesOrigin.LIVE, SeriesTimeBasis.PHONE_RECEPTION
    ))

    /** Converts a bounded storage projection into analysis-ready points without reading SQLite. */
    fun load(
        repository: HistoricalObservationProjectionQueryPort,
        spec: ScienceSeriesSpec,
        startMs: Long,
        endMs: Long
    ): SeriesData = load(spec, startMs, endMs, repository::scienceProjection)

    /** Batch adapters can bind this reader to an already-open database session. */
    internal fun load(
        spec: ScienceSeriesSpec,
        startMs: Long,
        endMs: Long,
        projectionReader: (HistoricalObservationProjectionQuery) -> HistoricalObservationProjection
    ): SeriesData {
        val span = (endMs - startMs).coerceAtLeast(1L)
        val bucketMs = (span / TARGET_BUCKETS).coerceAtLeast(1_000L)
        val origin = when (spec.origin) {
            MeasurementOrigin.BAND -> HistoricalProjectionOrigin.BAND
            MeasurementOrigin.LIVE -> HistoricalProjectionOrigin.LIVE
            MeasurementOrigin.IMPORT -> error("Science projection does not support imported series")
        }
        val projection = projectionReader(HistoricalObservationProjectionQuery(
            origin = origin,
            metric = spec.metric,
            unit = spec.unit,
            startInclusiveMs = startMs,
            endInclusiveMs = endMs,
            bucketWidthMs = bucketMs,
            validValues = spec.validValues,
            statusValues = spec.statusValues,
            maxFlaggedRows = MAX_FLAGGED
        ))
        val values = projection.buckets.map { bucket ->
            SeriesPoint(
                // The query range is inclusive. A value exactly on endMs can occupy a
                // final partial bucket whose midpoint would be outside the chart range.
                timeMs = minOf(endMs, startMs + bucket.index * bucketMs + bucketMs / 2),
                value = bucket.sum / bucket.count,
                quality = spec.validQuality,
                count = bucket.count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                low = bucket.minimum,
                high = bucket.maximum
            )
        }
        val flagged = projection.flagged.map { row ->
            SeriesPoint(
                timeMs = row.measuredAtMs,
                value = null,
                quality = if (row.status) SeriesQuality.STATUS else SeriesQuality.INVALID,
                rawCode = row.value.toLong()
            )
        }
        return SeriesData(spec.metric, spec.unit, spec.seriesOrigin, spec.timeBasis, startMs, endMs, null, values + flagged)
    }
}
