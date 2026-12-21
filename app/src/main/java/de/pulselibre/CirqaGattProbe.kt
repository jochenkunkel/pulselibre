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
    private val generation = BleAttemptGeneration()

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
        if (!CirqaBleSessionGate.acquire(
                this, de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.DIAGNOSTIC,
            )) {
            callback("Bluetooth ist durch einen anderen Auftrag belegt. Keine Verbindung aufgebaut.")
            return
        }
        val attempt = generation.begin()
        active = true
        onResult = callback
        callback("CIRQA: GATT-Verbindung wird angefragt (nur Dienstsuche).")
        try {
            gatt = AndroidGattTransport.connect(context, device, handler, listenerFor(attempt))
            if (gatt == null) {
                finish(attempt, "GATT-Verbindung nicht möglich.")
                return
            }
            handler.postDelayed({ if (isCurrent(attempt)) finish(attempt, "GATT-Zeitlimit nach 15 Sekunden.") }, 15_000)
        } catch (_: SecurityException) { finish(attempt, "Bluetooth-Berechtigung fehlt.") }
        catch (e: IllegalArgumentException) { finish(attempt, "GATT-Verbindung nicht möglich: ${e.javaClass.simpleName}") }
        catch (e: Exception) { finish(attempt, "GATT-Verbindung fehlgeschlagen: ${e.javaClass.simpleName}") }
    }

    private fun isCurrent(attempt: Any): Boolean = active && generation.isCurrent(attempt)

    private fun listenerFor(attempt: Any) = object : GattConnection.Listener {
        override fun onConnectionState(status: Int, newState: Int) {
            if (!isCurrent(attempt)) return
            if (status != GattProperties.STATUS_SUCCESS || newState == GattProperties.STATE_DISCONNECTED) {
                finish(attempt, "GATT beendet: Status $status, Zustand $newState")
            } else if (newState == GattProperties.STATE_CONNECTED) {
                try {
                    if (gatt?.discoverServices() != true) finish(attempt, "Dienstsuche konnte nicht gestartet werden.")
                } catch (_: SecurityException) {
                    finish(attempt, "Bluetooth-Berechtigung während Dienstsuche entzogen.")
                }
            }
        }

        override fun onServicesDiscovered(
            status: Int,
            serviceUuids: List<String>,
            characteristics: List<GattCharacteristicInfo>,
        ) {
            if (!isCurrent(attempt)) return
            if (status != GattProperties.STATUS_SUCCESS) {
                finish(attempt, "GATT-Dienstsuche fehlgeschlagen: $status")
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
            finish(attempt, result)
        }

        override fun onCharacteristicRead(characteristicUuid: String, value: ByteArray, status: Int) = Unit
        override fun onDescriptorWrite(descriptorUuid: String, status: Int) = Unit
        override fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray) = Unit
        override fun onCharacteristicWrite(characteristicUuid: String, status: Int) = Unit
    }

    private fun finish(attempt: Any, message: String) {
        handler.post {
            if (!isCurrent(attempt)) return@post
            active = false
            generation.finish(attempt)
            handler.removeCallbacksAndMessages(null)
            gatt?.disconnectAndClose()
            gatt = null
            CirqaBleSessionGate.release(this)
            val resultCallback = onResult
            onResult = null
            resultCallback?.invoke(message)
        }
    }

    fun close() {
        active = false
        generation.cancel()
        handler.removeCallbacksAndMessages(null)
        gatt?.disconnectAndClose()
        gatt = null
        CirqaBleSessionGate.release(this)
        onResult = null
    }
}

/** Identity guard for delayed Android callbacks from an older GATT attempt. */
internal class BleAttemptGeneration {
    private var current: Any? = null

    fun begin(): Any = Any().also { current = it }

    fun isCurrent(attempt: Any): Boolean = current === attempt

    fun finish(attempt: Any): Boolean {
        if (current !== attempt) return false
        current = null
        return true
    }

    fun cancel() { current = null }
}
