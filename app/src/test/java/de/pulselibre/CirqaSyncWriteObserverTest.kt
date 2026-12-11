package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaSyncContinuationRequest
import de.pulselibre.ble.sync.CirqaSyncWriteObserver
import de.pulselibre.ble.sync.CirqaSyncWriteTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaSyncWriteObserverTest {
    @Test fun acceptedPullRecordsWriteAndRejectedPullFailsOnlyBeforeResponse() {
        var now = 0L
        val ledger = CirqaSyncPipelineLedger()
        val localId = ledger.select()
        ledger.record(localId, CirqaSyncPipelineLedger.Stage.QUEUED)
        val timing = CirqaSyncTiming { now }
        val observer = observer(ledger = ledger, timing = timing)
        val tag = CirqaSyncWriteTag.Pull(requestId = 7, localId = localId)

        assertTrue(observer.accepted(tag))
        assertEquals(1, ledger.count(CirqaSyncPipelineLedger.Stage.BLE_WRITE_ACCEPTED))
        now = 12_000_000L

        assertTrue(observer.rejected(tag))
        assertFalse(observer.rejected(tag))
        assertEquals(1, ledger.count(CirqaSyncPipelineLedger.Stage.FAILED))
        assertEquals(1, timing.snapshot().getValue(CirqaSyncTiming.Stage.FILE_TRANSFER).count)
        assertEquals(12_000_000L, timing.snapshot().getValue(CirqaSyncTiming.Stage.FILE_TRANSFER).totalNanos)
    }

    @Test fun latePullCallbackFailureDoesNotOverrideAReceivedResponse() {
        val ledger = CirqaSyncPipelineLedger()
        val localId = ledger.select()
        val observer = observer(ledger = ledger)
        val tag = CirqaSyncWriteTag.Pull(requestId = 8, localId = localId)
        observer.accepted(tag)
        ledger.record(localId, CirqaSyncPipelineLedger.Stage.RESPONSE_RECEIVED)

        assertFalse(observer.callbackFailed(tag))
        assertEquals(0, ledger.count(CirqaSyncPipelineLedger.Stage.FAILED))
    }

    @Test fun rejectedContinuationInvalidatesItsQueuedWrite() {
        val continuation = CirqaSyncContinuationRequest()
        continuation.enqueue(CirqaSyncContinuationRequest.Kind.SESSION_PAGE, 9)
        val observer = observer(continuation = continuation)
        val tag = CirqaSyncWriteTag.ItemList(9, CirqaSyncContinuationRequest.Kind.SESSION_PAGE)

        assertFalse(observer.rejected(tag))

        assertEquals("unknown", continuation.terminalLabel())
    }

    @Test fun failedContinuationCallbackInvalidatesAcceptedWrite() {
        val continuation = CirqaSyncContinuationRequest()
        continuation.enqueue(CirqaSyncContinuationRequest.Kind.TRANSACTION_FOLLOWUP, 10)
        val observer = observer(continuation = continuation)
        val tag = CirqaSyncWriteTag.ItemList(
            10,
            CirqaSyncContinuationRequest.Kind.TRANSACTION_FOLLOWUP
        )
        observer.accepted(tag)

        assertFalse(observer.callbackFailed(tag))
        assertEquals("unknown", continuation.terminalLabel())
    }

    @Test fun bootstrapWriteAcceptanceAndRejectionAreTimed() {
        var now = 0L
        val timing = CirqaSyncTiming { now }
        val observer = observer(timing = timing)

        assertFalse(observer.accepted(CirqaSyncWriteTag.Bootstrap(1)))
        now = 3_000_000L
        assertFalse(observer.rejected(CirqaSyncWriteTag.Bootstrap(1)))
        assertEquals(3_000_000L, timing.snapshot().getValue(CirqaSyncTiming.Stage.BOOTSTRAP).totalNanos)
    }

    private fun observer(
        ledger: CirqaSyncPipelineLedger = CirqaSyncPipelineLedger(),
        continuation: CirqaSyncContinuationRequest = CirqaSyncContinuationRequest(),
        timing: CirqaSyncTiming = CirqaSyncTiming()
    ) = CirqaSyncWriteObserver(ledger, continuation, timing)
}
