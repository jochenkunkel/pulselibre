package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import de.pulselibre.wearable.core.WearableSessionCoordinator

/**
 * A second GATT client beside a running history download subscribes the same ML channel, registers GFDI again and
 * the download takes that foreign registration response for its own handle. Guard both the start policy of the
 * device page and the rule that every writing BLE client takes [CirqaBleSessionGate].
 */
class BleSessionExclusionTest {
    private val src = listOf(File("src/main/java/de/pulselibre"), File("app/src/main/java/de/pulselibre")).first { it.isDirectory }

    @Test fun metadataProbeNeverStartsBesideAnotherSession() {
        assertTrue(DeviceMetadataStartPolicy.mayStart(bleSessionBusy = false, historySyncActive = false))
        assertFalse(DeviceMetadataStartPolicy.mayStart(bleSessionBusy = true, historySyncActive = false))
        assertFalse(DeviceMetadataStartPolicy.mayStart(bleSessionBusy = false, historySyncActive = true))
        assertFalse(DeviceMetadataStartPolicy.mayStart(bleSessionBusy = true, historySyncActive = true))
    }

    @Test fun everyGattClientTakesTheSessionGate() {
        val sources = src.listFiles().orEmpty().filter { it.extension == "kt" }
        val clients = sources.filter { "AndroidGattTransport.connect(" in it.readText() }.map { it.name }.sorted()
        assertTrue("no GATT client found: wrong working directory?", clients.isNotEmpty())
        val withoutGate = clients.filter { "CirqaBleSessionGate.acquire(" !in File(src, it).readText() }
        assertEquals("GATT clients without CirqaBleSessionGate.acquire", emptyList<String>(), withoutGate)

        val moduleRoot = listOf(
            File("../wearable-cirqa-android/src/main/java/de/pulselibre/wearable/cirqa/android/ble"),
            File("wearable-cirqa-android/src/main/java/de/pulselibre/wearable/cirqa/android/ble"),
        ).first { it.isDirectory }
        listOf("CirqaDeviceMetadataGattSession.kt", "CirqaSettingsGattSession.kt").forEach { name ->
            assertTrue("$name must use injected central ownership",
                File(moduleRoot, name).readText().contains("ownership.acquire(this)"))
        }
        val handshake = File(src, "CirqaMlHandshakeProbe.kt").readText()
        assertTrue("CIRQA ML GATT connection must be admitted before it is opened",
            handshake.indexOf("CirqaBleSessionGate.acquire(") < handshake.indexOf("CirqaMlGattClient.connect("))
    }

    @Test fun probeAndMetadataReleaseTheGateOnEveryEnd() {
        val metadata = File(src, "DeviceMetadataProbe.kt").readText()
        val session = File("../wearable-cirqa-android/src/main/java/de/pulselibre/wearable/cirqa/android/ble/CirqaDeviceMetadataGattSession.kt").readText()
        // finish() (both branches) and close() release; a leaked owner would block every later download.
        assertTrue("app adapter must connect the injected owner port to the process gate",
            "CirqaBleSessionGate.acquire(" in metadata && "CirqaBleSessionGate.release(candidate)" in metadata)
        assertTrue("session must release ownership on finish and close",
            Regex("ownership\\.release\\(this\\)").findAll(session).count() >= 3)
        val discovery = File(src, "CirqaGattProbe.kt").readText()
        assertTrue("read-only GATT discovery must also take the shared gate",
            "CirqaBleSessionGate.acquire(" in discovery)
        assertTrue("GATT discovery must release ownership on finish and close",
            Regex("CirqaBleSessionGate\\.release\\(this\\)").findAll(discovery).count() >= 2)
    }

