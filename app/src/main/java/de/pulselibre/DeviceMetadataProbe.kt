package de.pulselibre

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import de.pulselibre.wearable.cirqa.android.ble.CirqaDeviceMetadataGattSession
import de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataDiagnosticKind
import de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataDiagnostics
import de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataSessionOwnership
import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

/** App composition adapter: selects the paired band and supplies app-owned lock/diagnostic ports. */
internal class DeviceMetadataProbe(private val context: Context, private val adapter: BluetoothAdapter) {
    private var session: CirqaDeviceMetadataGattSession? = null

    data class ProbeResult(val values: List<LiveDeviceMetadata>, val summary: String)

    fun start(result: (ProbeResult) -> Unit) {
        if (session != null) {
            result(ProbeResult(emptyList(), "Metadaten-Abfrage läuft bereits."))
            return
        }
        val device: BluetoothDevice = try {
            adapter.bondedDevices.orEmpty().firstOrNull {
                it.name?.contains("CIRQA", ignoreCase = true) == true
            } ?: run {
                result(ProbeResult(emptyList(), "Kein gekoppeltes CIRQA gefunden; keine Verbindung aufgebaut."))
                return
            }
        } catch (_: SecurityException) {
            result(ProbeResult(emptyList(), "Bluetooth-Berechtigung fehlt."))
            return
        }
        val current = CirqaDeviceMetadataGattSession(
            context = context,
            device = device,
            ownership = object : CirqaMetadataSessionOwnership {
                override fun acquire(candidate: Any): Boolean = CirqaBleSessionGate.acquire(
                    candidate, de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.DEVICE_STATUS,
                )
                override fun release(candidate: Any) = CirqaBleSessionGate.release(candidate)
            },
            diagnostics = object : CirqaMetadataDiagnostics {
                override fun record(kind: CirqaMetadataDiagnosticKind, size: Int, status: Int?, channel: Int?) {
                    val captureKind = when (kind) {
                        CirqaMetadataDiagnosticKind.CONNECT -> BleCapture.Kind.CONNECT
                        CirqaMetadataDiagnosticKind.DISCONNECT -> BleCapture.Kind.DISCONNECT
                        CirqaMetadataDiagnosticKind.SERVICE_DISCOVERY -> BleCapture.Kind.SERVICE_DISCOVERY
                        CirqaMetadataDiagnosticKind.GATT_READ -> BleCapture.Kind.GATT_READ
                        CirqaMetadataDiagnosticKind.NOTIFICATION -> BleCapture.Kind.NOTIFICATION
                        CirqaMetadataDiagnosticKind.WRITE -> BleCapture.Kind.WRITE
                        CirqaMetadataDiagnosticKind.ERROR -> BleCapture.Kind.ERROR
                    }
                    BleCapture.record(captureKind, size = size, status = status, channel = channel)
                }
            },
        )
        session = current
        current.start { probeResult ->
            if (session === current) session = null
            result(ProbeResult(probeResult.values, probeResult.summary))
        }
    }

    fun close() {
        session?.close()
        session = null
    }
}

/** When the device page may start [DeviceMetadataProbe]: never beside another BLE session or a history download. */
internal object DeviceMetadataStartPolicy {
    fun mayStart(bleSessionBusy: Boolean, historySyncActive: Boolean): Boolean = !bleSessionBusy && !historySyncActive
}
