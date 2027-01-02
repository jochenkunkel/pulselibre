package de.pulselibre.activities

import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import java.time.LocalDateTime
import java.time.ZoneId

class ActivityEditEngineTest {
    private val originalStart = 1_700_000_000_000L
    private val originalEnd = originalStart + 600_000L

    private fun sample(time: Long, value: Double) = ActivityEditSample(time, value)

    private fun gpsPoint(offsetMs: Long, metersEast: Double, accuracy: Float = 5f, altitude: Double? = 100.0) = PositionPoint(
        timeMs = originalStart + offsetMs,
        latitude = 48.1000,
        longitude = 11.5000 + metersEast / 73_000.0,
        accuracyMeters = accuracy,
        provider = "gps",
        altitudeMeters = altitude,
    )

    private fun dataset(
        points: List<PositionPoint> = emptyList(),
        series: Map<String, List<ActivityEditSample>> = emptyMap(),
        band: BandSession? = BandSession(
            startMs = originalStart,
            durationSeconds = 600.0,
            avgHeartRate = 150.0,
            maxHeartRate = 180.0,
            calories = 320.0,
            trainingEffect = 3.4,
            sourceDeviceId = "band-A",
            sourceRecordId = "source:1",
        ),
        track: PositionSession? = PositionSession(1L, originalStart, originalEnd, null),
    ) = ActivityEditDataset("band:key", originalStart, originalEnd, points, series, band, track)

    @Test
    fun previewTrimsBothBoundariesExtendsBothAndNeverProratesOriginalTotals() {
        val points = (0..60).map { gpsPoint(it * 10_000L, it * 100.0) }
        val hr = (0..60).map { sample(originalStart + it * 10_000L, 120.0 + it % 20) }
        val speed = (0..60).map { sample(originalStart + it * 10_000L, 10.0) }
        val steps = (0..60).map { sample(originalStart + it * 10_000L, it * 10.0) }
        val data = dataset(points, mapOf("heart_rate" to hr, "speed" to speed, "steps" to steps))

        val trimmed = ActivityEditEngine.preview(data, originalStart + 60_000L, originalEnd - 120_000L)
        assertEquals(420.0, trimmed.durationSeconds, 0.0)
        assertEquals(43, trimmed.selectedPointCount)
        val trimmedDistance = trimmed.summary.distanceMeters!!
        assertTrue(trimmedDistance > 0.0 && trimmedDistance < 6000.0)
        assertNotNull(trimmed.summary.avgHeartRate)
        assertEquals(420, trimmed.summary.movingSeconds!!.toInt())
        assertEquals(0.0, trimmed.summary.pauseSeconds!!, 1.0)
        assertEquals(420.0, trimmed.summary.steps!!, 0.0)
        // Session-only proprietary values are shown as original values, never as a freshly calculated summary.
        assertEquals(320.0, trimmed.originalCalories!!, 0.0)
        assertEquals(3.4, trimmed.originalTrainingEffect!!, 0.0)

        val extended = ActivityEditEngine.preview(data, originalStart - 60_000L, originalEnd + 60_000L)
        assertEquals(720.0, extended.durationSeconds, 0.0)
        assertTrue(extended.summary.distanceMeters!! > trimmedDistance)

        val shrunk = ActivityEditEngine.preview(data, originalStart + 540_000L, originalEnd + 60_000L)
        assertEquals(120.0, shrunk.durationSeconds, 0.0)
        assertEquals(7, shrunk.selectedPointCount)
    }

    @Test
    fun gapsRemainGapsAndDistanceDoesNotBridgeUnobservedTime() {
        // 20 minutes of points, then a 30 minute gap, then 20 more minutes.
        val before = (0..120).map { gpsPoint(it * 10_000L, it * 100.0) }
        val gap = 30 * 60_000L
        val after = (0..120).map { gpsPoint(1_200_000L + gap + it * 10_000L, 12_000.0 + it * 100.0) }
        val points = before + after
        val end = originalStart + 1_200_000L + gap + 1_200_000L
        val hr = (before.map { it.timeMs } + after.map { it.timeMs }).map { sample(it, 140.0) }
        val data = ActivityEditDataset("key", originalStart, end, points, mapOf("heart_rate" to hr))

        val preview = ActivityEditEngine.preview(data, originalStart, end)
        val singleBefore = ActivityEditEngine.preview(data, originalStart, originalStart + 1_200_000L)
        val singleAfter = ActivityEditEngine.preview(data, originalStart + 1_200_000L + gap, end)
        val expected = (singleBefore.summary.distanceMeters ?: 0.0) + (singleAfter.summary.distanceMeters ?: 0.0)
        assertEquals(expected, preview.summary.distanceMeters!!, 0.1)
        val chart = ActivityEditEngine.chartMetrics(data, originalStart, end, setOf("heart_rate")).single()
        assertEquals(2, chart.runs.size)
        assertTrue(chart.runs[1].samples.first().timeMs - chart.runs[0].samples.last().timeMs > ActivityEditEngine.GAP_MS)
    }

