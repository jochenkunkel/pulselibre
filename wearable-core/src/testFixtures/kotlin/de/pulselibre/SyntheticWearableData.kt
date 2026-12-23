package de.pulselibre

import de.pulselibre.activities.SportRecognitionSignals
import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricSource
import java.time.Instant

/**
 * One synthetic stored projection row. Tests seed both the fake providers and an isolated productive SQLite
 * adapter with the same deterministic fixture; no production database, hardware or protocol is involved.
 */
data class SyntheticSignalSample(
    val origin: MeasurementOrigin,
    val metric: String,
    val deviceId: String,
    val sampleId: String,
    val measuredAtMs: Long,
    val value: Double,
    val unit: String,
    val duplicate: Boolean = false,
    /** Optional phone reception time; kept distinct from [measuredAtMs] and never synthesized. */
    val receivedAtMs: Long? = null
) {
    fun toProjectionPoint(): ProjectionPoint = ProjectionPoint(measuredAtMs, value, unit)

    /**
     * Maps a synthetic sample into the canonical observation contract without inventing provenance:
     * only BAND rows get synthetic FIT provenance; LIVE and IMPORT rows keep provenance absent (UNATTRIBUTED).
     * Measurement time and optional phone reception time stay separate.
     */
    fun toHistoricalObservation(): HistoricalObservation = HistoricalObservation(
        deviceId = deviceId,
        metric = metric,
        measuredAt = Instant.ofEpochMilli(measuredAtMs),
        value = value,
        unit = unit,
        sampleId = sampleId,
        receivedAt = receivedAtMs?.let(Instant::ofEpochMilli),
        provenance = if (origin == MeasurementOrigin.BAND) HistoricalObservation.Provenance(
            sourceFileSha256 = if (deviceId.endsWith("-b")) "b".repeat(64) else "a".repeat(64),
            recordOrdinal = (measuredAtMs / 1_000L).toInt(),
            globalMessageNumber = 20,
            fieldNumber = 0,
            quality = "PROFILE_VALID",
            decoderVersion = "17",
            timestampOrigin = "DIRECT"
        ) else null
    )
}

/** Historical-observation form of one fixture row while keeping the display-duplicate flag explicit. */
data class SyntheticHistoricalSignalRow(
    val observation: HistoricalObservation,
    val duplicate: Boolean
)

/**
 * Deterministic synthetic wearable fixture data for AP11.7/AP07.07 tests and synthetic previews only.
 *
 * No CIRQA/Garmin/BLE/SQLite dependency, no second database and no physiological claim. The fixture contains
 * BAND/LIVE rows for heart rate, speed and cumulative steps, a deliberate HR gap, a counter reset, duplicate
 * display flags, equal-timestamp ordering, differently named same-unit metrics (resting pulse), a LIVE fallback
 * scenario, sleep stages, unknown quality/missing provenance and two FIT sources/devices.
 */
object SyntheticWearableData {
    const val START_MS = 1_800_000_000_000L
    const val DURATION_MS = 120_000L
    const val STEP_EXTENSION_MS = 60_000L
    /** Starts at the earliest step sample so the productive ±60 s query returns no negative activity seconds. */
    const val ANALYSIS_START_MS = START_MS - STEP_EXTENSION_MS - 1_000L
    const val FALLBACK_START_MS = START_MS + 300_000L
    const val FALLBACK_DURATION_MS = 60_000L
    const val SLEEP_WINDOW_MS = 120 * 60_000L

    val primarySportRequest = SportRecognitionSignalsRequest(START_MS, START_MS + DURATION_MS)
    val analysisSportRequest = SportRecognitionSignalsRequest(ANALYSIS_START_MS, ANALYSIS_START_MS + DURATION_MS)
    val fallbackSportRequest = SportRecognitionSignalsRequest(
        FALLBACK_START_MS, FALLBACK_START_MS + FALLBACK_DURATION_MS
    )

    private fun band(
        metric: String,
        offsetMs: Long,
        value: Double,
        unit: String,
        deviceId: String = "band-a",
        sampleId: String = "band-$metric-$offsetMs-$deviceId",
        duplicate: Boolean = false
    ) = SyntheticSignalSample(
        origin = MeasurementOrigin.BAND,
        metric = metric,
        deviceId = deviceId,
        sampleId = sampleId,
        measuredAtMs = START_MS + offsetMs,
        value = value,
        unit = unit,
        duplicate = duplicate
    )

