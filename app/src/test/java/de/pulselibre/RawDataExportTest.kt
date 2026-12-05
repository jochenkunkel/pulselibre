package de.pulselibre

import org.junit.Assert.*
import org.junit.Test

class RawDataExportTest {
    private fun record(time: Long, id: String = "band") =
        RawExportRecord(id, "spo2", time, 97.0, "%", "sample-1", time + 1000)

    @Test fun windowIncludesStartAndExcludesEnd() {
        val csv = exportRawCsv(listOf(record(1000), record(2000), record(3000)), ExportWindow(1000, 3000))
        assertEquals(3, csv.trim().split("\r\n").size)
        assertTrue(csv.contains("1970-01-01T00:00:01Z"))
        val dataRows = csv.trim().split("\r\n").drop(1)
        assertFalse(dataRows.any { it.contains("\"1970-01-01T00:00:03Z\",") })
        assertTrue(dataRows.any { it.contains("\"1970-01-01T00:00:03Z\"") }) // valid receive timestamp
    }
    @Test fun emptyExportStillHasHeader() {
        assertEquals(1, exportRawCsv(emptyList(), ExportWindow(0, 1)).trim().split("\r\n").size)
    }
    @Test fun invalidWindowRejected() {
        try { ExportWindow(100, 100); fail("Expected exception") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun csvEscapesCommasQuotesAndSpreadsheetFormulas() {
        val csv = exportRawCsv(listOf(record(100, "=2+2,\"x\"")), ExportWindow(0, 200))
        assertTrue(csv.contains("\"'=2+2,\"\"x\"\"\""))
    }
    @Test fun nonFiniteValuesAreExcluded() {
        val invalid = record(100).copy(value = Double.NaN)
        assertEquals(1, exportRawCsv(listOf(invalid), ExportWindow(0, 200)).trim().split("\r\n").size)
    }
    @Test fun exportIsChronologicalAndPreservesRepeatedSamples() {
        val csv = exportRawCsv(listOf(record(200), record(100), record(200)), ExportWindow(0, 300))
        assertEquals(4, csv.trim().split("\r\n").size)
        assertTrue(csv.indexOf("1970-01-01T00:00:00.100Z") < csv.indexOf("1970-01-01T00:00:00.200Z"))
    }
    @Test fun negativeStatusCodesStayNumbers() {
        // Garmin respiration status -100 must be exported as the number -100.0, not as the text '-100.0.
        val csv = exportRawCsv(listOf(RawExportRecord("CIRQA", "breaths_per_min", 100, -100.0, "breaths/min")), ExportWindow(0, 200))
        assertTrue(csv, csv.contains(",\"-100.0\","))
        assertFalse(csv, csv.contains("'-100.0"))
    }
    @Test fun textStartingWithMinusIsStillGuarded() {
        val csv = exportRawCsv(listOf(RawExportRecord("-cmd", "hr", 100, 70.0, "bpm")), ExportWindow(0, 200))
        assertTrue(csv, csv.contains("\"'-cmd\""))
    }

    @Test fun compactedCounterIsStampedWhenItsLastSnapshotWasMeasured() {
        val bucket = ObservationRollups.Rollup("band", "steps", "count", 1, 3_600_000L, 7_200_000L, 4, 1000.0, 100.0, 400.0,
            3_660_000L, 7_100_000L, 400.0)
        val counter = rollupExportRecord(bucket, "rollup", counter = true)
        org.junit.Assert.assertEquals(7_100_000L, counter.measuredAtEpochMillis)
        org.junit.Assert.assertEquals(400.0, counter.value, 0.0)
        org.junit.Assert.assertEquals("rollup-60min n=4 min=100.0 max=400.0 last", counter.sampleId)
        val gauge = rollupExportRecord(bucket, "live-rollup", counter = false)
        org.junit.Assert.assertEquals(3_600_000L, gauge.measuredAtEpochMillis)
        org.junit.Assert.assertEquals(250.0, gauge.value, 0.0)
        org.junit.Assert.assertEquals("live-rollup-60min n=4 min=100.0 max=400.0 mean", gauge.sampleId)
    }
}
