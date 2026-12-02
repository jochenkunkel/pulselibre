package de.pulselibre.ble.report

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaLegacyHandshakeReportBuilderTest {
    @Test fun ordinary5007ReportKeepsBoundedSingleRequestAndNoFollowUpStatement() {
        val report = build(responseType = null, responseStatus = null)

        assertTrue(report.startsWith("PulseLibre · CIRQA GFDI-5007-Einzeltest\nErgebnis: finished\n"))
        assertTrue(report.contains("5007-Request gesendet: true (höchstens ein Versuch)"))
        assertTrue(report.contains("CRC-validierte Ergebnisframes=0."))
        assertTrue(report.endsWith("Keine Folgekommandos, Rohframes, Dateiinhalte oder Messwerte erfasst."))
        assertFalse(report.contains("5031-Request gesendet"))
    }

    @Test fun bootstrap5031ReportPreservesAcknowledgementsAndNo5002FollowUp() {
        val report = build(
            legacy5031TestMode = true,
            bootstrapPrerequisiteLine = "Vorbedingung: 5024-ACK gesendet=true; GATT bestätigt=true.",
            legacy5031RequestDetails = "5031-Request gesendet: true; erkannte Dateitypen=128/0:FIT; 5002=NICHT GESENDET.",
            responseType = "5007",
            responseStatus = "0",
        )

        assertTrue(report.startsWith("PulseLibre · CIRQA GFDI-5031-Einzeltest\n"))
        assertTrue(report.contains("Vorbedingung: 5024-ACK gesendet=true; GATT bestätigt=true."))
        assertTrue(report.contains("5002=NICHT GESENDET."))
        assertTrue(report.contains("Antwort: 5007; Status=0; CRC-validierte Ergebnisframes=1."))
    }

    private fun build(
        legacy5031TestMode: Boolean = false,
        reason: String = "finished",
        bootstrapPrerequisiteLine: String? = null,
        legacy5007RequestSent: Boolean = true,
        legacy5031RequestDetails: String? = null,
        handle: String = "unbekannt",
        rxUuid: String = "rx",
        txUuid: String = "tx",
        txProperties: Int = 0,
        responseType: String? = "5007",
        responseStatus: String? = "0",
        writeTrace: String = "trace",
    ) = CirqaLegacyHandshakeReportBuilder.build(
        legacy5031TestMode = legacy5031TestMode,
        reason = reason,
        bootstrapPrerequisiteLine = bootstrapPrerequisiteLine,
        legacy5007RequestSent = legacy5007RequestSent,
        legacy5031RequestDetails = legacy5031RequestDetails,
        handle = handle,
        rxUuid = rxUuid,
        txUuid = txUuid,
        txProperties = txProperties,
        responseType = responseType,
        responseStatus = responseStatus,
        writeTrace = writeTrace,
    )
}
