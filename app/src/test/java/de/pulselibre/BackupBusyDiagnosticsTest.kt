package de.pulselibre

import de.pulselibre.wearable.core.WearableSessionCoordinator
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupBusyDiagnosticsTest {
    @Test fun namesEveryHolderWithItsDuration() {
        assertEquals("restore · session SyncProbe 42s · maintenance FIT-retention 2 min · refresh 9s",
            BackupBusyDiagnostics.describe(true, WearableSessionCoordinator.Holder("SyncProbe", 42_500L),
                "FIT-retention 2 min", 9_400L))
    }

    @Test fun saysSoWhenNothingWasHeld() {
        assertEquals("no holder seen", BackupBusyDiagnostics.describe(false, null, null, null))
    }
}
