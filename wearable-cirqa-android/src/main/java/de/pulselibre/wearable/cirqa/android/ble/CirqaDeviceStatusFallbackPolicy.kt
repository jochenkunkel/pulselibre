package de.pulselibre.wearable.cirqa.android.ble

import de.pulselibre.wearable.android.ble.GattProperties

sealed interface CirqaDeviceStatusFallbackDecision {
    data object GattBatteryAvailable : CirqaDeviceStatusFallbackDecision
    data object ChannelUnavailable : CirqaDeviceStatusFallbackDecision
    data class UseChannel(val channel: CirqaMlGattChannel) : CirqaDeviceStatusFallbackDecision
}

/** Allows the CIRQA status query only when GATT supplied no battery value and the ML channel is usable. */
object CirqaDeviceStatusFallbackPolicy {
    fun decide(
        gattBatterySeen: Boolean,
        channel: CirqaMlGattChannel?,
    ): CirqaDeviceStatusFallbackDecision {
        if (gattBatterySeen) return CirqaDeviceStatusFallbackDecision.GattBatteryAvailable
        if (channel == null || !channel.rx.hasClientConfigurationDescriptor ||
            channel.rx.properties and GattProperties.NOTIFY == 0 ||
            channel.tx.properties and (GattProperties.WRITE or GattProperties.WRITE_WITHOUT_RESPONSE) == 0
        ) return CirqaDeviceStatusFallbackDecision.ChannelUnavailable
        return CirqaDeviceStatusFallbackDecision.UseChannel(channel)
    }
}
