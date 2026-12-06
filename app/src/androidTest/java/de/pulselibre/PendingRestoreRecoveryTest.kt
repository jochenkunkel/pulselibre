package de.pulselibre

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PendingRestoreRecoveryTest {
    /** S25 06.12.: a long rollback inside Application.onCreate was killed as a startup ANR on every start. */
    @Test fun rollbackRunsOffTheCallingThreadAndReportsWhenDone() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = File(context.filesDir, ".restore-pending")
        marker.writeText("x")
        try {
            val release = CountDownLatch(1); val done = CountDownLatch(1)
            val caller = Thread.currentThread(); var worker: Thread? = null
            PendingRestoreRecovery.start(context) { worker = Thread.currentThread(); release.await(10, TimeUnit.SECONDS); done.countDown() }
            assertTrue("start must return while the rollback is still running", PendingRestoreRecovery.isRunning)
            release.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            for (i in 0 until 100) { if (!PendingRestoreRecovery.isRunning) break; Thread.sleep(20) }
            assertFalse(PendingRestoreRecovery.isRunning)
            assertTrue(worker != null && worker !== caller)
            assertNull(PendingRestoreRecovery.failed)
        } finally { marker.delete() }
    }

    @Test fun nothingStartsWithoutAPendingRestore() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.filesDir, ".restore-pending").delete()
        var calls = 0
        PendingRestoreRecovery.start(context) { calls++ }
        Thread.sleep(100)
        assertEquals(0, calls); assertFalse(PendingRestoreRecovery.isRunning)
    }
}
