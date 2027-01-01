package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderSamplerStatusContractTest {
    @Test fun samplerStatusTracksFixedCategoriesCountersAndGenerationFencing() {
        val store = RecorderLiveQueueDiagnosticsStore
        store.resetSamplerStatusForTest()
        try {
            val first = "raw-sampler-generation-a"
            val second = "raw-sampler-generation-b"
            val firstFp = store.fingerprint(first)
            val secondFp = store.fingerprint(second)
            assertNull(store.currentSamplerStatus())

            store.recordSamplerOperation(first, RecorderSamplerOperation.BEGIN, true, nowMs = 100L)
            var status = store.currentSamplerStatus()
            assertNotNull(status)
            assertEquals(firstFp, status?.generationFingerprint)
            assertEquals(RecorderSamplerState.STARTING, status?.state)
            assertEquals(1L, status?.attempts)
            assertEquals(1L, status?.successes)
            assertEquals(0L, status?.failures)
            assertEquals(RecorderSamplerOperation.BEGIN, status?.lastOperation)
            assertNull(status?.lastErrorCategory)
            assertEquals(100L, status?.lastSuccessAtMs)

            store.recordSamplerOperation(first, RecorderSamplerOperation.SCHEDULE, true, nowMs = 200L)
            assertEquals(RecorderSamplerState.SCHEDULED, store.currentSamplerStatus()?.state)
            store.recordSamplerOperation(first, RecorderSamplerOperation.PUBLISH, true, nowMs = 300L)
            status = store.currentSamplerStatus()
            assertEquals(RecorderSamplerState.RUNNING, status?.state)
            assertEquals(3L, status?.attempts)
            assertEquals(3L, status?.successes)

            store.recordSamplerOperation(
                first, RecorderSamplerOperation.PUBLISH, false,
                RecorderSamplerErrorCategory.PUBLISH_FAILED, nowMs = 400L,
            )
            status = store.currentSamplerStatus()
            assertEquals(RecorderSamplerState.FAILED, status?.state)
            assertEquals(4L, status?.attempts)
            assertEquals(3L, status?.successes)
            assertEquals(1L, status?.failures)
            assertEquals(RecorderSamplerOperation.PUBLISH, status?.lastOperation)
            assertEquals(RecorderSamplerErrorCategory.PUBLISH_FAILED, status?.lastErrorCategory)
            assertEquals(400L, status?.lastAttemptAtMs)
            assertEquals(400L, status?.lastFailureAtMs)
            assertEquals(300L, status?.lastSuccessAtMs)

            // Recovery keeps the last fixed failure category visible while the current state is RUNNING again.
            store.recordSamplerOperation(first, RecorderSamplerOperation.PUBLISH, true, nowMs = 500L)
            status = store.currentSamplerStatus()
            assertEquals(RecorderSamplerState.RUNNING, status?.state)
            assertEquals(5L, status?.attempts)
            assertEquals(4L, status?.successes)
            assertEquals(1L, status?.failures)
            assertEquals(RecorderSamplerErrorCategory.PUBLISH_FAILED, status?.lastErrorCategory)
            assertEquals(400L, status?.lastFailureAtMs)
            assertEquals(500L, status?.lastSuccessAtMs)

            // A new generation resets the status; a delayed operation of the old generation is ignored.
            store.recordSamplerOperation(second, RecorderSamplerOperation.BEGIN, true, nowMs = 600L)
            status = store.currentSamplerStatus()
            assertEquals(secondFp, status?.generationFingerprint)
            assertEquals(RecorderSamplerState.STARTING, status?.state)
            assertEquals(1L, status?.attempts)
            assertEquals(1L, status?.successes)
            assertEquals(0L, status?.failures)
            assertNull(status?.lastErrorCategory)
            store.recordSamplerOperation(
                first, RecorderSamplerOperation.PUBLISH, false,
                RecorderSamplerErrorCategory.PUBLISH_FAILED, nowMs = 700L,
            )
            assertEquals(status, store.currentSamplerStatus())

            store.recordSamplerOperation(
                second, RecorderSamplerOperation.FINISH, false,
                RecorderSamplerErrorCategory.FINISH_FAILED, nowMs = 800L,
            )
            status = store.currentSamplerStatus()
            assertEquals(RecorderSamplerState.FAILED, status?.state)
            assertEquals(RecorderSamplerErrorCategory.FINISH_FAILED, status?.lastErrorCategory)
            assertEquals(2L, status?.attempts)
            assertEquals(1L, status?.failures)

            store.recordSamplerOperation(second, RecorderSamplerOperation.FINISH, true, nowMs = 900L)
            assertEquals(RecorderSamplerState.STOPPED, store.currentSamplerStatus()?.state)
            assertNull("another process token must not expose this process-local status",
                store.currentSamplerStatus("other-process"))
        } finally {
            store.resetSamplerStatusForTest()
        }
    }

    @Test fun reportRendersFixedSamplerFieldsButNeverRawGenerationOrExceptionText() {
        val store = RecorderLiveQueueDiagnosticsStore
        store.resetSamplerStatusForTest()
        try {
            val unknown = RecorderLiveQueueDiagnostics(null, null, null, null)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(unknown)
                .contains("Sampler-Status: UNBEKANNT"))

            val generation = "raw-sampler-generation-secret"
            store.recordSamplerOperation(generation, RecorderSamplerOperation.PUBLISH, false,
                RecorderSamplerErrorCategory.PUBLISH_FAILED, nowMs = 1_700_000_000_000L)
            val withStatus = RecorderLiveQueueDiagnostics(
                current = null,
                staleCurrent = null,
                lastCompleted = null,
                lastEnded = null,
                currentUnavailableReason = RecorderCurrentUnavailableReason.SERVICE_NOT_ALIVE,
                samplerStatus = store.currentSamplerStatus(),
            )
            val report = RecorderLiveQueueDiagnosticsFormat.report(withStatus)
            assertTrue(report.contains("Sampler-Status: Zustand=FAILED"))
            assertTrue(report.contains("Operationen Versuche=1, Erfolge=0, Fehler=1"))
            assertTrue(report.contains("letzte Operation=PUBLISH; letzter Fehler=PUBLISH_FAILED"))
            assertTrue(report.contains("Generation=${store.fingerprint(generation)}"))
            assertFalse("raw generation string must not be exported", report.contains(generation))
            assertFalse("exception message/stacktrace must not be exported", report.contains("Exception"))
        } finally {
            store.resetSamplerStatusForTest()
        }
    }
}
