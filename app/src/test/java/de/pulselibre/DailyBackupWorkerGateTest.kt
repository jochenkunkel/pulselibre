package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #1151: the full live recording holds the BLE session all night; a nightly backup must not depend on it. */
class DailyBackupWorkerGateTest {
    private val source = File("src/main/java/de/pulselibre/DailyBackupWorker.kt").readText()

    @Test fun nightlyBackupDoesNotRequireTheBleSession() {
        assertFalse(source.contains("CirqaBleSessionGate"))
        assertFalse(source.contains("WearableSessionCoordinator"))
    }

    @Test fun aRunningRestoreStillBlocksTheBackup() {
        assertTrue(source.contains("RestoreQuiescenceGate.isExclusive()"))
    }
}