    private fun live(
        metric: String,
        offsetMs: Long,
        value: Double,
        unit: String,
        deviceId: String = "phone-a",
        sampleId: String = "live-$metric-$offsetMs-$deviceId",
        duplicate: Boolean = false
    ) = SyntheticSignalSample(
        origin = MeasurementOrigin.LIVE,
        metric = metric,
        deviceId = deviceId,
        sampleId = sampleId,
        measuredAtMs = START_MS + offsetMs,
        value = value,
        unit = unit,
        duplicate = duplicate
    )

    private fun fallbackLive(metric: String, offsetMs: Long, value: Double, unit: String) =
        SyntheticSignalSample(
            origin = MeasurementOrigin.LIVE,
            metric = metric,
            deviceId = "phone-a",
            sampleId = "fallback-$metric-$offsetMs",
            measuredAtMs = FALLBACK_START_MS + offsetMs,
            value = value,
            unit = unit
        )

    private fun fallbackBand(metric: String, offsetMs: Long, value: Double, unit: String) =
        SyntheticSignalSample(
            origin = MeasurementOrigin.BAND,
            metric = metric,
            deviceId = "band-a",
            sampleId = "fallback-$metric-$offsetMs",
            measuredAtMs = FALLBACK_START_MS + offsetMs,
            value = value,
            unit = unit
        )

    private fun primarySamples(): List<SyntheticSignalSample> = listOf(
        // BAND heart rate inside [0, 120 s), with a 20 s missing gap between 40 s and 70 s.
        band("heart_rate", -10_000L, 98.0, "bpm"),
        band("heart_rate", 0L, 100.0, "bpm"),
        band("heart_rate", 10_000L, 104.0, "bpm"),
        band("heart_rate", 20_000L, 108.0, "bpm"),
        band("heart_rate", 30_000L, 112.0, "bpm"),
        band("heart_rate", 40_000L, 116.0, "bpm"),
        band("heart_rate", 70_000L, 120.0, "bpm"),
        band("heart_rate", 80_000L, 124.0, "bpm"),
        band("heart_rate", 90_000L, 127.0, "bpm", deviceId = "band-a", sampleId = "hr-90000-a"),
        band("heart_rate", 90_000L, 128.0, "bpm", deviceId = "band-b", sampleId = "hr-90000-b"),
        band("heart_rate", 100_000L, 132.0, "bpm"),
        band("heart_rate", 110_000L, 136.0, "bpm"),
        band("heart_rate", 120_000L, 140.0, "bpm"), // exact normal-window end: excluded from [0, 120 s)
        band("heart_rate", 130_000L, 142.0, "bpm"), // after normal-window end: excluded
        band("heart_rate", 80_000L, 220.0, "bpm", sampleId = "hr-80000-duplicate", duplicate = true),
        // Same stored unit (bpm), different canonical metric identities: must never leak into heart rate.
        band("resting_heart_rate", 30_000L, 55.0, "bpm"),
        band("current_day_resting_heart_rate", 30_000L, 58.0, "bpm"),
        live("resting_bpm", 30_000L, 59.0, "bpm"),
        live("bpm", 15_000L, 180.0, "bpm"), // hidden while BAND heart_rate is non-empty

        // BAND speed only; LIVE speed is not a canonical sport input.
        band("speed", -10_000L, 1.5, "m/s"),
        band("speed", 0L, 2.0, "m/s"),
        band("speed", 10_000L, 2.5, "m/s"),
        band("speed", 20_000L, 2.5, "m/s"),
        band("speed", 30_000L, 3.0, "m/s"),
        band("speed", 40_000L, 3.0, "m/s"),
        band("speed", 50_000L, 0.0, "m/s"), // reported zero is a real value
        band("speed", 60_000L, 2.5, "m/s"),
        band("speed", 70_000L, 3.0, "m/s"),
        band("speed", 80_000L, 3.0, "m/s"),
        band("speed", 90_000L, 2.5, "m/s"),
        band("speed", 100_000L, 2.0, "m/s"),
        band("speed", 110_000L, 2.0, "m/s"),
        band("speed", 120_000L, 2.0, "m/s"),
        band("speed", 130_000L, 2.0, "m/s"),
        band("speed", 60_000L, 99.0, "m/s", sampleId = "speed-60000-duplicate", duplicate = true),
        live("speed", 50_000L, 9.0, "m/s"),

        // LIVE cumulative steps; production reads [start - 60 s, end + 60 s).
        live("steps", -61_000L, 80.0, "steps"), // outside extended lower bound
        live("steps", -60_000L, 85.0, "steps"), // exactly at extended lower bound (included)
        live("steps", -10_000L, 100.0, "steps"), // before activity start (included by extension)
        live("steps", 0L, 110.0, "steps"), // exact activity start
        live("steps", 10_000L, 120.0, "steps"),
        live("steps", 20_000L, 130.0, "steps"),
        live("steps", 30_000L, 140.0, "steps"),
        live("steps", 40_000L, 150.0, "steps"),
        live("steps", 50_000L, 160.0, "steps"),
        live("steps", 60_000L, 5.0, "steps"), // reset 160 -> 5
        live("steps", 70_000L, 15.0, "steps"),
        live("steps", 80_000L, 25.0, "steps"),
        live("steps", 90_000L, 35.0, "steps"),
        live("steps", 100_000L, 45.0, "steps"),
        live("steps", 110_000L, 55.0, "steps"),
        live("steps", 120_000L, 65.0, "steps"), // exact activity end (included by extension)
        live("steps", 130_000L, 75.0, "steps"), // after activity end (included by extension)
        live("steps", 180_000L, 95.0, "steps"), // exactly at extended upper bound (excluded)
        live("steps", 180_001L, 96.0, "steps"), // outside extended window
        live("steps", 10_000L, 999.0, "steps", sampleId = "steps-10000-duplicate", duplicate = true),
        band("steps", 50_000L, 999.0, "steps") // not a LIVE step counter
    )

