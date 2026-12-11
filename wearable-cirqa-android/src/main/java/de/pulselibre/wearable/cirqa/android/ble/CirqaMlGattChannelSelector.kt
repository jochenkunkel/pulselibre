package de.pulselibre.wearable.cirqa.android.ble

import de.pulselibre.wearable.android.ble.GattCharacteristicInfo
import de.pulselibre.wearable.android.ble.GattProperties
import de.pulselibre.wearable.cirqa.protocol.GarminMlOffline

data class CirqaMlGattChannel(
    val serviceUuid: String,
    val rx: GattCharacteristicInfo,
    val tx: GattCharacteristicInfo,
)

enum class CirqaMlGattSetupFailure {
    DISCOVERY_START_REJECTED,
    SERVICE_DISCOVERY_FAILED,
    ML_SERVICE_NOT_FOUND,
    CHARACTERISTIC_PAIR_NOT_FOUND,
    CHANNEL_NOT_COMPATIBLE,
    NOTIFICATIONS_REJECTED,
    CCCD_WRITE_REJECTED,
    PERMISSION_DENIED,
}

sealed interface CirqaMlGattSelection {
    data class Selected(val channel: CirqaMlGattChannel) : CirqaMlGattSelection
    data class Failed(val reason: CirqaMlGattSetupFailure) : CirqaMlGattSelection
}

/** Selects a usable Garmin ML notification/write pair from generic GATT discovery results. */
object CirqaMlGattChannelSelector {
    fun select(
        serviceUuids: List<String>,
        characteristics: List<GattCharacteristicInfo>,
    ): CirqaMlGattSelection {
        val serviceUuid = serviceUuids.firstOrNull { it.equals(GarminMlOffline.SERVICE_UUID, ignoreCase = true) }
            ?: return CirqaMlGattSelection.Failed(CirqaMlGattSetupFailure.ML_SERVICE_NOT_FOUND)
        val mlCharacteristics = characteristics.filter { it.serviceUuid.equals(serviceUuid, ignoreCase = true) }
        val pairs = GarminMlOffline.characteristicPairCandidates(mlCharacteristics.map { it.characteristicUuid })
        if (pairs.isEmpty()) return CirqaMlGattSelection.Failed(CirqaMlGattSetupFailure.CHARACTERISTIC_PAIR_NOT_FOUND)

        val selected = pairs.firstNotNullOfOrNull { pair ->
            val rx = mlCharacteristics.firstOrNull { it.characteristicUuid.equals(pair.rx, ignoreCase = true) }
            val tx = mlCharacteristics.firstOrNull { it.characteristicUuid.equals(pair.tx, ignoreCase = true) }
            if (rx != null && tx != null &&
                rx.properties and GattProperties.NOTIFY != 0 &&
                rx.hasClientConfigurationDescriptor &&
                tx.properties and (GattProperties.WRITE or GattProperties.WRITE_WITHOUT_RESPONSE) != 0
            ) CirqaMlGattChannel(serviceUuid, rx, tx) else null
        }
        return selected?.let(CirqaMlGattSelection::Selected)
            ?: CirqaMlGattSelection.Failed(CirqaMlGattSetupFailure.CHANNEL_NOT_COMPATIBLE)
    }
}

/** Preserves CIRQA's existing preference for write-without-response when the TX property allows it. */
enum class CirqaMlGattWriteMode { WITH_RESPONSE, WITHOUT_RESPONSE }

object CirqaMlGattWritePolicy {
    fun mode(characteristicProperties: Int): CirqaMlGattWriteMode =
        if (characteristicProperties and GattProperties.WRITE_WITHOUT_RESPONSE != 0)
            CirqaMlGattWriteMode.WITHOUT_RESPONSE else CirqaMlGattWriteMode.WITH_RESPONSE

    fun writeType(characteristicProperties: Int): Int = when (mode(characteristicProperties)) {
        CirqaMlGattWriteMode.WITH_RESPONSE -> GattProperties.WRITE_TYPE_DEFAULT
        CirqaMlGattWriteMode.WITHOUT_RESPONSE -> GattProperties.WRITE_TYPE_NO_RESPONSE
    }
}
