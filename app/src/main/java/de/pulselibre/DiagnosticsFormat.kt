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
    val dbBytes: Long?,
    val tableCounts: Map<String, Long?>,
    val dbStatus: DatabaseDiagnosticsState = databaseDiagnosticsStateFor(dbIntegrity),
    val tableCountsKnown: Boolean = tableCounts.isNotEmpty(),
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
    val recorderQueue: String? = null,
    /** Read-only aggregate FIT import journal / SQLite correspondence, or null when not collected. */
    val fitImport: FitImportDiagnostics? = null,
    /** Capture time of this diagnostics snapshot in epoch milliseconds. */
    val capturedAtMs: Long = 0L
)

internal object DiagnosticsFormat {
    private fun yn(v: Boolean?) = when (v) { true -> "ja"; false -> "nein"; null -> "unbekannt" }
    private fun bytesOrUnknown(b: Long?): String = b?.let(::bytes) ?: "unbekannt"
    private fun statusLabel(status: DatabaseDiagnosticsState): String = when (status) {
        DatabaseDiagnosticsState.NOT_REQUESTED -> "nicht angefordert"
        DatabaseDiagnosticsState.OK -> "ok"
        DatabaseDiagnosticsState.INTEGRITY_PROBLEM -> "Integritätsproblem festgestellt"
        DatabaseDiagnosticsState.TIMEOUT -> "Zeitbudget überschritten"
        DatabaseDiagnosticsState.CANCELLED -> "abgebrochen"
        DatabaseDiagnosticsState.BUSY -> "vorherige Prüfung läuft oder ist blockiert"
        DatabaseDiagnosticsState.UNAVAILABLE -> "nicht verfügbar"
    }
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
    private fun diagnosticTime(ms: Long): String =
        if (ms <= 0L) "unbekannt" else java.time.Instant.ofEpochMilli(ms)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss", java.util.Locale.GERMANY))
    private fun duration(sec: Long): String = when {
        sec < 60 -> "$sec s"
        sec < 3600 -> "${sec / 60} min"
        else -> "${sec / 3600} h ${(sec % 3600) / 60} min"
    }
    private fun known(v: Any?): String = v?.toString() ?: "unbekannt"

    fun app(s: DiagnosticsSnapshot): String = buildString {
        appendLine("App-Version: ${s.appVersion}")
        appendLine("Android: ${s.androidRelease} (API ${s.sdkInt}) · ${s.deviceModel}")
        appendLine("Aufnahmezeit des Snapshots: ${diagnosticTime(s.capturedAtMs)}")
        appendLine("Datenbank-Integrität (quick_check): ${s.dbIntegrity}")
        appendLine("Datenbankstatus: ${statusLabel(s.dbStatus)}")
        append("Datenbankgröße: ${bytesOrUnknown(s.dbBytes)}")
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
        if (!s.tableCountsKnown) {
            appendLine("Tabellenzählungen: unbekannt")
        } else {
            s.tableCounts.forEach { (table, count) ->
                appendLine("Tabelle $table: ${count?.let { "$it Zeilen" } ?: "unbekannt"}")
            }
        }
        appendLine()
        append(s.fitInventory)
        appendLine()
        append(fitImport(s))
        appendLine()
        append("Nur lesende Prüfung; ein Sync wird hier nicht gestartet.")
    }

    fun recorderQueue(s: DiagnosticsSnapshot): String = s.recorderQueue
        ?: "Recorder-Queue-Diagnostik: UNBEKANNT (kein Snapshot verfügbar)."
    fun fitImport(s: DiagnosticsSnapshot): String =
        s.fitImport?.let(::formatFitImport) ?: "FIT-Importdiagnose: unbekannt"

