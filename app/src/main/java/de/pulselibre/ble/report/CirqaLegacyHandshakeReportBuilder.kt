package de.pulselibre.ble.report

/** Formats the bounded legacy handshake diagnostic from values captured by its BLE state machine. */
internal object CirqaLegacyHandshakeReportBuilder {
    fun build(
        legacy5031TestMode: Boolean,
        reason: String,
        bootstrapPrerequisiteLine: String?,
        legacy5007RequestSent: Boolean,
        legacy5031RequestDetails: String?,
        handle: String,
        rxUuid: String,
        txUuid: String,
        txProperties: Int,
        responseType: String?,
        responseStatus: String?,
        writeTrace: String,
    ): String =
        "PulseLibre · CIRQA ${if (legacy5031TestMode) "GFDI-5031-Einzeltest" else "GFDI-5007-Einzeltest"}\n" +
            "Ergebnis: $reason\n" +
            (bootstrapPrerequisiteLine?.let { "$it\n" } ?: "") +
            "5007-Request gesendet: $legacy5007RequestSent (höchstens ein Versuch)\n" +
            (legacy5031RequestDetails?.let { "$it\n" } ?: "") +
            "Connect-Kandidat: Typ 5007, Body 03, GFDI/CRC/COBS offline geprüft.\n" +
            "GFDI-Handle: $handle; RX=$rxUuid; TX=$txUuid; TX-Properties=$txProperties.\n" +
            "Antwort: ${responseType ?: "keine klassifizierte Antwort"}; " +
            "Status=${responseStatus ?: "unbekannt"}; " +
            "CRC-validierte Ergebnisframes=${if (responseType == null) 0 else 1}.\n" +
            "$writeTrace\n" +
            "Keine Folgekommandos, Rohframes, Dateiinhalte oder Messwerte erfasst."
}
