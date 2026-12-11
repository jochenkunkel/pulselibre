package de.pulselibre.ble.report

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import de.pulselibre.GarminServiceDiscovery

/** Builds the bounded realtime diagnostic summary without owning BLE state or transport behavior. */
internal object CirqaRealtimeSummaryBuilder {
    fun build(
        reason: String,
        heartRate: GarminRealtime.Reading.HeartRate?,
        steps: GarminRealtime.Reading.Steps?,
        realtimeFrames: Int,
        exploratoryMode: Boolean,
        mousePodsMode: Boolean,
        motionStartIssued: Boolean,
        motionPackets: Int,
        exploratoryAccepted: Map<Int, Int>,
        rejectedServices: List<Int>,
        exploratoryFrames: Map<Int, Int>,
        expandedMode: Boolean,
        extraReadings: Collection<GarminRealtime.Reading>,
        phase: String,
        rxUuid: String,
        txUuid: String,
        txProperties: Int,
        writeTrace: String,
    ): String =
        "CIRQA Echtzeit-Test: $reason. " +
            "Puls: ${heartRate?.bpm?.toString() ?: "nicht empfangen"}; " +
            "Ruhepuls: ${heartRate?.restingBpm?.toString() ?: "unbekannt"}; " +
            "Schritte: ${steps?.count?.toString() ?: "nicht empfangen"}; " +
            "Ziel: ${steps?.goal?.toString() ?: "unbekannt"}; " +
            "gültige Messpakete: $realtimeFrames; " +
            (if (exploratoryMode) "Modus: ${if (mousePodsMode) "MousePods Start 0x01" else "Nur Registrierung"}; Start gesendet: $motionStartIssued; Service-16-Pakete: $motionPackets; Discovery: ${GarminServiceDiscovery.describe(exploratoryAccepted, rejectedServices, exploratoryFrames)}; " else if (expandedMode) "Weitere Werte: ${extraReadings.joinToString()}; abgelehnte Dienste: ${rejectedServices.joinToString()}; " else "") +
            "Phase: $phase. Keine Daten gespeichert.\n" +
            "GATT-Merkmale: RX=$rxUuid; TX=$txUuid; TX-Properties=$txProperties; MTU nicht aktiv ausgehandelt.\n" +
            writeTrace
}
