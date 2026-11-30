package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaConnectionPriorityPolicyTest {
    @Test fun requestsLowPowerOnlyForAnIdleLiveRecorder() {
        assertTrue(CirqaConnectionPriorityPolicy.mayRequestLowPower(
            continuousRecordingMode = true,
            realtimeRegistrationComplete = true,
            writePending = false,
            queuedWrites = 0,
            fileTransferActive = false
        ))
    }

    @Test fun defersLowPowerWhileRegistrationWritesOrFileTransfersAreActive() {
        val idle = { recording: Boolean, registered: Boolean, writing: Boolean, queued: Int, transfer: Boolean ->
            CirqaConnectionPriorityPolicy.mayRequestLowPower(recording, registered, writing, queued, transfer)
        }
        assertFalse(idle(false, true, false, 0, false))
        assertFalse(idle(true, false, false, 0, false))
        assertFalse(idle(true, true, true, 0, false))
        assertFalse(idle(true, true, false, 1, false))
        assertFalse(idle(true, true, false, 0, true))
    }
}
