package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivitiesLoadErrorTest {
    @Test fun summaryNamesRootCauseAndAppFrameWithoutFollowingLines() {
        val root = IllegalStateException("broken row\nsecond line with details")
        root.stackTrace = arrayOf(StackTraceElement("java.util.Foo", "f", "Foo.java", 1),
            StackTraceElement("de.pulselibre.activities.ActivityCatalog", "merge", "ActivityCatalog.kt", 42))
        val summary = ActivitiesView.loadErrorSummary(RuntimeException("wrapper", root))
        assertEquals("IllegalStateException: broken row @ ActivityCatalog:42", summary)
    }

    @Test fun summaryWithoutMessageOrAppFrameStaysShort() {
        val e = NullPointerException()
        e.stackTrace = arrayOf(StackTraceElement("java.util.Foo", "f", "Foo.java", 1))
        val summary = ActivitiesView.loadErrorSummary(e)
        assertTrue(summary, summary.startsWith("NullPointerException"))
        assertTrue(summary, !summary.contains("@"))
    }

    @Test fun busyRefreshIsSkippedSoTheListStillReads() {
        class Busy : RuntimeException()
        assertEquals(false, DatabaseActivitiesReadPort.refreshBestEffort({ it is Busy }) { throw Busy() })
        assertEquals(true, DatabaseActivitiesReadPort.refreshBestEffort({ it is Busy }) { })
    }

    @Test(expected = IllegalStateException::class) fun otherRefreshErrorsStillFail() {
        DatabaseActivitiesReadPort.refreshBestEffort({ false }) { throw IllegalStateException("corrupt") }
    }
}
