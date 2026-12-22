package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearableStatusReadPortContractTest {
    private val inputs = WearableStatusReader.Inputs(
        respiration = RespirationSample(1_000L, 15.0),
        battery = BatteryReading(67, null, 1_200L, source = "GATT_BATTERY"),
        lastPulseMs = 900L
    )

    @Test fun helperReturnsPortInputs() {
        assertEquals(inputs, readWearableStatusOrNull(WearableStatusReadPort { inputs }))
    }

    @Test fun helperReturnsNullWhenPortFails() {
        assertNull(readWearableStatusOrNull(WearableStatusReadPort { error("busy") }))
    }
}
