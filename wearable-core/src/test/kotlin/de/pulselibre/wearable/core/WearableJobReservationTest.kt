package de.pulselibre.wearable.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearableJobReservationTest {
    private val coordinator = WearableSessionCoordinator
    private val reservations = mutableListOf<WearableSessionCoordinator.Reservation>()
    private val owners = mutableListOf<Any>()

    private class FakeBleTransport(private val coordinator: WearableSessionCoordinator) {
        private var connectedOwner: Any? = null
        val history = mutableListOf<String>()

        fun start(owner: Any, reservation: WearableSessionCoordinator.Reservation? = null): Boolean {
            val acquired = if (reservation == null) coordinator.acquire(owner, kind = WearableSessionCoordinator.JobKind.LIVE) else
                coordinator.withReservation(reservation) { coordinator.acquire(owner) }
            if (acquired) {
                check(connectedOwner == null) { "fake GATT overlap" }
                connectedOwner = owner
                history += "start"
            }
            return acquired
        }

        fun close(owner: Any) {
            if (connectedOwner === owner) {
                connectedOwner = null
                history += "close"
                coordinator.release(owner)
            }
        }
    }

    @After fun cleanup() {
        owners.forEach(coordinator::release)
        reservations.forEach(coordinator::releaseReservation)
    }

    @Test fun acceptedHistoryBlocksLiveWhileItWaitsForMaintenanceAndClaimsAfterLiveCloses() {
        val live = Any()
        val historyGatt = Any()
        assertTrue(acquire(live, WearableSessionCoordinator.JobKind.LIVE))

        // This is the deterministic race: history is accepted before its DB-maintenance wait,
        // while the existing live transport is allowed to continue until explicit handover.
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        assertTrue(coordinator.holder() != null)
        assertEquals(history.id, coordinator.snapshot().reservationId)
        assertEquals(WearableSessionCoordinator.JobKind.HISTORY, coordinator.snapshot().reservedKind)
        assertNull(coordinator.reserve(WearableSessionCoordinator.JobKind.MANUAL_SYNC)) // duplicate is rejected before transport starts
        assertFalse(coordinator.acquire(Any())) // a live/reconnect start cannot steal admission

        coordinator.release(live)
        assertTrue(coordinator.withReservation(history) { acquire(historyGatt) })
        assertEquals(history.id to history.kind, coordinator.reservedJob())
        assertFalse(coordinator.acquire(Any()))
        coordinator.releaseReservation(history)
        coordinator.release(historyGatt)
        assertNull(coordinator.reservedJob())
    }

    @Test fun pendingHistoryDuringDatabaseMaintenanceRejectsNewLiveGattStart() {
        val transport = FakeBleTransport(coordinator)
        val acceptedHistory = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        assertNull(coordinator.holder()) // accepted, waiting before any history GATT connection
        assertFalse(transport.start(Any())) // live service start arrives during that wait
        assertTrue(transport.history.isEmpty())

        val historyGatt = Any()
        assertTrue(transport.start(historyGatt, acceptedHistory))
        assertEquals(listOf("start"), transport.history)
        coordinator.releaseReservation(acceptedHistory)
        transport.close(historyGatt)
        assertEquals(listOf("start", "close"), transport.history)
    }

    @Test fun historyWaitsForExistingShortGattOwnerAndThenClaimsSameReservation() {
        val statusOwner = Any()
        assertTrue(acquire(statusOwner, WearableSessionCoordinator.JobKind.DEVICE_STATUS))
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        var starts = 0
        var historyOwner: Any? = null

        val readiness = coordinator.whenReservationOwnerReleased(history) {
            val candidate = Any()
            assertTrue(coordinator.withReservation(history) { coordinator.acquire(candidate) })
            historyOwner = candidate
            starts++
        }
        assertEquals(WearableSessionCoordinator.ReservationReadiness.WAITING, readiness)
        assertEquals(0, starts)
        assertEquals(WearableSessionCoordinator.JobKind.DEVICE_STATUS, coordinator.snapshot().ownerKind)

        coordinator.release(statusOwner)
        owners.remove(statusOwner)
        assertEquals(1, starts)
        assertEquals(WearableSessionCoordinator.JobKind.HISTORY, coordinator.snapshot().ownerKind)
        assertEquals(history.id, coordinator.snapshot().reservationId)

        coordinator.releaseReservation(history)
        coordinator.release(historyOwner!!)
        assertTrue(coordinator.isAvailable())
    }

    @Test fun historyWaitsForPairingJobAndStartsAfterBondOwnerReleases() {
        val pairingOwner = Any()
        assertTrue(acquire(pairingOwner, WearableSessionCoordinator.JobKind.PAIRING))
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        var historyStarts = 0
        var historyOwner: Any? = null
        assertEquals(WearableSessionCoordinator.ReservationReadiness.WAITING,
            coordinator.whenReservationOwnerReleased(history) {
                val candidate = Any()
                assertTrue(coordinator.withReservation(history) { coordinator.acquire(candidate) })
                historyOwner = candidate
                historyStarts++
            })

        coordinator.release(pairingOwner)
        owners.remove(pairingOwner)
        assertEquals(1, historyStarts)
        assertEquals(WearableSessionCoordinator.JobKind.HISTORY, coordinator.snapshot().ownerKind)
        coordinator.releaseReservation(history)
        coordinator.release(historyOwner!!)
        assertTrue(coordinator.isAvailable())
    }

    @Test fun cancellingHistoryWhileWaitingNotifiesContinuationForLeaseCleanup() {
        val statusOwner = Any()
        assertTrue(acquire(statusOwner, WearableSessionCoordinator.JobKind.DEVICE_STATUS))
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        var cancellationObserved = 0
        assertEquals(WearableSessionCoordinator.ReservationReadiness.WAITING,
            coordinator.whenReservationOwnerReleased(history) { cancellationObserved++ })

        coordinator.releaseReservation(history)
        assertEquals(1, cancellationObserved)
        assertFalse(coordinator.isAvailable()) // status GATT is still closing
        assertNull(coordinator.reservedJob())
        coordinator.release(statusOwner)
        owners.remove(statusOwner)
        assertTrue(coordinator.isAvailable())
    }

    @Test fun reconnectWaitsThroughReservedHistoryAndStartsOnceAfterHistoryCloses() {
        val statusOwner = Any()
        assertTrue(acquire(statusOwner, WearableSessionCoordinator.JobKind.DEVICE_STATUS))
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        val historyTransport = FakeBleTransport(coordinator)
        val historyOwner = Any()
        var historyStarts = 0
        var reconnectStarts = 0

        assertEquals(WearableSessionCoordinator.ReservationReadiness.WAITING,
            coordinator.whenReservationOwnerReleased(history) {
                assertTrue(historyTransport.start(historyOwner, history))
                historyStarts++
            })
        assertTrue(coordinator.whenAvailable { reconnectStarts++ })

        coordinator.release(statusOwner)
        owners.remove(statusOwner)
        assertEquals(1, historyStarts)
        assertEquals(0, reconnectStarts)

        coordinator.releaseReservation(history)
        historyTransport.close(historyOwner)
        assertEquals(1, reconnectStarts)
        assertTrue(coordinator.isAvailable())
    }

    @Test fun simultaneousTransportClaimsProduceOneOwner() {
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        val contenders = 12
        val start = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(contenders)
        val successfulClaims = java.util.concurrent.atomic.AtomicInteger()
        val winner = java.util.concurrent.atomic.AtomicReference<Any?>()

        repeat(contenders) {
            Thread {
                try {
                    start.await()
                    val candidate = Any()
                    val acquired = coordinator.withReservation(history) { coordinator.acquire(candidate) }
                    if (acquired) {
                        successfulClaims.incrementAndGet()
                        winner.set(candidate) // retain the owner until every competing attempt has completed
                    }
                } finally {
                    finished.countDown()
                }
            }.start()
        }

        start.countDown()
        assertTrue("transport claim contenders did not finish", finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, successfulClaims.get())
        coordinator.release(winner.get()!!)
        coordinator.releaseReservation(history)
        assertTrue(coordinator.isAvailable())
    }

    @Test fun reservationSurvivesTransportAttemptForRetryButBlocksCompetingStarts() {
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        val firstAttempt = Any()
        assertTrue(coordinator.withReservation(history) { acquire(firstAttempt) })
        coordinator.release(firstAttempt) // transport attempt closed; job remains admitted for retry
        assertEquals(history.id to history.kind, coordinator.reservedJob())
        assertFalse(coordinator.acquire(Any()))

        val retry = Any()
        assertTrue(coordinator.withReservation(history) { acquire(retry) })
        coordinator.releaseReservation(history) // terminal result arrived while GATT was closing
        coordinator.release(retry)
        assertNull(coordinator.reservedJob())
    }

    @Test fun cancelledHistoryKeepsAdmissionUntilActiveGattOwnerCloses() {
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        val gattOwner = Any()
        assertTrue(coordinator.withReservation(history) { acquire(gattOwner) })

        var liveResumes = 0
        coordinator.whenAvailable { liveResumes++ }
        coordinator.releaseReservation(history) // cancel arrives while the transport is still closing
        assertFalse(coordinator.isAvailable())
        assertNull(coordinator.reserve(WearableSessionCoordinator.JobKind.LIVE))
        assertEquals(0, liveResumes)

        coordinator.release(gattOwner) // GATT owner confirms its close path
        owners.remove(gattOwner)
        assertTrue(coordinator.isAvailable())
        assertEquals(1, liveResumes)
        val next = reserve(WearableSessionCoordinator.JobKind.LIVE)
        coordinator.releaseReservation(next)
    }

    @Test fun duplicateHistoryAndStatusOrSettingsJobsCannotStartBesideAcceptedHistory() {
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        assertNull(coordinator.reserve(WearableSessionCoordinator.JobKind.MANUAL_SYNC))
        listOf(
            WearableSessionCoordinator.JobKind.LIVE,
            WearableSessionCoordinator.JobKind.RECONNECT,
            WearableSessionCoordinator.JobKind.DEVICE_STATUS,
            WearableSessionCoordinator.JobKind.CHARGE_END,
            WearableSessionCoordinator.JobKind.PAIRING,
            WearableSessionCoordinator.JobKind.SETTINGS,
            WearableSessionCoordinator.JobKind.DIAGNOSTIC,
            WearableSessionCoordinator.JobKind.MANUAL_SYNC,
        ).forEach { kind -> assertFalse("$kind entered beside history", coordinator.acquire(Any(), kind = kind)) }
        coordinator.releaseReservation(history)
        assertNull(coordinator.reservedJob())
    }

    @Test fun releasedReservationCannotAuthorizeLateCallbackOrClaim() {
        val stale = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        coordinator.releaseReservation(stale)
        assertEquals(WearableSessionCoordinator.ReservationReadiness.STALE,
            coordinator.whenReservationOwnerReleased(stale) { throw AssertionError("stale job resumed") })
        val current = reserve(WearableSessionCoordinator.JobKind.HISTORY)

        try {
            coordinator.withReservation(stale) { coordinator.acquire(Any()) }
            throw AssertionError("stale reservation unexpectedly admitted a transport")
        } catch (_: IllegalStateException) {
            // A stale timer/callback must not claim the newer request's GATT slot.
        }
        val currentOwner = Any()
        assertTrue(coordinator.withReservation(current) { acquire(currentOwner) })
        coordinator.releaseReservation(current)
        coordinator.release(currentOwner)
        assertNull(coordinator.reservedJob())
    }

    @Test fun releaseRacingWithScopedClaimFailsClosed() {
        val current = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        val owner = Any()
        val admitted = coordinator.withReservation(current) {
            coordinator.releaseReservation(current)
            acquire(owner)
        }
        assertFalse(admitted)
        assertNull(coordinator.reservedJob())
    }

    @Test fun waitingLiveStartRunsExactlyOnceAfterHistoryAndGattBothRelease() {
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        val historyOwner = Any()
        assertTrue(coordinator.withReservation(history) { acquire(historyOwner) })
        var resumed = 0
        coordinator.whenAvailable { resumed++ }
        coordinator.releaseReservation(history)
        assertEquals(0, resumed)
        coordinator.release(historyOwner)
        assertEquals(1, resumed)
    }

    @Test fun coordinatorSnapshotReportsTypedOwnerAndReservationState() {
        val status = Any()
        assertTrue(coordinator.acquire(status, kind = WearableSessionCoordinator.JobKind.DEVICE_STATUS).also {
            if (it) owners += status
        })
        val snapshot = coordinator.snapshot()
        assertEquals(WearableSessionCoordinator.JobKind.DEVICE_STATUS, snapshot.ownerKind)
        assertTrue(snapshot.transportHeld)
        assertEquals(status.javaClass.simpleName, snapshot.ownerName)
        coordinator.release(status)
        owners.remove(status)
        assertEquals(WearableSessionCoordinator.Snapshot(null, null, null, null, false), coordinator.snapshot())
    }

    @Test fun fakeTransportReproducesHistoryMaintenanceWaitAndOrderedLiveHandover() {
        val transport = FakeBleTransport(coordinator)
        val existingLive = Any()
        val waitingLive = Any()
        val historyGatt = Any()
        assertTrue(transport.start(existingLive))

        var maintenanceBusy = true
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY) // accepted before maintenance wait
        assertEquals(WearableSessionCoordinator.JobKind.LIVE, coordinator.snapshot().ownerKind)
        assertEquals(WearableSessionCoordinator.JobKind.HISTORY, coordinator.snapshot().reservedKind)
        var liveResumeRequests = 0
        coordinator.whenAvailable {
            liveResumeRequests++
            assertTrue(transport.start(waitingLive))
        }

        assertFalse(transport.start(Any())) // live/reconnect cannot enter while History waits
        assertTrue(maintenanceBusy)
        assertEquals(listOf("start"), transport.history)
        assertTrue(coordinator.holder() != null) // existing live is retained until handover

        maintenanceBusy = false
        assertFalse(maintenanceBusy)
        transport.close(existingLive)
        assertTrue(transport.start(historyGatt, history))
        assertEquals(listOf("start", "close", "start"), transport.history)
        coordinator.releaseReservation(history)
        transport.close(historyGatt)

        assertEquals(1, liveResumeRequests)
        assertEquals(listOf("start", "close", "start", "close", "start"), transport.history)
        transport.close(waitingLive)
        assertEquals(listOf("start", "close", "start", "close", "start", "close"), transport.history)
    }

    private fun reserve(kind: WearableSessionCoordinator.JobKind): WearableSessionCoordinator.Reservation {
        val value = coordinator.reserve(kind)
        assertNotNull(value)
        return value!!.also(reservations::add)
    }

    private fun acquire(
        owner: Any,
        kind: WearableSessionCoordinator.JobKind = WearableSessionCoordinator.JobKind.OTHER,
    ): Boolean = coordinator.acquire(owner, kind = kind).also { if (it) owners += owner }
}