    private fun formatFitImport(d: FitImportDiagnostics): String = buildString {
        appendLine("FIT-Import-Journal (Aufnahmezeit: ${diagnosticTime(d.capturedAtMs)})")
        val j = d.journal
        if (!j.available) {
            appendLine("Journal: nicht vorhanden oder nicht lesbar; Zustände, Versuche, Fehlerkategorien und Retry: unbekannt")
        } else {
            appendLine("Lesbare Jobs: ${known(j.readableJobs)}; beschädigte/unlesbare Jobdateien: ${known(j.corruptJobFiles)}")
            val states = j.states ?: emptyMap()
            appendLine("Zustände: " + FitImportQueue.State.entries.joinToString(" · ") {
                "${it.name} ${known(states[it])}"
            })
            appendLine("Versuche (lesbare Jobs): gesamt ${known(j.attemptsTotal)}, max. je Job ${known(j.attemptsMax)}, " +
                "Jobs mit Versuchen ${known(j.jobsWithAttempts)}")
            val errors = j.errorCategories
            appendLine("Fehlerkategorien: " + when {
                errors == null -> "unbekannt"
                errors.isEmpty() -> "keine"
                else -> errors.entries.sortedBy { it.key.ordinal }.joinToString(", ") { "${it.key.label}: ${it.value}" }
            })
            appendLine("Retry: " + if (j.retryDue == null) "unbekannt" else {
                val overdue = j.oldestOverdueRetrySeconds?.let { "ältester überfällig seit ${duration(it)}" } ?: "keiner überfällig"
                val next = j.nextRetryInSeconds?.let { "nächster in ${duration(it)}" } ?: "keiner geplant"
                "fällig ${j.retryDue} ($overdue); geplant ${j.retryScheduled} ($next); ohne Retry-Zeit ${j.retryWithoutTime}"
            })
        }
        val c = d.correspondence
        appendLine("Abgleich (nur Zähler; keine Hashes, Dateinamen oder Messwerte):")
        appendLine("FIT-Originale lokal: ${known(c.originals)}" +
            if (!c.originalsAvailable) " (Verzeichnis nicht lesbar)" else "")
        appendLine("Journal↔Originale: mit Original ${known(c.journalJobsWithOriginal)}; " +
            "ohne Original ${known(c.journalJobsWithoutOriginal)}; Originale ohne Journal ${known(c.originalsWithoutJournal)}")
        appendLine("Journal↔Datenbank: COMPLETE mit Quelle ${known(c.completeJobsInDatabase)}; " +
            "COMPLETE ohne Quelle ${known(c.completeJobsMissingInDatabase)}; " +
            "andere Zustände mit Quelle ${known(c.nonCompleteJobsInDatabase)}")
        appendLine("Datenbank-FIT-Quellen: ${known(c.databaseSources)}; " +
            "FIT-Beobachtungszeilen: ${known(c.databaseFitObservations)}; " +
            "inkonsistente FIT-Referenzen: ${known(c.databaseInconsistentFitReferences)}")
        appendLine("Datenbank-FIT-Quellen↔Journal/Originale: ohne Journal ${known(c.databaseSourcesWithoutJournal)}; " +
            "mit Original ${known(c.databaseSourcesWithOriginal)}; ohne Original ${known(c.databaseSourcesWithoutOriginal)}")
        appendLine("Hinweis: Der Zählerabgleich belegt keine vollständige Gerätehistorie und keine erfolgreiche Zuordnung " +
            "einzelner Importläufe; fehlende oder beschädigte Journaldaten erscheinen als unbekannt.")
    }

    /** Text for the explicit, user-initiated export. Preview is shown before sharing; nothing is uploaded automatically. */
    fun exportPackage(s: DiagnosticsSnapshot, createdAt: String): String = buildString {
        appendLine("PulseLibre Diagnosepaket · $createdAt")
        appendLine("Aufnahmezeit des Snapshots: ${diagnosticTime(s.capturedAtMs)}")
        appendLine("Enthält nur Zähler, Versionen und Statusflags. Keine MAC-Adressen, Seriennummern, Gerätenamen, Tokens oder Messwerte.")
        appendLine()
        appendLine("[App]"); appendLine(app(s)); appendLine()
        appendLine("[Bluetooth]"); appendLine(bluetooth(s)); appendLine()
        appendLine("[Recorder-Queue]"); appendLine(recorderQueue(s)); appendLine()
        appendLine("[Synchronisation]"); appendLine(sync(s))
    }
}
