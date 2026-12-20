package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitImportQueueWorkPolicyTest {
    @Test fun pendingOrTruncatedBatchSchedulesBoundedContinuation() {
        assertEquals(2_000L, FitImportQueueWorkPolicy.nextDelayMs(
            listOf(FitImportQueue.State.PENDING to 0L), truncated = false, nowMs = 10_000L
        ))
        assertEquals(2_000L, FitImportQueueWorkPolicy.nextDelayMs(emptyList(), truncated = true, nowMs = 10_000L))
    }

    @Test fun retrySchedulesForEarliestPersistedDeadline() {
        assertEquals(5_000L, FitImportQueueWorkPolicy.nextDelayMs(
            listOf(FitImportQueue.State.RETRY to 15_000L, FitImportQueue.State.RETRY to 19_000L),
            truncated = false,
            nowMs = 10_000L
        ))
    }

    @Test fun dueRetryUsesNonZeroDelayAndTerminalQueueDoesNotReschedule() {
        assertEquals(1_000L, FitImportQueueWorkPolicy.nextDelayMs(
            listOf(FitImportQueue.State.RETRY to 9_000L), truncated = false, nowMs = 10_000L
        ))
        assertNull(FitImportQueueWorkPolicy.nextDelayMs(
            listOf(FitImportQueue.State.COMPLETE to 0L, FitImportQueue.State.INVALID to 0L,
                FitImportQueue.State.FAILED to 0L),
            truncated = false,
            nowMs = 10_000L
        ))
    }
}
