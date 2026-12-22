package de.pulselibre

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

    val HEART_RATE_BAND = ScienceSeriesSpec("hr_band", MeasurementOrigin.BAND, "heart_rate", "bpm", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(1.0, maximum = 240.0), SeriesQuality.VALID)
    /** Band heart rate from FIT `record` messages, i.e. recorded activities; [HEART_RATE_BAND] is the all-day history. */
    val HEART_RATE_BAND_ACTIVITY = ScienceSeriesSpec("hr_band_activity", MeasurementOrigin.BAND, "heart_rate", "bpm", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(1.0, maximum = 240.0), SeriesQuality.VALID)
    /** FIT-only (verified via [ScienceFitSeriesAdapter]); never read from unified_measurements. */
    val DISTANCE_BAND = ScienceSeriesSpec("distance_band", MeasurementOrigin.BAND, "distance", "m", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(0.0), SeriesQuality.VALID)
    val SPEED_BAND = ScienceSeriesSpec("speed_band", MeasurementOrigin.BAND, "speed", "m/s", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(0.0), SeriesQuality.VALID)
    // #696: canonical FIT values (Garmin profile 21.222.0); SpO2 remains UNVERIFIED.
    val SPO2_BAND = ScienceSeriesSpec("spo2_band", MeasurementOrigin.BAND, "spo2", "percent", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(1.0, maximum = 100.0), SeriesQuality.UNVERIFIED)
    val RESPIRATION_BAND = ScienceSeriesSpec("resp_band", MeasurementOrigin.BAND, "respiration", "breaths/min", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(0.0, minimumInclusive = false, maximum = 100.0), SeriesQuality.VALID)
    val STRESS_BAND = ScienceSeriesSpec("stress_band", MeasurementOrigin.BAND, "stress", "device_scale", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(1.0, maximum = 100.0), SeriesQuality.VALID)
    // Device values from FIT hrv_value (371) and monitoring_hr_data (211); shown as written by the band.
    val HRV_BAND = ScienceSeriesSpec("hrv_band", MeasurementOrigin.BAND, "hrv", "ms", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(0.0, minimumInclusive = false, maximum = 300.0), SeriesQuality.UNVERIFIED)
    // 211/1 is the day value; 211/0 is the band's 7-day average and must not be shown as a day value.
    val RESTING_HR_BAND = ScienceSeriesSpec("rhr_band", MeasurementOrigin.BAND, "current_day_resting_heart_rate", "bpm", SeriesOrigin.BAND,
        SeriesTimeBasis.BAND_CLOCK, HistoricalProjectionValueRange(1.0, maximum = 240.0), SeriesQuality.VALID)
    val HEART_RATE_LIVE = ScienceSeriesSpec("hr_live", MeasurementOrigin.LIVE, "bpm", "bpm", SeriesOrigin.LIVE,
        SeriesTimeBasis.PHONE_RECEPTION, HistoricalProjectionValueRange(1.0, maximum = 240.0), SeriesQuality.VALID)
    val SPO2_LIVE = ScienceSeriesSpec("spo2_live", MeasurementOrigin.LIVE, "spo2_percent", "%", SeriesOrigin.LIVE,
        SeriesTimeBasis.PHONE_RECEPTION, HistoricalProjectionValueRange(1.0, maximum = 100.0), SeriesQuality.UNVERIFIED)
    val RESPIRATION_LIVE = ScienceSeriesSpec("resp_live", MeasurementOrigin.LIVE, "breaths_per_min", "breaths/min", SeriesOrigin.LIVE,
        SeriesTimeBasis.PHONE_RECEPTION, HistoricalProjectionValueRange(1.0, maximum = 100.0), SeriesQuality.VALID,
        statusValues = setOf(-100.0, -200.0, -300.0))
    val STRESS_LIVE = ScienceSeriesSpec("stress_live", MeasurementOrigin.LIVE, "stress", "device_scale", SeriesOrigin.LIVE,
        SeriesTimeBasis.PHONE_RECEPTION, HistoricalProjectionValueRange(0.0, maximum = 100.0), SeriesQuality.VALID)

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
