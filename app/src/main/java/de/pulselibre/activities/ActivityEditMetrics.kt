package de.pulselibre.activities

import de.pulselibre.datenaggregation.DailyCounterAggregation
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import de.pulselibre.positiontracking.PositionTrackSummary
import java.time.ZoneId

/** Raw points and derived series a dashboard/editor may use for one activity (#1419). */
data class ActivityEditSample(val timeMs: Long, val value: Double)

data class ActivityEditDataset(
    val activityKey: String,
    val originalStartMs: Long,
    val originalEndMs: Long,
    /** Original stored GPS points; never filtered or rewritten by an edit. */
    val points: List<PositionPoint>,
    /** Canonical series: heart_rate, spo2, speed, distance, altitude, cadence, power, respiration, steps. */
    val series: Map<String, List<ActivityEditSample>>,
    val originalBand: BandSession? = null,
    val originalTrack: PositionSession? = null,
)

data class ActivityEditPreview(
    val startMs: Long,
    val endMs: Long,
    val durationSeconds: Double,
    val summary: ActivityEditSummary,
    val hasGps: Boolean,
    val selectedPointCount: Int,
    val heartRateSamples: Int,
    val speedSamples: Int,
    val altitudeSamples: Int,
    val stepsSamples: Int,
    val originalCalories: Double?,
    val originalTrainingEffect: Double?,
) {
    val avgPaceSPerKm: Double?
        get() = summary.avgSpeedMps?.takeIf { it > 0.0 }?.let { 1000.0 / it }
}

data class ActivityChartRun(val samples: List<ActivityEditSample>)

data class ActivityChartMetric(
    val key: String,
    val unit: String,
    val runs: List<ActivityChartRun>,
)

data class ActivityEditRange(val key: String, val startMs: Long, val endMs: Long, val label: String? = null)

enum class SuggestionReason { LOW_SPEED_TAIL, LOW_SPEED_HEAD }

data class ActivityEditSuggestion(
    val originalStartMs: Long,
    val originalEndMs: Long,
    val proposedStartMs: Long,
    val proposedEndMs: Long,
    val reason: SuggestionReason,
)

/**
 * Pure, deterministic preview calculations from stored samples and track points only (#1419 AP3/AP6/AP7/AP10).
 * No missing values are interpolated, no original FIT session totals are prorated and no engine result is written.
 */
object ActivityEditEngine {
    const val MOVING_MPS = 0.5
    const val MAX_PLAUSIBLE_MPS = 40.0
    const val GAP_MS = 60_000L
    const val ALT_MIN = -450.0
    const val ALT_MAX = 9000.0
    const val ALT_HYSTERESIS = 4.0

    val METRIC_KEYS: List<String> = listOf(
        "heart_rate", "speed", "altitude", "cadence", "distance", "respiration", "spo2", "steps", "power", "rr_ms",
    )

