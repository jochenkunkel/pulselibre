package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

class CirqaDeviceStatusFallbackPolicyTest {
    @Test
    fun standardGattBatteryPreventsTheGarminFallback() {
        assertEquals(
            CirqaDeviceStatusFallbackDecision.GattBatteryAvailable,
            CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen = true, channel = null),
        )
    }

    @Test
    fun rejectsMissingOrIncompatibleChannels() {
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen = false, channel = null),
        )
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(false, channel(hasCccd = false)),
        )
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(false, channel(supportsNotifications = false)),
        )
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(false, channel(supportsWrites = false)),
        )
    }

    @Test
    fun selectsTheGarminStatusChannelOnlyWhenEveryCapabilityIsPresent() {
        assertEquals(
            CirqaDeviceStatusFallbackDecision.UseGarminStatusChannel,
            CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen = false, channel = channel()),
        )
    }

    private fun channel(
        hasCccd: Boolean = true,
        supportsNotifications: Boolean = true,
        supportsWrites: Boolean = true,
    ) = CirqaDeviceStatusChannelCapabilities(
        hasClientConfigurationDescriptor = hasCccd,
        supportsNotifications = supportsNotifications,
        supportsWrites = supportsWrites,
    )
}
