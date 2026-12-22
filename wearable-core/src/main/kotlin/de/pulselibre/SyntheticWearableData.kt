package de.pulselibre

import de.pulselibre.activities.SportRecognitionSignals
import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import java.time.Instant

/**
 * Deterministic synthetic wearable data for AP11.7/AP07.07 fixture tests and synthetic previews only.
 *
 * No CIRQA/Garmin/BLE/SQLite dependency, no second database and no physiological claim. Values are fixed
 * constants; a reset, a gap and unknown provenance are represented explicitly instead of being smoothed over.
 */
object SyntheticWearableData {
    const val START_MS = 1_800_000_000_000L
    const val DURATION_MS = 120_000L
    const val SLEEP_WINDOW_MS = 120 * 60_000L

    private fun point(offsetMs: Long, value: Double, unit: String) =
        ProjectionPoint(START_MS + offsetMs, value, unit)

    /** Heart rate with a deliberate 20 s missing-data gap between 40 s and 70 s. */
    val heartRate: List<ProjectionPoint> = listOf(
        point(0L, 100.0, "bpm"),
        point(10_000L, 104.0, "bpm"),
        point(20_000L, 108.0, "bpm"),
        point(30_000L, 112.0, "bpm"),
        point(40_000L, 116.0, "bpm"),
        point(70_000L, 120.0, "bpm"),
        point(80_000L, 124.0, "bpm"),
        point(90_000L, 128.0, "bpm"),
        point(100_000L, 132.0, "bpm"),
        point(110_000L, 136.0, "bpm")
    )

    /** Band-speed-like synthetic series; zero is a reported value, not a missing sentinel. */
    val speed: List<ProjectionPoint> = listOf(
        point(0L, 2.0, "m/s"),
        point(10_000L, 2.5, "m/s"),
        point(20_000L, 2.5, "m/s"),
        point(30_000L, 3.0, "m/s"),
        point(40_000L, 3.0, "m/s"),
        point(50_000L, 0.0, "m/s"),
        point(60_000L, 2.5, "m/s"),
        point(70_000L, 3.0, "m/s"),
        point(80_000L, 3.0, "m/s"),
        point(90_000L, 2.5, "m/s"),
        point(100_000L, 2.0, "m/s"),
        point(110_000L, 2.0, "m/s")
    )

    /** Cumulative live step counter with an explicit day/device reset at 60 s (200 -> 5). */
    val steps: List<ProjectionPoint> = listOf(
        point(0L, 100.0, "steps"),
        point(10_000L, 120.0, "steps"),
        point(20_000L, 140.0, "steps"),
        point(30_000L, 160.0, "steps"),
        point(40_000L, 180.0, "steps"),
        point(50_000L, 200.0, "steps"),
        point(60_000L, 5.0, "steps"),
        point(70_000L, 25.0, "steps"),
        point(80_000L, 45.0, "steps"),
        point(90_000L, 65.0, "steps"),
        point(100_000L, 85.0, "steps"),
        point(110_000L, 105.0, "steps")
    )

    /** Sleep-stage reports (profile codes 1 awake, 2 light, 3 deep, 4 REM) covering two synthetic hours. */
    val sleepStages: List<ProjectionPoint> = listOf(
        point(0L, 1.0, "profile_code"),
        point(30 * 60_000L, 2.0, "profile_code"),
        point(60 * 60_000L, 3.0, "profile_code"),
        point(90 * 60_000L, 4.0, "profile_code"),
        point(SLEEP_WINDOW_MS, 1.0, "profile_code")
    )

    private fun observation(
        metric: String,
        point: ProjectionPoint,
        index: Int,
        sourceSha: String = "a".repeat(64),
        deviceId: String = "synthetic-device",
        quality: String = "PROFILE_VALID",
        timestampOrigin: String = "DIRECT"
    ) = HistoricalObservation(
        deviceId = deviceId,
        metric = metric,
        measuredAt = Instant.ofEpochMilli(point.measuredAtMs),
        value = point.value,
        unit = point.unit,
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

    /** Canonical observation-form copy of the synthetic sport series for a second provider path. */
    val sportHistoricalObservations: List<HistoricalObservation> =
        heartRate.mapIndexed { i, p -> observation("heart_rate", p, i) } +
            speed.mapIndexed { i, p -> observation("speed", p, i) } +
            steps.mapIndexed { i, p -> observation("steps", p, i) }

    /** Unknown quality and missing provenance must remain explicit, never be guessed into PROFILE_VALID. */
    val unknownQualityObservations: List<HistoricalObservation> = listOf(
        observation(
            metric = "heart_rate",
            point = point(0L, 70.0, "bpm"),
            index = 0,
            quality = "NEW_UNSEEN_QUALITY",
            timestampOrigin = "UNKNOWN"
        ),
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
        observation("heart_rate", point(0L, 60.0, "bpm"), 0, sourceSha = "a".repeat(64), deviceId = "band-a"),
        observation("heart_rate", point(1_000L, 61.0, "bpm"), 1, sourceSha = "b".repeat(64), deviceId = "band-b")
    )
}

private fun List<ProjectionPoint>.inWindow(request: de.pulselibre.activities.SportRecognitionSignalsRequest): List<ProjectionPoint> =
    filter { it.measuredAtMs >= request.startMs && it.measuredAtMs < request.endMs }

/** Direct in-memory provider over [SyntheticWearableData] with normal half-open canonical windowing. */
class SyntheticSportSignalsReadPort : SportRecognitionSignalsReadPort {
    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals = SportRecognitionSignals(
        heartRate = SyntheticWearableData.heartRate.inWindow(request),
        speed = SyntheticWearableData.speed.inWindow(request),
        steps = SyntheticWearableData.steps.inWindow(request)
    )
}

/** Second provider path: derives the same canonical projection rows from [HistoricalObservation] records. */
class SyntheticHistoricalSportSignalsReadPort : SportRecognitionSignalsReadPort {
    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals {
        val points = SyntheticWearableData.sportHistoricalObservations
            .asSequence()
            .filter { it.measuredAt.toEpochMilli() in request.startMs until request.endMs }
            .map { ProjectionPoint(it.measuredAt.toEpochMilli(), it.value, it.unit) }
            .toList()
        return SportRecognitionSignals(
            heartRate = points.filter { it.unit == "bpm" },
            speed = points.filter { it.unit == "m/s" },
            steps = points.filter { it.unit == "steps" }
        )
    }
}