    fun preview(
        dataset: ActivityEditDataset,
        startMs: Long,
        endMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ActivityEditPreview {
        require(endMs > startMs) { "Das Ende muss nach dem Start liegen" }
        val points = dataset.points.filter { it.timeMs in startMs..endMs }.sortedBy { it.timeMs }
        val duration = (endMs - startMs) / 1000.0

        val hrValues = valuesInRange(dataset, "heart_rate", startMs, endMs)
            .filter { it.value.isFinite() && it.value in 30.0..240.0 }
        val spo2Values = valuesInRange(dataset, "spo2", startMs, endMs)
            .filter { it.value.isFinite() && it.value in 1.0..100.0 }
        val respirationValues = valuesInRange(dataset, "respiration", startMs, endMs)
            .filter { it.value.isFinite() && it.value > 0.0 && it.value <= 200.0 }
        val speedValues = valuesInRange(dataset, "speed", startMs, endMs)
            .filter { it.value.isFinite() && it.value >= 0.0 && it.value <= MAX_PLAUSIBLE_MPS }
        val altitudeValues = valuesInRange(dataset, "altitude", startMs, endMs)
            .filter { it.value.isFinite() && it.value in ALT_MIN..ALT_MAX }
        val stepValues = valuesInRange(dataset, "steps", startMs, endMs)
            .filter { it.value.isFinite() && it.value >= 0.0 }

        val segments = TrackSpeeds.segments(points)
        val gpsDistance = if (segments.isEmpty()) null else segments.sumOf {
            PositionTrackSummary.haversine(it.from, it.to)
        }
        val pace = ActivityProfiles.pace(points)
        val elevation = ActivityProfiles.elevation(points)

        val maxGpsSpeed = TrackSpeeds.smoothed(points).maxOfOrNull { it.speedMps }?.takeIf { it.isFinite() && it <= MAX_PLAUSIBLE_MPS }
        val maxRawSpeed = speedValues.maxOfOrNull { it.value }
        val maxSpeed = listOfNotNull(maxGpsSpeed, maxRawSpeed).maxOrNull()

        val speedStats = speedIntervals(speedValues)
        val movingSeconds = pace?.movingS?.toDouble() ?: speedStats.movingSeconds
        val avgSpeed = pace?.averageSpeedKmh?.let { it / 3.6 } ?: speedStats.avgSpeedMps
        val sampleTimes = points.filter { p ->
            p.accuracyMeters?.let { accuracy -> accuracy <= PositionTrackSummary.MAX_DISTANCE_ACCURACY_M } == true
        }.map { it.timeMs }.ifEmpty { speedValues.map { it.timeMs } }
        val sortedSampleTimes = sampleTimes.distinct().sorted()
        val coverageMarginMs = 30_000L
        val coveredToBoundaries = sortedSampleTimes.isNotEmpty() &&
            sortedSampleTimes.first() <= startMs + coverageMarginMs && sortedSampleTimes.last() >= endMs - coverageMarginMs
        // Pause is only derivable when the selected window is continuously observed. An interior gap > GAP_MS is
        // unobserved time, not evidence of a pause; never turn it into "pauseSeconds" via duration - moving.
        val coveredInterior = sortedSampleTimes.size >= 2 &&
            sortedSampleTimes.zipWithNext().all { (a, b) -> b - a <= GAP_MS }
        val pauseSeconds = if (coveredToBoundaries && coveredInterior) {
            movingSeconds?.let { duration - it }
                ?.takeIf { it >= -0.001 && it <= duration + 0.001 }?.coerceAtLeast(0.0)
        } else null

        val steps = stepDelta(stepValues, zone)

        val rawAltStats = altitudeStats(altitudeValues)
        val ascent = elevation?.ascentM?.toDouble() ?: rawAltStats.ascent
        val descent = elevation?.descentM?.toDouble() ?: rawAltStats.descent
        val minAlt = elevation?.minM?.toDouble() ?: rawAltStats.min
        val maxAlt = elevation?.maxM?.toDouble() ?: rawAltStats.max

        val summary = ActivityEditSummary(
            distanceMeters = gpsDistance,
            movingSeconds = movingSeconds,
            pauseSeconds = pauseSeconds,
            avgSpeedMps = avgSpeed,
            maxSpeedMps = maxSpeed,
            avgHeartRate = hrValues.takeIf { it.isNotEmpty() }?.map { it.value }?.average(),
            minHeartRate = hrValues.minOfOrNull { it.value },
            maxHeartRate = hrValues.maxOfOrNull { it.value },
            ascentMeters = ascent,
            descentMeters = descent,
            minAltitudeMeters = minAlt,
            maxAltitudeMeters = maxAlt,
            steps = steps,
            avgSpo2 = spo2Values.takeIf { it.isNotEmpty() }?.map { it.value }?.average(),
            avgRespiration = respirationValues.takeIf { it.isNotEmpty() }?.map { it.value }?.average(),
        )
        return ActivityEditPreview(
            startMs = startMs,
            endMs = endMs,
            durationSeconds = duration,
            summary = summary,
            hasGps = dataset.points.isNotEmpty(),
            selectedPointCount = points.size,
            heartRateSamples = hrValues.size,
            speedSamples = speedValues.size,
            altitudeSamples = altitudeValues.size,
            stepsSamples = stepValues.size,
            originalCalories = dataset.originalBand?.calories,
            originalTrainingEffect = dataset.originalBand?.trainingEffect,
        )
    }

    fun overlaps(startMs: Long, endMs: Long, others: List<ActivityEditRange>): List<ActivityEditRange> =
        others.filter { it.endMs > it.startMs && it.startMs < endMs && it.endMs > startMs }
            .sortedBy { it.startMs }

    /**
     * Optional advisory boundary hints from existing speed/pause samples only. Never rewrites or saves anything and
     * never claims a transport type; no data or an ambiguous pattern gives an empty list.
     */
    fun suggestions(dataset: ActivityEditDataset): List<ActivityEditSuggestion> {
        val originalStart = dataset.originalStartMs
        val originalEnd = dataset.originalEndMs
        if (originalEnd <= originalStart) return emptyList()
        val speeds = (dataset.series["speed"].orEmpty() + gpsSpeeds(dataset.points))
            .filter { it.value.isFinite() && it.value >= 0.0 && it.value <= MAX_PLAUSIBLE_MPS }
            .sortedBy { it.timeMs }
            .distinctBy { it.timeMs }
            .filter { it.timeMs in originalStart..originalEnd }
        if (speeds.size < 4) return emptyList()
        val low = speeds.map { it.value < MOVING_MPS }
        if (low.all { it } || low.none { it }) return emptyList()
        val out = ArrayList<ActivityEditSuggestion>()

        val firstMoving = low.indexOfFirst { !it }
        if (firstMoving >= 2) {
            val before = speeds.subList(0, firstMoving)
            if (before.all { it.value < MOVING_MPS } && before.last().timeMs - before.first().timeMs >= GAP_MS) {
                val proposal = speeds[firstMoving].timeMs
                if (proposal > originalStart && originalEnd - proposal >= GAP_MS) {
                    out += ActivityEditSuggestion(originalStart, originalEnd, proposal, originalEnd, SuggestionReason.LOW_SPEED_HEAD)
                }
            }
        }
        val lastMoving = low.indexOfLast { !it }
        if (lastMoving in 0 until speeds.lastIndex) {
            val tail = speeds.subList(lastMoving + 1, speeds.size)
            if (tail.all { it.value < MOVING_MPS } && tail.last().timeMs - tail.first().timeMs >= GAP_MS) {
                val proposal = tail.first().timeMs
                if (proposal > originalStart && originalEnd - proposal >= GAP_MS) {
                    out += ActivityEditSuggestion(originalStart, originalEnd, originalStart, proposal, SuggestionReason.LOW_SPEED_TAIL)
                }
            }
        }
        return out.distinctBy { Triple(it.proposedStartMs, it.proposedEndMs, it.reason) }
    }

    /** Synchronized chart runs for the selected window; missing periods stay separate runs (no interpolation). */
    fun chartMetrics(dataset: ActivityEditDataset, startMs: Long, endMs: Long, visible: Set<String>): List<ActivityChartMetric> =
        METRIC_KEYS.filter { it in visible }.mapNotNull { key ->
            val samples = valuesInRange(dataset, key, startMs, endMs)
                .filter { it.value.isFinite() }
            if (samples.isEmpty()) return@mapNotNull null
            val runs = ArrayList<ActivityChartRun>()
            var current = ArrayList<ActivityEditSample>()
            var previous = Long.MIN_VALUE
            for (sample in samples) {
                if (previous != Long.MIN_VALUE && sample.timeMs - previous > GAP_MS) {
                    if (current.isNotEmpty()) runs += ActivityChartRun(current)
                    current = ArrayList()
                }
                current += sample
                previous = sample.timeMs
            }
            if (current.isNotEmpty()) runs += ActivityChartRun(current)
            ActivityChartMetric(key, metricUnit(key), runs)
        }

    fun metricUnit(key: String): String = when (key) {
        "heart_rate" -> "bpm"
        "speed" -> "m/s"
        "altitude" -> "m"
        "cadence" -> "rpm"
        "distance" -> "m"
        "respiration" -> "1/min"
        "spo2" -> "%"
        "steps" -> "steps"
        "power" -> "W"
        "rr_ms" -> "ms"
        else -> ""
    }

    internal fun valuesInRange(dataset: ActivityEditDataset, key: String, startMs: Long, endMs: Long): List<ActivityEditSample> =
        dataset.series[key].orEmpty().filter { it.timeMs in startMs..endMs }.sortedBy { it.timeMs }

    private data class SpeedStats(val movingSeconds: Double?, val avgSpeedMps: Double?)

    private fun speedIntervals(samples: List<ActivityEditSample>): SpeedStats {
        if (samples.size < 2) return SpeedStats(null, samples.singleOrNull()?.value)
        var moving = 0.0
        var movingDist = 0.0
        var totalTime = 0.0
        var totalDist = 0.0
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            val dtMs = b.timeMs - a.timeMs
            if (dtMs <= 0 || dtMs > GAP_MS) continue
            val dt = dtMs / 1000.0
            val v = (a.value + b.value) / 2.0
            totalTime += dt
            totalDist += v * dt
            if (v >= MOVING_MPS) {
                moving += dt
                movingDist += v * dt
            }
        }
        if (totalTime <= 0.0) return SpeedStats(null, samples.singleOrNull()?.value)
        return SpeedStats(
            movingSeconds = moving.takeIf { it > 0.0 },
            avgSpeedMps = if (moving > 0.0) movingDist / moving else totalDist / totalTime,
        )
    }