    @Test
    fun noGpsActivityStillPreviewsFromAvailableSeries() {
        val speed = (0..12).map { sample(originalStart + it * 10_000L, if (it <= 6) 3.0 else 0.0) }
        val steps = (0..12).map { sample(originalStart + it * 10_000L, it * 5.0) }
        val hr = (0..12).map { sample(originalStart + it * 10_000L, 100.0 + it) }
        val data = dataset(
            points = emptyList(),
            series = mapOf("speed" to speed, "steps" to steps, "heart_rate" to hr),
        )

        val preview = ActivityEditEngine.preview(data, originalStart, originalEnd)
        assertFalse(preview.hasGps)
        assertNull(preview.summary.distanceMeters)
        assertNotNull(preview.summary.movingSeconds)
        assertTrue(preview.summary.movingSeconds!! in 60.0..120.0)
        // The series only covers 120 s of the 600 s window: the unobserved tail is not claimed as a pause.
        assertNull(preview.summary.pauseSeconds)
        val covered = ActivityEditEngine.preview(data, originalStart, originalStart + 120_000L)
        assertNotNull(covered.summary.pauseSeconds)
        assertTrue(covered.summary.pauseSeconds!! > 0.0)
        assertEquals(60.0, preview.summary.steps!!, 0.0)
        assertNotNull(preview.summary.avgHeartRate)
    }

    @Test
    fun observedInteriorGapIsNotTurnedIntoPauseTime() {
        val speeds = (0..6).map { sample(originalStart + it * 10_000L, 2.0) } +
            (0..60).map { sample(originalStart + 3_000_000L + it * 10_000L, 2.0) }
        val data = ActivityEditDataset("gap", originalStart, originalStart + 3_600_000L, emptyList(),
            mapOf("speed" to speeds))
        val preview = ActivityEditEngine.preview(data, originalStart, originalStart + 3_600_000L)
        assertEquals(660.0, preview.summary.movingSeconds!!, 1.0)
        assertNull("49-minute unobserved gap must not be reported as pause", preview.summary.pauseSeconds)

        // A continuous observation covering the whole window still yields a derivable pause.
        val continuous = (0..60).map { sample(originalStart + it * 10_000L, if (it < 30) 0.0 else 2.0) }
        val covered = ActivityEditEngine.preview(
            ActivityEditDataset("covered", originalStart, originalStart + 600_000L, emptyList(),
                mapOf("speed" to continuous)),
            originalStart, originalStart + 600_000L,
        )
        assertNotNull(covered.summary.pauseSeconds)
        // The single 0->2 m/s interval averages 1 m/s (moving), so 290 s remain as observed pause.
        assertEquals(290.0, covered.summary.pauseSeconds!!, 1.0)
    }

    @Test
    fun invalidWindowAndNonMonotonicStepsAreRejectedOrUnavailable() {
        val data = dataset(
            series = mapOf("steps" to listOf(
                sample(originalStart, 10.0), sample(originalStart + 60_000L, 20.0), sample(originalStart + 120_000L, 15.0),
            )),
        )
        val preview = ActivityEditEngine.preview(data, originalStart, originalEnd)
        assertNull(preview.summary.steps)
        try {
            ActivityEditEngine.preview(data, originalEnd, originalStart)
            error("invalid range must fail")
        } catch (_: IllegalArgumentException) { }
        try {
            ActivityEditWindow("band:v2:1:aaaaaaaaaaaaaaaaaaaa", originalStart, originalEnd, originalEnd, originalStart, 1L)
            error("invalid correction must fail")
        } catch (_: IllegalArgumentException) { }
        val window = ActivityEditWindow("band:v2:1:aaaaaaaaaaaaaaaaaaaa", originalStart, originalEnd, originalStart + 1000L, originalEnd - 1000L, 1L)
        assertTrue(window.edited)
        assertEquals(originalEnd - originalStart - 2000L, window.durationMs)
    }

