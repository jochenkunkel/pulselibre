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

    @Test fun describeStepNamesStarterDurationStateAndAppFrame() {
        val stack = arrayOf(StackTraceElement("android.database.sqlite.SQLiteConnection", "nativeExecute", null, 0),
            StackTraceElement("de.pulselibre.ObservationRollups", "update", null, 0))
        assertEquals("app-start 61s RUNNABLE ObservationRollups.update",
            DashboardWorkerWatch.describeStep("app-start", 61_500, "RUNNABLE", stack))
    }

    @Test fun describeStepFallsBackToTopFrameWhenNoAppFrame() {
        val stack = arrayOf(StackTraceElement("java.util.concurrent.LinkedBlockingQueue", "take", null, 0))
        assertEquals("after-sync 3s WAITING java.util.concurrent.LinkedBlockingQueue.take",
            DashboardWorkerWatch.describeStep("after-sync", 3_000, "WAITING", stack))
    }

    @Test fun describeStepReportsMissingThread() {
        assertEquals("none 0s no-thread none", DashboardWorkerWatch.describeStep("none", 0, null, null))
    }

    @Test fun nowNamesStageMinutesStateAndTopFrames() {
        val stack = arrayOf(
            StackTraceElement("java.lang.Object", "wait", null, -2),
            StackTraceElement("android.database.sqlite.SQLiteConnectionPool", "waitForConnection", null, 1),
            StackTraceElement("a.b", "c", null, 3),
            StackTraceElement("x.y", "z", null, 4))
        org.junit.Assert.assertEquals(
            "app-start/FIT-import/recover 7 min WAITING: Object.wait < SQLiteConnectionPool.waitForConnection < b.c",
            DashboardWorkerWatch.describeNow("app-start", "FIT-import/recover", 7 * 60_000L + 5, "WAITING", stack))
        org.junit.Assert.assertEquals("after-sync/start 0 min no-thread: none",
            DashboardWorkerWatch.describeNow("after-sync", "", 1_000, null, null))
    }
}
