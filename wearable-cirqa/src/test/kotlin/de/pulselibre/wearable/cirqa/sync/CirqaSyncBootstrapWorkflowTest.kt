package de.pulselibre.wearable.cirqa.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CirqaSyncBootstrapWorkflowTest {
    @Test fun waitsForVerifiedSyncAndHandleThenPlansSetupExactlyOnce() {
        val workflow = CirqaSyncBootstrapWorkflow()
        val ids = CirqaSyncRequestIdSequence(3)
        assertNull(workflow.planIfReady(syncAccepted = false, handleAvailable = true, requestIds = ids))
        assertNull(workflow.planIfReady(syncAccepted = true, handleAvailable = false, requestIds = ids))
        assertEquals(
            CirqaSyncBootstrapWorkflow.RequestPlan(3, 4, 5, 2),
            workflow.planIfReady(syncAccepted = true, handleAvailable = true, requestIds = ids),
        )
        assertNull(workflow.planIfReady(syncAccepted = true, handleAvailable = true, requestIds = ids))
        assertEquals(6, ids.next())
    }

    @Test fun resetAllowsPlanningForANewSession() {
        val workflow = CirqaSyncBootstrapWorkflow()
        val ids = CirqaSyncRequestIdSequence(3)
        workflow.planIfReady(true, true, ids)
        workflow.reset()
        assertEquals(CirqaSyncBootstrapWorkflow.RequestPlan(4, 5, 6, 2), workflow.planIfReady(true, true, ids))
    }
}
