package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class DashboardWorkerWatchStepTest {
    private fun frame(cls: String, method: String) = StackTraceElement(cls, method, "F.kt", 1)

    @Test
    fun namesFirstAppFrameWithoutPackage() {
        val stack = arrayOf(
            frame("android.database.sqlite.SQLiteConnection", "nativeExecute"),
            frame("de.pulselibre.ObservationRollups", "update"),
            frame("de.pulselibre.MainActivity", "scheduleUnknownFitInventoryScan")
        )
        assertEquals("ObservationRollups.update", DashboardWorkerWatch.topAppFrame(stack))
    }

    @Test
    fun skipsTheWatchItselfAndReportsUnknownWithoutStack() {
        val stack = arrayOf(frame("de.pulselibre.DashboardWorkerWatch\$runMaintenanceOnce\$1", "run"))
        assertEquals("unknown", DashboardWorkerWatch.topAppFrame(stack))
        assertEquals("unknown", DashboardWorkerWatch.topAppFrame(null))
    }
}
