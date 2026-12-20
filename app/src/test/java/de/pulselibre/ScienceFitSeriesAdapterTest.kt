package de.pulselibre

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScienceFitSeriesAdapterTest {
    private fun observation(
        metric: String = "heart_rate",
        unit: String = "bpm",
        value: Double = 72.0,
        timeMs: Long = 1_000L,
        quality: String = "PROFILE_VALID",
        timestampOrigin: String = "DIRECT",
        withProvenance: Boolean = true,
        globalMessage: Int = 20
    ) = HistoricalObservation(
        deviceId = "band",
        metric = metric,
        measuredAt = Instant.ofEpochMilli(timeMs),
        value = value,
        unit = unit,
        sampleId = "sample-$timeMs-$metric",
        receivedAt = null,
        provenance = if (withProvenance) HistoricalObservation.Provenance(
            sourceFileSha256 = "a".repeat(64),
            recordOrdinal = 1,
            globalMessageNumber = globalMessage,
            fieldNumber = 3,
            quality = quality,
            decoderVersion = FitHistoricalObservations.DECODER_VERSION,
            timestampOrigin = timestampOrigin
        ) else null
    )

    @Test fun allDayHistoryAndActivityAreSeparateSeries() {
        val rows = listOf(
            observation(timeMs = 2_000L, value = 61.0, globalMessage = 55),  // monitoring: all-day history
            observation(timeMs = 2_100L, value = 62.0, globalMessage = 55),
            observation(timeMs = 3_000L, value = 140.0, globalMessage = 20), // record: activity
            observation(timeMs = 3_100L, value = 70.0, globalMessage = 18)   // other message: in neither card
        )
        val allDay = ScienceFitSeriesAdapter.verifiedSeries(ScienceFitSeriesAdapter.Metric.HEART_RATE, rows, 1_000L, 5_000L, BandRecordKind.MONITORING)
        val activity = ScienceFitSeriesAdapter.verifiedSeries(ScienceFitSeriesAdapter.Metric.HEART_RATE, rows, 1_000L, 5_000L, BandRecordKind.ACTIVITY)
        assertEquals(listOf(61.0, 62.0), allDay.points.map { it.value })
        assertEquals(listOf(140.0), activity.points.map { it.value })
        // Without a kind (old callers) every valid value stays in one series.
        assertEquals(4, ScienceFitSeriesAdapter.heartRate(rows, 1_000L, 5_000L).points.size)
    }

    @Test fun projectsOnlyProvenanceBackedInRangeProfileValidFitHeartRate() {
        val start = 1_000L
        val endExclusive = 5_000L
        val series = ScienceFitSeriesAdapter.heartRate(
            listOf(
                observation(timeMs = 2_000L),
                observation(timeMs = 3_000L, timestampOrigin = "RECONSTRUCTED_TS16"),
                observation(metric = "distance", unit = "m", value = 10.0, timeMs = 2_500L),
                observation(timeMs = 1_500L, withProvenance = false),
                observation(timeMs = 1_600L, quality = "OUTSIDE_DISPLAY_RANGE"),
                observation(timeMs = 1_700L, timestampOrigin = "UNKNOWN"),
                observation(timeMs = 1_800L, timestampOrigin = "RECONSTRUCTED_COMPRESSED"),
                observation(timeMs = 4_000L, value = 0.0),
                observation(timeMs = 4_100L, value = 241.0),
                observation(timeMs = start - 1),
                observation(timeMs = endExclusive)
            ),
            rangeStartMs = start,
            rangeEndExclusiveMs = endExclusive
        )

        assertEquals("heart_rate", series.metricKey)
        assertEquals("bpm", series.unit)
        assertEquals(SeriesOrigin.BAND, series.origin)
        assertEquals(SeriesTimeBasis.BAND_CLOCK, series.timeBasis)
        assertEquals(start, series.rangeStartMs)
        assertEquals(endExclusive - 1, series.rangeEndMs)
        assertEquals(null, series.nominalIntervalMs)
        assertEquals(listOf(2_000L, 3_000L), series.points.map { it.timeMs })
        assertTrue(series.points.all { it.quality == SeriesQuality.VALID })
    }

    @Test fun queryPortDtoExposesKnownSourceBasisAndUnavailableSnapshotExplicitly() {
        val fit = observation(timeMs = 1_100L)
        val unknown = observation(timeMs = 1_200L, withProvenance = false)
        val unknownFitTime = observation(timeMs = 1_300L, timestampOrigin = "UNKNOWN")
        val reconstructed = observation(timeMs = 1_400L, timestampOrigin = "RECONSTRUCTED_TS16")
        val missingTimestamp = observation(timeMs = 1_500L, quality = "MISSING_TIMESTAMP")
        val unrecognizedQuality = observation(timeMs = 1_600L, quality = "FUTURE_QUALITY")
        val outOfRange = observation(timeMs = 1_700L, quality = "OUTSIDE_DISPLAY_RANGE")
        assertEquals(HistoricalObservationSource.FIT, fit.source)
        assertEquals("a".repeat(64), fit.sourceId)
        assertEquals(HistoricalObservationQuality.PROFILE_VALID, fit.qualityKind)
        assertEquals(HistoricalObservationQuality.MISSING_TIMESTAMP, missingTimestamp.qualityKind)
        assertEquals(HistoricalObservationQuality.OUTSIDE_DISPLAY_RANGE, outOfRange.qualityKind)
        assertEquals(HistoricalObservationQuality.UNKNOWN, unknown.qualityKind)
        assertEquals(HistoricalObservationQuality.UNKNOWN, unrecognizedQuality.qualityKind)
        assertEquals(HistoricalObservationTimeBasis.FIT_DIRECT, fit.timeBasis)
        assertEquals(HistoricalObservationTimeBasis.FIT_RECONSTRUCTED, reconstructed.timeBasis)
        assertEquals(HistoricalObservationTimeBasis.UNKNOWN, unknownFitTime.timeBasis)
        assertEquals(HistoricalObservationSource.UNATTRIBUTED, unknown.source)
        assertEquals(null, unknown.sourceId)
        assertEquals(HistoricalObservationTimeBasis.UNKNOWN, unknown.timeBasis)
        assertEquals(null, HistoricalObservationPage(listOf(fit), null).snapshotVersion)
    }

    @Test fun queryPortDtoClassifiesKnownUnitsAndPreservesUnknownUnitStrings() {
        assertEquals(HistoricalObservationUnitKind.BEATS_PER_MINUTE, observation(unit = "bpm").unitKind)
        assertEquals(HistoricalObservationUnitKind.MILLISECONDS, observation(unit = "ms").unitKind)
        assertEquals(HistoricalObservationUnitKind.METERS, observation(unit = "m").unitKind)
        assertEquals(HistoricalObservationUnitKind.METERS_PER_SECOND, observation(unit = "m/s").unitKind)
        assertEquals(HistoricalObservationUnitKind.KILOCALORIES, observation(unit = "kcal").unitKind)
        assertEquals(HistoricalObservationUnitKind.PERCENT, observation(unit = "%").unitKind)
        assertEquals(HistoricalObservationUnitKind.CELSIUS, observation(unit = "°C").unitKind)
        assertEquals(HistoricalObservationUnitKind.BREATHS_PER_MINUTE, observation(unit = "breaths/min").unitKind)
        assertEquals(HistoricalObservationUnitKind.STEPS, observation(unit = "steps").unitKind)
        assertEquals(HistoricalObservationUnitKind.DEVICE_SCALE, observation(unit = "device_scale").unitKind)
        val unknownUnit = "vendor-unit-v2"
        val unknown = observation(unit = unknownUnit)
        assertEquals(HistoricalObservationUnitKind.UNKNOWN, unknown.unitKind)
        assertEquals(unknownUnit, unknown.unit)
    }

    @Test fun queryPortDtoUsesSharedFitAggregationSemanticsConservatively() {
        assertEquals(HistoricalObservationValueKind.GAUGE, observation(metric = "heart_rate").valueKind)
        assertEquals(HistoricalObservationValueKind.COUNTER,
            observation(metric = "distance", unit = "m").valueKind)
        assertEquals(HistoricalObservationValueKind.UNKNOWN,
            observation(metric = "future_metric").valueKind)
        assertEquals(HistoricalObservationValueKind.UNKNOWN,
            observation(metric = "heart_rate", withProvenance = false).valueKind)
    }

    @Test fun returnsAnEmptyBandSeriesWhenNoVerifiedFitHeartRateExists() {
        val series = ScienceFitSeriesAdapter.heartRate(emptyList(), 1_000L, 2_000L)
        assertTrue(series.points.isEmpty())
        assertEquals(SeriesOrigin.BAND, series.origin)
        assertEquals(SeriesTimeBasis.BAND_CLOCK, series.timeBasis)
    }

    @Test fun projectsOnlyTheAlreadyStoredCanonicalFitMetricsAndTheirUnits() {
        val source = listOf(
            observation(metric = "distance", unit = "m", value = 12.5, timeMs = 1_100L),
            observation(metric = "speed", unit = "m/s", value = 1.25, timeMs = 1_200L),
            observation(metric = "cadence", unit = "rpm", value = 70.0, timeMs = 1_300L),
            observation(metric = "power", unit = "W", value = 80.0, timeMs = 1_400L)
        )

        val distance = ScienceFitSeriesAdapter.verifiedSeries(
            ScienceFitSeriesAdapter.Metric.DISTANCE, source, 1_000L, 2_000L
        )
        val speed = ScienceFitSeriesAdapter.verifiedSeries(
            ScienceFitSeriesAdapter.Metric.SPEED, source, 1_000L, 2_000L
        )

        assertEquals("m", distance.unit)
        assertEquals(listOf(12.5), distance.points.map { it.value })
        assertEquals("m/s", speed.unit)
        assertEquals(listOf(1.25), speed.points.map { it.value })
    }

    @Test fun readsEveryRepositoryPageAndPassesTheCursorForward() {
        val first = observation(timeMs = 1_100L)
        val second = observation(timeMs = 1_200L)
        val cursor = HistoricalObservationQuery.Cursor(1_100L, "band", "heart_rate", first.sampleId)
        val seen = mutableListOf<HistoricalObservationQuery.Cursor?>()

        val result = ScienceFitSeriesAdapter.readAllPages { after ->
            seen += after
            if (after == null) HistoricalObservationPage(listOf(first), cursor)
            else HistoricalObservationPage(listOf(second), null)
        }

        assertEquals(listOf(null, cursor), seen)
        assertEquals(listOf(first, second), result)
    }

    @Test fun rangeReaderConsumesThePureQueryPortWithHalfOpenWindowAndCursor() {
        val first = observation(timeMs = 1_100L)
        val second = observation(timeMs = 1_200L)
        val cursor = HistoricalObservationQuery.Cursor(1_100L, "band", "heart_rate", first.sampleId)
        val seen = mutableListOf<HistoricalObservationQuery>()
        val port = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? = null

            override fun count(query: HistoricalObservationCountQuery): Long = 2L

            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
                seen += query
                return if (query.after == null) HistoricalObservationPage(listOf(first), cursor, snapshotVersion = 7L)
                else HistoricalObservationPage(listOf(second), null, snapshotVersion = 7L)
            }
        }

        val result = ScienceFitSeriesAdapter.readVerifiedPageSet(
            port, ScienceFitSeriesAdapter.Metric.HEART_RATE, 1_000L, 2_000L, pageSize = 1
        )

        assertEquals(listOf(first, second), result.observations)
        assertEquals(7L, result.snapshotVersion)
        assertEquals(2, seen.size)
        assertEquals(Instant.ofEpochMilli(1_000L), seen[0].startInclusive)
        assertEquals(Instant.ofEpochMilli(2_000L), seen[0].endExclusive)
        assertEquals("heart_rate", seen[0].metric)
        assertEquals(1, seen[0].limit)
        assertEquals(null, seen[0].after)
        assertEquals(cursor, seen[1].after)
    }

    @Test fun pagedReadRejectsChangedSnapshotAndReportsUnpinnedAdapter() {
        val first = observation(timeMs = 1_100L)
        val second = observation(timeMs = 1_200L)
        val cursor = HistoricalObservationQuery.Cursor(1_100L, "band", "heart_rate", first.sampleId)
        var call = 0
        val changingPort = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? = null
            override fun count(query: HistoricalObservationCountQuery): Long = 2L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage =
                if (call++ == 0) HistoricalObservationPage(listOf(first), cursor, snapshotVersion = 7L)
                else HistoricalObservationPage(listOf(second), null, snapshotVersion = 8L)
        }

        val failure = runCatching {
            ScienceFitSeriesAdapter.readVerifiedPageSet(
                changingPort, ScienceFitSeriesAdapter.Metric.HEART_RATE, 1_000L, 2_000L, pageSize = 1
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("Historical observation snapshot changed during paged read", failure?.message)

        val unpinnedPort = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? = null
            override fun count(query: HistoricalObservationCountQuery): Long = 1L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage =
                HistoricalObservationPage(listOf(first), null, snapshotVersion = null)
        }
        val unpinned = ScienceFitSeriesAdapter.readVerifiedPageSet(
            unpinnedPort, ScienceFitSeriesAdapter.Metric.HEART_RATE, 1_000L, 2_000L, pageSize = 1
        )
        assertEquals(listOf(first), unpinned.observations)
        assertEquals(null, unpinned.snapshotVersion)
    }
}
