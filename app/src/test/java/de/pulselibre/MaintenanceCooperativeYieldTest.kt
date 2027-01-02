package de.pulselibre

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic AP15.3 probe: payload-free wait lease, safe yield signal, cancellation and follow-up fairness. */
class MaintenanceCooperativeYieldTest {
    private val leases = mutableListOf<DashboardWorkerWatch.MaintenanceWaitLease>()

    @After fun cleanup() {
        leases.forEach { try { it.release() } catch (_: Exception) { } }
        leases.clear()
        DashboardWorkerWatch.awaitMaintenanceIdle(2_000L)
        DashboardWorkerWatch.consumeDeferredMaintenanceRequest()
        DashboardWorkerWatch.resetMaintenanceYieldForTest()
    }

    private fun waitLease(): DashboardWorkerWatch.MaintenanceWaitLease =
        DashboardWorkerWatch.beginHistoryMaintenanceWait().also { leases += it }

    @Test fun waitLeaseSignalsOnlyWhileActiveAndReleaseIsIdempotent() {
        assertFalse(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
        assertFalse(DashboardWorkerWatch.maintenanceShouldYield())

        val first = waitLease()
        val second = waitLease()
        assertTrue(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
        assertTrue(DashboardWorkerWatch.maintenanceShouldYield())
        assertTrue(DashboardWorkerWatch.maintenanceShouldYield())

        first.release()
        first.release()
        assertTrue(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
        second.release()
        assertFalse(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
        assertFalse(DashboardWorkerWatch.maintenanceShouldYield())
    }

    @Test fun timeoutOrCancelledWaitClearsSignalWithoutClosingRunningMaintenance() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("ap153-signal-cancel") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val lease = waitLease()
            assertTrue(DashboardWorkerWatch.maintenanceShouldYield())
            // Bounded History wait can time out and release its lease while maintenance is still running.
            assertFalse(DashboardWorkerWatch.awaitMaintenanceIdle(40L))
            lease.release()
            assertFalse(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
            assertFalse(DashboardWorkerWatch.maintenanceShouldYield())
            assertTrue("maintenance keeps its slot after wait timeout", DashboardWorkerWatch.isMaintenanceBusy())
            release.countDown()
            assertTrue(DashboardWorkerWatch.awaitMaintenanceIdle(2_000L))
        } finally {
            release.countDown()
            DashboardWorkerWatch.awaitMaintenanceIdle(2_000L)
        }
    }

    @Test fun protectedFollowUpCannotYieldAgainDespiteRepeatedHistoryWaits() {
        val firstEntered = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val firstSawSignal = AtomicBoolean(false)
        try {
            val waitLease = waitLease()
            assertTrue(DashboardWorkerWatch.maintenanceShouldYield())
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("ap153-yield-once") {
                firstEntered.countDown()
                firstRelease.await(5, TimeUnit.SECONDS)
                firstSawSignal.set(DashboardWorkerWatch.maintenanceShouldYield())
                if (firstSawSignal.get()) DashboardWorkerWatch.markMaintenanceYielded()
            })
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            firstRelease.countDown()
            assertTrue(DashboardWorkerWatch.awaitMaintenanceIdle(2_000L))
            assertTrue("first chain sees the wait signal", firstSawSignal.get())

            // The History wait lease is still active (for example a repeated/new request): immediate follow-up
            // must still make progress and cannot be yielded again by the same wait signal.
            assertTrue(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
            assertFalse("follow-up run is protected from another yield", DashboardWorkerWatch.maintenanceShouldYield())
            val secondSawSignal = AtomicBoolean(true)
            val secondEntered = CountDownLatch(1)
            val secondRelease = CountDownLatch(1)
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("ap153-protected-follow-up") {
                secondEntered.countDown()
                secondRelease.await(5, TimeUnit.SECONDS)
                secondSawSignal.set(DashboardWorkerWatch.maintenanceShouldYield())
            })
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
            assertFalse(DashboardWorkerWatch.maintenanceShouldYield())
            secondRelease.countDown()
            assertTrue(DashboardWorkerWatch.awaitMaintenanceIdle(2_000L))
            assertFalse("protected follow-up never yields", secondSawSignal.get())

            // Only the next maintenance chain may see the still-active wait signal again.
            assertTrue(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
            assertTrue(DashboardWorkerWatch.maintenanceShouldYield())
            val thirdSawSignal = AtomicBoolean(false)
            val thirdEntered = CountDownLatch(1)
            val thirdRelease = CountDownLatch(1)
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("ap153-next-chain") {
                thirdEntered.countDown()
                thirdRelease.await(5, TimeUnit.SECONDS)
                thirdSawSignal.set(DashboardWorkerWatch.maintenanceShouldYield())
                if (thirdSawSignal.get()) DashboardWorkerWatch.markMaintenanceYielded()
            })
            assertTrue(thirdEntered.await(2, TimeUnit.SECONDS))
            thirdRelease.countDown()
            assertTrue(DashboardWorkerWatch.awaitMaintenanceIdle(2_000L))
            assertTrue(thirdSawSignal.get())
            waitLease.release()
            assertFalse(DashboardWorkerWatch.isHistoryWaitingForMaintenance())
        } finally {
            firstRelease.countDown()
            DashboardWorkerWatch.awaitMaintenanceIdle(2_000L)
        }
    }
}
