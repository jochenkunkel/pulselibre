package de.pulselibre.activities

import de.pulselibre.HistoricalObservation
import de.pulselibre.HistoricalObservationCountQuery
import de.pulselibre.HistoricalObservationPage
import de.pulselibre.HistoricalObservationQuery
import de.pulselibre.HistoricalObservationQueryPort
import de.pulselibre.LatestHistoricalObservationQuery
import de.pulselibre.ProjectionPoint
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoricalObservationSportSignalsReadPortTest {
    private fun obs(metric: String, at: Long, value: Double, unit: String, id: String, device: String = "dev-a") =
        HistoricalObservation(
            deviceId = device, metric = metric, measuredAt = Instant.ofEpochMilli(at),
            value = value, unit = unit, sampleId = id, receivedAt = null, provenance = null,
        )

    private class PagedPort(private val rows: List<HistoricalObservation>, private val pageSize: Int) : HistoricalObservationQueryPort {
        val requests = ArrayList<HistoricalObservationQuery>()
        override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? = null
        override fun count(query: HistoricalObservationCountQuery): Long = 0
        override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
            requests += query
            val filtered = rows.filter { row ->
                row.metric == query.metric && (query.deviceId == null || row.deviceId == query.deviceId) &&
                    !row.measuredAt.isBefore(query.startInclusive) && row.measuredAt.isBefore(query.endExclusive)
            }.sortedWith(compareBy<HistoricalObservation> { it.measuredAt }.thenBy { it.deviceId }.thenBy { it.metric }.thenBy { it.sampleId })
            val after = query.after
            val all = if (after == null) filtered else filtered.filter {
                val time = it.measuredAt.toEpochMilli()
                time > after.measuredAtEpochMillis ||
                    (time == after.measuredAtEpochMillis && it.deviceId > after.deviceId) ||
                    (time == after.measuredAtEpochMillis && it.deviceId == after.deviceId && it.metric > after.metric) ||
                    (time == after.measuredAtEpochMillis && it.deviceId == after.deviceId && it.metric == after.metric && it.sampleId > after.sampleId)
            }
            val page = all.take(minOf(query.limit, pageSize))
            val next = if (all.size > page.size) page.lastOrNull()?.let {
                HistoricalObservationQuery.Cursor(it.measuredAt.toEpochMilli(), it.deviceId, it.metric, it.sampleId)
            } else null
            return HistoricalObservationPage(page, next)
        }
    }

    @Test fun readsAllPagesAndAppliesTheSameSixtySecondStepExtensionWithoutInventingSignals() {
        val rows = listOf(
            obs("heart_rate", 40_000, 70.0, "bpm", "hr-1"),
            obs("heart_rate", 50_000, 72.0, "bpm", "hr-2"),
            obs("speed", 45_000, 2.5, "m/s", "sp-1"),
            obs("steps", 39_999, 10.0, "count", "st-before"),
            obs("steps", 40_000, 20.0, "count", "st-first"),
            obs("steps", 100_000, 30.0, "count", "st-last"),
            obs("steps", 100_001, 99.0, "count", "st-after"),
            obs("sleep_level", 45_000, 2.0, "profile_code", "sleep-1"),
        )
        val port = PagedPort(rows, pageSize = 1)
        val signals = HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Single("dev-a")).read(SportRecognitionSignalsRequest(40_000, 100_000))
        assertEquals(listOf(ProjectionPoint(40_000, 70.0, "bpm"), ProjectionPoint(50_000, 72.0, "bpm")), signals.heartRate)
        assertEquals(listOf(ProjectionPoint(45_000, 2.5, "m/s")), signals.speed)
        assertEquals(listOf(
            ProjectionPoint(39_999, 10.0, "count"),
            ProjectionPoint(40_000, 20.0, "count"),
            ProjectionPoint(100_000, 30.0, "count"),
            ProjectionPoint(100_001, 99.0, "count"),
        ), signals.steps)
        assertTrue("steps query extends by 60s while HR/Speed do not",
            port.requests.filter { it.metric == "steps" }.all {
                it.startInclusive == Instant.ofEpochMilli(-20_000) && it.endExclusive == Instant.ofEpochMilli(160_000)
            })
        assertTrue("heart rate query keeps the request window and does not filter by FIT provenance",
            port.requests.filter { it.metric == "heart_rate" }.all {
                it.startInclusive == Instant.ofEpochMilli(40_000) && it.endExclusive == Instant.ofEpochMilli(100_000) && it.source == null
            })
        assertEquals(0, port.requests.count { it.metric == "sleep_level" })
        assertTrue(port.requests.any { it.after != null })
        assertTrue("every signal query must pin the selected device", port.requests.all { it.deviceId == "dev-a" })
        val device = HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Single("dev-a")).read(SportRecognitionSignalsRequest(40_000, 100_000))
        assertEquals(signals, device)
        val missingDevice = HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Single("dev-b")).read(SportRecognitionSignalsRequest(40_000, 100_000))
        assertEquals(SportRecognitionSignals(emptyList(), emptyList(), emptyList()), missingDevice)
    }
}
