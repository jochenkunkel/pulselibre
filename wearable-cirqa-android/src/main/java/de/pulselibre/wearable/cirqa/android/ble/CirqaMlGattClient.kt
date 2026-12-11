package de.pulselibre.wearable.cirqa.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import de.pulselibre.wearable.android.ble.AndroidGattTransport
import de.pulselibre.wearable.android.ble.GattCharacteristicInfo
import de.pulselibre.wearable.android.ble.GattConnection
import de.pulselibre.wearable.android.ble.GattProperties
import java.util.UUID

/**
 * CIRQA-specific GATT setup over the vendor-neutral Android transport. Owns ML service/channel
 * discovery and notification subscription while leaving handshake sequencing and payload handling
 * to the application listener.
 */
class CirqaMlGattClient private constructor(private val listener: Listener) : GattConnection.Listener {
    interface Listener {
        /** Return false to fence stale or already-terminated sessions before discovery begins. */
        fun onConnectionState(status: Int, newState: Int): Boolean
        /** Return false to fence stale or terminated sessions before channel setup. */
        fun onServicesDiscovered(status: Int): Boolean
        /** Return false to stop before notifications are enabled. */
        fun onChannelSelected(channel: CirqaMlGattChannel): Boolean
        fun onSetupFailure(reason: CirqaMlGattSetupFailure, status: Int?)
        fun onCccdWrite(status: Int)
        fun onNotification(characteristicUuid: String, value: ByteArray)
        fun onCharacteristicWrite(characteristicUuid: String, status: Int)
    }

    @Volatile
    private var connection: GattConnection? = null

    @Volatile
    private var selectedRxUuid: String? = null

    @Volatile
    private var selectedChannel: CirqaMlGattChannel? = null

    val txProperties: Int? get() = selectedChannel?.tx?.properties
    val txWriteMode: CirqaMlGattWriteMode? get() = selectedChannel?.let { CirqaMlGattWritePolicy.mode(it.tx.properties) }

    /** Writes to the selected CIRQA ML TX characteristic using its supported GATT write mode. */
    @SuppressLint("MissingPermission")
    fun writeTx(value: ByteArray): Boolean? {
        val channel = selectedChannel ?: return null
        val gatt = connection ?: return null
        val writeType = CirqaMlGattWritePolicy.writeType(channel.tx.properties)
        return gatt.writeCharacteristic(channel.serviceUuid, channel.tx.characteristicUuid, value, writeType)
    }

    @SuppressLint("MissingPermission")
    fun requestLowPowerPriority(): Boolean =
        connection?.requestConnectionPriority(GattProperties.CONNECTION_PRIORITY_LOW_POWER) ?: false

    fun closeSession() {
        connection?.disconnectAndClose()
        connection = null
        selectedRxUuid = null
        selectedChannel = null
    }

    @SuppressLint("MissingPermission")
    override fun onConnectionState(status: Int, newState: Int) {
        if (!listener.onConnectionState(status, newState)) return
        if (status != GattProperties.STATUS_SUCCESS || newState != GattProperties.STATE_CONNECTED) return
        val gatt = connection ?: run {
            listener.onSetupFailure(CirqaMlGattSetupFailure.DISCOVERY_START_REJECTED, null)
            return
        }
        try {
            if (!gatt.discoverServices())
                listener.onSetupFailure(CirqaMlGattSetupFailure.DISCOVERY_START_REJECTED, null)
        } catch (_: SecurityException) {
            listener.onSetupFailure(CirqaMlGattSetupFailure.PERMISSION_DENIED, null)
        }
    }

    override fun onServicesDiscovered(
        status: Int,
        serviceUuids: List<String>,
        characteristics: List<GattCharacteristicInfo>,
    ) {
        if (!listener.onServicesDiscovered(status)) return
        if (status != GattProperties.STATUS_SUCCESS) {
            listener.onSetupFailure(CirqaMlGattSetupFailure.SERVICE_DISCOVERY_FAILED, status)
            return
        }
        when (val selection = CirqaMlGattChannelSelector.select(serviceUuids, characteristics)) {
            is CirqaMlGattSelection.Failed -> listener.onSetupFailure(selection.reason, null)
            is CirqaMlGattSelection.Selected -> setupChannel(selection.channel)
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupChannel(channel: CirqaMlGattChannel) {
        if (!listener.onChannelSelected(channel)) return
        selectedChannel = channel
        selectedRxUuid = channel.rx.characteristicUuid
        val gatt = connection ?: run {
            listener.onSetupFailure(CirqaMlGattSetupFailure.DISCOVERY_START_REJECTED, null)
            return
        }
        try {
            if (!gatt.setCharacteristicNotification(channel.serviceUuid, channel.rx.characteristicUuid, true)) {
                listener.onSetupFailure(CirqaMlGattSetupFailure.NOTIFICATIONS_REJECTED, null)
                return
            }
            if (!gatt.writeDescriptor(
                    channel.serviceUuid,
                    channel.rx.characteristicUuid,
                    CCCD_UUID,
                    ENABLE_NOTIFICATION_VALUE,
                )
            ) listener.onSetupFailure(CirqaMlGattSetupFailure.CCCD_WRITE_REJECTED, null)
        } catch (_: SecurityException) {
            listener.onSetupFailure(CirqaMlGattSetupFailure.PERMISSION_DENIED, null)
        }
    }

    override fun onCharacteristicRead(characteristicUuid: String, value: ByteArray, status: Int) = Unit

    override fun onDescriptorWrite(descriptorUuid: String, status: Int) {
        if (descriptorUuid.equals(CCCD_UUID, ignoreCase = true) && selectedRxUuid != null)
            listener.onCccdWrite(status)
    }

    override fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray) =
        listener.onNotification(characteristicUuid, value.clone())

    override fun onCharacteristicWrite(characteristicUuid: String, status: Int) =
        listener.onCharacteristicWrite(characteristicUuid, status)

    companion object {
        private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
        private val ENABLE_NOTIFICATION_VALUE = byteArrayOf(1, 0)

        /** Connects using the generic transport and routes all callbacks through this CIRQA adapter. */
        @SuppressLint("MissingPermission")
        fun connect(
            context: Context,
            device: BluetoothDevice,
            callbackHandler: Handler,
            listener: Listener,
        ): CirqaMlGattClient? {
            val client = CirqaMlGattClient(listener)
            val gatt = AndroidGattTransport.connect(context, device, callbackHandler, client)
            client.connection = gatt
            return if (gatt == null) null else client
        }
    }
}
