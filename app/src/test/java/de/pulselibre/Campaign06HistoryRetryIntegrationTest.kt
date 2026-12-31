package de.pulselibre

import de.pulselibre.ui.main.HistoryDownloadHeaderController
import de.pulselibre.wearable.core.WearableConnectionAction
import de.pulselibre.wearable.core.WearableLifecycleState
import de.pulselibre.wearable.core.WearableRetrievalPlanner
import de.pulselibre.wearable.core.WearableSessionCoordinator
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Campaign-06 integration contract across #1466, #1467 and #1470 (plus #1451/#1468/#1469 tree). */
class Campaign06HistoryRetryIntegrationTest {
    private val src = listOf(File("src/main/java/de/pulselibre"), File("app/src/main/java/de/pulselibre"))
        .first { it.isDirectory }

    @Test fun longRetryReleasesReservationAndNewLogicalRequestInvalidatesOldRetry() {
        val coordinator = WearableSessionCoordinator
        val reservations = mutableListOf<WearableSessionCoordinator.Reservation>()
        val owners = mutableListOf<Any>()
        try {
            val header = HistoryDownloadHeaderController()
            val oldGeneration = header.beginAttempt(1)
            val oldReservation = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))
            reservations += oldReservation
            var liveResumes = 0
            val liveOwner = Any()
            coordinator.whenAvailable {
                liveResumes++
                assertTrue(coordinator.acquire(liveOwner, kind = WearableSessionCoordinator.JobKind.LIVE))
            }
            val busyDelay = HistorySyncRetryPolicy.BUSY_DELAYS_MS.first()
            assertFalse("long retry releases pause and physical reservation",
                HistorySyncRetryPolicy.keepsPausedAndReservation(busyDelay))
            assertEquals("reserved band blocks live until long retry releases it", 0, liveResumes)

            coordinator.releaseReservation(oldReservation)
            reservations.remove(oldReservation)
            assertEquals("long-retry release enables immediate live reconnect", 1, liveResumes)
            assertEquals(WearableSessionCoordinator.JobKind.LIVE, coordinator.snapshot().ownerKind)
            owners += liveOwner

