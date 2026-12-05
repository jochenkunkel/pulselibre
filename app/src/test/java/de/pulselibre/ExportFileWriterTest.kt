package de.pulselibre

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ExportFileWriterTest {
    @Test fun writesUtf8HeaderAndOnlyRequestedMeasurements() {
        val out = ByteArrayOutputStream()
        writeRawExport(out, listOf(
            RawExportRecord("gerät-1", "hr", 1000, 70.0, "bpm"),
            RawExportRecord("gerät-1", "hr", 3000, 80.0, "bpm")
        ), ExportWindow(1000, 3000))
        val csv = out.toString("UTF-8")
        assertTrue(csv.contains("gerät-1"))
        assertTrue(csv.contains("70.0"))
        assertFalse(csv.contains("80.0"))
        assertEquals(2, csv.trim().split("\r\n").size)
    }

    @Test fun emptySelectionStillWritesHeader() {
        val out = ByteArrayOutputStream()
        writeRawExport(out, emptyList(), ExportWindow(0, 1))
        assertTrue(out.toString("UTF-8").startsWith("device_id,metric,"))
        assertEquals(1, out.toString("UTF-8").trim().split("\r\n").size)
    }

    @Test fun streamingWriterIsByteIdenticalToTheStringExport() {
        val records = (0 until 2_000).map { RawExportRecord("CIRQA", if (it % 3 == 0) "stress" else "bpm", 1_000L + it * 997L % 50_000L,
            if (it % 7 == 0) -100.0 else 60.0 + it % 40, "u", "s$it", if (it % 2 == 0) null else 5_000L + it) }
        val window = ExportWindow(0, 100_000)
        val out = ByteArrayOutputStream()
        writeRawExport(out, records, window)
        assertArrayEquals(exportRawCsv(records, window).toByteArray(Charsets.UTF_8), out.toByteArray())
    }

    /** S10 05.12.: the 30-day export ran out of memory. Slicing must not change a single byte or the row count. */
    @Test fun chunkedExportIsByteIdenticalIncludingDuplicatesAndBoundaries() {
        val records = (0 until 3_000).map { RawExportRecord("CIRQA", if (it % 3 == 0) "stress" else "bpm", it * 37L % 100_000L,
            60.0 + it % 40, "u", "s${it % 500}", if (it % 2 == 0) null else 5_000L + it) } +
            RawExportRecord("CIRQA", "bpm", 10_000L, 1.0, "u", "edge") + RawExportRecord("CIRQA", "bpm", 10_000L, 2.0, "u", "edge")
        val window = ExportWindow(500, 99_000)
        val distinct = records.distinctBy { listOf(it.deviceId, it.metric, it.measuredAtEpochMillis.toString(), it.sampleId.orEmpty()).joinToString("\u0000") }
        val expected = ByteArrayOutputStream().also { writeRawExport(it, distinct, window) }.toByteArray()
        for (step in listOf(1L, 999L, 10_000L, 1_000_000L)) {
            val out = ByteArrayOutputStream()
            val loaded = mutableListOf<ExportWindow>()
            val count = writeChunkedExport(out, window, step) { c -> loaded += c; records.filter { it.measuredAtEpochMillis in c.startInclusiveEpochMillis until c.endExclusiveEpochMillis } }
            assertArrayEquals("step $step", expected, out.toByteArray())
            assertEquals(distinct.count { it.measuredAtEpochMillis in 500 until 99_000 }, count)
            assertEquals(500L, loaded.first().startInclusiveEpochMillis); assertEquals(99_000L, loaded.last().endExclusiveEpochMillis)
            assertTrue(loaded.zipWithNext().all { (a, b) -> a.endExclusiveEpochMillis == b.startInclusiveEpochMillis })
        }
    }
}