    @Test
    fun overlapsAndOptionalSuggestionsAreDeterministicAndNeverAutomatic() {
        val speed = (0..30).map { i ->
            val value = when {
                i <= 6 -> 0.0           // 0..60 s low before movement
                i <= 18 -> 5.0          // 70..180 s moving
                else -> 0.0             // 190..300 s low tail
            }
            sample(originalStart + i * 10_000L, value)
        }
        val data = dataset(series = mapOf("speed" to speed))
        val suggestions = ActivityEditEngine.suggestions(data)
        assertTrue(suggestions.any { it.reason == SuggestionReason.LOW_SPEED_HEAD })
        assertTrue(suggestions.any { it.reason == SuggestionReason.LOW_SPEED_TAIL })
        val tail = suggestions.first { it.reason == SuggestionReason.LOW_SPEED_TAIL }
        assertEquals(originalStart + 190_000L, tail.proposedEndMs)
        val overlaps = ActivityEditEngine.overlaps(
            originalStart + 10_000L, originalStart + 200_000L,
            listOf(ActivityEditRange("other", originalStart + 100_000L, originalStart + 150_000L)),
        )
        assertEquals(listOf("other"), overlaps.map { it.key })
        assertTrue(ActivityEditEngine.overlaps(originalStart, originalStart + 1000L, listOf(ActivityEditRange("x", originalStart + 1000L, originalStart + 2000L))).isEmpty())
        assertTrue(ActivityEditEngine.suggestions(dataset()).isEmpty())
    }

