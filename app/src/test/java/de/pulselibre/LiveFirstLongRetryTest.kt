package de.pulselibre

import de.pulselibre.wearable.core.WearableSessionCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** F1: long History retry waits must not keep the BLE reservation against live reconnect. */
class LiveFirstLongRetryTest {
    private val src = listOf(File("src/main/java/de/pulselibre"), File("app/src/main/java/de/pulselibre"))
        .first { it.isDirectory }

    @Test fun onlyQuickRetryKeepsPausedRecordingAndBleReservation() {
        assertTrue(HistorySyncRetryPolicy.keepsPausedAndReservation(HistorySyncRetryPolicy.DELAY_MS))
        assertTrue(HistorySyncRetryPolicy.keepsPausedAndReservation(1L))
        assertFalse(HistorySyncRetryPolicy.keepsPausedAndReservation(HistorySyncRetryPolicy.DELAY_MS + 1))
        assertFalse(HistorySyncRetryPolicy.keepsPausedAndReservation(HistorySyncRetryPolicy.AFTER_SAVE_DELAY_MS))
        HistorySyncRetryPolicy.BUSY_DELAYS_MS.forEach {
            assertFalse("busy retry $it ms must release reservation", HistorySyncRetryPolicy.keepsPausedAndReservation(it))
        }
        assertFalse(HistorySyncRetryPolicy.keepsPausedAndReservation(null))
    }

    @Test fun longRetryReleaseLetsDeferredLiveStartImmediately() {
        val coordinator = WearableSessionCoordinator
        val reservation = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))
        val liveOwner = Any()
        var liveResumes = 0
        try {
            coordinator.whenAvailable {
                liveResumes++
                assertTrue(coordinator.acquire(liveOwner, kind = WearableSessionCoordinator.JobKind.LIVE))
            }
            assertFalse("reservation blocks live while held", coordinator.isAvailable())
            assertEquals(0, liveResumes)

            val busyDelay = HistorySyncRetryPolicy.BUSY_DELAYS_MS.first()
            assertFalse(HistorySyncRetryPolicy.keepsPausedAndReservation(busyDelay))
            // MainActivity releases the reservation for a long wait before starting the handover.
            coordinator.releaseReservation(reservation)
            assertEquals("long-retry release must unblock live immediately", 1, liveResumes)
            assertEquals(WearableSessionCoordinator.JobKind.LIVE, coordinator.snapshot().ownerKind)
        } finally {
            coordinator.releaseReservation(reservation)
            coordinator.release(liveOwner)
        }
    }

    @Test fun mainActivityReleasesReservationForLongWaitAndReentersAdmissionOnRetry() {
        val main = File(src, "MainActivity.kt").readText()
        val run = main.substringAfter("private fun runHistoricalDownload(")
            .substringBefore("private fun recordHistoricalSyncResult")
        val handle = main.substringAfter("fun handleResult(message: String)")
            .substringBefore("val operationHandle")
        assertTrue("retry decision must use the tested policy",
            handle.contains("HistorySyncRetryPolicy.keepsPausedAndReservation(delay)"))
        assertTrue("long wait must release the reservation before resume/handover",
            handle.contains("if (delay != null && !keepPaused)") &&
                handle.contains("releaseHistoryReservation(acceptedReservation)") &&
                handle.indexOf("retry reservation released for long wait") <
                handle.indexOf("resumeRecordingAfterHistoryTransport(recordingWasPaused = paused)"))
        assertTrue("retry closures must carry only a retained quick-retry reservation",
            !handle.contains("bleReservation = acceptedReservation") &&
                handle.contains("bleReservation = retainedReservation"))
        assertTrue("destroyed/stale retry paths release only a still-retained reservation",
            handle.contains("retainedReservation?.let(::releaseHistoryReservation)"))
        assertTrue("logical generation is claimed after successful admission and before waits",
            run.contains("val gen = requestedGeneration ?: historyDownloadHeaderController.beginAttempt(1)"))
        assertTrue("retry carries its logical generation explicitly",
            run.contains("logicalGeneration = gen") &&
                Regex("logicalGeneration = gen").findAll(run).count() >= 4)
        assertTrue("stale logical retry is rejected before admission",
            run.contains("historyDownloadHeaderController.isCurrent(requestedGeneration)") &&
                run.contains("stale logical generation"))
        assertTrue("stale retry entry defensively releases caller-provided lease/reservation and resumes pause",
            run.contains("maintenanceLease?.release()") &&
                run.contains("bleReservation?.let(::releaseHistoryReservation)") &&
                run.contains("if (recordingPaused && !destroyed)"))
        assertTrue("stale admission wait and stale results are dropped without old callbacks",
            run.contains("stale before maintenance wait completed") &&
                run.contains("stale during owner wait") &&
                run.contains("fun deliverResult(message: String)") &&
                run.contains("if (historyDownloadHeaderController.isCurrent(gen)) onResult(message)"))
        assertTrue("retry keeps original manual/automatic intent across cleared UI flags",
            run.contains("val manualIntent = logicalManualSync ?: manualHistoricalSyncActive") &&
                run.contains("val automaticIntent = logicalAutomaticSync ?: automaticHistoricalSyncActive") &&
                run.contains("if (manualIntent)") &&
                Regex("logicalManualSync = manualIntent").findAll(run).count() >= 4 &&
                Regex("logicalAutomaticSync = automaticIntent").findAll(run).count() >= 4 &&
                run.contains("reason = if (automaticIntent) WearableSyncReason.AUTOMATIC else WearableSyncReason.MANUAL"))
        assertTrue("already admitted history request is not superseded and no technical BLE reservation error is shown",
            run.contains("if (acceptedReservation == null)") &&
                !run.contains("bluetooth-job-already-reserved") &&
                run.contains("onResult(getString(R.string.main_hist_already_requested))") &&
                run.contains("history request already admitted/running"))
        assertTrue("retry/reservation/recovery contracts stay intact",
            run.contains("val acceptedReservation = bleReservation ?: CirqaBleSessionGate.reserveHistory(") &&
                run.contains("logicalGeneration = gen") &&
                run.contains("R.string.main_hist_waiting_for_transport"))
        listOf(
            "app/src/main/res/values/strings.xml",
            "app/src/main/res/values-de/strings.xml",
            "app/src/main/res/values-es/strings.xml",
            "app/src/main/res/values-fr/strings.xml",
        ).forEach { path ->
            val resource = listOf(File(path), File(path.removePrefix("app/"))).first { it.isFile }.readText()
            assertTrue("missing localized already-requested string in $path",
                resource.contains("name=\"main_hist_already_requested\""))
        }
        assertNotNull(HistorySyncRetryPolicy.delayFor(
            "details=pull-rejected(result=3);pull-rejected(result=3);pull-rejected(result=3); " +
                "Pull-Antwort nicht erfolgreich; 3 Ablehnungen in Folge, weitere Abrufe gestoppt. files=[successful=0,notSuccessful=3]",
            1,
        ))
    }
}
