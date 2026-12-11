package de.pulselibre.wearable.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import java.util.UUID

/** Vendor-neutral view of a discovered GATT characteristic. UUIDs are canonical strings. */
data class GattCharacteristicInfo(
    val serviceUuid: String,
    val characteristicUuid: String,
    val properties: Int,
    val hasClientConfigurationDescriptor: Boolean,
)

/** Bluetooth SIG/GATT property and write-type bit values, kept out of the protocol state machines. */
object GattProperties {
    const val READ = 0x02
    const val WRITE_WITHOUT_RESPONSE = 0x04
    const val WRITE = 0x08
    const val NOTIFY = 0x10
    const val WRITE_TYPE_DEFAULT = 2
    const val WRITE_TYPE_NO_RESPONSE = 1
    const val STATUS_SUCCESS = 0
    const val STATE_DISCONNECTED = 0
    const val STATE_CONNECTED = 2
    const val CONNECTION_PRIORITY_LOW_POWER = 2
}

/** Android GATT operations and callback translation used by vendor-specific BLE protocol adapters. */
interface GattConnection {
    interface Listener {
        fun onConnectionState(status: Int, newState: Int)
        fun onServicesDiscovered(
            status: Int,
            serviceUuids: List<String>,
            characteristics: List<GattCharacteristicInfo>,
        )
        fun onCharacteristicRead(characteristicUuid: String, value: ByteArray, status: Int)
        fun onDescriptorWrite(descriptorUuid: String, status: Int)
        fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray)
        fun onCharacteristicWrite(characteristicUuid: String, status: Int)
    }

    fun discoverServices(): Boolean
    fun readCharacteristic(serviceUuid: String, characteristicUuid: String): Boolean
    fun setCharacteristicNotification(serviceUuid: String, characteristicUuid: String, enabled: Boolean): Boolean
    fun writeDescriptor(serviceUuid: String, characteristicUuid: String, descriptorUuid: String, value: ByteArray): Boolean
    fun writeCharacteristic(serviceUuid: String, characteristicUuid: String, value: ByteArray, writeType: Int): Boolean
    fun requestConnectionPriority(priority: Int): Boolean
    fun disconnectAndClose()
}

/** Owns the Android BluetoothGatt handle; caller owns permission policy, protocol sequencing and timeout policy. */
object AndroidGattTransport {
    @SuppressLint("MissingPermission")
    fun connect(
        context: Context,
        device: BluetoothDevice,
        callbackHandler: Handler,
        listener: GattConnection.Listener,
    ): GattConnection? {
        val connection = AndroidGattConnection(listener)
        connection.attach(device.connectGatt(
            context,
            false,
            connection.callback,
            BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK,
            callbackHandler,
        ))
        return if (connection.hasGatt) connection else null
    }
}

@SuppressLint("MissingPermission")
private class AndroidGattConnection(private val listener: GattConnection.Listener) : GattConnection {
    @Volatile private var gatt: BluetoothGatt? = null
    val hasGatt: Boolean get() = gatt != null

    val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) =
            listener.onConnectionState(status, newState)

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val services = gatt.services.orEmpty()
            val characteristics = services.flatMap { it.characteristics.orEmpty() }.map { ch ->
                GattCharacteristicInfo(
                    serviceUuid = ch.service.uuid.toString(),
                    characteristicUuid = ch.uuid.toString(),
                    properties = ch.properties,
                    hasClientConfigurationDescriptor = ch.getDescriptor(CCCD_UUID) != null,
                )
            }
            listener.onServicesDiscovered(
                status,
                services.map { it.uuid.toString() },
                characteristics,
            )
        }

        @Deprecated("Android compatibility callback")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            listener.onCharacteristicRead(characteristic.uuid.toString(), characteristic.value?.clone() ?: byteArrayOf(), status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
        ) = listener.onCharacteristicRead(characteristic.uuid.toString(), value.clone(), status)

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            listener.onDescriptorWrite(descriptor.uuid.toString(), status)

        @Deprecated("Android compatibility callback")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            listener.onCharacteristicChanged(characteristic.uuid.toString(), characteristic.value?.clone() ?: byteArrayOf())
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray,
        ) = listener.onCharacteristicChanged(characteristic.uuid.toString(), value.clone())

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            listener.onCharacteristicWrite(characteristic.uuid.toString(), status)
    }

    fun attach(value: BluetoothGatt?) { gatt = value }

    override fun discoverServices(): Boolean = gatt?.discoverServices() ?: false

    override fun readCharacteristic(serviceUuid: String, characteristicUuid: String): Boolean =
        characteristic(serviceUuid, characteristicUuid)?.let { ch ->
            @Suppress("DEPRECATION")
            gatt?.readCharacteristic(ch) == true
        } ?: false

    override fun setCharacteristicNotification(serviceUuid: String, characteristicUuid: String, enabled: Boolean): Boolean =
        characteristic(serviceUuid, characteristicUuid)?.let { ch -> gatt?.setCharacteristicNotification(ch, enabled) == true } ?: false

    override fun writeDescriptor(
        serviceUuid: String, characteristicUuid: String, descriptorUuid: String, value: ByteArray,
    ): Boolean {
        val owner = gatt ?: return false
        val descriptor = characteristic(serviceUuid, characteristicUuid)?.getDescriptor(UUID.fromString(descriptorUuid))
            ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            owner.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value.clone()
            @Suppress("DEPRECATION")
            owner.writeDescriptor(descriptor)
        }
    }

    override fun writeCharacteristic(
        serviceUuid: String, characteristicUuid: String, value: ByteArray, writeType: Int,
    ): Boolean {
        val owner = gatt ?: return false
        val ch = characteristic(serviceUuid, characteristicUuid) ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            owner.writeCharacteristic(ch, value, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = value.clone()
            @Suppress("DEPRECATION")
            owner.writeCharacteristic(ch)
        }
    }

    override fun requestConnectionPriority(priority: Int): Boolean =
        gatt?.requestConnectionPriority(priority) ?: false

    override fun disconnectAndClose() {
        val current = gatt ?: return
        gatt = null
        try { current.disconnect() } catch (_: Exception) { }
        try { current.close() } catch (_: Exception) { }
    }

    private fun characteristic(serviceUuid: String, characteristicUuid: String): BluetoothGattCharacteristic? =
        runCatching {
            gatt?.getService(UUID.fromString(serviceUuid))?.getCharacteristic(UUID.fromString(characteristicUuid))
        }.getOrNull()

    private companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
