package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecoveryGateFgsPolicyTest {
    private val src = listOf(File("src/main/java/de/pulselibre"), File("app/src/main/java/de/pulselibre"))
        .first { it.isDirectory }

    @Test fun mainActivityPassesRecoveryGateToConnectionModeAndHistoryRestart() {
        val main = File(src, "MainActivity.kt").readText()
        val mode = main.substringAfter("MainConnectionModePolicy.action(")
            .substringBefore("},\n            canConnect")
        assertTrue("connection mode must receive the durable storage recovery gate",
            mode.contains("storageRecoveryRequired = RecorderStorageRecoveryGate.isRequired(prefs)"))
        val restart = main.substringAfter("private fun restartRecordingAfterSync(): Boolean {")
            .substringBefore("if (alive) {")
        assertTrue("automatic restart after history must fail closed on recovery gate",
            restart.contains("RecorderStorageRecoveryGate.isRequired(state)") &&
                restart.contains("KEY_LIVE_RESTART_AFTER_HISTORY"))
        assertFalse("history restart must not clear or bypass the recovery gate",
            restart.contains("completeCleanClose") || restart.contains("recordCloseFailure"))
    }
}
