package de.pulselibre.activities.recognition

import de.pulselibre.HistoricalObservation
import de.pulselibre.HistoricalObservationCountQuery
import de.pulselibre.HistoricalObservationPage
import de.pulselibre.HistoricalObservationQuery
import de.pulselibre.HistoricalObservationQueryPort
import de.pulselibre.LatestHistoricalObservationQuery
import de.pulselibre.activities.HistoricalObservationSportSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportSignalDeviceSelection
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** End-to-end generic unit normalization: 10.8 km/h and 3 m/s must yield identical speed features. */
class SportSpeedUnitNormalizationTest {
    private class RowsPort(private val rows: List<HistoricalObservation>) : HistoricalObservationQueryPort {
        override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? = null
        override fun count(query: HistoricalObservationCountQuery): Long = 0
        override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
            val rows = rows.filter { row ->
                row.metric == query.metric && (query.deviceId == null || row.deviceId == query.deviceId) &&
                    !row.measuredAt.isBefore(query.startInclusive) && row.measuredAt.isBefore(query.endExclusive)
            }.sortedWith(compareBy<HistoricalObservation> { it.measuredAt }.thenBy { it.deviceId }.thenBy { it.sampleId })
                .filter { row ->
                    val after = query.after ?: return@filter true
                    val key = HistoricalObservationQuery.Cursor(row.measuredAt.toEpochMilli(), row.deviceId, row.metric, row.sampleId)
                    compareValuesBy(key, after, { it.measuredAtEpochMillis }, { it.deviceId }, { it.metric }, { it.sampleId }) > 0
                }
            val page = rows.take(query.limit)
            val next = if (rows.size > page.size) page.lastOrNull()?.let {
                HistoricalObservationQuery.Cursor(it.measuredAt.toEpochMilli(), it.deviceId, it.metric, it.sampleId)
            } else null
            return HistoricalObservationPage(page, next)
        }
    }

    private fun snapshots(): Pair<SportRecognition.Vector, SportRecognition.Vector> {
        val times = listOf(5_000L, 15_000L, 25_000L, 35_000L, 45_000L, 55_000L)
        val rows = buildList {
            times.forEachIndexed { index, at ->
                add(HistoricalObservation("alpha", "speed", Instant.ofEpochMilli(at), 3.0, "m/s", "a-$index", null, null))
                add(HistoricalObservation("beta", "speed", Instant.ofEpochMilli(at), 10.8, "km/h", "b-$index", null, null))
                add(HistoricalObservation("alpha", "heart_rate", Instant.ofEpochMilli(at), 70.0 + index, "bpm", "ah-$index", null, null))
                add(HistoricalObservation("beta", "heart_rate", Instant.ofEpochMilli(at), 70.0 + index, "bpm", "bh-$index", null, null))
                add(HistoricalObservation("alpha", "steps", Instant.ofEpochMilli(at), 1000.0 + index * 10, "count", "as-$index", null, null))
                add(HistoricalObservation("beta", "steps", Instant.ofEpochMilli(at), 1000.0 + index * 10, "steps", "bs-$index", null, null))
            }
        }
        val port = RowsPort(rows)
        val alpha = SportSignalAnalyzer.vector(0L, 60_000L, emptyList(),
            HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Single("alpha")))
        val beta = SportSignalAnalyzer.vector(0L, 60_000L, emptyList(),
            HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Single("beta")))
        return requireNotNull(alpha) to requireNotNull(beta)
    }

    private fun snapshot(vector: SportRecognition.Vector): Map<SportRecognition.Feature, Pair<Double?, Double>> =
        SportRecognition.Feature.values().associateWith { vector.get(it) to vector.reliability(it) }

    @Test fun metersPerSecondAndKilometersPerHourProduceIdenticalSpeedFeaturesPerDevice() {
        val (alpha, beta) = snapshots()
        assertNotNull(alpha.get(SportRecognition.Feature.SPEED_MEDIAN))
        assertEquals(3.0, alpha.get(SportRecognition.Feature.SPEED_MEDIAN)!!, 1e-9)
        assertEquals(3.0, beta.get(SportRecognition.Feature.SPEED_MEDIAN)!!, 1e-9)
        assertEquals(snapshot(alpha), snapshot(beta))
    }
}
