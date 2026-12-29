package de.pulselibre

/**
 * Read-only diagnostics snapshot of the app (#172). Counters, flags and versions only: there is deliberately no field
 * for MAC addresses, serial numbers, device names, tokens or measured health values.
 */
internal data class DiagnosticsSnapshot(
    val appVersion: String,
    val androidRelease: String,
    val sdkInt: Int,
    val deviceModel: String,
    val dbIntegrity: String,
    val dbBytes: Long,
    val tableCounts: Map<String, Long?>,
    val verifiedFitFiles: Int,
    val verifiedFitBytes: Long,
    val recorderFlagFresh: Boolean,
    val serviceAlive: Boolean,
    val lastReadingAgeSeconds: Long?,
    val heartbeatAgeSeconds: Long?,
    val bluetoothEnabled: Boolean?,
    val permissionConnect: Boolean,
    val permissionScan: Boolean,
    val permissionNotifications: Boolean,
    val fitInventory: String,
    /** Where a day view last waited too long for the dashboard worker (stack frames only), or null. */
    val lastStall: String? = null,
    /** Counters-only summary of the approved generic provenance schema migration, or null if not run. */
    val provenanceMigration: String? = null,
    /** Fixed counters-only summary of the productive canonical wearable integration, or null when no event occurred. */
    val canonicalIntegration: String? = null,
    /** Payload-free current/last-completed recorder queue snapshots; absent values render as unknown. */
    val recorderQueue: String? = null
)

internal object DiagnosticsFormat {
    private fun yn(v: Boolean?) = when (v) { true -> "ja"; false -> "nein"; null -> "unbekannt" }
    private fun bytes(b: Long) = when {
        b >= 1_048_576 -> "%.1f MB".format(java.util.Locale.GERMANY, b / 1_048_576.0)
        b >= 1024 -> "%.1f kB".format(java.util.Locale.GERMANY, b / 1024.0)
        else -> "$b B"
    }
    private fun age(sec: Long?) = if (sec == null) "kein Wert" else when {
        sec < 60 -> "vor $sec s"
        sec < 3600 -> "vor ${sec / 60} min"
        else -> "vor ${sec / 3600} h ${(sec % 3600) / 60} min"
    }

    fun app(s: DiagnosticsSnapshot): String = buildString {
        appendLine("App-Version: ${s.appVersion}")
        appendLine("Android: ${s.androidRelease} (API ${s.sdkInt}) · ${s.deviceModel}")
        appendLine("Datenbank-Integrität (quick_check): ${s.dbIntegrity}")
        append("Datenbankgröße: ${bytes(s.dbBytes)}")
        s.provenanceMigration?.let { append("\n").append(it) }
        s.canonicalIntegration?.let { append("\n").append(it) }
        s.lastStall?.let { append("\nLetzte hängende Ansicht (nur Programmstellen): ").append(it) }
    }

    fun bluetooth(s: DiagnosticsSnapshot): String = buildString {
        appendLine("Bluetooth eingeschaltet: ${yn(s.bluetoothEnabled)}")
        appendLine("Berechtigung Geräte in der Nähe (Verbinden): ${yn(s.permissionConnect)}")
        appendLine("Berechtigung Geräte in der Nähe (Suchen): ${yn(s.permissionScan)}")
        appendLine("Benachrichtigungen erlaubt: ${yn(s.permissionNotifications)}")
        appendLine("Aufzeichnungsdienst läuft: ${yn(s.recorderFlagFresh && s.serviceAlive)} (Flag/Herzschlag: ${yn(s.recorderFlagFresh)}, Dienst aktiv: ${yn(s.serviceAlive)})")
        appendLine("Letzter Herzschlag des Dienstes: ${age(s.heartbeatAgeSeconds)}")
        append("Letzte empfangene Messung: ${age(s.lastReadingAgeSeconds)}")
    }

    fun sync(s: DiagnosticsSnapshot): String = buildString {
        appendLine("Verifizierte FIT-Dateien lokal: ${s.verifiedFitFiles} (${bytes(s.verifiedFitBytes)})")
        s.tableCounts.forEach { (table, count) -> appendLine("Tabelle $table: ${count?.toString() ?: "nicht verfügbar"} Zeilen") }
        appendLine()
        append(s.fitInventory)
        append("Nur lesende Prüfung; ein Sync wird hier nicht gestartet.")
    }

    fun recorderQueue(s: DiagnosticsSnapshot): String = s.recorderQueue
        ?: "Recorder-Queue-Diagnostik: UNBEKANNT (kein Snapshot verfügbar)."

    /** Text for the explicit, user-initiated export. Preview is shown before sharing; nothing is uploaded automatically. */
    fun exportPackage(s: DiagnosticsSnapshot, createdAt: String): String = buildString {
        appendLine("PulseLibre Diagnosepaket · $createdAt")
        appendLine("Enthält nur Zähler, Versionen und Statusflags. Keine MAC-Adressen, Seriennummern, Gerätenamen, Tokens oder Messwerte.")
        appendLine()
        appendLine("[App]"); appendLine(app(s)); appendLine()
        appendLine("[Bluetooth]"); appendLine(bluetooth(s)); appendLine()
        appendLine("[Recorder-Queue]"); appendLine(recorderQueue(s)); appendLine()
        appendLine("[Synchronisation]"); appendLine(sync(s))
    }
}