    @Test
    fun correctedBandAndTrackKeepStableSourceIdentity() {
        val band = BandSession(
            startMs = originalStart, durationSeconds = 600.0, sourceDeviceId = "band-A", sourceRecordId = "source:1",
        )
        val originalKey = band.sessionKey
        val window = ActivityEditWindow(originalKey, originalStart, originalEnd, originalStart + 60_000L, originalEnd - 60_000L, 10L)
        val corrected = ActivityEditApplication.correctedBand(band, window, ActivityEditSummary(movingSeconds = 300.0, distanceMeters = 1000.0))
        assertEquals(originalKey, corrected.sessionKey)
        assertEquals(originalKey, corrected.preferenceKeys.first())
        assertEquals(originalStart + 60_000L, corrected.startMs)
        assertEquals(originalEnd - 60_000L, corrected.endMs)
        assertNull(corrected.calories)
        val entry = ActivityEntry(band = null, track = PositionSession(7L, originalStart, originalEnd, null))
        val trackKey = entry.key
        val correctedEntry = ActivityEditApplication.applyToEntry(entry, window, null)
        assertEquals(trackKey, correctedEntry.key)
        val correctedTrack = correctedEntry.track!!
        assertEquals(window.startMs, correctedTrack.startMs)
        assertEquals(window.endMs, correctedTrack.endMs)
        assertNull(correctedEntry.band)
    }
    @Test
    fun stepDeltaHandlesProvenMidnightResetAcrossDaysAndDstButRefusesUnprovenDecreases() {
        val berlin = ZoneId.of("Europe/Berlin")
        fun ms(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0) =
            LocalDateTime.of(y, mo, d, h, mi, s).atZone(zone).toInstant().toEpochMilli()

        // Monotone within one local day keeps last - first.
        val monotone = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 12, 0), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 10, 12, 1), 130.0),
            ActivityEditSample(ms(berlin, 2026, 1, 10, 12, 2), 180.0),
        )
        assertEquals(80.0, ActivityEditEngine.stepDelta(monotone, berlin)!!, 0.0)

        // Proven local-midnight reset: 23:58/23:59/00:00 closing record (belongs to previous day) then new day.
        val provenReset = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 58), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 59), 140.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0), 150.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 20), 10.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 40), 30.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 1), 60.0),
        )
        assertEquals(100.0, ActivityEditEngine.stepDelta(provenReset, berlin)!!, 0.0)

        // Three consecutive local days with proven resets sum only the observed per-day deltas.
        val threeDays = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 58), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 59), 130.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0), 140.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 30), 5.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 50), 35.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 1, 10), 60.0),
            ActivityEditSample(ms(berlin, 2026, 1, 12, 0, 0), 70.0),
            ActivityEditSample(ms(berlin, 2026, 1, 12, 0, 0, 20), 0.0),
            ActivityEditSample(ms(berlin, 2026, 1, 12, 0, 0, 40), 25.0),
            ActivityEditSample(ms(berlin, 2026, 1, 12, 0, 1), 50.0),
        )
        assertEquals(155.0, ActivityEditEngine.stepDelta(threeDays, berlin)!!, 0.0)

        // Unassignable decrease inside one local day stays unavailable.
        val sameDayDrop = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 12, 0), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 10, 12, 1), 140.0),
            ActivityEditSample(ms(berlin, 2026, 1, 10, 12, 2), 10.0),
        )
        assertNull(ActivityEditEngine.stepDelta(sameDayDrop, berlin))
        // A non-decreasing boundary does not prove a reset.
        val noResetEvidence = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 59), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0), 110.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 20), 130.0),
        )
        assertNull(ActivityEditEngine.stepDelta(noResetEvidence, berlin))

        // Uncovered midnight (last sample > 60 s before) and a single-sample day are refused.
        val uncoveredMidnight = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 58), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 58, 50), 140.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 30), 10.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 50), 30.0),
        )
        assertNull(ActivityEditEngine.stepDelta(uncoveredMidnight, berlin))
        val singleSampleDay = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 59), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0), 120.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0, 20), 10.0),
        )
        assertNull(ActivityEditEngine.stepDelta(singleSampleDay, berlin))
        val missingDay = listOf(
            ActivityEditSample(ms(berlin, 2026, 1, 10, 23, 59), 100.0),
            ActivityEditSample(ms(berlin, 2026, 1, 11, 0, 0), 120.0),
            ActivityEditSample(ms(berlin, 2026, 1, 12, 0, 0, 20), 10.0),
            ActivityEditSample(ms(berlin, 2026, 1, 12, 0, 0, 40), 30.0),
        )
        assertNull(ActivityEditEngine.stepDelta(missingDay, berlin))

        // Zone semantics matter: the same instants prove a reset in UTC but are an unassignable drop in Berlin.
        val utc = ZoneId.of("UTC")
        val aroundUtcMidnight = listOf(
            ActivityEditSample(ms(utc, 2026, 1, 10, 23, 59, 30), 100.0),
            ActivityEditSample(ms(utc, 2026, 1, 11, 0, 0), 130.0),
            ActivityEditSample(ms(utc, 2026, 1, 11, 0, 0, 20), 10.0),
            ActivityEditSample(ms(utc, 2026, 1, 11, 0, 0, 40), 30.0),
        )
        assertEquals(50.0, ActivityEditEngine.stepDelta(aroundUtcMidnight, utc)!!, 0.0)
        assertNull(ActivityEditEngine.stepDelta(aroundUtcMidnight, berlin))

        // DST midnight boundary: America/Santiago starts 2026-09-07 at 03:00Z (the day before has 23 h).
        val santiago = ZoneId.of("America/Santiago")
        val dstBoundary = listOf(
            ActivityEditSample(ms(santiago, 2026, 9, 6, 23, 59, 20), 100.0),
            ActivityEditSample(ms(santiago, 2026, 9, 6, 23, 59, 40), 130.0),
            ActivityEditSample(ms(santiago, 2026, 9, 7, 0, 0), 140.0),
            ActivityEditSample(ms(santiago, 2026, 9, 7, 0, 0, 20), 10.0),
            ActivityEditSample(ms(santiago, 2026, 9, 7, 0, 0, 40), 30.0),
        )
        assertEquals(60.0, ActivityEditEngine.stepDelta(dstBoundary, santiago)!!, 0.0)

        // preview() exposes the zoned result; the unchanged review fixture drops inside one day -> null.
        val dataset = ActivityEditDataset(
            "steps", aroundUtcMidnight.first().timeMs, aroundUtcMidnight.last().timeMs,
            emptyList(), mapOf("steps" to aroundUtcMidnight),
        )
        assertEquals(50.0, ActivityEditEngine.preview(dataset, dataset.originalStartMs, dataset.originalEndMs, utc).summary.steps!!, 0.0)
        assertNull(ActivityEditEngine.preview(dataset, dataset.originalStartMs, dataset.originalEndMs, berlin).summary.steps)
    }

}
