package de.pulselibre.ble.report

import de.pulselibre.GarminRealtime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaRealtimeSummaryBuilderTest {
    @Test fun ordinaryRealtimeSummaryKeepsExistingLabelsAndExplicitNoPersistenceStatement() {
        val summary = build(
            reason = "Beide Messwerte empfangen",
            heartRate = GarminRealtime.Reading.HeartRate(bpm = 72, restingBpm = 54),
            steps = GarminRealtime.Reading.Steps(count = 1234, goal = 8000),
            realtimeFrames = 2,
            phase = "subscribed",
            writeTrace = "TX summary",
        )

        assertEquals(
            "CIRQA Echtzeit-Test: Beide Messwerte empfangen. Puls: 72; Ruhepuls: 54; " +
                "Schritte: 1234; Ziel: 8000; gültige Messpakete: 2; Phase: subscribed. Keine Daten gespeichert.\n" +
                "GATT-Merkmale: RX=rx; TX=tx; TX-Properties=3; MTU nicht aktiv ausgehandelt.\nTX summary",
            summary,
        )
    }

    @Test fun exploratorySummaryReportsReviewedDiscoveryAndNeverAddsPayloadData() {
        val summary = build(
            reason = "Zeitlimit",
            exploratoryMode = true,
            exploratoryAccepted = mapOf(16 to 9),
            exploratoryFrames = mapOf(16 to 3),
            rejectedServices = listOf(21),
            writeTrace = "trace",
        )

        assertTrue(summary.contains("Modus: Nur Registrierung; Start gesendet: false; Service-16-Pakete: 0"))
        assertTrue(summary.contains("Discovery: Service 16 registriert (Handle 9, Pakete 3); Inhalt nicht validiert"))
        assertTrue(summary.contains("Keine Daten gespeichert."))
        assertTrue(!summary.contains("payload"))
    }

    @Test fun expandedAndMousePodsModesKeepTheirSpecificSummaryDetails() {
        val mousePods = build(
            exploratoryMode = true,
            mousePodsMode = true,
            motionStartIssued = true,
            motionPackets = 4,
        )
        val expanded = build(
            expandedMode = true,
            extraReadings = listOf(GarminRealtime.Reading.Calories(total = 900, active = 100)),
            rejectedServices = listOf(7, 8),
        )

        assertTrue(mousePods.contains("Modus: MousePods Start 0x01; Start gesendet: true; Service-16-Pakete: 4"))
        assertTrue(expanded.contains("Weitere Werte: Calories(total=900, active=100); abgelehnte Dienste: 7, 8"))
    }

    private fun build(
        reason: String = "test",
        heartRate: GarminRealtime.Reading.HeartRate? = null,
        steps: GarminRealtime.Reading.Steps? = null,
        realtimeFrames: Int = 0,
        exploratoryMode: Boolean = false,
        mousePodsMode: Boolean = false,
        motionStartIssued: Boolean = false,
        motionPackets: Int = 0,
        exploratoryAccepted: Map<Int, Int> = emptyMap(),
        rejectedServices: List<Int> = emptyList(),
        exploratoryFrames: Map<Int, Int> = emptyMap(),
        expandedMode: Boolean = false,
        extraReadings: Collection<GarminRealtime.Reading> = emptyList(),
        phase: String = "idle",
        rxUuid: String = "rx",
        txUuid: String = "tx",
        txProperties: Int = 3,
        writeTrace: String = "",
    ) = CirqaRealtimeSummaryBuilder.build(
        reason = reason,
        heartRate = heartRate,
        steps = steps,
        realtimeFrames = realtimeFrames,
        exploratoryMode = exploratoryMode,
        mousePodsMode = mousePodsMode,
        motionStartIssued = motionStartIssued,
        motionPackets = motionPackets,
        exploratoryAccepted = exploratoryAccepted,
        rejectedServices = rejectedServices,
        exploratoryFrames = exploratoryFrames,
        expandedMode = expandedMode,
        extraReadings = extraReadings,
        phase = phase,
        rxUuid = rxUuid,
        txUuid = txUuid,
        txProperties = txProperties,
        writeTrace = writeTrace,
    )
}
