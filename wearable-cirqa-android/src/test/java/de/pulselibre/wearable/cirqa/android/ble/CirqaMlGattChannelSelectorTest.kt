package de.pulselibre.wearable.cirqa.android.ble

import de.pulselibre.wearable.android.ble.GattCharacteristicInfo
import de.pulselibre.wearable.android.ble.GattProperties
import de.pulselibre.wearable.cirqa.protocol.GarminMlOffline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaMlGattChannelSelectorTest {
    @Test fun selectsFirstNotifyAndWriteCompatiblePairWithinTheMlService() {
        val pair = GarminMlOffline.characteristicPairCandidates(listOf(RX, TX)).single()
        val result = CirqaMlGattChannelSelector.select(
            listOf(GarminMlOffline.SERVICE_UUID),
            listOf(
                characteristic("0000180f-0000-1000-8000-00805f9b34fb", RX, GattProperties.NOTIFY, true),
                characteristic(GarminMlOffline.SERVICE_UUID, RX, GattProperties.NOTIFY, true),
                characteristic(GarminMlOffline.SERVICE_UUID, TX, GattProperties.WRITE_WITHOUT_RESPONSE),
            ),
        )

        assertTrue(result is CirqaMlGattSelection.Selected)
        assertEquals(pair.rx, (result as CirqaMlGattSelection.Selected).channel.rx.characteristicUuid)
        assertEquals(pair.tx, result.channel.tx.characteristicUuid)
    }

    @Test fun rejectsMissingMlService() {
        val result = CirqaMlGattChannelSelector.select(emptyList(), emptyList())
        assertEquals(
            CirqaMlGattSelection.Failed(CirqaMlGattSetupFailure.ML_SERVICE_NOT_FOUND),
            result,
        )
    }

    @Test fun distinguishesMissingPairFromIncompatiblePair() {
        // No ML RX characteristic in the service: no candidate pair exists at all.
        val missingPair = CirqaMlGattChannelSelector.select(
            listOf(GarminMlOffline.SERVICE_UUID),
            listOf(characteristic(GarminMlOffline.SERVICE_UUID, "00002a19-0000-1000-8000-00805f9b34fb", GattProperties.NOTIFY, true)),
        )
        // A lone RX falls back to a combined RX/TX pair; without a write property it is incompatible.
        val loneNotifyOnlyRx = CirqaMlGattChannelSelector.select(
            listOf(GarminMlOffline.SERVICE_UUID),
            listOf(characteristic(GarminMlOffline.SERVICE_UUID, RX, GattProperties.NOTIFY, true)),
        )
        val incompatiblePair = CirqaMlGattChannelSelector.select(
            listOf(GarminMlOffline.SERVICE_UUID),
            listOf(
                characteristic(GarminMlOffline.SERVICE_UUID, RX, GattProperties.READ, true),
                characteristic(GarminMlOffline.SERVICE_UUID, TX, GattProperties.WRITE),
            ),
        )

        assertEquals(CirqaMlGattSetupFailure.CHARACTERISTIC_PAIR_NOT_FOUND,
            (missingPair as CirqaMlGattSelection.Failed).reason)
        assertEquals(CirqaMlGattSetupFailure.CHANNEL_NOT_COMPATIBLE,
            (incompatiblePair as CirqaMlGattSelection.Failed).reason)
        assertEquals(CirqaMlGattSetupFailure.CHANNEL_NOT_COMPATIBLE,
            (loneNotifyOnlyRx as CirqaMlGattSelection.Failed).reason)
    }

    @Test fun requiresCccdAndKeepsServiceOwnershipStrict() {
        val missingCccd = CirqaMlGattChannelSelector.select(
            listOf(GarminMlOffline.SERVICE_UUID),
            listOf(
                characteristic(GarminMlOffline.SERVICE_UUID, RX, GattProperties.NOTIFY),
                characteristic(GarminMlOffline.SERVICE_UUID, TX, GattProperties.WRITE),
            ),
        )
        val foreignService = CirqaMlGattChannelSelector.select(
            listOf(GarminMlOffline.SERVICE_UUID),
            listOf(
                characteristic("0000180f-0000-1000-8000-00805f9b34fb", RX, GattProperties.NOTIFY, true),
                characteristic(GarminMlOffline.SERVICE_UUID, TX, GattProperties.WRITE),
            ),
        )

        assertEquals(CirqaMlGattSetupFailure.CHANNEL_NOT_COMPATIBLE,
            (missingCccd as CirqaMlGattSelection.Failed).reason)
        assertEquals(CirqaMlGattSetupFailure.CHARACTERISTIC_PAIR_NOT_FOUND,
            (foreignService as CirqaMlGattSelection.Failed).reason)
    }

    @Test fun writePolicyPreservesNoResponsePreferenceAndDefaultFallback() {
        assertEquals(
            GattProperties.WRITE_TYPE_NO_RESPONSE,
            CirqaMlGattWritePolicy.writeType(GattProperties.WRITE or GattProperties.WRITE_WITHOUT_RESPONSE),
        )
        assertEquals(
            GattProperties.WRITE_TYPE_DEFAULT,
            CirqaMlGattWritePolicy.writeType(GattProperties.WRITE),
        )
    }

    private fun characteristic(
        service: String,
        uuid: String,
        properties: Int,
        hasCccd: Boolean = false,
    ) = GattCharacteristicInfo(service, uuid, properties, hasCccd)

    private companion object {
        const val RX = "6a4e2810-667b-11e3-949a-0800200c9a66"
        const val TX = "6a4e2820-667b-11e3-949a-0800200c9a66"
    }
}
