package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncFailureReasonsTest {
    @Test fun extractsCompleteReason() {
        val detail = "len=10;type=format_0;sqlite=failed:IllegalArgumentException;" +
            "reason=IllegalArgumentException: Duplicate FIT idempotency key in one file;pipeline=FAILED"
        assertEquals("IllegalArgumentException: Duplicate FIT idempotency key in one file", SyncFailureReasons.of(detail))
    }

    @Test fun noReasonNoEntry() { assertNull(SyncFailureReasons.of("len=10;sqlite=ok:4")) }

    @Test fun bracketsCannotBreakTheReportAndLengthIsBounded() {
        val r = SyncFailureReasons.of("reason=A[b]|c" + "x".repeat(500))!!
        assertTrue('[' !in r && ']' !in r && '|' !in r)
        assertEquals(SyncFailureReasons.MAX_CHARS, r.length)
    }

    @Test fun priorityBlockRepeatsFailures() {
        val report = "Sync-Beobachtung: runId=x; files=[successful=1,failures=[file1:format_0:IllegalArgumentException: X],details=...]; terminal=[cause=y]"
        val out = SyncReportStore.prioritized(report)
        val block = out.substringAfter(SyncReportStore.PRIORITY_LABEL).substringBefore("Vollständiger Bericht")
        assertTrue(block.contains("failures=[file1:format_0:IllegalArgumentException: X]"))
    }
}
