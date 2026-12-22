package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderStorageRecoveryGateTest {
    @Test
    fun failurePublishedBeforeCancellableStopPostStillBlocksModeChangeDrainRestart() {
        // Deterministic ordering from the reviewed race:
        // writer publishes fault -> main mode change removes the queued handler -> mode change requests restart.
        val recoveryRequired = true
        val restartAfterStop = true

        assertFalse(
            "drain completion must consult the durable fault decision, not just restartAfterStop",
            RecorderStorageRecoveryGate.allowsAutomaticRestartAfterDrain(recoveryRequired, restartAfterStop),
        )
    }

    @Test
    fun explicitStartAloneMayCrossRecoveryBarrier() {
        assertFalse(RecorderStorageRecoveryGate.allowsStart(recoveryRequired = true, explicitUserStart = false))
        assertTrue(RecorderStorageRecoveryGate.allowsStart(recoveryRequired = true, explicitUserStart = true))
        assertTrue(RecorderStorageRecoveryGate.allowsStart(recoveryRequired = false, explicitUserStart = false))
    }
}
