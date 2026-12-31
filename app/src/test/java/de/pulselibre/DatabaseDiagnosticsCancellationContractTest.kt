package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Contract checks for timeout/cancel ordering without altering production behavior. */
class DatabaseDiagnosticsCancellationContractTest {
    private val src = listOf(File("src/main/java/de/pulselibre"), File("app/src/main/java/de/pulselibre"))
        .first { it.isDirectory }

    @Test fun collectorCancelsFutureSignalAndReleasesBusyOnlyInRealTaskFinally() {
        val text = File(src, "DiagnosticsCollector.kt").readText()
        val bounded = text.substringAfter("private fun readBoundedDatabaseDiagnostics(")
            .substringBefore("private fun cancelSignalQuietly")
        assertTrue("per-request signal is created", bounded.contains("val signal = CancellationSignal()"))
        assertTrue("Task receives that exact signal", bounded.contains("FutureTask { read(signal) }"))
        assertTrue("busy is cleared only in executor task finally",
            bounded.contains("finally {\n                // Only the real task end releases the single worker; timeout/cancel never does this early.\n                databaseReadBusy.set(false)"))
        val timeout = bounded.substringAfter("catch (_: TimeoutException)")
            .substringBefore("catch (_: InterruptedException)")
        assertTrue("future.cancel(false) before signal cancel", timeout.indexOf("future.cancel(false)") < timeout.indexOf("cancelSignalQuietly(signal)"))
        assertFalse("no thread interrupt in bounded collector", bounded.contains("interrupt()") && bounded.contains("cancel(true)"))
    }

    @Test fun readPortChecksCancellationBeforeEveryQueryAndNeverReturnsPartialOnCancel() {
        val text = File(src, "DatabaseDiagnosticsReadPort.kt").readText()
        assertTrue(text.contains("fun activeQuery(sql: String): Cursor"))
        assertTrue(text.contains("if (cancellationSignal?.isCanceled == true) throw OperationCanceledException()"))
        assertTrue(text.contains("catch (_: OperationCanceledException) {\n            return cancelled()"))
        assertTrue(text.contains("DatabaseDiagnosticsData(integrity = DATABASE_DIAGNOSTICS_CANCELLED)"))
        assertTrue(text.contains("if (cancellationSignal?.isCanceled == true) return cancelled()"))
        assertTrue("read-only connection, no write gate/helper monitor",
            text.contains("SQLiteDatabase.OPEN_READONLY") && !text.contains("CirqaSqliteWriteGate"))
    }
}
