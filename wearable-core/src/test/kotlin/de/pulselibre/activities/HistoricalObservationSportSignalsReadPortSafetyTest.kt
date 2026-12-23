package de.pulselibre.activities

import de.pulselibre.HistoricalObservation
import de.pulselibre.HistoricalObservationCountQuery
import de.pulselibre.HistoricalObservationPage
import de.pulselibre.HistoricalObservationQuery
import de.pulselibre.HistoricalObservationQueryPort
import de.pulselibre.LatestHistoricalObservationQuery
import de.pulselibre.MeasurementAnalysisRejection
import de.pulselibre.MeasurementQualityEvidence
import de.pulselibre.MeasurementRejectionDiagnostic
import de.pulselibre.ProjectionPoint
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        quality: String? = null,
    ) = HistoricalObservation(
        deviceId = device, metric = metric, measuredAt = Instant.ofEpochMilli(at),
        value = value, unit = unit, sampleId = id, receivedAt = null,
        provenance = quality?.let {
            HistoricalObservation.Provenance(
                sourceFileSha256 = "a".repeat(64), recordOrdinal = 1, globalMessageNumber = 20,
                fieldNumber = 3, quality = it, decoderVersion = "decoder-1", timestampOrigin = "DIRECT"
            )
        },
    )

    private class MatrixPort(
        val rows: List<HistoricalObservation>,
        private val pageSize: Int = 10,
        private val overridePage: ((HistoricalObservationQuery, HistoricalObservationPage) -> HistoricalObservationPage)? = null,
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
            }.sortedWith(compareBy<HistoricalObservation> { it.measuredAt }.thenBy { it.deviceId }.thenBy { it.metric }.thenBy { it.sampleId })
            val after = query.after
            val eligible = if (after == null) filtered else filtered.filter { row ->
                val key = HistoricalObservationQuery.Cursor(row.measuredAt.toEpochMilli(), row.deviceId, row.metric, row.sampleId)
                compare(key, after) > 0
            }
            val page = eligible.take(pageSize)
            val normal = HistoricalObservationPage(
                page,
                if (eligible.size > page.size) HistoricalObservationQuery.Cursor(
                    page.last().measuredAt.toEpochMilli(), page.last().deviceId, page.last().metric, page.last().sampleId
                ) else null
            )
            return overridePage?.invoke(query, normal) ?: normal
        }
        private fun compare(a: HistoricalObservationQuery.Cursor, b: HistoricalObservationQuery.Cursor): Int =
            compareValuesBy(a, b, { it.measuredAtEpochMillis }, { it.deviceId }, { it.metric }, { it.sampleId })
    }

    private val rows = listOf(
        obs("heart_rate", 10_000, 70.0, "bpm", "a-hr-1", "alpha"),
        obs("heart_rate", 10_000, 90.0, "bpm", "b-hr-1", "beta"),
        obs("heart_rate", 20_000, 71.0, "bpm", "a-hr-2", "alpha"),
        obs("speed", 10_000, 2.5, "m/s", "a-sp-1", "alpha"),
        obs("speed", 10_000, 4.0, "m/s", "b-sp-1", "beta"),
        obs("steps", 10_000, 100.0, "count", "a-st-1", "alpha"),
        obs("steps", 10_000, 900.0, "count", "b-st-1", "beta"),
        obs("steps", 20_000, 10.0, "steps", "a-st-reset", "alpha"),
        obs("steps", 20_000, 1000.0, "steps", "b-st-2", "beta"),
    )

    @Test fun sameTimestampDevicesNeverMixThroughSingleOrPerDeviceSelection() {
        val port = MatrixPort(rows, pageSize = 1)
        val request = SportRecognitionSignalsRequest(10_000, 25_000)
        val alpha = HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Single("alpha")).read(request)
        assertEquals(listOf(ProjectionPoint(10_000, 70.0, "bpm"), ProjectionPoint(20_000, 71.0, "bpm")), alpha.heartRate)
        assertEquals(listOf(ProjectionPoint(10_000, 2.5, "m/s")), alpha.speed)
        assertEquals(listOf(ProjectionPoint(10_000, 100.0, "steps"), ProjectionPoint(20_000, 10.0, "steps")), alpha.steps)
        assertTrue(port.queries.all { it.deviceId == "alpha" })
        assertFalse(port.queries.any { it.metric == "sleep_level" })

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
            listOf(ProjectionPoint(10_000, 90.0, "bpm"), ProjectionPoint(10_000, 4.0, "m/s"), ProjectionPoint(10_000, 900.0, "steps"), ProjectionPoint(20_000, 1000.0, "steps")),
            perDevice.signalsByDevice.getValue("beta").heartRate + perDevice.signalsByDevice.getValue("beta").speed + perDevice.signalsByDevice.getValue("beta").steps,
        )
        assertTrue(perDevice.unavailableDeviceIds.isEmpty())
        assertTrue(perDevice.rejectedByDevice.isEmpty())
    }

    @Test fun missingBlankUnavailableAndEmptyWindowHaveExplicitHandling() {
        val port = MatrixPort(rows)
        try {
            HistoricalObservationSportSignalsReadPort(port, SportSignalDeviceSelection.Missing)
                .read(SportRecognitionSignalsRequest(0, 100_000))
            fail("missing selection must not query all devices")
        } catch (_: SportSignalSelectionException) { /* expected */ }
        try { SportSignalDeviceSelection.Selected(emptySet()); fail("empty Selected must fail") } catch (_: IllegalArgumentException) { }
        try { SportSignalDeviceSelection.Selected(setOf("alpha", " ")); fail("blank selected device must fail") } catch (_: IllegalArgumentException) { }
        try { SportSignalDeviceSelection.Single(" "); fail("blank device must fail") } catch (_: IllegalArgumentException) { }
        val unavailable = HistoricalObservationSportSignalsReadPort(
            MatrixPort(rows), SportSignalDeviceSelection.Selected(setOf("alpha", "missing"))
        ).readByDevice(SportRecognitionSignalsRequest(10_000, 25_000))
        assertEquals(setOf("missing"), unavailable.unavailableDeviceIds)
        assertEquals(SportRecognitionSignals(emptyList(), emptyList(), emptyList()), unavailable.signalsByDevice.getValue("missing"))

        val emptyPort = MatrixPort(rows)
        val empty = HistoricalObservationSportSignalsReadPort(emptyPort, SportSignalDeviceSelection.Single("alpha"))
            .readByDevice(SportRecognitionSignalsRequest(20_000, 20_000))
        assertEquals(SportRecognitionSignals(emptyList(), emptyList(), emptyList()), empty.signalsByDevice.getValue("alpha"))
        assertTrue("invalid/empty window must not query", emptyPort.queries.isEmpty())
        assertEquals(setOf("alpha"), empty.unavailableDeviceIds)
    }

    @Test fun cursorWithoutLastRowReferenceRepeatedOrUnrelatedCursorsFailLoudly() {
        // Cursor points somewhere unrelated instead of the last delivered row.
        val unrelated = HistoricalObservationSportSignalsReadPort(
            MatrixPort(rows, pageSize = 1) { _, normal ->
                if (normal.next != null) normal.copy(next = HistoricalObservationQuery.Cursor(9_999, "alpha", "heart_rate", "a-hr-1"))
                else normal
            }, SportSignalDeviceSelection.Single("alpha")
        )
        try { unrelated.read(SportRecognitionSignalsRequest(0, 100_000)); fail("unrelated cursor must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("does not point to the last delivered row")) }

        // Repeated non-advancing cursor / empty page with a cursor.
        val emptyWithCursor = HistoricalObservationSportSignalsReadPort(
            object : HistoricalObservationQueryPort {
                override fun latest(query: LatestHistoricalObservationQuery) = null
                override fun count(query: HistoricalObservationCountQuery) = 0L
                override fun read(query: HistoricalObservationQuery) =
                    HistoricalObservationPage(emptyList(), HistoricalObservationQuery.Cursor(1, "alpha", query.metric ?: "heart_rate", "x"))
            }, SportSignalDeviceSelection.Single("alpha")
        )
        try { emptyWithCursor.read(SportRecognitionSignalsRequest(0, 100_000)); fail("empty page with cursor must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("Empty historical page")) }

        // Page 2 returns an unrelated cursor.
        var calls = 0
        val cyclic = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
                calls++
                val metric = query.metric ?: "heart_rate"
                val row = HistoricalObservation("alpha", metric, Instant.ofEpochMilli(1_000L + calls * 10_000L), 70.0,
                    if (metric == "steps") "steps" else "bpm", "s$calls", null, null)
                val next = if (calls == 1) HistoricalObservationQuery.Cursor(row.measuredAt.toEpochMilli(), "alpha", metric, row.sampleId)
                else HistoricalObservationQuery.Cursor(1_000L, "alpha", metric, "old")
                return HistoricalObservationPage(listOf(row), next)
            }
        }
        try { HistoricalObservationSportSignalsReadPort(cyclic, SportSignalDeviceSelection.Single("alpha")).read(SportRecognitionSignalsRequest(0, 1_000_000)); fail("bad cursor must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("does not point") || e.message!!.contains("did not advance")) }
    }

    @Test fun unsortedOverlappingDuplicateOutOfWindowAndSnapshotChangePagesFail() {
        // Duplicate/unsorted row inside a page.
        val duplicate = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery) = if (query.metric == "heart_rate" && query.after == null)
                HistoricalObservationPage(
                    listOf(obs("heart_rate", 10_000, 70.0, "bpm", "a", "alpha"), obs("heart_rate", 10_000, 71.0, "bpm", "a", "alpha")), null
                ) else HistoricalObservationPage(emptyList(), null)
        }
        try { HistoricalObservationSportSignalsReadPort(duplicate, SportSignalDeviceSelection.Single("alpha")).read(SportRecognitionSignalsRequest(0, 100_000)); fail("duplicate/unsorted rows must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("unsorted")) }

        // Overlap page2 starting at page1's last row.
        var overlapCalls = 0
        val overlap = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
                overlapCalls++
                return when (query.metric) {
                    "heart_rate" -> if (overlapCalls == 1) HistoricalObservationPage(
                        listOf(obs("heart_rate", 10_000, 70.0, "bpm", "a", "alpha")),
                        HistoricalObservationQuery.Cursor(10_000, "alpha", "heart_rate", "a"),
                    ) else HistoricalObservationPage(
                        listOf(obs("heart_rate", 10_000, 70.0, "bpm", "a", "alpha")), null
                    )
                    else -> HistoricalObservationPage(emptyList(), null)
                }
            }
        }
        try { HistoricalObservationSportSignalsReadPort(overlap, SportSignalDeviceSelection.Single("alpha")).read(SportRecognitionSignalsRequest(0, 100_000)); fail("overlap must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("unsorted") || e.message!!.contains("did not start")) }

        // Out-of-window row.
        val outside = HistoricalObservationSportSignalsReadPort(
            object : HistoricalObservationQueryPort {
                override fun latest(query: LatestHistoricalObservationQuery) = null
                override fun count(query: HistoricalObservationCountQuery) = 0L
                override fun read(query: HistoricalObservationQuery) = HistoricalObservationPage(
                    if (query.metric == "heart_rate") listOf(obs("heart_rate", 99_999, 70.0, "bpm", "x", "alpha")) else emptyList(), null
                )
            }, SportSignalDeviceSelection.Single("alpha")
        )
        try { outside.read(SportRecognitionSignalsRequest(0, 10_000)); fail("out-of-window row must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("time window")) }

        // Snapshot version changes between pages.
        var snapshotCalls = 0
        val snapshot = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
                snapshotCalls++
                return if (query.metric != "heart_rate" || snapshotCalls > 2) HistoricalObservationPage(emptyList(), null)
                else HistoricalObservationPage(
                    listOf(obs("heart_rate", 10_000L * snapshotCalls, 70.0, "bpm", "s$snapshotCalls", "alpha")),
                    HistoricalObservationQuery.Cursor(10_000L * snapshotCalls, "alpha", "heart_rate", "s$snapshotCalls"),
                    snapshotVersion = if (snapshotCalls == 1) 1L else 2L,
                )
            }
        }
        try { HistoricalObservationSportSignalsReadPort(snapshot, SportSignalDeviceSelection.Single("alpha")).read(SportRecognitionSignalsRequest(0, 100_000)); fail("snapshot change must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("Snapshot version changed")) }
    }

    @Test fun pageRowAndOversizedPageBudgetsFailLoudly() {
        val endless = object : HistoricalObservationQueryPort {
            var calls = 0
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage {
                calls++
                val metric = query.metric ?: "steps"
                return HistoricalObservationPage(
                    listOf(HistoricalObservation("alpha", metric, Instant.ofEpochMilli(1_000L * calls), 70.0,
                        if (metric == "steps") "steps" else "bpm", "s$calls", null, null)),
                    HistoricalObservationQuery.Cursor(1_000L * calls, "alpha", metric, "s$calls"),
                    snapshotVersion = 7L,
                )
            }
        }
        val pageBounded = HistoricalObservationSportSignalsReadPort(
            endless, SportSignalDeviceSelection.Single("alpha"), pageLimit = 1, maxPagesPerMetric = 3
        )
        try { pageBounded.read(SportRecognitionSignalsRequest(0, 100_000)); fail("endless pages must hit maxPagesPerMetric") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("maxPagesPerMetric")) }
        val rowBounded = HistoricalObservationSportSignalsReadPort(
            endless, SportSignalDeviceSelection.Single("alpha"), pageLimit = 1, maxRowsPerMetric = 2
        )
        try { rowBounded.read(SportRecognitionSignalsRequest(0, 100_000)); fail("rows must hit maxRowsPerMetric") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("maxRowsPerMetric")) }
        val oversized = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery) = HistoricalObservationPage(
                listOf(obs("heart_rate", 1_000, 70.0, "bpm", "a", "alpha"), obs("heart_rate", 2_000, 71.0, "bpm", "b", "alpha")), null
            )
        }
        try {
            HistoricalObservationSportSignalsReadPort(oversized, SportSignalDeviceSelection.Single("alpha"), pageLimit = 1)
                .read(SportRecognitionSignalsRequest(0, 100_000))
            fail("oversized page must fail")
        } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("over pageLimit")) }
    }

    @Test fun measurementContractNormalizesUnitsAndReportsRejectedRowsInsteadOfSilentlyFeedingThem() {
        val rows = listOf(
            obs("heart_rate", 1_000, 72.0, "bpm", "ok-hr", "alpha"),
            obs("heart_rate", 2_000, 0.0, "bpm", "range-hr", "alpha"),
            obs("heart_rate", 3_000, Double.NaN, "bpm", "nan-hr", "alpha"),
            obs("heart_rate", 4_000, 75.0, "furlong", "unknown-unit-hr", "alpha"),
            obs("speed", 1_000, 10.8, "km/h", "kmh", "alpha"),
            obs("speed", 2_000, 5.0, "bpm", "bad-unit-speed", "alpha"),
            obs("steps", 1_000, 120.0, "count", "count-steps", "alpha"),
            obs("steps", 2_000, -1.0, "steps", "negative-steps", "alpha"),
        )
        val result = HistoricalObservationSportSignalsReadPort(
            MatrixPort(rows), SportSignalDeviceSelection.Single("alpha")
        ).readByDevice(SportRecognitionSignalsRequest(0, 10_000))
        val signals = result.signalsByDevice.getValue("alpha")
        assertEquals(listOf(ProjectionPoint(1_000, 72.0, "bpm")), signals.heartRate)
        assertEquals(listOf(ProjectionPoint(1_000, 3.0, "m/s")), signals.speed)
        assertEquals(listOf(ProjectionPoint(1_000, 120.0, "steps")), signals.steps)
        val rejected = result.rejectedByDevice.getValue("alpha")
        assertEquals(5, rejected.size)
        assertEquals(
            setOf(MeasurementAnalysisRejection.OUT_OF_RANGE, MeasurementAnalysisRejection.NON_FINITE,
                MeasurementAnalysisRejection.UNKNOWN_UNIT, MeasurementAnalysisRejection.INCOMPATIBLE_UNIT),
            rejected.map { it.rejection }.toSet(),
        )
        assertTrue(rejected.all { it.qualityEvidence == MeasurementQualityEvidence.UNATTESTED })
        val strictRead = HistoricalObservationSportSignalsReadPort(
            MatrixPort(rows), SportSignalDeviceSelection.Single("alpha")
        ).read(SportRecognitionSignalsRequest(0, 10_000))
        assertEquals(signals, strictRead)
    }

    @Test fun wrongDeviceRowAndExtremeEpochStepsWindowAreHandledExplicitly() {
        val wrong = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery) = HistoricalObservationPage(
                if (query.metric == "heart_rate") listOf(obs("heart_rate", 10_000, 80.0, "bpm", "x", "beta")) else emptyList(), null
            )
        }
        try { HistoricalObservationSportSignalsReadPort(wrong, SportSignalDeviceSelection.Single("alpha")).read(SportRecognitionSignalsRequest(0, 100_000)); fail("cross-device row leakage must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("outside the requested metric/device scope")) }

        val queries = ArrayList<HistoricalObservationQuery>()
        val extreme = object : HistoricalObservationQueryPort {
            override fun latest(query: LatestHistoricalObservationQuery) = null
            override fun count(query: HistoricalObservationCountQuery) = 0L
            override fun read(query: HistoricalObservationQuery): HistoricalObservationPage { queries += query; return HistoricalObservationPage(emptyList(), null) }
        }
        val start = Long.MIN_VALUE + 1_000L
        val end = Long.MAX_VALUE - 1_000L
        HistoricalObservationSportSignalsReadPort(extreme, SportSignalDeviceSelection.Single("alpha"))
            .read(SportRecognitionSignalsRequest(start, end))
        val stepsQuery = queries.single { it.metric == "steps" }
        assertEquals(Instant.ofEpochMilli(Long.MIN_VALUE), stepsQuery.startInclusive)
        assertEquals(Instant.ofEpochMilli(Long.MAX_VALUE), stepsQuery.endExclusive)
    }
    @Test fun regularReadNotifiesSafeRejectionDiagnosticsWithoutRawValues() {
        val captured = ArrayList<List<MeasurementRejectionDiagnostic>>()
        val rows = listOf(
            obs("heart_rate", 1_000, 72.0, "bpm", "ok", "alpha"),
            obs("heart_rate", 2_000, 0.0, "bpm", "range", "alpha"),
            obs("heart_rate", 3_000, Double.NaN, "bpm", "nan", "alpha"),
            obs("speed", 1_000, 5.0, "furlong", "unit", "alpha"),
        )
        val port = HistoricalObservationSportSignalsReadPort(
            MatrixPort(rows), SportSignalDeviceSelection.Single("alpha"),
            rejectionObserver = { captured += it },
        )
        val signals = port.read(SportRecognitionSignalsRequest(0, 10_000))
        assertEquals(listOf(72.0), signals.heartRate.map { it.value })
        assertTrue(signals.speed.isEmpty())
        val diagnostics = captured.single()
        assertEquals(
            listOf(
                MeasurementRejectionDiagnostic("heart_rate", MeasurementAnalysisRejection.NON_FINITE, 1),
                MeasurementRejectionDiagnostic("heart_rate", MeasurementAnalysisRejection.OUT_OF_RANGE, 1),
                MeasurementRejectionDiagnostic("speed", MeasurementAnalysisRejection.UNKNOWN_UNIT, 1),
            ),
            diagnostics,
        )
        assertEquals(setOf("metric", "rejection", "count"), MeasurementRejectionDiagnostic::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet())
        val invalidTime = HistoricalObservation(
            "alpha", "heart_rate", Instant.ofEpochMilli(-500), 70.0, "bpm", "neg-time", null, null
        )
        val timeCaptured = ArrayList<List<MeasurementRejectionDiagnostic>>()
        val timePort = HistoricalObservationSportSignalsReadPort(
            MatrixPort(listOf(invalidTime)), SportSignalDeviceSelection.Single("alpha"),
            rejectionObserver = { timeCaptured += it },
        )
        val timeResult = timePort.readByDevice(SportRecognitionSignalsRequest(-1_000, 1_000))
        assertTrue(timeResult.signalsByDevice.getValue("alpha").heartRate.isEmpty())
        assertEquals(MeasurementAnalysisRejection.INVALID_TIME, timeResult.rejectedByDevice.getValue("alpha").single().rejection)
        assertEquals(listOf(MeasurementRejectionDiagnostic("heart_rate", MeasurementAnalysisRejection.INVALID_TIME, 1)), timeCaptured.single())
    }

}
