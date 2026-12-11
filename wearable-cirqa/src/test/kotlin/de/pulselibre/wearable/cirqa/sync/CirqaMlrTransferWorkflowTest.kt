package de.pulselibre.wearable.cirqa.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaMlrTransferWorkflowTest {
    @Test fun requiresRegistrationAndSuccessfulConfigureBeforeRoutingData() {
        val flow = CirqaMlrTransferWorkflow()
        assertEquals(CirqaMlrTransferWorkflow.Decision.RegisterService, flow.beginPull(0x12345678))
        assertEquals(CirqaMlrTransferWorkflow.Phase.AWAITING_REGISTRATION, flow.phase)
        val configure = flow.observeRegistration(true, 7) as CirqaMlrTransferWorkflow.Decision.Configure
        assertEquals(7, configure.routingHandle)
        assertEquals(0x12345678L, configure.transferHandle)
        assertArrayEquals(byteArrayOf(7, 0, 0, 0x78, 0x56, 0x34, 0x12), configure.value)
        assertFalse(flow.routesTransferData(7))
        assertEquals(CirqaMlrTransferWorkflow.Decision.Configured, flow.observeConfigureResponse(true))
        assertTrue(flow.routesTransferData(7))
        assertFalse(flow.routesTransferData(8))
        flow.completeTransfer()
        assertEquals(CirqaMlrTransferWorkflow.Phase.IDLE, flow.phase)
        assertNull(flow.routingHandle)
    }

    @Test fun rejectsBadHandlesAndRegistrationOrConfigureFailures() {
        val invalidTransfer = CirqaMlrTransferWorkflow()
        assertEquals(
            CirqaMlrTransferWorkflow.Decision.Failed(CirqaMlrTransferWorkflow.Failure.INVALID_TRANSFER_HANDLE),
            invalidTransfer.beginPull(0),
        )
        val rejectedRegistration = CirqaMlrTransferWorkflow()
        rejectedRegistration.beginPull(1)
        assertEquals(
            CirqaMlrTransferWorkflow.Decision.Failed(CirqaMlrTransferWorkflow.Failure.REGISTRATION_REJECTED),
            rejectedRegistration.observeRegistration(false, null),
        )
        val invalidRoute = CirqaMlrTransferWorkflow()
        invalidRoute.beginPull(1)
        assertEquals(
            CirqaMlrTransferWorkflow.Decision.Failed(CirqaMlrTransferWorkflow.Failure.INVALID_ROUTING_HANDLE),
            invalidRoute.observeRegistration(true, 0),
        )
        val failedConfigure = CirqaMlrTransferWorkflow()
        failedConfigure.beginPull(1)
        failedConfigure.observeRegistration(true, 1)
        assertEquals(
            CirqaMlrTransferWorkflow.Decision.Failed(CirqaMlrTransferWorkflow.Failure.CONFIGURATION_REJECTED),
            failedConfigure.observeConfigureResponse(false),
        )
        assertFalse(failedConfigure.routesTransferData(1))
    }

    @Test fun ignoresDuplicatePullsWhileAFileTransferIsInFlight() {
        val flow = CirqaMlrTransferWorkflow()
        flow.beginPull(1)
        assertEquals(CirqaMlrTransferWorkflow.Decision.Ignore, flow.beginPull(2))
    }
}
