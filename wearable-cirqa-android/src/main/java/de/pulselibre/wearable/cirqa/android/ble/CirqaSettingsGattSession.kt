package de.pulselibre.wearable.cirqa.android.ble

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.Looper
import de.pulselibre.wearable.android.ble.AndroidGattTransport
import de.pulselibre.wearable.android.ble.GattCharacteristicInfo
import de.pulselibre.wearable.android.ble.GattConnection
import de.pulselibre.wearable.android.ble.GattProperties
import de.pulselibre.wearable.cirqa.protocol.CirqaNotificationSettingsCatalog
import de.pulselibre.wearable.cirqa.protocol.CirqaSettingsSession
import de.pulselibre.wearable.cirqa.protocol.GarminMlHandshake
import de.pulselibre.wearable.cirqa.protocol.GarminMlOffline

/**
 * Bounded GATT driver for one [CirqaSettingsSession] (#1168): connect, subscribe to the Garmin ML
 * channel, register GFDI, run the read (and optional single toggle change) conversation, close.
 *
 * Stop gates: no pairing/unpairing, reset, CLOSE_ALL or file commands. Writes are limited to the
 * ML registration, extension-42 definition/state requests, at most one toggle change chosen by
 * the user, and transport ACKs for the band's answers. The session never overlaps another
 * PulseLibre BLE session ([ownership]).
 */
