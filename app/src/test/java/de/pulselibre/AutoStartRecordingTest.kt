package de.pulselibre

import org.junit.Assert.*
import org.junit.Test

class AutoStartRecordingTest {
    private fun decide(enabled: Boolean = true, fresh: Boolean = true, perms: Boolean = true, bt: Boolean = true, running: Boolean = false) =
        AutoStartRecording.shouldStart(enabled, fresh, perms, bt, running)

    @Test fun startsWhenEnabledAndEverythingIsReady() = assertTrue(decide())
    @Test fun neverStartsWhenDisabled() = assertFalse(decide(enabled = false))
    @Test fun doesNotRestartOnRecreateOrRotation() = assertFalse(decide(fresh = false))
    @Test fun doesNotStartWithoutPermissions() = assertFalse(decide(perms = false))
    @Test fun doesNotStartWithBluetoothOff() = assertFalse(decide(bt = false))
    @Test fun doesNotStartTwiceWhenAlreadyRunning() = assertFalse(decide(running = true))
    @Test fun storageRecoveryInterlockBlocksOtherwiseHealthyAutoStart() {
        assertFalse(AutoStartRecording.shouldStart(true, true, true, true, false, storageRecoveryRequired = true))
        assertTrue("healthy sessions retain the normal opt-in autostart",
            AutoStartRecording.shouldStart(true, true, true, true, false, storageRecoveryRequired = false))
    }

    @Test fun staleRecorderFlagWithoutAliveServiceDoesNotBlockAutostart() {
        // Android force-stopped the service (app update): flag + heartbeat still look fresh, service is gone (#212).
        val alreadyRunning = AutoStartRecording.isAlreadyRunning(recorderFlagFresh = true, serviceAlive = false)
        assertFalse(alreadyRunning)
        assertTrue(AutoStartRecording.shouldStart(true, true, true, true, alreadyRunning))
    }

    @Test fun aliveServiceWithFreshFlagStillBlocksDoubleStart() {
        val alreadyRunning = AutoStartRecording.isAlreadyRunning(recorderFlagFresh = true, serviceAlive = true)
        assertTrue(alreadyRunning)
        assertFalse(AutoStartRecording.shouldStart(true, true, true, true, alreadyRunning))
    }

    private fun resume(enabled: Boolean = true, interrupted: Boolean = false, userStopped: Boolean = false,
                       sync: Boolean = false, restore: Boolean = false, perms: Boolean = true, bt: Boolean = true,
                       alive: Boolean = false) =
        AutoStartRecording.shouldResume(enabled, interrupted, userStopped, sync, restore, perms, bt, alive)

    // #1049: return to the app after Android ended the service in the background
    @Test fun resumesFullRecordingOnReturnWhenAutostartIsOn() = assertTrue(resume())
    @Test fun resumesAnInterruptedFullRecordingEvenWithAutostartOff() = assertTrue(resume(enabled = false, interrupted = true))
    @Test fun doesNotResumeWithoutAutostartOrInterruption() = assertFalse(resume(enabled = false))
    @Test fun aUserStopIsRespectedOnReturn() = assertFalse(resume(userStopped = true, interrupted = true))
    @Test fun aPausedSyncOwnsTheConnection() = assertFalse(resume(sync = true))
    @Test fun aRestoreBlocksTheResume() = assertFalse(resume(restore = true))
    @Test fun noResumeWithoutPermissionsOrBluetooth() { assertFalse(resume(perms = false)); assertFalse(resume(bt = false)) }
    @Test fun anAliveServiceIsNeverStartedTwice() = assertFalse(resume(alive = true))
    @Test fun storageRecoveryInterlockBlocksInterruptedAndOptInResume() {
        assertFalse(AutoStartRecording.shouldResume(
            enabled = true, interruptedFull = true, userStopped = false, resumeAfterSync = false,
            restoreExclusive = false, permissionsGranted = true, bluetoothOn = true, serviceAlive = false,
            storageRecoveryRequired = true,
        ))
        assertTrue("healthy interrupted recordings keep their normal resume behavior",
            AutoStartRecording.shouldResume(
                enabled = true, interruptedFull = true, userStopped = false, resumeAfterSync = false,
                restoreExclusive = false, permissionsGranted = true, bluetoothOn = true, serviceAlive = false,
            ))
    }
}
