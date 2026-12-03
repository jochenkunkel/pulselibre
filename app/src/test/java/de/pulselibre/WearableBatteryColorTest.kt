package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WearableBatteryColorTest {
    private val neutral = 0xFF8990A0.toInt()

    @Test fun batteryThresholds() {
        assertEquals(0xFF16A34A.toInt(), WearableStatusButton.batteryLevelColor(100, false, neutral))
        assertEquals(0xFF16A34A.toInt(), WearableStatusButton.batteryLevelColor(30, false, neutral))
        assertEquals(0xFFFACC15.toInt(), WearableStatusButton.batteryLevelColor(29, false, neutral))
        assertEquals(0xFFEA580C.toInt(), WearableStatusButton.batteryLevelColor(11, false, neutral))
        assertEquals(0xFFD33D46.toInt(), WearableStatusButton.batteryLevelColor(10, false, neutral))
        assertEquals(0xFFD33D46.toInt(), WearableStatusButton.batteryLevelColor(0, false, neutral))
    }

    @Test fun intermediateColorIsInterpolated() {
        val color = WearableStatusButton.batteryLevelColor(20, false, neutral)
        assertEquals(0xFF, (color ushr 24) and 0xFF)
        assertNotEquals(color, WearableStatusButton.batteryLevelColor(29, false, neutral))
        assertNotEquals(color, WearableStatusButton.batteryLevelColor(11, false, neutral))
    }

    @Test fun missingInvalidOrStaleBatteryIsNeutral() {
        assertEquals(neutral, WearableStatusButton.batteryLevelColor(null, false, neutral))
        assertEquals(neutral, WearableStatusButton.batteryLevelColor(50, true, neutral))
        assertEquals(neutral, WearableStatusButton.batteryLevelColor(-1, false, neutral))
        assertEquals(neutral, WearableStatusButton.batteryLevelColor(101, false, neutral))
    }
}
