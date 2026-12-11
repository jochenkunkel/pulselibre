package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class AggregationMaintenanceFailureSiteTest {
    @Test fun keepsOnlyResultCodeAndFirstAppFrame() {
        val e = IllegalStateException("database is locked (code 5 SQLITE_BUSY): , while compiling: SELECT private FROM x WHERE v=42")
        e.stackTrace = arrayOf(
            StackTraceElement("android.database.sqlite.SQLiteConnection", "nativeExecute", "SQLiteConnection.java", 1),
            StackTraceElement("de.pulselibre.CirqaDatabase", "archiveExistingDownloads", "CirqaDatabase.kt", 1234))
        assertEquals("; code 5 SQLITE_BUSY; CirqaDatabase.archiveExistingDownloads:1234", AggregationMaintenanceDiagnostics.failureSite(e))
    }

    @Test fun nothingKnownAddsNothing() {
        val e = RuntimeException("x"); e.stackTrace = emptyArray()
        assertEquals("", AggregationMaintenanceDiagnostics.failureSite(e))
    }

    @Test fun concurrentRefreshIsNamedInTheStage() {
        org.junit.Assert.assertEquals("FIT-retention [refresh 15s]",
            AggregationMaintenanceDiagnostics.withConcurrentRefresh("FIT-retention", 15_248L))
        org.junit.Assert.assertEquals("FIT-retention",
            AggregationMaintenanceDiagnostics.withConcurrentRefresh("FIT-retention", null))
    }
}
