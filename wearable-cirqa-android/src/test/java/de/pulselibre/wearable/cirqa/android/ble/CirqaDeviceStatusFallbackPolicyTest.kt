package de.pulselibre.wearable.cirqa.android.ble

import de.pulselibre.wearable.android.ble.GattCharacteristicInfo
import de.pulselibre.wearable.android.ble.GattProperties
import org.junit.Assert.assertEquals
import org.junit.Test

class CirqaDeviceStatusFallbackPolicyTest {
    @Test fun existingGattBatteryPreventsTheGarminFallback() {
        assertEquals(
            CirqaDeviceStatusFallbackDecision.GattBatteryAvailable,
            CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen = true, channel = null),
        )
    }

    @Test fun rejectsMissingOrIncompatibleChannels() {
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen = false, channel = null),
        )
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(false, channel(rxProperties = GattProperties.READ)),
        )
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(false, channel(hasCccd = false)),
        )
        assertEquals(
            CirqaDeviceStatusFallbackDecision.ChannelUnavailable,
            CirqaDeviceStatusFallbackPolicy.decide(false, channel(txProperties = GattProperties.READ)),
        )
    }

    @Test fun acceptsOnlyTheProvidedCompatibleChannel() {
        val channel = channel()

        assertEquals(
            CirqaDeviceStatusFallbackDecision.UseChannel(channel),
            CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen = false, channel = channel),
        )
    }

    private fun channel(
        rxProperties: Int = GattProperties.NOTIFY,
        txProperties: Int = GattProperties.WRITE_WITHOUT_RESPONSE,
        hasCccd: Boolean = true,
    ) = CirqaMlGattChannel(
        serviceUuid = "ml-service",
        rx = GattCharacteristicInfo("ml-service", "rx", rxProperties, hasCccd),
        tx = GattCharacteristicInfo("ml-service", "tx", txProperties, false),
    )
}
