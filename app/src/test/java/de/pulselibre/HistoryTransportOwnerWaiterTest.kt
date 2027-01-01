package de.pulselibre

import de.pulselibre.wearable.core.WearableSessionCoordinator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class HistoryTransportOwnerWaiterTest {
    private val coordinator = WearableSessionCoordinator
    private val owners = mutableListOf<Any>()
    private val reservations = mutableListOf<WearableSessionCoordinator.Reservation>()

    @After fun cleanup() {
        reservations.forEach { candidate ->
            try { coordinator.releaseReservation(candidate) } catch (_: Exception) { }
        }
        owners.forEach { coordinator.release(it) }
        reservations.clear()
        owners.clear()
    }

    private class FakeTimeoutScheduler {
        var scheduledDelayMs: Long? = null
        var action: (() -> Unit)? = null
        var cancelled = false

        val schedule: (Long, () -> Unit) -> () -> Unit = { delayMs, timeoutAction ->
            scheduledDelayMs = delayMs
            action = timeoutAction
            cancelled = false
            { cancelled = true }
        }

        fun fire() { action?.invoke() }
    }

    private fun reserve(kind: WearableSessionCoordinator.JobKind = WearableSessionCoordinator.JobKind.HISTORY):
        WearableSessionCoordinator.Reservation {
        val reservation = requireNotNull(coordinator.reserve(kind))
        reservations += reservation
        return reservation
    }

    private fun acquire(owner: Any, kind: WearableSessionCoordinator.JobKind) {
        assertTrue(coordinator.acquire(owner, kind = kind))
        owners += owner
    }

    @Test fun nonLiveOwnerThatNeverReleasesEndsInBoundedTimeoutAndCannotResumeLater() {
        val owner = Any()
        acquire(owner, WearableSessionCoordinator.JobKind.DEVICE_STATUS)
        val history = reserve()
        val scheduler = FakeTimeoutScheduler()
        val waiter = HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
        val releases = AtomicInteger()
        val timeouts = AtomicInteger()

        val readiness = waiter.awaitOwnerRelease(history, { releases.incrementAndGet() }, { timeouts.incrementAndGet() })

        assertEquals(WearableSessionCoordinator.ReservationReadiness.WAITING, readiness)
        assertEquals(120_000L, scheduler.scheduledDelayMs)
        assertEquals(0, releases.get())
        assertEquals(0, timeouts.get())

        scheduler.fire()
        assertEquals(0, releases.get())
        assertEquals(1, timeouts.get())

        // A late owner release after the timeout must not resume the abandoned admission attempt.
        coordinator.release(owner)
        owners.remove(owner)
        assertEquals(0, releases.get())
        assertEquals(1, timeouts.get())

        // The timeout is one-shot.
        scheduler.fire()
        assertEquals(0, releases.get())
        assertEquals(1, timeouts.get())
    }

    @Test fun ownerReleaseBeforeTimeoutCancelsTimerAndContinuesExactlyOnce() {
        val owner = Any()
        acquire(owner, WearableSessionCoordinator.JobKind.DEVICE_STATUS)
        val history = reserve()
        val scheduler = FakeTimeoutScheduler()
        val releases = AtomicInteger()
        val timeouts = AtomicInteger()

        val readiness = HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
            .awaitOwnerRelease(history, { releases.incrementAndGet() }, { timeouts.incrementAndGet() })
        assertEquals(WearableSessionCoordinator.ReservationReadiness.WAITING, readiness)

        coordinator.release(owner)
        owners.remove(owner)
        assertEquals(1, releases.get())
        assertEquals(0, timeouts.get())
        assertTrue("pending timeout must be cancelled on owner release", scheduler.cancelled)

        // Even an already queued timeout callback is ignored after release.
        scheduler.fire()
        assertEquals(1, releases.get())
        assertEquals(0, timeouts.get())
    }

    @Test fun freeOwnerContinuesSynchronouslyWithoutSchedulingTimeout() {
        val history = reserve()
        val scheduler = FakeTimeoutScheduler()
        val releases = AtomicInteger()
        val timeouts = AtomicInteger()

        val readiness = HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
            .awaitOwnerRelease(history, { releases.incrementAndGet() }, { timeouts.incrementAndGet() })

        assertEquals(WearableSessionCoordinator.ReservationReadiness.READY, readiness)
        assertEquals(1, releases.get())
        assertEquals(0, timeouts.get())
        assertNull(scheduler.scheduledDelayMs)
    }

    @Test fun staleReservationNeitherSchedulesTimeoutNorResumes() {
        val history = reserve()
        coordinator.releaseReservation(history)
        val scheduler = FakeTimeoutScheduler()
        val releases = AtomicInteger()
        val timeouts = AtomicInteger()

        val readiness = HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
            .awaitOwnerRelease(history, { releases.incrementAndGet() }, { timeouts.incrementAndGet() })

        assertEquals(WearableSessionCoordinator.ReservationReadiness.STALE, readiness)
        assertEquals(0, releases.get())
        assertEquals(0, timeouts.get())
        assertNull(scheduler.scheduledDelayMs)
        scheduler.fire()
        assertEquals(0, timeouts.get())
    }

    @Test fun timeoutNeverForceReleasesForeignOwnerAndAllowsARetry() {
        val foreignOwner = Any()
        acquire(foreignOwner, WearableSessionCoordinator.JobKind.DEVICE_STATUS)
        val first = reserve()
        val scheduler = FakeTimeoutScheduler()
        val firstReleases = AtomicInteger()
        val firstTimeouts = AtomicInteger()
        val firstWaiter = HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
        firstWaiter.awaitOwnerRelease(first, { firstReleases.incrementAndGet() }, { firstTimeouts.incrementAndGet() })
        scheduler.fire()
        assertEquals(1, firstTimeouts.get())
        assertEquals(WearableSessionCoordinator.JobKind.DEVICE_STATUS, coordinator.snapshot().ownerKind)
        assertTrue("timeout must not release the foreign BLE owner", coordinator.holder() != null)

        // Caller cleanup releases only its own reservation; a fresh attempt can then reserve and wait again.
        coordinator.releaseReservation(first)
        val second = reserve()
        val secondScheduler = FakeTimeoutScheduler()
        val secondReleases = AtomicInteger()
        val secondTimeouts = AtomicInteger()
        HistoryTransportOwnerWaiter(120_000L, secondScheduler.schedule).awaitOwnerRelease(
            second,
            { secondReleases.incrementAndGet() },
            { secondTimeouts.incrementAndGet() },
        )
        assertEquals(0, secondReleases.get())
        assertTrue(secondScheduler.scheduledDelayMs == 120_000L)
        coordinator.release(foreignOwner)
        owners.remove(foreignOwner)
        assertEquals(1, secondReleases.get())
        assertEquals(0, secondTimeouts.get())
        assertEquals(0, firstReleases.get())
        assertEquals(1, firstTimeouts.get())
    }

    @Test fun cancellingReservationDuringWaitWakesOnceAndCancelsTimeout() {
        val owner = Any()
        acquire(owner, WearableSessionCoordinator.JobKind.DEVICE_STATUS)
        val history = reserve()
        val scheduler = FakeTimeoutScheduler()
        val releases = AtomicInteger()
        val timeouts = AtomicInteger()
        val waiter = HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
        assertEquals(
            WearableSessionCoordinator.ReservationReadiness.WAITING,
            waiter.awaitOwnerRelease(history, { releases.incrementAndGet() }, { timeouts.incrementAndGet() }),
        )

        // Abort/Activity teardown releases the pending reservation; the blocked waiter must wake once.
        coordinator.releaseReservation(history)
        assertEquals(1, releases.get())
        assertEquals(0, timeouts.get())
        assertTrue("aborted waiter must cancel its timeout", scheduler.cancelled)
        scheduler.fire()
        coordinator.release(owner)
        owners.remove(owner)
        assertEquals(1, releases.get())
        assertEquals(0, timeouts.get())
    }

    @Test fun competingForeignOwnerCannotStealTransportWhileHistoryReservationWaits() {
        val firstOwner = Any()
        acquire(firstOwner, WearableSessionCoordinator.JobKind.DEVICE_STATUS)
        val history = reserve()
        val scheduler = FakeTimeoutScheduler()
        val releases = AtomicInteger()
        val waiter = HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
        assertEquals(
            WearableSessionCoordinator.ReservationReadiness.WAITING,
            waiter.awaitOwnerRelease(history, { releases.incrementAndGet() }, { }),
        )
        coordinator.release(firstOwner)
        owners.remove(firstOwner)
        assertEquals(1, releases.get())

        val competingOwner = Any()
        assertTrue("foreign owner must be rejected while accepted history is pending",
            !coordinator.acquire(competingOwner, kind = WearableSessionCoordinator.JobKind.PAIRING))
        val historyGattOwner = Any()
        assertTrue(coordinator.withReservation(history) { coordinator.acquire(historyGattOwner) })
        owners += historyGattOwner
        assertEquals(WearableSessionCoordinator.JobKind.HISTORY, coordinator.snapshot().ownerKind)
    }

    @Test fun concurrentOwnerReleaseAndTimeoutProduceExactlyOneOutcome() {
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            repeat(25) {
                val owner = Any()
                acquire(owner, WearableSessionCoordinator.JobKind.DEVICE_STATUS)
                val history = reserve()
                val scheduler = FakeTimeoutScheduler()
                val releases = AtomicInteger()
                val timeouts = AtomicInteger()
                HistoryTransportOwnerWaiter(120_000L, scheduler.schedule)
                    .awaitOwnerRelease(history, { releases.incrementAndGet() }, { timeouts.incrementAndGet() })
                val start = CountDownLatch(1)
                val done = CountDownLatch(2)
                executor.execute {
                    start.await()
                    scheduler.fire()
                    done.countDown()
                }
                executor.execute {
                    start.await()
                    coordinator.release(owner)
                    done.countDown()
                }
                owners.remove(owner)
                start.countDown()
                assertTrue("race participants did not finish", done.await(2, TimeUnit.SECONDS))
                assertEquals("exactly one of release/timeout must win", 1, releases.get() + timeouts.get())
                coordinator.releaseReservation(history)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun releaseRacingWithTimerSetupCancelsLateTimeoutHandle() {
        val owner = Any()
        acquire(owner, WearableSessionCoordinator.JobKind.DEVICE_STATUS)
        val history = reserve()
        val scheduled = CountDownLatch(1)
        val allowScheduleReturn = CountDownLatch(1)
        val releases = AtomicInteger()
        val timeouts = AtomicInteger()
        val cancelled = AtomicInteger()
        val timeoutAction = AtomicReference<(() -> Unit)?>()
        var worker: Thread? = null
        try {
            val waiter = HistoryTransportOwnerWaiter(120_000L) { _, action ->
                timeoutAction.set(action)
                scheduled.countDown()
                val allowed = allowScheduleReturn.await(2, TimeUnit.SECONDS)
                assertTrue("schedule timeout was not released", allowed)
                val cancelHandle: () -> Unit = { cancelled.incrementAndGet() }
                cancelHandle
            }
            worker = Thread {
                waiter.awaitOwnerRelease(history, { releases.incrementAndGet() }, { timeouts.incrementAndGet() })
            }
            worker.start()
            assertTrue(scheduled.await(2, TimeUnit.SECONDS))

            // Owner releases while scheduleTimeout is still returning: the timeout must be cancelled immediately.
            coordinator.release(owner)
            owners.remove(owner)
            assertEquals(1, releases.get())
            allowScheduleReturn.countDown()
            worker.join(2_000L)
            assertTrue("waiter thread did not finish", !worker.isAlive)
            assertEquals(1, cancelled.get())
            assertEquals(0, timeouts.get())

            timeoutAction.get()?.invoke()
            assertEquals(1, releases.get())
            assertEquals(0, timeouts.get())
        } finally {
            allowScheduleReturn.countDown()
            worker?.join(2_000L)
        }
    }
}