    @Test fun historyReservesBeforeMaintenanceWaitAndLiveReconnectWaitsForCoordinator() {
        val main = File(src, "MainActivity.kt").readText()
        val service = File(src, "CirqaContinuousRecordingService.kt").readText()
        val session = File(src, "CirqaWearableComposition.kt").readText()

        assertTrue("History must reserve BLE before it waits for DB maintenance",
            main.indexOf("reserveHistory(") in 0 until main.indexOf("awaitMaintenanceIdle(HISTORY_MAINTENANCE_WAIT_MS)"))
        assertTrue("the accepted reservation must reach the adapter session", main.contains("bindTransportReservation(acceptedReservation)"))
        assertTrue("CIRQA transport must claim only inside that request's reservation", session.contains("withReservation(reservation)"))
        assertTrue("live and reconnect attempts must wait instead of opening GATT beside admitted work",
            service.contains("CirqaBleSessionGate.isAvailable()") && service.contains("CirqaBleSessionGate.whenAvailable"))
        assertTrue("live handover must include queued/reserved work, not only an open GATT handle",
            main.contains("transportOwned = { !CirqaBleSessionGate.isAvailable() }") )
        assertTrue("rotation and explicit app exit must release or cancel the pending reservation",
            main.countOccurrences("pendingHistoryReservation?.let(::releaseHistoryReservation)") >= 2)
        assertTrue("the UI must distinguish an accepted history job waiting for Bluetooth",
            main.contains("R.string.main_hist_waiting_for_transport"))
        assertTrue("charge-end live resume must wait for pending reservations as well as open GATT",
            main.contains("val blocked = !CirqaBleSessionGate.isAvailable()"))
        assertTrue("history must retain its reservation while an existing short GATT operation closes",
            main.contains("HistoryTransportOwnerWaiter(") && main.contains("awaitOwnerRelease(") &&
                main.contains("reservation = acceptedReservation"))
        assertTrue("owner wait must be bounded and fail with a retryable terminal reason",
            main.contains("HISTORY_TRANSPORT_WAIT_TIMEOUT_MS") &&
                main.contains("reason=bluetooth-transport-busy") &&
                main.contains("onTimeout = {"))
        assertTrue("owner-release callback must return to the UI thread and validate request identity",
            main.contains("runOnUiThread {\n                        if (destroyed || pendingHistoryReservation !== acceptedReservation)"))
        assertTrue("an existing Live session must remain available for the explicit history handover",
            main.contains("WearableSessionCoordinator.JobKind.LIVE"))
        assertTrue("history must remain in waiting status until transport progress is actually received",
            main.indexOf("R.string.main_hist_waiting_for_transport") < main.indexOf("is WearableEvent.Progress") &&
                main.indexOf("is WearableEvent.Progress") < main.lastIndexOf("R.string.main_hist_running"))
        assertTrue("a retained reservation during retry must be shown as waiting, not as active transport",
            main.substringAfter("val delay = HistorySyncRetryPolicy.delayFor(message, attempt)")
                .contains("historicalSyncStatusView?.setText(R.string.main_hist_waiting_for_transport)"))
    }

    @Test fun historyAdmissionTimeoutNeverStealsForeignOwnerAndResumesPausedRecording() {
        val main = File(src, "MainActivity.kt").readText()
        val maintenanceTimeout = main.substringAfter("!idle ->").substringBefore("destroyed ->")
        assertTrue("maintenance timeout during a paused retry must resume live recording",
            maintenanceTimeout.contains("resumeRecordingAfterHistoryTransport(recordingWasPaused = true)"))
        val transportTimeout = main.substringAfter("onTimeout = {").substringBefore("if (readiness ==")
        assertTrue("transport timeout during a paused retry must resume live recording",
            transportTimeout.contains("resumeRecordingAfterHistoryTransport(recordingWasPaused = true)"))
        assertTrue("history timeout must never release the foreign BLE session",
            !transportTimeout.contains("CirqaBleSessionGate.release(") &&
                !transportTimeout.contains("releasePairingTransportOwner("))
        assertTrue("duplicate manual clicks must stay guarded while a manual run is active",
            main.contains("if (manualHistoricalSyncActive)") &&
                main.contains("HistorySyncExclusion.canStartManual(automaticHistoricalSyncActive)"))
    }

    @Test fun maintenanceWaitIsLabelledSeparatelyFromBluetoothTransportWait() {
        val main = File(src, "MainActivity.kt").readText()
        val maintenanceBranch = main.substringAfter("if (maintenanceLease == null)")
            .substringBefore("val transportOwner =")
        val transportBranch = main.substringAfter("val transportOwner =")
            .substringBefore("if (attempt == 1)")
        assertTrue("DB maintenance wait must not claim to wait for Bluetooth",
            maintenanceBranch.contains("R.string.main_hist_waiting_for_database") &&
                !maintenanceBranch.contains("R.string.main_hist_waiting_for_transport"))
        assertTrue("transport owner wait must keep the Bluetooth waiting status",
            transportBranch.contains("R.string.main_hist_waiting_for_transport"))
        assertTrue("maintenance timeout must be logged with its payload-free step",
            maintenanceBranch.contains("wait: database maintenance timeout step=") &&
                maintenanceBranch.contains("DashboardWorkerWatch.maintenanceStep()"))
    }

    @Test fun delayedGattCallbackCannotActOnNewerProbeGeneration() {
        val generations = BleAttemptGeneration()
        val first = generations.begin()
        assertTrue(generations.isCurrent(first))
        assertTrue(generations.finish(first))

        val second = generations.begin()
        assertFalse(generations.isCurrent(first))
        assertFalse(generations.finish(first))
        assertTrue(generations.isCurrent(second))
        generations.cancel()
        assertFalse(generations.isCurrent(second))
    }

