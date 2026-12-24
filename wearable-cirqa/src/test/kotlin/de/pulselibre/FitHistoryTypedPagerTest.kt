package de.pulselibre

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FitHistoryTypedPagerTest {
    private val start = Instant.ofEpochMilli(1_000L)
    private val end = Instant.ofEpochMilli(20_000L)

    private fun row(index: Int, metric: String = "heart_rate", at: Long = 1_000L + index * 1_000L, sample: String = "s$index") =
        HistoricalObservation(
            deviceId = "fit-device", metric = metric, measuredAt = Instant.ofEpochMilli(at), value = 70.0 + index,
            unit = "bpm", sampleId = sample, receivedAt = null, provenance = null,
        )

    private fun cursor(row: HistoricalObservation) = HistoricalObservationQuery.Cursor(
        row.measuredAt.toEpochMilli(), row.deviceId, row.metric, row.sampleId
    )

    private fun page(rows: List<HistoricalObservation>, next: HistoricalObservationQuery.Cursor? = null, version: Long? = null) =
        HistoricalObservationPage(rows, next, version)

    private fun read(
        maxPoints: Int = 150_000,
        pageLimit: Int = 5_000,
        block: (HistoricalObservationQuery) -> HistoricalObservationPage,
    ) = FitHistoryTypedPager.read("heart_rate", start, end, maxPoints, pageLimit, block)

    @Test fun readsSequentialPagesAndValidatesCursorFromLastRow() {
        val r0 = row(0); val r1 = row(1); val r2 = row(2)
        val pages = ArrayDeque(listOf(
            page(listOf(r0), cursor(r0)),
            page(listOf(r1), cursor(r1)),
            page(listOf(r2), null),
        ))
        val result = read { pages.removeFirst() }
        assertEquals(listOf(r0, r1, r2), result.observations)
        assertFalse(result.truncated)
        assertEquals(null, result.snapshotVersion)
        assertTrue(pages.isEmpty())
    }

    @Test fun emptyPageWithCursorAndBadOrRepeatedCursorFail() {
        try { read { page(emptyList(), cursor(row(0))) }; fail("empty page + cursor must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("Empty typed FIT page")) }

        val first = row(0)
        try { read { page(listOf(first), cursor(row(1))) }; fail("cursor unrelated to last row must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("does not point to the last delivered row")) }

        var calls = 0
        try {
            read(pageLimit = 1) {
                calls++
                if (calls == 1) page(listOf(first), cursor(first)) else page(emptyList(), cursor(first))
            }
            fail("repeated cursor/empty page must fail")
        } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("Empty typed FIT page")) }
    }

    @Test fun unsortedDuplicateOverlappingOutOfBoundsWrongMetricAndOversizedPagesFail() {
        val r0 = row(0); val r1 = row(1)
        try { read { page(listOf(r1, r0), null) }; fail("unsorted must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("unsorted")) }
        try { read { page(listOf(r0, r0), null) }; fail("duplicate must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("unsorted")) }
        try {
            var calls = 0
            read {
                calls++
                if (calls == 1) page(listOf(r0), cursor(r0)) else page(listOf(r0), null)
            }
            fail("overlap must fail")
        } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("unsorted") || e.message!!.contains("did not start")) }
        try { read { page(listOf(row(0, at = 20_000L)), null) }; fail("out of bounds must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("outside requested time bounds")) }
        try { read { page(listOf(row(0, metric = "speed")), null) }; fail("wrong metric must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("another metric")) }
        try { read(pageLimit = 1) { page(listOf(row(0), row(1)), null) }; fail("oversized page must fail") }
        catch (e: IllegalStateException) { assertTrue(e.message!!.contains("over requested limit")) }
    }

    @Test fun snapshotChangesBetweenPagesFailAndStableSnapshotIsCarried() {
        val r0 = row(0); val r1 = row(1)
        try {
            var calls = 0
            read {
                calls++
                if (calls == 1) page(listOf(r0), cursor(r0), version = 1L)
                else page(listOf(r1), null, version = 2L)
            }
            fail("snapshot change must fail")
        } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("Snapshot version changed")) }
        var calls = 0
        val stable = read {
            calls++
            if (calls == 1) page(listOf(r0), cursor(r0), version = 7L) else page(listOf(r1), null, version = 7L)
        }
        assertEquals(7L, stable.snapshotVersion)
        assertEquals(listOf(r0, r1), stable.observations)
    }

    @Test fun maxPointsTruncationIsExplicitAndExactCountIsNotTruncated() {
        val rows = (0..3).map(::row)
        var index = 0
        val truncated = read(maxPoints = 3, pageLimit = 2) {
            val chunk = rows.subList(index, minOf(index + 2, rows.size))
            index += chunk.size
            page(chunk, if (index < rows.size) cursor(chunk.last()) else null)
        }
        assertEquals(3, truncated.observations.size)
        assertTrue(truncated.truncated)
        var indexExact = 0
        val exact = read(maxPoints = 3, pageLimit = 2) {
            val chunk = rows.subList(indexExact, minOf(indexExact + 2, 3))
            indexExact += chunk.size
            page(chunk, if (indexExact < 3) cursor(chunk.last()) else null)
        }
        assertEquals(3, exact.observations.size)
        assertFalse("exact maxPoints with no extra cursor is not truncated", exact.truncated)
    }

    @Test fun truncatedPageStillValidatesFinalCursorContract() {
        val r0 = row(0); val r1 = row(1); val r2 = row(2)
        // Truncation occurs inside this page (out has maxPoints=2 before r2), but its cursor must still be
        // validated instead of being skipped on the truncation fast path.
        try {
            read(maxPoints = 2, pageLimit = 3) { page(listOf(r0, r1, r2), cursor(r1)) }
            fail("truncated page with cursor not pointing to page's last row must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("does not point to the last delivered row"))
        }
        val valid = read(maxPoints = 2, pageLimit = 3) { page(listOf(r0, r1, r2), cursor(r2)) }
        assertEquals(listOf(r0, r1), valid.observations)
        assertTrue(valid.truncated)
        val nullCursor = read(maxPoints = 2, pageLimit = 3) { page(listOf(r0, r1, r2), null) }
        assertEquals(listOf(r0, r1), nullCursor.observations)
        assertTrue(nullCursor.truncated)

        var calls = 0
        try {
            read(maxPoints = 3, pageLimit = 2) {
                calls++
                if (calls == 1) page(listOf(r0, r1), cursor(r1))
                else page(listOf(r2, row(3)), cursor(r1)) // repeats previous cursor instead of advancing
            }
            fail("truncated second page with wrong cursor must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("does not point to the last delivered row"))
        }
    }

    @Test fun invalidWindowIsEmptyWithoutCallingPort() {
        var calls = 0
        val result = FitHistoryTypedPager.read("heart_rate", end, start, queryPage = { calls++; page(emptyList()) })
        assertTrue(result.observations.isEmpty())
        assertFalse(result.truncated)
        assertEquals(0, calls)
    }
}
