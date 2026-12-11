package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingNotificationThrottleTest {
    @Test fun firstReadingAtOnceThenOncePerMinute() {
        assertTrue(ReadingNotificationThrottle.due(1, 0L, 1_000L))
        assertFalse(ReadingNotificationThrottle.due(2, 1_000L, 2_000L))
        assertFalse(ReadingNotificationThrottle.due(80, 1_000L, 60_999L))
        assertTrue(ReadingNotificationThrottle.due(81, 1_000L, 61_000L))
    }

    @Test fun aClockStepBackDoesNotSilenceTheCounter() {
        assertTrue(ReadingNotificationThrottle.due(5, 100_000L, 50_000L))
    }
}
