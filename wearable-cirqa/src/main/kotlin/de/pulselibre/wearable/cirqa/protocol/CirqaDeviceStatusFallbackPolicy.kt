package de.pulselibre.wearable.cirqa.protocol

/** Android-free GATT channel facts needed to decide whether CIRQA status fallback can run. */
data class CirqaDeviceStatusChannelCapabilities(
    val hasClientConfigurationDescriptor: Boolean,
    val supportsNotifications: Boolean,
    val supportsWrites: Boolean,
)

sealed interface CirqaDeviceStatusFallbackDecision {
    data object GattBatteryAvailable : CirqaDeviceStatusFallbackDecision
    data object ChannelUnavailable : CirqaDeviceStatusFallbackDecision
    data object UseGarminStatusChannel : CirqaDeviceStatusFallbackDecision
}

/** Allows the CIRQA status query only when standard GATT supplied no battery and the ML channel is usable. */
object CirqaDeviceStatusFallbackPolicy {
    fun decide(
        gattBatterySeen: Boolean,
        channel: CirqaDeviceStatusChannelCapabilities?,
    ): CirqaDeviceStatusFallbackDecision {
        if (gattBatterySeen) return CirqaDeviceStatusFallbackDecision.GattBatteryAvailable
        if (channel == null || !channel.hasClientConfigurationDescriptor ||
            !channel.supportsNotifications || !channel.supportsWrites
        ) return CirqaDeviceStatusFallbackDecision.ChannelUnavailable
        return CirqaDeviceStatusFallbackDecision.UseGarminStatusChannel
    }
}
