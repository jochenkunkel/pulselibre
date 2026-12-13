package de.pulselibre.wearable.cirqa.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.Looper
import de.pulselibre.wearable.android.ble.AndroidGattTransport
import de.pulselibre.wearable.android.ble.GattCharacteristicInfo
import de.pulselibre.wearable.android.ble.GattConnection
import de.pulselibre.wearable.android.ble.GattProperties
import de.pulselibre.wearable.android.ble.StandardGattMetadataReadPlanner
import de.pulselibre.wearable.cirqa.protocol.GarminMlOffline
import de.pulselibre.wearable.cirqa.protocol.GarminMlHandshake
import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec
import de.pulselibre.wearable.cirqa.protocol.GarminDeviceStatusProtobuf as ProtocolGarminDeviceStatusProtobuf
import de.pulselibre.wearable.cirqa.protocol.GarminDeviceStatusResponseDecoder as ProtocolGarminDeviceStatusResponseDecoder
import de.pulselibre.wearable.cirqa.protocol.GarminCompactTransport as ProtocolGarminCompactTransport
import de.pulselibre.wearable.core.metadata.DeviceMetadataGattDecoder
import de.pulselibre.wearable.core.metadata.DeviceMetadataSources
import de.pulselibre.wearable.core.metadata.DeviceMetadataFields
import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata
import java.util.ArrayDeque
import java.util.UUID

/**
 * Bounded, read-only device metadata query (#142/#159): standard GATT battery/device-info reads
 * first, then — only when no GATT battery level was obtained — a single Garmin `GDIDeviceStatus`
 * battery query over the ML data channel. Every observed value is returned for persistence.
 *
 * Stop gates: no pairing/unpairing, no reset, no CLOSE_ALL, no config/profile writes. The only
 * writes are the ML registration + battery-status query (an approved read-only query) and the
 * CCCD subscription needed to observe its response. No notifications are subscribed on GATT
 * services other than the Garmin ML data channel. No instrumentation tests run against the S25.
 */
enum class CirqaMetadataDiagnosticKind { CONNECT, DISCONNECT, SERVICE_DISCOVERY, GATT_READ, NOTIFICATION, WRITE, ERROR }

interface CirqaMetadataSessionOwnership {
    fun acquire(candidate: Any): Boolean
    fun release(candidate: Any)
}

fun interface CirqaMetadataDiagnostics {
    fun record(kind: CirqaMetadataDiagnosticKind, size: Int = 0, status: Int? = null, channel: Int? = null)
}