    @Test fun bluetoothOffOnDuringAcceptedHistoryCannotRaceLiveRestart() {
        val coordinator = WearableSessionCoordinator
        val live = Any()
        assertTrue(coordinator.acquire(live, kind = WearableSessionCoordinator.JobKind.LIVE))
        val history = requireNotNull(coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY))

        assertEquals(RecorderBluetoothPolicy.Action.ABANDON_ATTEMPT,
            RecorderBluetoothPolicy.actionFor(android.bluetooth.BluetoothAdapter.STATE_OFF))
        coordinator.release(live) // service closes its old GATT attempt after Bluetooth turns off

        var liveRestartCount = 0
        var restartedLiveOwner: Any? = null
        assertEquals(RecorderBluetoothPolicy.Action.RESTART_ATTEMPT,
            RecorderBluetoothPolicy.actionFor(android.bluetooth.BluetoothAdapter.STATE_ON))
        assertTrue(coordinator.whenAvailable {
            liveRestartCount++
            restartedLiveOwner = Any().also {
                assertTrue(coordinator.acquire(it, kind = WearableSessionCoordinator.JobKind.LIVE))
            }
        })

        val historyOwner = Any()
        assertTrue(coordinator.withReservation(history) { coordinator.acquire(historyOwner) })
        assertEquals(0, liveRestartCount)
        coordinator.releaseReservation(history)
        coordinator.release(historyOwner)

        assertEquals(1, liveRestartCount)
        assertEquals(WearableSessionCoordinator.JobKind.LIVE, coordinator.snapshot().ownerKind)
        coordinator.release(restartedLiveOwner!!)
        assertTrue(coordinator.isAvailable())
    }

    @Test fun activityLifecycleKeepsHistoryIdentityAndReleasesItOnTerminalExit() {
        val main = File(src, "MainActivity.kt").readText()
        val paused = main.substringAfter("override fun onPause()").substringBefore("private fun applyConnectionMode")
        assertTrue(paused.indexOf("activityInForeground = false") < paused.indexOf("applyConnectionMode(false)"))
        assertFalse("backgrounding must not silently cancel the accepted History job",
            "releaseHistoryReservation" in paused)

        val resumed = main.substringAfter("override fun onResume()").substringBefore("override fun onPause()")
        assertTrue("foreground mode is restored before automatic history scheduling",
            resumed.indexOf("applyConnectionMode(true)") < resumed.indexOf("maybeStartAutomaticHistoricalSync"))

        val destroyed = main.substringAfter("override fun onDestroy()")
        assertTrue(destroyed.indexOf("historicalDownloadHandle?.cancel") <
            destroyed.indexOf("pendingHistoryReservation?.let(::releaseHistoryReservation)"))
        assertTrue("pending exit must release the same reservation", main.contains("pendingHistoryReservation?.let(::releaseHistoryReservation)"))
    }

    @Test fun systemPairingIsAdmittedByTypedCoordinatorAndHasBoundedRelease() {
        val main = File(src, "MainActivity.kt").readText()
        val pairingStart = main.indexOf("JobKind.PAIRING")
        val bondStart = main.indexOf("device.createBond()")
        assertTrue("system pairing must own the central gate before createBond", pairingStart >= 0 && pairingStart < bondStart)
        assertTrue("bond terminal state releases only the current pairing owner",
            main.contains("device.bondState != BluetoothDevice.BOND_BONDING) releasePairingTransportOwner()") &&
                main.contains("pairingTransportOwner !== expected"))
        assertTrue("pairing timeout is bounded", main.contains("handler.postDelayed(timeout, PAIRING_TRANSPORT_TIMEOUT_MS)"))
        assertTrue("permission revocation and Bluetooth-off release the pairing job",
            main.contains("releasePairingTransportOwner()\n                pairingTargetAddress = null") &&
                main.contains("if (pairingTransportOwner != null) {\n                        releasePairingTransportOwner()"))
        assertTrue("Activity destruction releases an outstanding pairing job",
            main.substringAfter("override fun onDestroy()").contains("releasePairingTransportOwner()"))
        val verification = main.substringAfter("private fun verifyGarminProtocol()").substringBefore("private var cirqaScanMatch")
        assertTrue("read-only pairing verification must wait behind accepted History rather than race its GATT start",
            verification.contains("pairingVerificationPending") && verification.contains("CirqaBleSessionGate.whenAvailable") &&
                verification.contains("JobKind.PAIRING"))
    }

    private fun String.countOccurrences(needle: String): Int = windowed(needle.length).count { it == needle }
}
