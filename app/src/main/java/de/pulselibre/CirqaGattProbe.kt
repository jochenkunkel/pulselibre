package de.pulselibre

import de.pulselibre.wearable.android.ble.AndroidGattTransport
import de.pulselibre.wearable.android.ble.GattCharacteristicInfo
import de.pulselibre.wearable.android.ble.GattConnection
import de.pulselibre.wearable.android.ble.GattProperties
import de.pulselibre.wearable.cirqa.protocol.GarminMlOffline

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * User-triggered GATT discovery only: connect -> discover services -> disconnect.
 * Does not read, write, subscribe, pair, unpair, or send CLOSE_ALL.
 * The Garmin ML handshake is a separate future opt-in step.
 */
class CirqaGattProbe(private val context: Context, private val adapter: BluetoothAdapter) {
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: GattConnection? = null
    private var active = false
    private var onResult: ((String) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun start(callback: (String) -> Unit) {
        if (active) { callback("GATT-Test läuft bereits."); return }
        val device: BluetoothDevice = try {
            adapter.bondedDevices.orEmpty().firstOrNull {
                it.name?.contains("CIRQA", ignoreCase = true) == true
            } ?: run { callback("Kein gekoppeltes CIRQA gefunden. Keine Verbindung aufgebaut."); return }
        } catch (_: SecurityException) {
            callback("Bluetooth-Berechtigung fehlt."); return
        }
        active = true
        onResult = callback
        callback("CIRQA: GATT-Verbindung wird angefragt (nur Dienstsuche).")
        try {
            gatt = AndroidGattTransport.connect(context, device, handler, gattCallback)
            if (gatt == null) {
                finish("GATT-Verbindung nicht möglich.")
                return
            }
            handler.postDelayed({ if (active) finish("GATT-Zeitlimit nach 15 Sekunden.") }, 15_000)
        } catch (_: SecurityException) { finish("Bluetooth-Berechtigung fehlt.") }
        catch (e: IllegalArgumentException) { finish("GATT-Verbindung nicht möglich: ${e.javaClass.simpleName}") }
    }

    private val gattCallback = object : GattConnection.Listener {
        override fun onConnectionState(status: Int, newState: Int) {
            if (!active) { gatt?.disconnectAndClose(); return }
            if (status != GattProperties.STATUS_SUCCESS || newState == GattProperties.STATE_DISCONNECTED) {
                finish("GATT beendet: Status $status, Zustand $newState")
            } else if (newState == GattProperties.STATE_CONNECTED) {
                try {
                    if (gatt?.discoverServices() != true) finish("Dienstsuche konnte nicht gestartet werden.")
                } catch (_: SecurityException) {
                    finish("Bluetooth-Berechtigung während Dienstsuche entzogen.")
                }
            }
        }

        override fun onServicesDiscovered(
            status: Int,
            serviceUuids: List<String>,
            characteristics: List<GattCharacteristicInfo>,
        ) {
            if (!active) { gatt?.disconnectAndClose(); return }
            if (status != GattProperties.STATUS_SUCCESS) {
                finish("GATT-Dienstsuche fehlgeschlagen: $status")
                return
            }
            val pair = GarminMlOffline.findCharacteristicPair(characteristics.map { it.characteristicUuid })
            val mlService = serviceUuids.any { it.equals(GarminMlOffline.SERVICE_UUID, true) }
            val result = buildString {
                appendLine("GATT-Dienstsuche abgeschlossen (nur Metadaten)")
                appendLine("Dienste: ${serviceUuids.size}, Characteristics: ${characteristics.size}")
                appendLine("Garmin ML Service: ${if (mlService) "gefunden" else "nicht gefunden"}")
                appendLine("Garmin RX/TX-Paar: ${if (pair != null) "gefunden" else "nicht gefunden"}")
                append("Keine GATT-Lese-/Schreibbefehle oder Abonnements.")
            }
            finish(result)
        }

        override fun onCharacteristicRead(characteristicUuid: String, value: ByteArray, status: Int) = Unit
        override fun onDescriptorWrite(descriptorUuid: String, status: Int) = Unit
        override fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray) = Unit
        override fun onCharacteristicWrite(characteristicUuid: String, status: Int) = Unit
    }

    private fun finish(message: String) {
        handler.post {
            if (!active) { gatt?.disconnectAndClose(); return@post }
            active = false
            handler.removeCallbacksAndMessages(null)
            gatt?.disconnectAndClose()
            gatt = null
            onResult?.invoke(message)
            onResult = null
        }
    }

    fun close() {
        active = false
        handler.removeCallbacksAndMessages(null)
        gatt?.disconnectAndClose()
        gatt = null
        onResult = null
    }
}
