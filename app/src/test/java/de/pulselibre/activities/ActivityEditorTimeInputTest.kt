package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class ActivityEditorTimeInputTest {
    private val berlin = ZoneId.of("Europe/Berlin")

    @Test fun validSecondPrecisionAndLeapDayParse() {
        assertEquals(
            LocalDateTime.of(2028, 2, 29, 12, 0, 0).atZone(berlin).toInstant().toEpochMilli(),
            ActivityEditorTimeInput.parse("2028-02-29 12:00:00", berlin),
        )
    }

    @Test fun impossibleCalendarDateIsRejected() {
        assertNull(ActivityEditorTimeInput.parse("2026-02-30 10:00:00", berlin))
        assertNull(ActivityEditorTimeInput.parse("2026-13-01 10:00:00", berlin))
        assertNull(ActivityEditorTimeInput.parse("not-a-date", berlin))
    }

    @Test fun springForwardNonexistentLocalTimeIsRejected() {
        assertNull(ActivityEditorTimeInput.parse("2026-03-29 02:30:00", berlin))
    }

    @Test fun fallBackAmbiguousLocalTimeResolvesDeterministicallyToEarlierInstant() {
        assertEquals(
            LocalDateTime.of(2026, 10, 25, 2, 30, 0).toInstant(ZoneOffset.ofHours(2)).toEpochMilli(),
            ActivityEditorTimeInput.parse("2026-10-25 02:30:00", berlin),
        )
        assertNotNull(ActivityEditorTimeInput.parse("2026-10-25 03:30:00", berlin))
    }
}
