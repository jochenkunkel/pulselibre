package de.pulselibre.wearable.android.ble

import org.junit.Assert.assertEquals
import org.junit.Test

class StandardGattMetadataReadPlannerTest {
    @Test fun prioritizesKnownMetadataButPreservesDiscoveryOrderWithinPriority() {
        val unknownFirst = characteristic("0000fff1-0000-1000-8000-00805f9b34fb")
        val battery = characteristic("00002a19-0000-1000-8000-00805f9b34fb")
        val firmware = characteristic("2a26")
        val unknownLast = characteristic("abcd")

        val plan = StandardGattMetadataReadPlanner.plan(listOf(unknownFirst, battery, firmware, unknownLast))

        assertEquals(4, plan.readableCount)
        assertEquals(listOf(battery, firmware, unknownFirst, unknownLast), plan.characteristics)
    }

    @Test fun filtersNonReadableCharacteristicsAndCapsTheQueue() {
        val nonReadable = characteristic("non-readable", GattProperties.WRITE)
        val unknown = (0 until StandardGattMetadataReadPlanner.MAX_READS + 1).map { index ->
            characteristic("fff${index.toString(16)}")
        }
        val battery = characteristic("2a19")
        val inputs = listOf(nonReadable) + unknown + battery

        val plan = StandardGattMetadataReadPlanner.plan(inputs)

        assertEquals(StandardGattMetadataReadPlanner.MAX_READS + 2, plan.readableCount)
        assertEquals(StandardGattMetadataReadPlanner.MAX_READS, plan.characteristics.size)
        assertEquals(battery, plan.characteristics.first())
        assertEquals(unknown.take(StandardGattMetadataReadPlanner.MAX_READS - 1), plan.characteristics.drop(1))
    }

    private fun characteristic(uuid: String, properties: Int = GattProperties.READ) =
        GattCharacteristicInfo("service", uuid, properties, false)
}
