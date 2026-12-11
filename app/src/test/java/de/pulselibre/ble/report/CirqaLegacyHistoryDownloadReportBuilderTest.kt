package de.pulselibre.ble.report

import de.pulselibre.wearable.cirqa.protocol.CirqaLegacyDownloadLimits
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaLegacyHistoryDownloadReportBuilderTest {
    @Test fun emptyRunReportsNoDownloadedFilesOrPrivateStorage() {
        val report = CirqaLegacyHistoryDownloadReportBuilder.build(data())

        assertTrue(report.contains("5002-Indizes angefordert: keine; Retry=0."))
        assertTrue(report.contains("Vollständig validierte und lokal gespeicherte FIT-Dateien=keine; Dateien=0; Bytes=0; Privater App-Speicher=kein FIT gespeichert."))
        assertTrue(report.contains("Kein 5008/Archive/Erase/SetFlags, CLOSE_ALL, Retry oder sonstiges Sync-Folgekommando."))
        assertTrue(report.contains("Dateiinhalte/Messwerte nicht in Bericht oder SQLite übernommen."))
    }

    @Test fun populatedRunPreservesLimitsValidationAndMetadataRedaction() {
        val report = CirqaLegacyHistoryDownloadReportBuilder.build(
            data().copy(
                reason = "complete",
                bootstrapAckConfirmed = true,
                configurationResponseConfirmed = true,
                configurationAckReceived = true,
                requestedIndices = listOf(1, 3),
                directoryEntries = 4,
                eligibleFiles = 2,
                skippedFiles = 1,
                directoryEntryDiagnostics = "2 Einträge geprüft",
                downloadedIndices = listOf(1),
                completedFiles = 1,
                storedBytes = 512,
                privateOutputDirectoryName = "fit-private",
                handle = "handle-safe",
                rxUuid = "rx-safe",
                txUuid = "tx-safe",
                writeTrace = "write trace",
            ),
        )

        assertTrue(report.contains("Bootstrap: 5024-ACK=true; 5050-Antwort=true; 5050-ACK=true."))
        assertTrue(report.contains("5002-Indizes angefordert: 1, 3; Retry=0."))
        assertTrue(report.contains("Directory-Eintrag-Metadaten (ohne Zeitstempel, Identifierbytes oder Rohdaten): 2 Einträge geprüft."))
        assertTrue(report.contains("Directory ${CirqaLegacyDownloadLimits.MAX_DIRECTORY_BYTES} B"))
        assertTrue(report.contains("${CirqaLegacyDownloadLimits.MAX_TOTAL_FIT_BYTES} B; Laufzeit höchstens 5 min."))
        assertTrue(report.contains("nur nach CRC/Offset-Validierung positiv bestätigt."))
        assertTrue(report.contains("GFDI-Handle=handle-safe; RX=rx-safe; TX=tx-safe."))
        assertTrue(report.endsWith("write trace"))
    }

    private fun data() = CirqaLegacyHistoryDownloadReportData(
        reason = "no-data",
        bootstrapAckConfirmed = false,
        configurationResponseConfirmed = false,
        configurationAckReceived = false,
        requestedIndices = emptyList(),
        directoryEntries = 0,
        eligibleFiles = 0,
        skippedFiles = 0,
        directoryEntryDiagnostics = "keine",
        downloadedIndices = emptyList(),
        completedFiles = 0,
        storedBytes = 0,
        privateOutputDirectoryName = null,
        handle = "unbekannt",
        rxUuid = "rx",
        txUuid = "tx",
        writeTrace = "",
    )
}
