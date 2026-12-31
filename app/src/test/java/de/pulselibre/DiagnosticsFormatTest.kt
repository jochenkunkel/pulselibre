package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsFormatTest {
    private val snapshot = DiagnosticsSnapshot(
        appVersion = "2.0.0_build1", androidRelease = "15", sdkInt = 35, deviceModel = "samsung SM-X",
        dbIntegrity = "ok", dbBytes = 62_000_000, tableCounts = linkedMapOf("events" to 125_000L, "fit_unmapped_fields" to null),
        verifiedFitFiles = 31, verifiedFitBytes = 4_200_000, recorderFlagFresh = true, serviceAlive = false,
        lastReadingAgeSeconds = 95, heartbeatAgeSeconds = 130, bluetoothEnabled = true,
        permissionConnect = true, permissionScan = false, permissionNotifications = true,
        fitInventory = "Importierbare Schlüssel in Datenbank: 1"
    )

    @Test fun sectionsContainTheKeyFacts() {
        assertTrue(DiagnosticsFormat.app(snapshot).contains("quick_check): ok"))
        assertTrue(DiagnosticsFormat.app(snapshot).contains("59,1 MB"))
        val bt = DiagnosticsFormat.bluetooth(snapshot)
        assertTrue(bt.contains("Berechtigung Geräte in der Nähe (Suchen): nein"))
        assertTrue(bt.contains("Aufzeichnungsdienst läuft: nein"))     // fresh flag but service gone (#212 case)
        assertTrue(bt.contains("vor 1 min"))
        val sync = DiagnosticsFormat.sync(snapshot)
        assertTrue(sync.contains("Verifizierte FIT-Dateien lokal: 31"))
        assertTrue(sync.contains("Tabelle fit_unmapped_fields: unbekannt"))
        assertTrue(sync.contains("Tabelle events: 125000 Zeilen"))
        assertTrue(sync.contains("Importierbare Schlüssel in Datenbank: 1"))
    }

    @Test fun exportPackageIsRedactedByConstruction() {
        val report = DiagnosticsFormat.exportPackage(snapshot, "19.11.2026 22:00")
        assertTrue(report.contains("[App]") && report.contains("[Bluetooth]") && report.contains("[Synchronisation]"))
        assertTrue(report.contains("Keine MAC-Adressen"))
        assertFalse("MAC-ähnliche Muster dürfen nicht vorkommen", Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}").containsMatchIn(report))
        assertFalse(report.lowercase().contains("seriennummer:"))
    }

    @Test fun missingValuesAreShownHonestly() {
        val unknown = snapshot.copy(bluetoothEnabled = null, lastReadingAgeSeconds = null, heartbeatAgeSeconds = null)
        val bt = DiagnosticsFormat.bluetooth(unknown)
        assertTrue(bt.contains("Bluetooth eingeschaltet: unbekannt"))
        assertTrue(bt.contains("Letzte empfangene Messung: kein Wert"))
    }

    @Test fun measuredZeroBytesIsShownAsZero() {
        val measuredZero = snapshot.copy(dbBytes = 0L, dbStatus = DatabaseDiagnosticsState.OK)
        val app = DiagnosticsFormat.app(measuredZero)
        val export = DiagnosticsFormat.exportPackage(measuredZero, "31.12.2026 22:00")
        assertTrue(app.contains("Datenbank-Integrität (quick_check): ok"))
        assertTrue(app.contains("Datenbankstatus: ok"))
        assertTrue(app.contains("Datenbankgröße: 0 B"))
        assertTrue(export.contains("Datenbankgröße: 0 B"))
    }

    @Test fun unknownSizeAndCountsAfterTimeoutCancelAndBusyAreNeverZeroBytes() {
        data class Case(
            val status: DatabaseDiagnosticsState,
            val integrity: String,
            val expectedStatus: String,
        )
        val cases = listOf(
            Case(DatabaseDiagnosticsState.TIMEOUT,
                "Datenbankprüfung nicht verfügbar (Zeitbudget 1500 ms überschritten; Datenbank blockiert oder langsam)",
                "Zeitbudget überschritten"),
            Case(DatabaseDiagnosticsState.CANCELLED, "Datenbankprüfung abgebrochen", "abgebrochen"),
            Case(DatabaseDiagnosticsState.BUSY,
                "Datenbankprüfung nicht verfügbar (vorherige Prüfung läuft noch oder ist blockiert)",
                "vorherige Prüfung läuft oder ist blockiert"),
            Case(DatabaseDiagnosticsState.INTEGRITY_PROBLEM,
                "*** in database main ***\nPage 7: btreeInitPage() returns error code 11",
                "Integritätsproblem festgestellt"),
        )
        for (case in cases) {
            val value = snapshot.copy(
                dbIntegrity = case.integrity, dbBytes = null, tableCounts = emptyMap(),
                dbStatus = case.status, tableCountsKnown = false,
            )
            val app = DiagnosticsFormat.app(value)
            val sync = DiagnosticsFormat.sync(value)
            val export = DiagnosticsFormat.exportPackage(value, "31.12.2026 22:00")
            assertTrue("status missing for ${case.status}: $app", app.contains("Datenbankstatus: ${case.expectedStatus}"))
            assertTrue("integrity message missing for ${case.status}: $app", app.contains(case.integrity))
            assertTrue("unknown size must not be 0 B for ${case.status}: $app", app.contains("Datenbankgröße: unbekannt"))
            assertFalse("unknown size must not render 0 B for ${case.status}: $app", app.contains("Datenbankgröße: 0 B"))
            assertTrue("unknown table counts must be explicit for ${case.status}: $sync",
                sync.contains("Tabellenzählungen: unbekannt"))
            assertFalse("unknown table counts must not render 0 rows: $sync", sync.contains("Tabelle events: 0 Zeilen"))
            assertTrue("export must show unknown size for ${case.status}", export.contains("Datenbankgröße: unbekannt"))
            assertFalse("export must not show 0 B for ${case.status}", export.contains("Datenbankgröße: 0 B"))
        }
    }

    @Test fun quickCheckTimeoutIsNotConfirmedIntegrityOrEmptyDatabase() {
        val timedOut = snapshot.copy(
            dbIntegrity = "Datenbankprüfung nicht verfügbar (Zeitbudget 1500 ms überschritten; Datenbank blockiert oder langsam)",
            dbBytes = null, tableCounts = emptyMap(), dbStatus = DatabaseDiagnosticsState.TIMEOUT,
            tableCountsKnown = false,
        )
        val app = DiagnosticsFormat.app(timedOut)
        val sync = DiagnosticsFormat.sync(timedOut)
        val export = DiagnosticsFormat.exportPackage(timedOut, "31.12.2026 22:00")
        assertFalse(app.contains("quick_check): ok"))
        assertTrue(app.contains("Zeitbudget 1500 ms"))
        assertTrue(sync.contains("Tabellenzählungen: unbekannt"))
        assertFalse(sync.contains("0 Zeilen"))
        assertTrue(export.contains("Zeitbudget überschritten"))
        assertTrue(export.contains("Datenbankgröße: unbekannt"))
    }

    @Test fun partiallyUnknownTableCountsAreShownPerTableAsUnknown() {
        val partial = snapshot.copy(
            tableCounts = linkedMapOf("events" to 12L, "fit_sources" to null),
            tableCountsKnown = true,
        )
        val sync = DiagnosticsFormat.sync(partial)
        assertTrue(sync.contains("Tabelle events: 12 Zeilen"))
        assertTrue(sync.contains("Tabelle fit_sources: unbekannt"))
        assertFalse(sync.contains("Tabelle fit_sources: 0 Zeilen"))
    }
}
