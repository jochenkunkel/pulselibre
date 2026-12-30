package de.pulselibre

import de.pulselibre.wearable.core.WearableSessionCoordinator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AP3.1 reproduction of the History/maintenance/BLE ownership conflict using production components.
 * The maintenance wait timeout is shortened from MainActivity.HISTORY_MAINTENANCE_WAIT_MS (3 min) to keep
 * the JVM test fast; maintenance, reservations, coordinator admission and live reconnect deferral are real.
 */
class HistoryMaintenanceReservationTest {
    private val coordinator = WearableSessionCoordinator
    private val owners = mutableListOf<Any>()
    private val reservations = mutableListOf<WearableSessionCoordinator.Reservation>()
    private val leases = mutableListOf<DashboardWorkerWatch.HistoricalSyncLease>()

    @After fun cleanup() {
        reservations.forEach { try { coordinator.releaseReservation(it) } catch (_: Exception) { } }
        reservations.clear()
        leases.forEach { try { it.release() } catch (_: Exception) { } }
        leases.clear()
        owners.forEach { try { coordinator.release(it) } catch (_: Exception) { } }
        owners.clear()
        DashboardWorkerWatch.awaitMaintenanceIdle(2_000L)
        DashboardWorkerWatch.consumeDeferredMaintenanceRequest()
    }

    @Test fun runningMaintenanceAndAcceptedHistoryBlockLiveRestartUntilTimeoutReleasesAdmission() {
        val maintenanceStarted = CountDownLatch(1)
        val releaseMaintenance = CountDownLatch(1)
        val historyWaitStarted = CountDownLatch(1)
        val historyWaitFinished = CountDownLatch(1)
        val historyWaitSucceeded = AtomicBoolean(false)
        var historyLease: DashboardWorkerWatch.HistoricalSyncLease? = null
        var historyReservation: WearableSessionCoordinator.Reservation? = null
        try {
            // 1. A real maintenance run is active and blocked in its task.
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("campaign04-reproduction") {
                maintenanceStarted.countDown()
                assertTrue(releaseMaintenance.await(5, TimeUnit.SECONDS))
            })
            assertTrue("maintenance task must start", maintenanceStarted.await(2, TimeUnit.SECONDS))

            // 2. A live recorder already owns the BLE transport.
            val liveOwner = Any()
            assertTrue(coordinator.acquire(liveOwner, kind = WearableSessionCoordinator.JobKind.LIVE))
            owners += liveOwner

            // 3. A manual History request is admitted: BLE reservation + maintenance reservation.
            historyReservation = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))
            reservations += historyReservation
            historyLease = DashboardWorkerWatch.reserveHistoricalSync()
            leases += historyLease
            assertEquals(WearableSessionCoordinator.JobKind.HISTORY, coordinator.snapshot().reservedKind)
            assertTrue("maintenance stays busy and retains the single slot", DashboardWorkerWatch.isMaintenanceBusy())

            // Repeated/new maintenance is skipped while the history reservation is active and marked deferred.
            assertFalse(DashboardWorkerWatch.runMaintenanceOnce("campaign04-deferred") {
                throw AssertionError("maintenance must not start during history admission")
            })
            assertTrue("deferred maintenance marker is visible once", DashboardWorkerWatch.consumeDeferredMaintenanceRequest())
            assertFalse(DashboardWorkerWatch.consumeDeferredMaintenanceRequest())

            // 4. The History request waits for maintenance (shortened timeout, same real waiter).
            val historyWait = Thread({
                historyWaitStarted.countDown()
                historyWaitSucceeded.set(DashboardWorkerWatch.awaitMaintenanceIdle(250L))
                historyWaitFinished.countDown()
            }, "campaign04-history-maintenance-wait")
            historyWait.start()
            assertTrue("history wait thread starts", historyWaitStarted.await(2, TimeUnit.SECONDS))

            // 5. Another BLE job cannot enter while the accepted History reservation waits.
            assertFalse("new BLE job is rejected while History reserves admission",
                coordinator.acquire(Any(), kind = WearableSessionCoordinator.JobKind.DEVICE_STATUS))
            assertTrue(coordinator.isBusy())

            // 6. The existing live recorder loses its connection and requests a live restart.
            var liveRestartCount = 0
            val restartedLiveOwner = Any()
            val deferredLiveRestart = coordinator.whenAvailable {
                liveRestartCount++
                assertTrue(coordinator.acquire(restartedLiveOwner, kind = WearableSessionCoordinator.JobKind.LIVE))
            }
            coordinator.release(liveOwner)
            owners.remove(liveOwner)
            assertTrue("live restart is deferred while History holds admission", deferredLiveRestart)
            assertEquals("live restart must not race the reserved History job", 0, liveRestartCount)

            // Maintenance still continues; History wait runs into its bounded timeout.
            assertTrue("History maintenance wait finishes", historyWaitFinished.await(2, TimeUnit.SECONDS))
            assertFalse("History wait times out while maintenance is still running", historyWaitSucceeded.get())
            assertTrue("maintenance continues after the History timeout", DashboardWorkerWatch.isMaintenanceBusy())
            assertEquals("live restart remains blocked while History still holds its reservation", 0, liveRestartCount)

            // 7. MainActivity timeout cleanup releases both reservations; live recovery runs immediately.
            historyLease.release()
            coordinator.releaseReservation(historyReservation)
            reservations.remove(historyReservation)
            leases.remove(historyLease)
            assertEquals("live restart runs after History releases admission", 1, liveRestartCount)
            assertEquals(WearableSessionCoordinator.JobKind.LIVE, coordinator.snapshot().ownerKind)

            // 8. Maintenance finishes; both sides can recover according to their contract.
            releaseMaintenance.countDown()
            assertTrue("maintenance becomes idle", DashboardWorkerWatch.awaitMaintenanceIdle(2_000L))
            coordinator.release(restartedLiveOwner)
            owners.remove(restartedLiveOwner)

            val retryLease = DashboardWorkerWatch.reserveHistoricalSync()
            leases += retryLease
            val retryReservation = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))
            reservations += retryReservation
            assertTrue("a later History retry sees maintenance idle", DashboardWorkerWatch.awaitMaintenanceIdle(200L))
            val historyGattOwner = Any()
            assertTrue(coordinator.withReservation(retryReservation) {
                coordinator.acquire(historyGattOwner, kind = WearableSessionCoordinator.JobKind.HISTORY)
            })
            owners += historyGattOwner
            assertEquals(WearableSessionCoordinator.JobKind.HISTORY, coordinator.snapshot().ownerKind)
            coordinator.release(historyGattOwner)
            owners.remove(historyGattOwner)
            retryLease.release()
            leases.remove(retryLease)
            coordinator.releaseReservation(retryReservation)
            reservations.remove(retryReservation)

            // 9. All reservations are released: a fresh maintenance run is accepted again.
            assertTrue("coordinator has no stale owner or reservation", coordinator.snapshot() ==
                WearableSessionCoordinator.Snapshot(null, null, null, null, false))
            val after = CountDownLatch(1)
            assertTrue(DashboardWorkerWatch.runMaintenanceOnce("campaign04-after-release") { after.countDown() })
            assertTrue("follow-up maintenance runs after full release", after.await(2, TimeUnit.SECONDS))
        } finally {
            releaseMaintenance.countDown()
            historyLease?.release()
            historyReservation?.let { try { coordinator.releaseReservation(it) } catch (_: Exception) { } }
            DashboardWorkerWatch.awaitMaintenanceIdle(2_000L)
            DashboardWorkerWatch.consumeDeferredMaintenanceRequest()
        }
    }
}