    /**
     * Differentiates a cumulative step counter conservatively (#1419 B9).
     *
     * Within one local day a monotone non-decreasing counter yields last - first. Across local days a reset is only
     * accepted when each day is monotone, consecutive days are observed, both sides of the local midnight are covered
     * within [GAP_MS] and the new day starts strictly below the previous day's last value (a demonstrated reset).
     * Any decrease inside a day, an unproven day boundary, a missing day or an uncovered midnight makes the result
     * unavailable (null); no reset, gap or missing steps are ever invented. Exactly 00:00:00.000 belongs to the
     * previous local day, matching [DailyCounterAggregation].
     */
    internal fun stepDelta(samples: List<ActivityEditSample>, zone: ZoneId = ZoneId.systemDefault()): Double? {
        if (samples.size < 2) return null
        val ordered = samples.sortedBy { it.timeMs }
        val days = ordered.groupBy { DailyCounterAggregation.dayOf(it.timeMs, zone) }
        val keys = days.keys.sorted()
        if (keys.size == 1) {
            val values = days.getValue(keys.single())
            for (i in 1 until values.size) if (values[i].value < values[i - 1].value) return null
            return values.last().value - values.first().value
        }
        var total = 0.0
        for (key in keys) {
            val values = days.getValue(key)
            // A single observation on a day is not enough to differentiate that day's partial counter.
            if (values.size < 2) return null
            for (i in 1 until values.size) if (values[i].value < values[i - 1].value) return null
            total += values.last().value - values.first().value
        }
        for (i in 1 until keys.size) {
            val prevKey = keys[i - 1]
            val nextKey = keys[i]
            if (nextKey != prevKey.plusDays(1)) return null
            val midnightMs = nextKey.atStartOfDay(zone).toInstant().toEpochMilli()
            val lastPrev = days.getValue(prevKey).last()
            val firstNext = days.getValue(nextKey).first()
            // The previous day's closing sample is at or before midnight; the new day starts after it.
            if (lastPrev.timeMs > midnightMs || midnightMs - lastPrev.timeMs > GAP_MS) return null
            if (firstNext.timeMs < midnightMs || firstNext.timeMs - midnightMs > GAP_MS) return null
            // Strict decrease across the boundary demonstrates a real counter reset; otherwise stay unavailable.
            if (firstNext.value >= lastPrev.value) return null
        }
        return total
    }

