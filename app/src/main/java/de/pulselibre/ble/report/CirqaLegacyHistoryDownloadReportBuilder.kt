package de.pulselibre.ble.report

import de.pulselibre.wearable.cirqa.protocol.CirqaLegacyDownloadLimits

/** Values already selected by the legacy download state machine for its bounded user-facing report. */
internal data class CirqaLegacyHistoryDownloadReportData(
    val reason: String,
    val bootstrapAckConfirmed: Boolean,
    val configurationResponseConfirmed: Boolean,
    val configurationAckReceived: Boolean,
    val requestedIndices: List<Int>,
    val directoryEntries: Int,
    val eligibleFiles: Int,
    val skippedFiles: Int,
    val directoryEntryDiagnostics: String,
    val downloadedIndices: List<Int>,
    val completedFiles: Int,
    val storedBytes: Int,
    val privateOutputDirectoryName: String?,
    val handle: String,
    val rxUuid: String,
    val txUuid: String,
    val writeTrace: String,
)

/** Formats transfer evidence without owning the BLE state machine, file I/O, or protocol sequencing. */
internal object CirqaLegacyHistoryDownloadReportBuilder {
    fun build(data: CirqaLegacyHistoryDownloadReportData): String =
        "PulseLibre · CIRQA Legacy-Verzeichnis-/FIT-Einzeltest\n" +
            "Ergebnis: ${data.reason}\n" +
            "Bootstrap: 5024-ACK=${data.bootstrapAckConfirmed}; 5050-Antwort=${data.configurationResponseConfirmed}; 5050-ACK=${data.configurationAckReceived}.\n" +
            "5007/5031 wurden in diesem Lauf nicht wiederholt; verwendet wurden nur die zuvor CRC-validierten 5031-Typen. " +
            "Der geschlossene 5007-Gate 5/5 blieb unverändert.\n" +
            "5002-Indizes angefordert: ${data.requestedIndices.joinToString().ifEmpty { "keine" }}; Retry=0.\n" +
            "Directory-Einträge=${data.directoryEntries}; geeignete FITs=${data.eligibleFiles}; " +
            "wegen Limits/Filter übersprungen=${data.skippedFiles}.\n" +
            "Directory-Eintrag-Metadaten (ohne Zeitstempel, Identifierbytes oder Rohdaten): ${data.directoryEntryDiagnostics}.\n" +
            "Vollständig validierte und lokal gespeicherte FIT-Dateien=${data.downloadedIndices.joinToString().ifEmpty { "keine" }}; " +
            "Dateien=${data.completedFiles}; Bytes=${data.storedBytes}; " +
            "Privater App-Speicher=${data.privateOutputDirectoryName ?: "kein FIT gespeichert"}.\n" +
            "Grenzen: max. Directory ${CirqaLegacyDownloadLimits.MAX_DIRECTORY_BYTES} B; " +
            "max. ${CirqaLegacyDownloadLimits.MAX_FIT_FILES} Dateien, je ${CirqaLegacyDownloadLimits.MAX_FIT_FILE_BYTES} B, " +
            "gesamt ${CirqaLegacyDownloadLimits.MAX_TOTAL_FIT_BYTES} B; Laufzeit höchstens 5 min.\n" +
            "Nur lesbare, als FIT (type 128) und in der gespeicherten 5031-Liste unterstützte Einträge. " +
            "Unkomprimierte 5004-Chunks nur nach CRC/Offset-Validierung positiv bestätigt.\n" +
            "Kein 5008/Archive/Erase/SetFlags, CLOSE_ALL, Retry oder sonstiges Sync-Folgekommando. " +
            "Dateiinhalte/Messwerte nicht in Bericht oder SQLite übernommen.\n" +
            "GFDI-Handle=${data.handle}; RX=${data.rxUuid}; TX=${data.txUuid}.\n" +
            data.writeTrace
}