/** Owns the bounded CIRQA metadata GATT callback/state machine. App policy is injected as ports. */
class CirqaDeviceMetadataGattSession(
    private val context: Context,
    private val device: BluetoothDevice,
    private val ownership: CirqaMetadataSessionOwnership,
    private val diagnostics: CirqaMetadataDiagnostics,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: GattConnection? = null
    private var active = false
    private var callback: ((ProbeResult) -> Unit)? = null
    private val collected = LinkedHashMap<String, LiveDeviceMetadata>()
    private val readQueue = ArrayDeque<GattCharacteristicInfo>()
    private var readInFlight = false
    private var gattBatterySeen = false
    private var notes = ArrayList<String>()

    private var rx: GattCharacteristicInfo? = null
    private var tx: GattCharacteristicInfo? = null
    private var mlServiceUuid: String? = null
    private var dataHandle: Int? = null
    private var registered = false
    private var statusRequestSent = false
    private val notifications = ArrayList<ByteArray>()

    data class ProbeResult(val values: List<LiveDeviceMetadata>, val summary: String)

    @Suppress("DEPRECATION") // Keep explicit LE transport, PHY, and callback handler on API 26+.
    fun start(result: (ProbeResult) -> Unit) {
        if (active) { result(ProbeResult(emptyList(), "Metadaten-Abfrage läuft bereits.")); return }
        // One BLE session at a time: a second GATT client would subscribe the same ML channel and register GFDI again,
        // and the running history download would take that foreign registration response for its own.
        if (!ownership.acquire(this)) {
            result(ProbeResult(emptyList(), "CIRQA Bluetooth belegt; Metadaten-Abfrage übersprungen.")); return
        }
        active = true
        callback = result
        notes = ArrayList()
        try {
            // Callbacks on the main looper, like every timeout and finish(): all state stays on one thread.
            gatt = AndroidGattTransport.connect(context, device, handler, gattCallback)
            if (gatt == null) { finish("GATT-Verbindung nicht möglich."); return }
            handler.postDelayed({ if (active) finish("Gesamt-Zeitlimit (40 s) erreicht.") }, TOTAL_TIMEOUT_MS)
        } catch (_: SecurityException) {
            finish("Bluetooth-Berechtigung fehlt.")
        } catch (_: IllegalArgumentException) {
            finish("GATT-Verbindung nicht möglich.")
        }
    }

    private val gattCallback = object : GattConnection.Listener {
        override fun onConnectionState(status: Int, newState: Int) {
            if (!active) { gatt?.disconnectAndClose(); return }
            if (newState == GattProperties.STATE_CONNECTED && status == GattProperties.STATUS_SUCCESS)
                diagnostics.record(CirqaMetadataDiagnosticKind.CONNECT, status = status)
            if (newState == GattProperties.STATE_DISCONNECTED)
                diagnostics.record(CirqaMetadataDiagnosticKind.DISCONNECT, status = status)
            if (status != GattProperties.STATUS_SUCCESS || newState == GattProperties.STATE_DISCONNECTED) {
                if (status != GattProperties.STATUS_SUCCESS)
                    diagnostics.record(CirqaMetadataDiagnosticKind.ERROR, status = status)
                finish("GATT beendet: Status $status, Zustand $newState")
                return
            }
            if (newState == GattProperties.STATE_CONNECTED) {
                try {
                    if (gatt?.discoverServices() != true) finish("Dienstsuche konnte nicht gestartet werden.")
                } catch (_: SecurityException) { finish("Berechtigung bei Dienstsuche entzogen.") }
            }
        }

        override fun onServicesDiscovered(
            status: Int,
            serviceUuids: List<String>,
            characteristics: List<GattCharacteristicInfo>,
        ) {
            if (!active) return
            diagnostics.record(CirqaMetadataDiagnosticKind.SERVICE_DISCOVERY, status = status)
            if (status != GattProperties.STATUS_SUCCESS) { finish("Dienstsuche fehlgeschlagen: $status"); return }
            val services = characteristics.groupBy { it.serviceUuid }
            notes.add("Dienste=${serviceUuids.size}")
            // Garmin ML pair for the optional status query fallback.
            val mlService = serviceUuids.firstOrNull { it.equals(GarminMlOffline.SERVICE_UUID, true) }
            mlServiceUuid = mlService
            val mlChars = services[mlService].orEmpty()
            val pair = GarminMlOffline.findCharacteristicPair(mlChars.map { it.characteristicUuid })
            if (pair != null) {
                rx = mlChars.firstOrNull { it.characteristicUuid.equals(pair.rx, true) }
                tx = mlChars.firstOrNull { it.characteristicUuid.equals(pair.tx, true) }
            }
            // Read every readable characteristic, known ones first; bound the count.
            val readPlan = StandardGattMetadataReadPlanner.plan(characteristics)
            readQueue.clear()
            readQueue.addAll(readPlan.characteristics)
            notes.add("Lesbare Characteristics=${readPlan.readableCount}, geplant=${readQueue.size}")
            if (readQueue.isEmpty()) {
                afterGattReads()
            } else {
                readNext()
            }
        }

        override fun onCharacteristicRead(characteristicUuid: String, value: ByteArray, status: Int) =
            onRead(characteristicUuid, status, value)

        override fun onDescriptorWrite(descriptorUuid: String, status: Int) {
            if (!active || descriptorUuid != CCCD_UUID.toString()) return
            diagnostics.record(CirqaMetadataDiagnosticKind.WRITE, status = status)
            if (status != GattProperties.STATUS_SUCCESS) {
                notes.add("CCCD-Fehler $status; kein Status-Request gesendet.")
                finish("GATT-Akku nicht verfügbar; Garmin-Status nicht abonnierbar.")
                return
            }
            // Never overlap GATT operations: the TX write must wait for the confirmed CCCD write.
            notes.add("CCCD bestätigt; sende ML-Registrierung")
            sendRegistration()
        }

        override fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray) = onNotification(characteristicUuid, value)

        override fun onCharacteristicWrite(characteristicUuid: String, status: Int) {
            if (!active) return
            if (status != GattProperties.STATUS_SUCCESS)
                diagnostics.record(CirqaMetadataDiagnosticKind.ERROR, status = status)
            if (status != GattProperties.STATUS_SUCCESS) notes.add("ML-Schreibfehler $status")
        }
    }

    private fun onRead(characteristicUuid: String, status: Int, value: ByteArray) {
        if (!active) return
        diagnostics.record(CirqaMetadataDiagnosticKind.GATT_READ, size = value.size, status = status)
        readInFlight = false
        if (status == GattProperties.STATUS_SUCCESS) {
            val now = System.currentTimeMillis()
            DeviceMetadataGattDecoder.decode(characteristicUuid, value, now)?.let { entry ->
                collected[entry.fieldKey] = entry
                if (entry.fieldKey == DeviceMetadataFields.BATTERY_LEVEL &&
                    entry.source == DeviceMetadataSources.GATT_BATTERY) gattBatterySeen = true
            }
        } else {
            notes.add("Lese-Fehler $characteristicUuid: $status")
        }
        if (readQueue.isNotEmpty()) readNext() else afterGattReads()
    }

    private fun readNext() {
        if (!active || readInFlight) return
        val characteristic = readQueue.pollFirst() ?: run { afterGattReads(); return }
        readInFlight = true
        try {
            val ok = gatt?.readCharacteristic(characteristic.serviceUuid, characteristic.characteristicUuid) == true
            if (!ok) { readInFlight = false; notes.add("Leseauftrag abgelehnt: ${characteristic.characteristicUuid}"); readNext() }
        } catch (_: SecurityException) {
            readInFlight = false
            finish("Berechtigung beim Lesen entzogen.")
        }
    }

    /** GATT first; the Garmin status query runs only when GATT offered no battery level. */
    private fun afterGattReads() {
        if (!active) return
        if (gattBatterySeen) {
            finish("GATT-Batterie ${collected[DeviceMetadataFields.BATTERY_LEVEL]?.valueText} % übernommen.")
            return
        }
        notes.add("Kein GATT-Akkustand; versuche Garmin-Gerätestatus.")
        val g = gatt ?: run { finish("Kein GATT; Gerätestatus nicht möglich."); return }
        val channel = mlServiceUuid?.let { serviceUuid ->
            val receiveCharacteristic = rx
            val transmitCharacteristic = tx
            if (receiveCharacteristic != null && transmitCharacteristic != null) {
                CirqaMlGattChannel(serviceUuid, receiveCharacteristic, transmitCharacteristic)
            } else null
        }
        val selectedChannel = when (val decision = CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen, channel)) {
            CirqaDeviceStatusFallbackDecision.GattBatteryAvailable -> {
                finish("GATT-Batterie ${collected[DeviceMetadataFields.BATTERY_LEVEL]?.valueText} % übernommen.")
                return
            }
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable -> {
                finish("Kein geeigneter Garmin-ML-Kanal für den Gerätestatus.")
                return
            }
            is CirqaDeviceStatusFallbackDecision.UseChannel -> decision.channel
        }
        val r = selectedChannel.rx
        val serviceUuid = selectedChannel.serviceUuid
        try {
            if (!g.setCharacteristicNotification(serviceUuid, r.characteristicUuid, true)) {
                finish("ML-Benachrichtigungen nicht aktivierbar."); return
            }
            val ok = g.writeDescriptor(serviceUuid, r.characteristicUuid, CCCD_UUID.toString(), byteArrayOf(1, 0))
            if (!ok) finish("CCCD-Schreibauftrag abgelehnt.")
            else handler.postDelayed({ if (active && !registered) finish("Keine ML-Registrierung innerhalb von 18 s.") }, GDI_TIMEOUT_MS)
        } catch (_: SecurityException) { finish("Berechtigung beim Abonnieren entzogen.") }
    }

    /** Read-only handshake step: register the GFDI service; no CLOSE_ALL, reset or pairing. */
    private fun sendRegistration() {
        val t = tx ?: run { finish("ML-TX fehlt."); return }
        writeBytes(t, GarminMlHandshake.registerRequest(GarminMlHandshake.GFDI_SERVICE))
    }

    private fun sendStatusRequest() {
        if (!active || statusRequestSent) return
        val handle = dataHandle ?: run { finish("Kein Daten-Handle nach ML-Registrierung."); return }
        val t = tx ?: run { finish("ML-TX fehlt."); return }
        // Frame the actual device-status request — never reuse the FileList request builder here.
        val protobuf = ProtocolGarminDeviceStatusProtobuf.batteryStatusRequest()
        val frame = ProtocolGarminCompactTransport.frame(0x39, 10, 1, protobuf)
        val cobs = GarminMlCobsCodec.encodeDelimited(frame)
        val chunks = cobs.toList().chunked(ML_MTU_PAYLOAD).map { part ->
            byteArrayOf(handle.toByte()) + part.toByteArray()
        }
        if (chunks.isEmpty()) { finish("Status-Request konnte nicht gerahmt werden."); return }
        notes.add("Status-Request an Handle $handle, Frame=${frame.size} B, Chunks=${chunks.size}")
        statusRequestSent = true
        // WRITE_NO_RESPONSE does not reliably produce a write callback; space the chunks in time.
        chunks.forEachIndexed { index, bytes ->
            handler.postDelayed({ if (active) writeBytes(t, bytes) }, index.toLong() * CHUNK_GAP_MS)
        }
        handler.postDelayed({ if (active) finish("Keine Status-Antwort innerhalb von 18 s.") },
            GDI_TIMEOUT_MS + chunks.size * CHUNK_GAP_MS)
    }

    private fun writeBytes(char: GattCharacteristicInfo, bytes: ByteArray) {
        diagnostics.record(CirqaMetadataDiagnosticKind.WRITE, size = bytes.size)
        val mode = if (char.properties and GattProperties.WRITE_WITHOUT_RESPONSE != 0)
            GattProperties.WRITE_TYPE_NO_RESPONSE else GattProperties.WRITE_TYPE_DEFAULT
        try {
            val ok = gatt?.writeCharacteristic(char.serviceUuid, char.characteristicUuid, bytes, mode) == true
            if (!ok) notes.add("ML-Schreibauftrag abgelehnt")
        } catch (_: SecurityException) { finish("Berechtigung beim Senden entzogen.") }
    }

    private fun onNotification(characteristicUuid: String, value: ByteArray) {
        if (!active || value.isEmpty()) return
        if (rx?.characteristicUuid?.equals(characteristicUuid, true) != true) return
        diagnostics.record(CirqaMetadataDiagnosticKind.NOTIFICATION, size = value.size,
            channel = value.firstOrNull()?.toInt())
        if (!registered) {
            val response = GarminMlOffline.inspectRegisterResponse(value)
            if (response != null && response.serviceId == GarminMlHandshake.GFDI_SERVICE && response.accepted) {
                registered = true
                dataHandle = response.handle
                notes.add("GFDI registriert, Handle=${response.handle}")
                sendStatusRequest()
            }
            return
        }
        if (statusRequestSent) notifications.add(value.clone())
    }

    private fun extraValues(payloads: List<ByteArray>, nowMs: Long, limit: Int = 8): List<LiveDeviceMetadata> {
        val found = LinkedHashSet<String>()
        for (payload in payloads) {
            val candidate = ProtocolGarminDeviceStatusResponseDecoder.stripHandle(payload)
            val frames = ProtocolGarminDeviceStatusResponseDecoder.cobsFrames(candidate)
            for (source in frames + listOf(candidate)) {
                val current = StringBuilder()
                fun flush() {
                    val text = current.toString().trim()
                    current.setLength(0)
                    if (text.length in 3..256 && text.any { it.isLetter() } &&
                        text.all { it == ' ' || it.isLetterOrDigit() || it in ".-_+" }) found.add(text)
                }
                for (byte in source) {
                    val value = byte.toInt() and 0xff
                    if (value in 32..126) current.append(value.toChar()) else flush()
                }
                flush()
            }
            if (found.size >= limit) break
        }
        return found.take(limit).mapIndexed { index, text ->
            LiveDeviceMetadata("gdi_text_${index + 1}", text, null,
                DeviceMetadataSources.GARMIN_GDI_OTHER, nowMs)
        }
    }

    private fun safeClose(g: GattConnection?) { g?.disconnectAndClose() }

    private fun finish(summary: String) {
        handler.post {
            if (!active) { safeClose(gatt); ownership.release(this); return@post }
            active = false
            handler.removeCallbacksAndMessages(null)
            // A late status response may still have arrived: decode before closing.
            if (statusRequestSent && notifications.isNotEmpty()) {
                val parsed = ProtocolGarminDeviceStatusResponseDecoder.decode(notifications)
                if (parsed != null && parsed.isOk && parsed.batteryLevel != null) {
                    val now = System.currentTimeMillis()
                    val level = LiveDeviceMetadata(DeviceMetadataFields.BATTERY_LEVEL,
                        parsed.batteryLevel.toString(), "%", DeviceMetadataSources.GARMIN_GDI_STATUS, now)
                    collected[level.fieldKey] = level
                    parsed.batteryStatus?.let { code ->
                        val status = LiveDeviceMetadata(DeviceMetadataFields.BATTERY_STATUS,
                            ProtocolGarminDeviceStatusProtobuf.statusName(code), null,
                            DeviceMetadataSources.GARMIN_GDI_STATUS, now)
                        collected[status.fieldKey] = status
                    }
                    parsed.hoursRemaining?.let { hours ->
                        val runtime = LiveDeviceMetadata(DeviceMetadataFields.BATTERY_HOURS,
                            hours.toString(), "h", DeviceMetadataSources.GARMIN_GDI_STATUS, now)
                        collected[runtime.fieldKey] = runtime
                    }
                    notes.add("Garmin-Status dekodiert: ${parsed.responseStatusName}")
                } else {
                    notes.add("Garmin-Status nicht dekodierbar (Notifications=${notifications.size}).")
                }
                // Keep every additional value the band offered, even when no battery response came.
                extraValues(notifications, System.currentTimeMillis())
                    .forEach { collected.putIfAbsent(it.fieldKey, it) }
            }
            safeClose(gatt)
            gatt = null
            ownership.release(this)
            val full = buildString {
                append(summary)
                notes.forEach { append(" | ").append(it) }
                append(" | Werte=").append(collected.size)
            }
            val cb = callback
            callback = null
            cb?.invoke(ProbeResult(collected.values.toList(), full))
        }
    }

    fun close() {
        active = false
        handler.removeCallbacksAndMessages(null)
        safeClose(gatt)
        gatt = null
        ownership.release(this)
        callback = null
    }

    private companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val TOTAL_TIMEOUT_MS = 40_000L
        const val GDI_TIMEOUT_MS = 18_000L
        const val ML_MTU_PAYLOAD = 19
        const val CHUNK_GAP_MS = 60L
    }
}


