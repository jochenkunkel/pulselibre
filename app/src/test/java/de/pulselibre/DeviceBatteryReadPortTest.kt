package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceBatteryReadPortTest {
    @Test fun readerReturnsPortReadingWithoutChangingFields() {
        val expected = BatteryReading(64, 6, 1_800_000_000_000L)
        val actual = DeviceBatteryReader.read(DeviceBatteryReadPort { expected })
        assertEquals(expected, actual)
    }

    @Test fun readerReturnsNullWhenPortFails() {
        val actual = DeviceBatteryReader.read(DeviceBatteryReadPort { error("database unavailable") })
        assertNull(actual)
    }
}
