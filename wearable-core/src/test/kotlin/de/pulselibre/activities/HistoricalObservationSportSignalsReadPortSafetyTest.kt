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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HistoricalObservationSportSignalsReadPortSafetyTest {
    private fun obs(
        metric: String,
        at: Long,
        value: Double,
        unit: String,
        id: String,
        device: String,
    ) = HistoricalObservation(
        deviceId = device, metric = metric, measuredAt = Instant.ofEpochMilli(at),
        value = value, unit = unit, sampleId = id, receivedAt = null, provenance = null,
    )

    private class MatrixPort(
        val rows: List<HistoricalObservation>,
        private val pageSize: Int = 10,
        private val overrideNext: ((HistoricalObservationQuery, HistoricalObservationPage) -> HistoricalObservationPage)? = null,
    ) : HistoricalObservationQueryPort {
        val queries = ArrayList<HistoricalObservationQuery>()
        override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? = null
        override fun count(query: HistoricalObservationCountQuery): Long = 0
        override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
            queries += query
            val device = query.deviceId
            val filtered = rows.filter { row ->
                row.metric == query.metric && (device == null || row.deviceId == device) &&
                    !row.measuredAt.isBefore(query.startInclusive) && row.measuredAt.isBefore(query.endExclusive)
            }.filter {
                val after = query.after ?: return@filter true
                val time = it.measuredAt.toEpochMilli()
                time > after.measuredAtEpochMillis ||
                    (time == after.measuredAtEpochMillis && it.deviceId > after.deviceId) ||
                    (time == after.measuredAtEpochMillis && it.deviceId == after.deviceId && it.metric > after.metric) ||
                    (time == after.measuredAtEpochMillis && it.deviceId == after.deviceId && it.metric == after.metric && it.sampleId > after.sampleId)
            }.sortedWith(compareBy<HistoricalObservation> { it.measuredAt }.thenBy { it.deviceId }.thenBy { it.metric }.thenBy { it.sampleId })
            val page = filtered.take(pageSize)
            val normal = HistoricalObservationPage(page, if (filtered.size > page.size) {
                HistoricalObservationQuery.Cursor(page.last().measuredAt.toEpochMilli(), page.last().deviceId, page.last().metric, page.last().sampleId)
            } else null)
            return overrideNext?.invoke(query, normal) ?: normal
        }
    }

    private val rows = listOf(
        obs("heart_rate", 10_000, 70.0, "bpm", "a-hr-1", "alpha"),
        obs("heart_rate", 10_000, 90.0, "bpm", "b-hr-1", "beta"),
        obs("heart_rate", 20_000, 71.0, "bpm", "a-hr-2", "alpha"),
        obs("speed", 10_000, 2.5, "m/s", "a-sp-1", "alpha"),
        obs("speed", 10_000, 4.0, "m/s", "b-sp-1", "beta"),
        obs("steps", 10_000, 100.0, "count", "a-st-1", "alpha"),
        obs("steps", 10_000, 900.0, "count", "b-st-1", "beta"),
        obs("steps", 20_000, 10.0, "count", "a-st-reset", "alpha"),
        obs("steps", 20_000, 1000.0, "count", "b-st-2", "beta"),
    )

    @Test fun sameTimestampDevicesNeverMixThroughSingleOrPerDeviceSelection() {
        val port = MatrixPort(rows, pageSize = 1)
        val request = SportRecognitionSignalsRequest(10_000, 25_000)
        val alpha = HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Single("alpha"))
            .read(request)
        assertEquals(listOf(ProjectionPoint(10_000, 70.0, "bpm"), ProjectionPoint(20_000, 71.0, "bpm")), alpha.heartRate)
        assertEquals(listOf(ProjectionPoint(10_000, 2.5, "m/s")), alpha.speed)
        assertEquals(listOf(ProjectionPoint(10_000, 100.0, "count"), ProjectionPoint(20_000, 10.0, "count")), alpha.steps)
        val alphaOnlyQueries = MatrixPort(rows, pageSize = 1)
        HistoricalObservationSportSignalsReadPort(alphaOnlyQueries, SportSignalDeviceSelection.Single("alpha"))
            .read(request)
        assertTrue(alphaOnlyQueries.queries.all { it.deviceId == "alpha" })
        assertFalse(alphaOnlyQueries.queries.any { it.metric == "sleep_level" })

        val both = HistoricalObservationSportSignalsReadPort(
            MatrixPort(rows, pageSize = 1), SportSignalDeviceSelection.Selected(setOf("alpha", "beta"))
        )
        try {
            both.read(request)
            fail("multi-device ProjectionPoint merge must be rejected")
        } catch (_: SportSignalSelectionException) { /* expected */ }
        val perDevice = both.readByDevice(request)
        assertEquals(setOf("alpha", "beta"), perDevice.signalsByDevice.keys)
        assertEquals(alpha, perDevice.signalsByDevice.getValue("alpha"))
        assertEquals(
            listOf(ProjectionPoint(10_000, 90.0, "bpm"), ProjectionPoint(10_000, 4.0, "m/s"), ProjectionPoint(10_000, 900.0, "count"), ProjectionPoint(20_000, 1000.0, "count")),
            perDevice.signalsByDevice.getValue("beta").heartRate + perDevice.signalsByDevice.getValue("beta").speed + perDevice.signalsByDevice.getValue("beta").steps,
        )
        assertTrue(perDevice.unavailableDeviceIds.isEmpty())
    }

    @Test fun missingBlankOrUnavailableSelectionHasExplicitHandling() {
        val port = MatrixPort(rows)
        try {
            HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Missing)
                .read(SportRecognitionSignalsRequest(0, 100_000))
            fail("missing selection must not query all devices")
        } catch (_: SportSignalSelectionException) { /* expected */ }
        try {
            SportSignalDeviceSelection.Selected(emptySet())
            fail("empty Selected must fail at construction")
        } catch (_: IllegalArgumentException) { /* expected */ }
        try {
            SportSignalDeviceSelection.Selected(setOf("alpha", " "))
            fail("blank selected device must fail")
        } catch (_: IllegalArgumentException) { /* expected */ }
        try {
            SportSignalDeviceSelection.Single(" ")
            fail("blank device must fail")
        } catch (_: IllegalArgumentException) { /* expected */ }
        val unavailable = HistoricalObservationSportSignalsReadPort(
            MatrixPort(rows), SportSignalDeviceSelection.Selected(setOf("alpha", "missing"))
        ).readByDevice(SportRecognitionSignalsRequest(10_000, 25_000))
        assertEquals(setOf("missing"), unavailable.unavailableDeviceIds)
        assertEquals(SportRecognitionSignals(emptyList(), emptyList(), emptyList()), unavailable.signalsByDevice.getValue("missing"))
        assertEquals(2, unavailable.signalsByDevice.getValue("alpha").heartRate.size)
    }

    @Test fun nonAdvancingRepeatedOrDecreasingCursorFailsInsteadOfLooping() {
        // First page produces cursor X; every following page returns the same cursor X.
        val cyclic = MatrixPort(rows, pageSize = 1) { query, normal ->
            normal.copy(next = query.after ?: HistoricalObservationQuery.Cursor(10_000, "alpha", "heart_rate", "a-hr-1"))
        }
        val port = HistoricalObservationSportSignalsReadPort(cyclic, SportSignalDeviceSelection.Single("alpha"))
        try {
            port.read(SportRecognitionSignalsRequest(10_000, 25_000))
            fail("non-advancing cursor must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("did not advance"))
        }
        // Second cursor is smaller than the prior cursor.
        val reversePort = HistoricalObservationSportSignalsReadPort(
            object : HistoricalObservationQueryPort {
                var calls = 0
                override fun latest(query: LatestHistoricalObservationQuery) = null
                override fun count(query: HistoricalObservationCountQuery) = 0L
                override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
                    calls++
                    val metric = query.metric ?: "steps"
                    return HistoricalObservationPage(
                        listOf(HistoricalObservation("alpha", metric, Instant.ofEpochMilli(20_000), 1.0,
                            if (metric == "steps") "count" else "bpm", "s$calls", null, null)),
                        HistoricalObservationQuery.Cursor(if (calls == 1) 20_000 else 10_000, "alpha", metric, "s$calls"),
                    )
                }
            }, SportSignalDeviceSelection.Single("alpha")
        )
        try {
            reversePort.read(SportRecognitionSignalsRequest(0, 100_000))
            fail("decreasing cursor must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("did not advance"))
        }
    }

    @Test fun pageRowAndOversizedPageBudgetsFailLoudly() {
        val endless = object : HistoricalObservationQueryPort {
            var calls = 0
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
                calls++
                return HistoricalObservationPage(
                    listOf(HistoricalObservation("alpha", query.metric ?: "steps", Instant.ofEpochMilli(1_000L + calls), 1.0, "count", "s$calls", null, null)),
                    HistoricalObservationQuery.Cursor(1_000L + calls, "alpha", query.metric ?: "steps", "s$calls"),
                )
            }
        }
        val pageBounded = HistoricalObservationSportSignalsReadPort(
            endless, SportSignalDeviceSelection.Single("alpha"), pageLimit = 1, maxPagesPerMetric = 3
        )
        try {
            pageBounded.read(SportRecognitionSignalsRequest(0, 100_000))
            fail("endless pages must hit maxPagesPerMetric")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("maxPagesPerMetric"))
        }
        val rowBounded = HistoricalObservationSportSignalsReadPort(
            endless, SportSignalDeviceSelection.Single("alpha"), pageLimit = 1, maxRowsPerMetric = 2
        )
        try {
            rowBounded.read(SportRecognitionSignalsRequest(0, 100_000))
            fail("rows must hit maxRowsPerMetric")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("maxRowsPerMetric"))
        }
        val oversized = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery) = HistoricalObservationPage(
                listOf(
                    HistoricalObservation("alpha", "steps", Instant.ofEpochMilli(1_000), 1.0, "count", "a", null, null),
                    HistoricalObservation("alpha", "steps", Instant.ofEpochMilli(2_000), 2.0, "count", "b", null, null),
                ), null
            )
        }
        try {
            HistoricalObservationSportSignalsReadPort(oversized, SportSignalDeviceSelection.Single("alpha"), pageLimit = 1)
                .read(SportRecognitionSignalsRequest(0, 100_000))
            fail("oversized page must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("over pageLimit"))
        }
    }

    @Test fun wrongDeviceRowFromMisbehavingPortIsRejected() {
        val wrong = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery) = HistoricalObservationPage(
                if (query.metric == "heart_rate") listOf(
                    HistoricalObservation("beta", "heart_rate", Instant.ofEpochMilli(10_000), 80.0, "bpm", "x", null, null)
                ) else emptyList(), null
            )
        }
        try {
            HistoricalObservationSportSignalsReadPort(wrong, SportSignalDeviceSelection.Single("alpha"))
                .read(SportRecognitionSignalsRequest(0, 100_000))
            fail("cross-device row leakage must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("outside the requested metric/device scope"))
        }
    }
}