    private fun fallbackSamples(): List<SyntheticSignalSample> = listOf(
        // No BAND heart_rate here: LIVE bpm is the valid fallback; resting metrics share the bpm unit.
        fallbackLive("bpm", 0L, 65.0, "bpm"),
        fallbackLive("bpm", 10_000L, 66.0, "bpm"),
        fallbackLive("resting_bpm", 0L, 55.0, "bpm"),
        fallbackBand("resting_heart_rate", 5_000L, 54.0, "bpm"),
        fallbackLive("speed", 0L, 3.0, "m/s"),
        fallbackLive("steps", 0L, 10.0, "steps"),
        fallbackLive("steps", 10_000L, 15.0, "steps"),
        fallbackBand("steps", 5_000L, 999.0, "steps")
    )

    /** Single shared fixture for both fake providers and the isolated productive SQLite adapter parity test. */
    val sportSamples: List<SyntheticSignalSample> = primarySamples() + fallbackSamples()

    /** Observation-form rows for the BAND subset; the provider filters identity/source before conversion. */
    val sportHistoricalRows: List<SyntheticHistoricalSignalRow> = sportSamples
        .filter { it.origin == MeasurementOrigin.BAND }
        .map { SyntheticHistoricalSignalRow(it.toHistoricalObservation(), it.duplicate) }

    /** Sleep-stage reports (profile codes 1 awake, 2 light, 3 deep, 4 REM) covering two synthetic hours. */
    val sleepStages: List<ProjectionPoint> = listOf(
        ProjectionPoint(START_MS, 1.0, "profile_code"),
        ProjectionPoint(START_MS + 30 * 60_000L, 2.0, "profile_code"),
        ProjectionPoint(START_MS + 60 * 60_000L, 3.0, "profile_code"),
        ProjectionPoint(START_MS + 90 * 60_000L, 4.0, "profile_code"),
        ProjectionPoint(START_MS + SLEEP_WINDOW_MS, 1.0, "profile_code")
    )

    private fun metadataObservation(
        metric: String,
        offsetMs: Long,
        value: Double,
        unit: String,
        index: Int,
        sourceSha: String = "a".repeat(64),
        deviceId: String = "synthetic-device",
        quality: String = "PROFILE_VALID",
        timestampOrigin: String = "DIRECT"
    ) = HistoricalObservation(
        deviceId = deviceId,
        metric = metric,
        measuredAt = Instant.ofEpochMilli(START_MS + offsetMs),
        value = value,
        unit = unit,
        sampleId = "synthetic-$metric-$index",
        receivedAt = null,
        provenance = HistoricalObservation.Provenance(
            sourceFileSha256 = sourceSha,
            recordOrdinal = index,
            globalMessageNumber = 20,
            fieldNumber = 0,
            quality = quality,
            decoderVersion = "17",
            timestampOrigin = timestampOrigin
        )
    )

    /** Unknown quality and missing provenance must remain explicit, never be guessed into PROFILE_VALID. */
    val unknownQualityObservations: List<HistoricalObservation> = listOf(
        metadataObservation("heart_rate", 0L, 70.0, "bpm", 0, quality = "NEW_UNSEEN_QUALITY", timestampOrigin = "UNKNOWN"),
        HistoricalObservation(
            deviceId = "synthetic-device",
            metric = "heart_rate",
            measuredAt = Instant.ofEpochMilli(START_MS + 1_000L),
            value = 72.0,
            unit = "bpm",
            sampleId = "synthetic-unattributed",
            receivedAt = null,
            provenance = null
        )
    )