class CirqaSettingsGattSession(
    private val context: Context,
    private val device: BluetoothDevice,
    private val ownership: CirqaMetadataSessionOwnership,
    private val diagnostics: CirqaMetadataDiagnostics,
) {
    enum class Failure { BUSY, PERMISSION, CONNECTION, NO_ML_CHANNEL, REGISTRATION, TIMEOUT, BOOTSTRAP_PENDING }

    data class Result(
        val outcome: CirqaSettingsSession.Outcome?,
        val failure: Failure?,
        val readings: List<CirqaNotificationSettingsCatalog.Reading>,
        val bandStatus: Long?,
        /** Band-initiated 5024/5050 frames seen; the session never answers them. */
        val bootstrapFrames: Int = 0,
    )

    private val handler = Handler(Looper.getMainLooper())
    private var gatt: GattConnection? = null
    private var channel: CirqaMlGattChannel? = null
    private var conversation: CirqaSettingsSession? = null
    private var active = false
    private var callback: ((Result) -> Unit)? = null
    private var locale = "en_US"
    private var change: Pair<CirqaNotificationSettingsCatalog.Setting, Boolean>? = null
    private val outgoing = ArrayDeque<ByteArray>()
    private var writing = false
    private var writeSeq = 0

    /** Reads every catalog setting; with [change], applies exactly one verified toggle change. */
    fun start(
        locale: String,
        change: Pair<CirqaNotificationSettingsCatalog.Setting, Boolean>?,
        result: (Result) -> Unit,
    ) {
        if (active || !ownership.acquire(this)) { result(Result(null, Failure.BUSY, emptyList(), null)); return }
        active = true
        callback = result
        this.locale = locale
        this.change = change
        try {
            gatt = AndroidGattTransport.connect(context, device, handler, listener)
            if (gatt == null) { finish(Failure.CONNECTION); return }
            handler.postDelayed({ if (active) finish(Failure.TIMEOUT) }, TOTAL_TIMEOUT_MS)
        } catch (_: SecurityException) {
            finish(Failure.PERMISSION)
        } catch (_: IllegalArgumentException) {
            finish(Failure.CONNECTION)
        }
    }

    fun close() {
        if (!active) return
        active = false
        handler.removeCallbacksAndMessages(null)
        gatt?.disconnectAndClose()
        gatt = null
        ownership.release(this)
        callback = null
    }

    private val listener = object : GattConnection.Listener {
        override fun onConnectionState(status: Int, newState: Int) {
            if (!active) return
            diagnostics.record(
                if (newState == GattProperties.STATE_CONNECTED) CirqaMetadataDiagnosticKind.CONNECT
                else CirqaMetadataDiagnosticKind.DISCONNECT, status = status,
            )
            if (status != GattProperties.STATUS_SUCCESS || newState == GattProperties.STATE_DISCONNECTED) {
                finish(Failure.CONNECTION); return
            }
            if (newState == GattProperties.STATE_CONNECTED) guard { if (gatt?.discoverServices() != true) finish(Failure.CONNECTION) }
        }

        override fun onServicesDiscovered(status: Int, serviceUuids: List<String>, characteristics: List<GattCharacteristicInfo>) {
            if (!active) return
            diagnostics.record(CirqaMetadataDiagnosticKind.SERVICE_DISCOVERY, status = status)
            if (status != GattProperties.STATUS_SUCCESS) { finish(Failure.CONNECTION); return }
            val selected = CirqaMlGattChannelSelector.select(serviceUuids, characteristics)
            val ml = (selected as? CirqaMlGattSelection.Selected)?.channel ?: run { finish(Failure.NO_ML_CHANNEL); return }
            channel = ml
            guard {
                val g = gatt ?: return@guard
                if (!g.setCharacteristicNotification(ml.serviceUuid, ml.rx.characteristicUuid, true) ||
                    !g.writeDescriptor(ml.serviceUuid, ml.rx.characteristicUuid, CCCD_UUID, byteArrayOf(1, 0))
                ) finish(Failure.NO_ML_CHANNEL)
            }
        }

        override fun onDescriptorWrite(descriptorUuid: String, status: Int) {
            if (!active || !descriptorUuid.equals(CCCD_UUID, ignoreCase = true)) return
            if (status != GattProperties.STATUS_SUCCESS) { finish(Failure.NO_ML_CHANNEL); return }
            enqueue(listOf(GarminMlHandshake.registerRequest(GarminMlHandshake.GFDI_SERVICE)))
            handler.postDelayed({ if (active && conversation == null) finish(Failure.REGISTRATION) }, REGISTRATION_TIMEOUT_MS)
        }

        override fun onCharacteristicRead(characteristicUuid: String, value: ByteArray, status: Int) = Unit

        override fun onCharacteristicWrite(characteristicUuid: String, status: Int) {
            if (!active) return
            diagnostics.record(CirqaMetadataDiagnosticKind.WRITE, status = status)
            writing = false
            if (status != GattProperties.STATUS_SUCCESS) { finish(Failure.CONNECTION); return }
            drain()
        }

        override fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray) {
            val ml = channel ?: return
            if (!active || value.isEmpty() || !characteristicUuid.equals(ml.rx.characteristicUuid, ignoreCase = true)) return
            diagnostics.record(CirqaMetadataDiagnosticKind.NOTIFICATION, size = value.size, channel = value[0].toInt())
            val current = conversation
            if (current == null) {
                val response = GarminMlOffline.inspectRegisterResponse(value) ?: return
                if (response.serviceId != GarminMlHandshake.GFDI_SERVICE) return
                if (!response.accepted) { finish(Failure.REGISTRATION); return }
                val session = CirqaSettingsSession(response.handle, locale, change)
                conversation = session
                enqueue(session.start())
                return
            }
            // Only this session's GFDI handle carries our conversation.
            if ((value[0].toInt() and 0xff) != current.handle) return
            val step = current.accept(value.copyOfRange(1, value.size))
            enqueue(step.writes)
            if (step.outcome != CirqaSettingsSession.Outcome.RUNNING) {
                // Let the final transport ACKs leave before closing.
                handler.postDelayed({ if (active) finish(null) }, ACK_GRACE_MS)
            }
        }
    }

    /** Values are split into ML-sized chunks and written strictly one at a time. */
    private fun enqueue(values: List<ByteArray>) {
        for (value in values) {
            val handleByte = value[0]
            value.copyOfRange(1, value.size).toList().chunked(ML_PAYLOAD_BYTES).forEach { part ->
                outgoing.addLast(byteArrayOf(handleByte) + part.toByteArray())
            }
        }
        drain()
    }

    private fun drain() {
        if (!active || writing) return
        val ml = channel ?: return
        val next = outgoing.removeFirstOrNull() ?: return
        val type = CirqaMlGattWritePolicy.writeType(ml.tx.properties)
        guard {
            writing = gatt?.writeCharacteristic(ml.serviceUuid, ml.tx.characteristicUuid, next, type) == true
            val seq = ++writeSeq
            if (!writing) finish(Failure.CONNECTION)
            else if (type == GattProperties.WRITE_TYPE_NO_RESPONSE) {
                // Write-without-response callbacks are not reliable on every stack; pace explicitly.
                handler.postDelayed({ if (active && writing && seq == writeSeq) { writing = false; drain() } }, NO_RESPONSE_GAP_MS)
            }
        }
    }

    private inline fun guard(block: () -> Unit) {
        try { block() } catch (_: SecurityException) { finish(Failure.PERMISSION) }
    }

    private fun finish(failure: Failure?) {
        if (!active) return
        active = false
        handler.removeCallbacksAndMessages(null)
        gatt?.disconnectAndClose()
        gatt = null
        ownership.release(this)
        val session = conversation
        val reported = if (failure == Failure.TIMEOUT && session?.bootstrapPending == true) Failure.BOOTSTRAP_PENDING else failure
        val result = Result(session?.outcome, reported, session?.readings().orEmpty(), session?.lastStatus, session?.bootstrapFrames ?: 0)
        val cb = callback
        callback = null
        handler.post { cb?.invoke(result) }
    }

    private companion object {
        const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
        const val TOTAL_TIMEOUT_MS = 45_000L
        const val REGISTRATION_TIMEOUT_MS = 18_000L
        const val ACK_GRACE_MS = 400L
        const val NO_RESPONSE_GAP_MS = 60L
        const val ML_PAYLOAD_BYTES = 19
    }
}
