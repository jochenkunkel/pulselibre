package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
            main.contains("whenReservationOwnerReleased(acceptedReservation)"))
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

    private fun String.countOccurrences(needle: String): Int = windowed(needle.length).count { it == needle }
}