            val newReservation = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.MANUAL_SYNC))
            reservations += newReservation
            val newGeneration = header.beginAttempt(1)
            assertTrue("new logical request claims a fresh generation", newGeneration > oldGeneration)
            assertTrue(header.isCurrent(newGeneration))
            assertFalse("old scheduled retry is stale before admission", header.isCurrent(oldGeneration))
        } finally {
            reservations.forEach { try { coordinator.releaseReservation(it) } catch (_: Exception) { } }
            owners.forEach { try { coordinator.release(it) } catch (_: Exception) { } }
        }
    }

    @Test fun quickRetryKeepsPhysicalReservationAndPauseWhileLongRetryReleases() {
        val coordinator = WearableSessionCoordinator
        val reservations = mutableListOf<WearableSessionCoordinator.Reservation>()
        try {
            val reservation = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))
            reservations += reservation
            var liveResumes = 0
            coordinator.whenAvailable { liveResumes++ }
            assertTrue(HistorySyncRetryPolicy.keepsPausedAndReservation(HistorySyncRetryPolicy.DELAY_MS))
            assertFalse(coordinator.isAvailable())
            assertEquals(0, liveResumes)
            assertFalse(HistorySyncRetryPolicy.keepsPausedAndReservation(HistorySyncRetryPolicy.AFTER_SAVE_DELAY_MS))
            coordinator.releaseReservation(reservation)
            reservations.remove(reservation)
            assertEquals(1, liveResumes)
        } finally {
            reservations.forEach { try { coordinator.releaseReservation(it) } catch (_: Exception) { } }
        }
    }

    @Test fun recoveryGateAndUserStopRemainFailClosedAcrossIntegratedChanges() {
        val stopForGate = WearableRetrievalPlanner.connectionAction(
            WearableLifecycleState(
                appVisible = true,
                overviewSelected = true,
                backgroundDetectionEnabled = true,
                resumeAfterSync = false,
                recordingRunning = true,
                stopRequested = false,
                activityWatchRunning = false,
                visibleRealtimeRunning = false,
                serviceAlive = true,
                storageRecoveryRequired = true,
            ),
        )
        assertEquals(WearableConnectionAction.STOP, stopForGate)
        assertFalse("explicit user stop blocks automatic full-recording resume",
            AutoStartRecording.shouldResume(
                enabled = true, interruptedFull = true, userStopped = true, resumeAfterSync = false,
                restoreExclusive = false, permissionsGranted = true, bluetoothOn = true, serviceAlive = false,
                storageRecoveryRequired = false,
            ))
        assertFalse("paused History sync marker keeps resume suppressed",
            AutoStartRecording.shouldResume(
                enabled = true, interruptedFull = true, userStopped = false, resumeAfterSync = true,
                restoreExclusive = false, permissionsGranted = true, bluetoothOn = true, serviceAlive = false,
                storageRecoveryRequired = false,
            ))
        assertFalse("storage recovery gate blocks automatic resume",
            AutoStartRecording.shouldResume(
                enabled = true, interruptedFull = true, userStopped = false, resumeAfterSync = false,
                restoreExclusive = false, permissionsGranted = true, bluetoothOn = true, serviceAlive = false,
                storageRecoveryRequired = true,
            ))
    }

    @Test fun integratedMainActivityKeepsLogicalGenerationAndTimeoutContracts() {
        val main = File(src, "MainActivity.kt").readText()
        val run = main.substringAfter("private fun runHistoricalDownload(")
            .substringBefore("private fun recordHistoricalSyncResult")
        assertTrue("new logical generation is claimed only after successful reservation and before waits",
            run.indexOf("val acceptedReservation =") in 0 until run.indexOf("val gen = requestedGeneration ?: historyDownloadHeaderController.beginAttempt(1)") &&
                run.indexOf("val gen = requestedGeneration ?: historyDownloadHeaderController.beginAttempt(1)") <
                run.indexOf("awaitMaintenanceIdle(HISTORY_MAINTENANCE_WAIT_MS)"))
        assertTrue("retries carry original logical generation explicitly",
            Regex("logicalGeneration = gen").findAll(run).count() >= 4)
        assertTrue("long retries preserve manual/automatic admission intent after interim result",
            run.contains("val manualIntent = logicalManualSync ?: manualHistoricalSyncActive") &&
                run.contains("val automaticIntent = logicalAutomaticSync ?: automaticHistoricalSyncActive") &&
                Regex("logicalManualSync = manualIntent").findAll(run).count() >= 4 &&
                Regex("logicalAutomaticSync = automaticIntent").findAll(run).count() >= 4 &&
                run.contains("reason = if (automaticIntent) WearableSyncReason.AUTOMATIC else WearableSyncReason.MANUAL"))
        assertTrue("stale callbacks are filtered before calling the caller result",
            run.contains("if (historyDownloadHeaderController.isCurrent(gen)) onResult(message)") &&
                run.contains("stale before maintenance wait completed") &&
                run.contains("stale during owner wait") &&
                run.contains("stale at transport timeout"))
        val handle = run.substringAfter("fun handleResult(message: String)").substringBefore("val operationHandle")
        val longRelease = handle.indexOf("if (delay != null && !keepPaused)")
        val releaseInLongWait = handle.indexOf("releaseHistoryReservation(acceptedReservation)", longRelease)
        assertTrue("long retry releases physical reservation before live resume",
            longRelease >= 0 && releaseInLongWait > longRelease &&
                releaseInLongWait < handle.indexOf("resumeRecordingAfterHistoryTransport(recordingWasPaused = paused)", releaseInLongWait))
        assertTrue("#1466 bounded owner waiter and timeout resume stay present",
            run.contains("HistoryTransportOwnerWaiter(") &&
                run.contains("HISTORY_TRANSPORT_WAIT_TIMEOUT_MS") &&
                run.contains("if (recordingPaused) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)") &&
                run.contains("terminal=failed,reason=bluetooth-transport-busy"))
        assertTrue("#1467 storage recovery gate remains wired to connection mode and restart",
            main.contains("storageRecoveryRequired = RecorderStorageRecoveryGate.isRequired(prefs)") &&
                main.contains("if (RecorderStorageRecoveryGate.isRequired(state))"))
        val mode = File(src, "ui/main/MainConnectionModePolicy.kt").readText()
        assertTrue(mode.contains("storageRecoveryRequired"))
        val planner = listOf(
            File("../wearable-core/src/main/kotlin/de/pulselibre/wearable/core/WearableRetrievalPlanner.kt"),
            File("wearable-core/src/main/kotlin/de/pulselibre/wearable/core/WearableRetrievalPlanner.kt"),
        ).first { it.isFile }.readText()
        assertTrue(planner.contains("storageRecoveryRequired"))
    }

    @Test fun boundedOwnerWaitTimeoutKeepsForeignOwnerAndLateReleaseOnlyWakesReAdmission() {
        val coordinator = WearableSessionCoordinator
        val reservations = mutableListOf<WearableSessionCoordinator.Reservation>()
        val owners = mutableListOf<Any>()
        try {
            val foreignOwner = Any()
            assertTrue(coordinator.acquire(foreignOwner, kind = WearableSessionCoordinator.JobKind.DEVICE_STATUS))
            owners += foreignOwner
            val first = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))
            reservations += first
            var firstScheduled: (() -> Unit)? = null
            var firstReleases = 0
            var firstTimeouts = 0
            val firstWaiter = HistoryTransportOwnerWaiter(120_000L) { _, action ->
                firstScheduled = action
                { }
            }
            assertEquals(
                WearableSessionCoordinator.ReservationReadiness.WAITING,
                firstWaiter.awaitOwnerRelease(first, { firstReleases++ }, { firstTimeouts++ }),
            )
            requireNotNull(firstScheduled).invoke()
            assertEquals("bounded wait times out exactly once", 1, firstTimeouts)
            assertEquals("timed-out wait must not resume", 0, firstReleases)
            assertEquals("timeout must not release a foreign BLE owner",
                WearableSessionCoordinator.JobKind.DEVICE_STATUS, coordinator.snapshot().ownerKind)
            assertTrue("foreign BLE owner remains held", coordinator.holder() != null)
            coordinator.releaseReservation(first)
            reservations.remove(first)

            // A fresh retry/re-admission after timeout must reserve anew and still wait for the foreign owner.
            val second = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.MANUAL_SYNC))
            reservations += second
            var secondScheduled: (() -> Unit)? = null
            var secondReleases = 0
            var secondTimeouts = 0
            val secondWaiter = HistoryTransportOwnerWaiter(120_000L) { _, action ->
                secondScheduled = action
                { }
            }
            assertEquals(
                WearableSessionCoordinator.ReservationReadiness.WAITING,
                secondWaiter.awaitOwnerRelease(second, { secondReleases++ }, { secondTimeouts++ }),
            )
            coordinator.release(foreignOwner)
            owners.remove(foreignOwner)
            assertEquals("foreign release wakes only the current re-admitted attempt", 1, secondReleases)
            assertEquals(0, firstReleases)
            assertEquals("timed-out first attempt stays settled without another timeout", 1, firstTimeouts)
            assertTrue("fresh attempt scheduled its own bound", secondScheduled != null)
        } finally {
            reservations.forEach { try { coordinator.releaseReservation(it) } catch (_: Exception) { } }
            owners.forEach { try { coordinator.release(it) } catch (_: Exception) { } }
        }
    }

    @Test fun cancelledReservationWaitWakesOnceCancelsTimeoutAndStaleGenerationCannotReAdmit() {
        val coordinator = WearableSessionCoordinator
        val reservations = mutableListOf<WearableSessionCoordinator.Reservation>()
        val owners = mutableListOf<Any>()
        try {
            val header = HistoryDownloadHeaderController()
            val oldGeneration = header.beginAttempt(1)
            val foreignOwner = Any()
            assertTrue(coordinator.acquire(foreignOwner, kind = WearableSessionCoordinator.JobKind.DEVICE_STATUS))
            owners += foreignOwner
            val canceled = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))
            reservations += canceled
            var scheduled: (() -> Unit)? = null
            var cancelledTimer = false
            var releases = 0
            var timeouts = 0
            val waiter = HistoryTransportOwnerWaiter(120_000L) { _, action ->
                scheduled = action
                cancelledTimer = false
                { cancelledTimer = true }
            }
            assertEquals(
                WearableSessionCoordinator.ReservationReadiness.WAITING,
                waiter.awaitOwnerRelease(canceled, { releases++ }, { timeouts++ }),
            )
            // Abort/cancel path releases the pending reservation while the wait is active.
            coordinator.releaseReservation(canceled)
            reservations.remove(canceled)
            assertEquals("cancel wakes owner-wait exactly once", 1, releases)
            assertEquals("cancel must not time out", 0, timeouts)
            assertTrue("cancel must cancel the scheduled timeout handle", cancelledTimer)
            requireNotNull(scheduled).invoke()
            coordinator.release(foreignOwner)
            owners.remove(foreignOwner)
            assertEquals(0, timeouts)
            assertEquals(1, releases)

            val freshReservation = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.MANUAL_SYNC))
            reservations += freshReservation
            val freshGeneration = header.beginAttempt(1)
            assertTrue("new logical request gets a fresh generation", freshGeneration > oldGeneration)
            assertFalse("old retry generation is stale for re-admission", header.isCurrent(oldGeneration))
            assertTrue(header.isCurrent(freshGeneration))
            var liveResumes = 0
            val liveOwner = Any()
            coordinator.whenAvailable {
                liveResumes++
                assertTrue(coordinator.acquire(liveOwner, kind = WearableSessionCoordinator.JobKind.LIVE))
            }
            assertEquals("live waits while fresh reservation is held", 0, liveResumes)
            coordinator.releaseReservation(freshReservation)
            reservations.remove(freshReservation)
            assertEquals("release after fresh attempt resumes live exactly once", 1, liveResumes)
            owners += liveOwner
        } finally {
            reservations.forEach { try { coordinator.releaseReservation(it) } catch (_: Exception) { } }
            owners.forEach { try { coordinator.release(it) } catch (_: Exception) { } }
        }
    }
}