    /** Two independent FIT source files/devices; the canonical layer must not silently merge their provenance. */
    val multiSourceObservations: List<HistoricalObservation> = listOf(
        metadataObservation("heart_rate", 0L, 60.0, "bpm", 0, sourceSha = "a".repeat(64), deviceId = "band-a"),
        metadataObservation("heart_rate", 1_000L, 61.0, "bpm", 1, sourceSha = "b".repeat(64), deviceId = "band-b")
    )
}

private fun identityOf(origin: MeasurementOrigin, metric: String): String? = when (origin) {
    MeasurementOrigin.BAND -> MetricCatalog.identityOf(MetricSource.FIT, metric)
    MeasurementOrigin.LIVE -> MetricCatalog.identityOf(MetricSource.LIVE, metric)
    MeasurementOrigin.IMPORT -> null
}

private val sampleOrder = compareBy<SyntheticSignalSample>({ it.measuredAtMs }, { it.deviceId }, { it.sampleId })
private val observationOrder = compareBy<HistoricalObservation>(
    { it.measuredAt.toEpochMilli() }, { it.deviceId }, { it.sampleId }
)

/** Direct in-memory provider over the shared fixture with the productive query/source rules. */
class SyntheticSportSignalsReadPort(
    private val samples: List<SyntheticSignalSample> = SyntheticWearableData.sportSamples
) : SportRecognitionSignalsReadPort {
    private fun select(origin: MeasurementOrigin, identity: String, startMs: Long, endMs: Long): List<ProjectionPoint> =
        samples.asSequence()
            .filter { !it.duplicate && it.origin == origin && it.measuredAtMs in startMs until endMs }
            .filter { identityOf(origin, it.metric) == identity }
            .sortedWith(sampleOrder)
            .map { it.toProjectionPoint() }
            .toList()

    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals {
        val bandHr = select(MeasurementOrigin.BAND, MetricCatalog.HEART_RATE.key, request.startMs, request.endMs)
        val heartRate = if (bandHr.isNotEmpty()) bandHr else
            select(MeasurementOrigin.LIVE, MetricCatalog.HEART_RATE.key, request.startMs, request.endMs)
        val speed = select(MeasurementOrigin.BAND, MetricCatalog.SPEED.key, request.startMs, request.endMs)
        val steps = select(
            MeasurementOrigin.LIVE,
            MetricCatalog.STEPS.key,
            request.startMs - SyntheticWearableData.STEP_EXTENSION_MS,
            request.endMs + SyntheticWearableData.STEP_EXTENSION_MS
        )
        return SportRecognitionSignals(heartRate, speed, steps)
    }
}

/** Second provider path: selects by canonical metric identity and required origin before converting to point. */
class SyntheticHistoricalSportSignalsReadPort(
    private val historicalRows: List<SyntheticHistoricalSignalRow> = SyntheticWearableData.sportHistoricalRows,
    private val liveSamples: List<SyntheticSignalSample> = SyntheticWearableData.sportSamples.filter {
        it.origin == MeasurementOrigin.LIVE
    }
) : SportRecognitionSignalsReadPort {
    private fun band(identity: String, startMs: Long, endMs: Long): List<ProjectionPoint> =
        historicalRows.asSequence()
            .filter { !it.duplicate }
            .map { it.observation }
            .filter { it.source == HistoricalObservationSource.FIT }
            .filter { MetricCatalog.identityOf(MetricSource.FIT, it.metric) == identity }
            .filter { it.measuredAt.toEpochMilli() in startMs until endMs }
            .sortedWith(observationOrder)
            .map { ProjectionPoint(it.measuredAt.toEpochMilli(), it.value, it.unit) }
            .toList()

    private fun live(identity: String, startMs: Long, endMs: Long): List<ProjectionPoint> =
        liveSamples.asSequence()
            .filter { !it.duplicate && it.origin == MeasurementOrigin.LIVE && it.measuredAtMs in startMs until endMs }
            .filter { MetricCatalog.identityOf(MetricSource.LIVE, it.metric) == identity }
            .sortedWith(sampleOrder)
            .map { it.toProjectionPoint() }
            .toList()

    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals {
        val bandHr = band(MetricCatalog.HEART_RATE.key, request.startMs, request.endMs)
        val heartRate = if (bandHr.isNotEmpty()) bandHr else
            live(MetricCatalog.HEART_RATE.key, request.startMs, request.endMs)
        val speed = band(MetricCatalog.SPEED.key, request.startMs, request.endMs)
        val steps = live(
            MetricCatalog.STEPS.key,
            request.startMs - SyntheticWearableData.STEP_EXTENSION_MS,
            request.endMs + SyntheticWearableData.STEP_EXTENSION_MS
        )
        return SportRecognitionSignals(heartRate, speed, steps)
    }
}
