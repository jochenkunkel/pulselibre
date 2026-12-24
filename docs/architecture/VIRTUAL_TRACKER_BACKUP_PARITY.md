# Backup-/Restore-Parität virtueller Tracker (AP11.7, Welle 10)

Status: Test-/Doku-Slice, keine Änderung an Backup-/Restore-/Transaktions-/Schema-/Migrations-/Retention-Semantik.

## Nachweis
`BackupRestoreParityInstrumentedTest.virtualDevicesBackupRestorePreservesBothIdentitiesConfigurationAndFreshInstances`
(API 35, isolierte temporäre SQLite-/Prefs-Wurzeln, keine Produktivdatenbank/Hardware):

1. Zwei synthetische virtuelle Geräte (`virtual-synthetic-alpha`, `virtual-synthetic-beta`) erzeugen über
   `VirtualWearableAdapter` Live- und History-Beobachtungen (Alpha: HR/Steps/Sleep/History, Beta: HR/Speed/History).
2. `DatabaseCanonicalObservationStore` schreibt 23 kanonische Zeilen in die bestehende `observations`-Tabelle.
3. Reale diskbasierte Konfiguration (`DiskPrefsContext` + `seedPortableConfiguration`) wird parallel gesetzt.
4. `DatabaseBackup.write` → `prepareRestore` → `restore` in ein frisches isoliertes Ziel.
5. **Kein echter Prozessneustart:** neue Context-/Repository-/Store-/Port-Instanzen auf demselben Ziel-Root im selben Instrumentierungsprozess; statische/in-memory Prozesszustände werden dadurch nicht zurückgesetzt (bewusste Grenze der Aussage).
6. Assertions: exakte Gleichheit der 23 `HistoricalObservation`-Zeilen inkl. beider Geräte-IDs und Reihenfolge;
   Count 23; beide Geräte-Signalabfragen (`HistoricalObservationSportSignalsReadPort` inkl. ±60-s-Stepp-Fenster)
   identisch vor/nach Restore; exportierte Einstellungszeilen exakt gleich; erneuter `append` derselben Records liefert 0
   (idempotent nach frischen Instanzen); der frühere `INSERT OR IGNORE`-Konfliktbefund ist durch die typisierten
Canonical-Write-Outcomes (Welle 13C/15A) überholt: gleiche Identität mit abweichendem Wert wird als `IdentityConflict`
abgewiesen, nicht still ignoriert; der Store bleibt Test-/Auditadapter ohne produktiven Aufrufer; keine erfundene
Provenienz/Metadatenzeilen.

## Unterstützte vs. nicht unterstützte Felder

| Bereich | Backup/Restore-Verhalten | Beleg / Grenze |
|---|---|---|
| Kanonische `observations`-Zeilen beider virtueller Geräte (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms) | unterstützt und exakt wiederhergestellt | kanonisches JSONL + bestehende SQLite-Wiederherstellung; Test 23/23 |
| Konfiguration/Einstellungen (persönliche Profile, Energie-/Aggregations-/Anzeige-/Backup-Einstellungen) | unterstützt über bestehenden `AppSettingsBackup`/Settings-Restore | `exportSettings` exakt gleich; reale Disk-Prefs |
| Generische Lese-/Analyseports (Repository, Count, generische Sport-Signale) | unterstützt nach Neustart | neue Instanzen auf Zielkontext |
| Idempotenz des kanonischen Stores nach Restore | unterstützt | zweiter `append` liefert 0; widersprüchlicher Re-Import wird derzeit still ignoriert (DECISION_REQUEST in `CANONICAL_OBSERVATION_STORE_REVIEW.md`) |
| Geräte-Metadaten (`manufacturer`, `model_number`, `battery_level_percent` aus `WearableEvent.Metadata`) | **nicht persistiert/gesichert** | kein Schemafeld/Store im aktuellen Vertrag; Test erfindet keine Metadatenzeilen |
| Vendor-Protokoll-/Decoder-/Sample-Provenienz (`WearableProvenance`) | **nicht persistiert/gesichert** | `observations` speichert nur `sample_id`; `HistoricalObservation.provenance=null`/`UNATTRIBUTED`/`UNKNOWN` |
| Live-Session-Zustand (Verbindung, Listener, aktive History-Operation, virtuelle Clock) | **nicht persistiert** | reiner In-Memory-/Testzustand; nach Neustart neue Session erforderlich |
| Device-lokale, vom bestehenden Backup bewusst ausgeschlossene Einstellungen (z. B. aktive Position-Session) | unverändert nicht Teil der Paritätszusage | bestehende Ausschlussregeln getestet in `pocketConfigurationParityUsesRealDiskBackedPrefsAndKeepsExcludedDeviceState` |
