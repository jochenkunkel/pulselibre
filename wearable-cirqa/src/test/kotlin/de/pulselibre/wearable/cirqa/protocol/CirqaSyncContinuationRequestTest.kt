package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaSyncContinuationRequestTest {
    @Test fun matchingResponseMustBeAppliedBeforeCompletion() {
        val session = CirqaSyncContinuationRequest()
        session.enqueue(CirqaSyncContinuationRequest.Kind.SESSION_PAGE, 7)
        session.writeAccepted(7)
        session.observeResponse(7, accepted = true)

        assertEquals("session-response-received", session.terminalLabel())
        assertTrue(session.isOutstanding())
        session.complete(7)
        assertEquals("session-completed", session.terminalLabel())
        assertTrue(session.isNormallyResolved())
    }

    @Test fun mismatchedResponseCannotCompleteTheTrackedRequest() {
        val session = CirqaSyncContinuationRequest()
        session.enqueue(CirqaSyncContinuationRequest.Kind.TRANSACTION_FOLLOWUP, 10)
        session.writeAccepted(10)

        session.observeResponse(11, accepted = true)

        assertEquals("transaction-write-accepted", session.terminalLabel())
        assertFalse(session.isNormallyResolved())
    }

    @Test fun rejectedWriteMakesOutcomeUnknown() {
        val session = CirqaSyncContinuationRequest()
        session.enqueue(CirqaSyncContinuationRequest.Kind.SESSION_PAGE, 12)

        session.writeRejected(12)

        assertEquals("unknown", session.terminalLabel())
        assertTrue(session.isOutstanding())
    }

    @Test fun timeoutCannotBeOverwrittenByLateResponse() {
        val session = CirqaSyncContinuationRequest()
        session.enqueue(CirqaSyncContinuationRequest.Kind.SESSION_PAGE, 13)
        session.writeAccepted(13)

        session.timeout()
        session.observeResponse(13, accepted = true)
        session.complete(13)

        assertEquals("session-timeout", session.terminalLabel())
        assertFalse(session.isOutstanding())
        assertFalse(session.isNormallyResolved())
    }

    @Test fun missingResponseIdMakesCorrelationUnknown() {
        val session = CirqaSyncContinuationRequest()
        session.enqueue(CirqaSyncContinuationRequest.Kind.SESSION_PAGE, 14)
        session.writeAccepted(14)

        session.observeResponse(null, accepted = true)

        assertEquals("unknown", session.terminalLabel())
        assertTrue(session.isOutstanding())
    }

    @Test fun completedContinuationCanBeReplacedByNextPage() {
        val session = CirqaSyncContinuationRequest()
        session.enqueue(CirqaSyncContinuationRequest.Kind.SESSION_PAGE, 15)
        session.writeAccepted(15)
        session.observeResponse(15, accepted = true)
        session.complete(15)

        val next = session.enqueue(CirqaSyncContinuationRequest.Kind.TRANSACTION_FOLLOWUP, 16)

        assertEquals(
            CirqaSyncContinuationRequest.State.Tracked(
                CirqaSyncContinuationRequest.Kind.TRANSACTION_FOLLOWUP,
                16,
                CirqaSyncContinuationRequest.Phase.QUEUED
            ),
            next
        )
    }
}
