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
            val acquired = if (reservation == null) coordinator.acquire(owner) else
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
        assertTrue(acquire(live))

        // This is the deterministic race: history is accepted before its DB-maintenance wait,
        // while the existing live transport is allowed to continue until explicit handover.
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        assertTrue(coordinator.holder() != null)
        assertFalse(coordinator.acquire(Any())) // a live/reconnect start cannot steal admission

        coordinator.release(live)
        assertTrue(coordinator.withReservation(history) { acquire(historyGatt) })
        assertEquals(history.id to history.kind, coordinator.reservedJob())
        assertFalse(coordinator.acquire(Any()))
        coordinator.releaseReservation(history)
        coordinator.release(historyGatt)
        assertNull(coordinator.reservedJob())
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

    @Test fun duplicateHistoryAndStatusOrSettingsJobsCannotStartBesideAcceptedHistory() {
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        assertNull(coordinator.reserve(WearableSessionCoordinator.JobKind.MANUAL_SYNC))
        assertFalse(coordinator.acquire(Any())) // status, pairing, settings, reconnect all use the same gate
        coordinator.releaseReservation(history)
        assertNull(coordinator.reservedJob())
    }

    @Test fun releasedReservationCannotAuthorizeLateCallbackOrClaim() {
        val stale = reserve(WearableSessionCoordinator.JobKind.HISTORY)
        coordinator.releaseReservation(stale)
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

    @Test fun fakeTransportReproducesHistoryMaintenanceWaitAndOrderedLiveHandover() {
        val transport = FakeBleTransport(coordinator)
        val existingLive = Any()
        val waitingLive = Any()
        val historyGatt = Any()
        assertTrue(transport.start(existingLive))

        var maintenanceBusy = true
        val history = reserve(WearableSessionCoordinator.JobKind.HISTORY) // accepted before maintenance wait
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

    private fun acquire(owner: Any): Boolean = coordinator.acquire(owner).also { if (it) owners += owner }
}