    private data class AltStats(val ascent: Double?, val descent: Double?, val min: Double?, val max: Double?)

    private fun altitudeStats(samples: List<ActivityEditSample>): AltStats {
        if (samples.isEmpty()) return AltStats(null, null, null, null)
        val min = samples.minOf { it.value }
        val max = samples.maxOf { it.value }
        if (samples.size < 2) return AltStats(null, null, min, max)
        var ascent = 0.0
        var descent = 0.0
        var run = ArrayList<Double>()
        var previous = Long.MIN_VALUE
        fun flush() {
            if (run.size >= 2) {
                val (up, down) = ActivityProfiles.climb(run, ALT_HYSTERESIS)
                ascent += up; descent += down
            }
        }
        for (sample in samples) {
            if (previous != Long.MIN_VALUE && sample.timeMs - previous > GAP_MS) { flush(); run = ArrayList() }
            run += sample.value
            previous = sample.timeMs
        }
        flush()
        return AltStats(ascent, descent, min, max)
    }

    private fun gpsSpeeds(points: List<PositionPoint>): List<ActivityEditSample> =
        TrackSpeeds.smoothed(points).map { ActivityEditSample((it.from.timeMs + it.to.timeMs) / 2, it.speedMps) }
}

/** Maps persisted observation/metric names onto the editor's canonical series keys. */
internal fun canonicalActivityMetric(raw: String): String? = when (raw.lowercase()) {
    "heart_rate", "bpm" -> "heart_rate"
    "spo2", "spo2_percent" -> "spo2"
    "speed", "enhanced_speed" -> "speed"
    "distance", "monitoring_distance" -> "distance"
    "altitude", "enhanced_altitude" -> "altitude"
    "cadence", "cadence_fraction", "fractional_cadence" -> "cadence"
    "power" -> "power"
    "respiration", "breaths_per_min", "enhanced_respiration_rate" -> "respiration"
    "steps" -> "steps"
    "rr_ms" -> "rr_ms"
    else -> null
}
