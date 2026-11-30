package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncLogLineTest {
    @Test fun keepsOnlyDiagnosticFields() {
        val line = SyncLogLine.of("120-s-Zeitlimit ohne Fortschritt; incompleteReason=session-time-limit; bandActivity=5,activityEnd=save-sent, files=[successful=0,notSuccessful=0]")
        assertEquals("incompleteReason=session-time-limit bandActivity=5 activityEnd=save-sent successful=0 notSuccessful=0 timeout=120s", line)
    }

    @Test fun shortFallbackForPlainMessages() {
        assertEquals("CIRQA Bluetooth belegt", SyncLogLine.of("CIRQA Bluetooth belegt"))
    }
}
