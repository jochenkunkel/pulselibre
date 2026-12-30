# Datenbank-Stabilität: Lock- und Ressourcenmatrix

Stand 29.12.2026 (Agent 2, Q2). Die Matrix beschreibt die tatsächlich verwendeten Produktionspfade in
`pulselibre` und trennt Prozess-Locks, SQLite-Transaktionen, gemessene Wartezeit und Haltedauer. Sie ist
keine Ursachenbehauptung zum S25-Vorfall: aus einem 22.225-ms-Aufruf, 64/64 Queue-Belegung, 225 angenommenen,
161 persistierten und 64 offenen Aufträgen sowie drei BUSY-Retries (750 ms) folgt ohne Build-/Log-Beleg weder
ein bestimmter Lockhalter noch ein Datenverlust.

## Hierarchie und Reihenfolgen

Die verbindliche grobe Ordnung ist (außen → innen):

1. `RestoreQuiescenceGate`: gemeinsame Writer-Leases (`beginWriter`) für Recorder-Service, Position-Tracking,
   `FitImportQueueWorker`/`DashboardWorkerWatch`, `AggregationMaintenanceWork`, `ActivityMigrationWorker`,
   `DatabaseBackup.write` und manuelle Präferenz-Synchronisation; exklusiver Token (`acquire`) für Restore/Reset
   nach `awaitWritersIdle` im Export-/Restore-Pfad. Ein exklusiver Token verhindert neue Writer-Leases und lässt
   Worker/Recorder ausweichen; Leser werden nicht durch den Gate-Lock blockiert.
2. `DashboardWorkerWatch.runMaintenanceOnce`: ein prozessweiter Maintenance-Slot (`maintenanceBusy`-CAS), der
   einen Writer-Lease hält und Maintenance-/Import-/Aggregation-/Activity-Migrationsarbeit serialisiert.
3. Weitere prozessweite Koordination: `CirqaSqliteWriteGate` (fairer `ReentrantLock` für alle koordinierten
   Haupt-DB-Schreibtransaktionen und den R1-Live-Autocommit), `UnifiedMeasurements.REFRESH_LOCK` (vor dem
   WriteGate), `DatabaseBackup.restoreLock` (unter exklusivem Restore-Token), `FitImportQueue`-Worker-/Journal-
   Dateilocks, `DatabaseCanonicalObservationStore`-Store-Lock, `CirqaDatabaseEventLineStore`-Store-Lock,
   `ActivityMigration.MIGRATION_LOCK` (Activity-Migration) sowie die SQLite-Helper-/DB-Monitore.
4. SQLite-Dateien und Transaktionen: Hauptdatenbank `cirqa_measurements.db` (WAL), Aktivitätsdatenbank
   `pulselibre_activity.db` (WAL), GPS-Store `position_tracks.db`, optionaler Legacy-Store
   `pulslibre_readings.db`. SQLite serialisiert Writer je Datei; WAL-Leser blockieren keine Writer und umgekehrt.
   Unkoordinierte/äußere SQLite-Locks umgehen das WriteGate und treffen den unveränderten begrenzten Busy-Retry
   des Recorders (`CirqaLocalLog`: 6 Versuche × 250 ms, SQLite-Busy-Timeout ≈ 2,5 s; fail-closed sichtbar).

Kein Pfad wartet auf Queue-, Store-, Callback- oder Activity-Migrations-Locks, während er den WriteGate hält,
und kein Pfad öffnet einen Haupt-DB-Helper mit DDL, während er einen Store-/Queue-Lock hält. Die dokumentierte
Invariante aus `RECORDER_SQLITE_WRITE_COORDINATION.md` bleibt erhalten; `Wave16aLockMatrixInstrumentedTest`
prüft die tatsächliche `onOpen`/WriteGate-Reihenfolge deterministisch.

## Matrix der Produktionspfade

| Pfad | Prozess-Locks (außen → innen) | SQLite-Datei / Transaktion | Kann R1-Live warten? | Bemerkung / Beleg |
|---|---|---|---|---|
| R1-Live-Append (`CirqaLocalLog` → `CirqaDatabaseEventLineStore` → `CirqaDatabase.insertLine`) | Recorder-Writer-Lease (Service) → EventLineStore-Lock (Append/Close) → fairer `CirqaSqliteWriteGate` → Helper-/DB-Monitor | Haupt-DB, ein Autocommit-`INSERT` in `events`; kein umschließender Bulk-TX | Am Gate hinter koordinierten Bulk-Schreibtransaktionen; bei äußerem Lock im SQLite-Busy-Retry | Ack erst nach `insertLine == true`; Queue-Monitor nur Admission/Snapshot, nie während Task; `WriteGateMixedLoadInstrumentedTest`, `Wave16aLockMatrixInstrumentedTest`. |
| FIT-Import/Backfill-Commit (`CirqaDatabase.commitFitFile`, `FitObservationCommitter`) | Maintenance-Slot/Writer-Lease (Worker) bzw. Aufrufer-Lease → optional WriteGate innerhalb `commitFitFile` → Helper-Monitor | Haupt-DB, eine Transaktion für `fit_sources`, `observations`, `fit_observation_provenance`, Generationen/Qualität/Audit; Generationenpflege/-pruning ebenfalls WriteGate+TX | Ja, am Gate; Live wird nicht durch Journal-Lock blockiert | Import-Decode/Datei-I/O liegt vor der SQLite-Transaktion; `FitImportLiveWriteIsolationTest` beweist Live-Commit während pausiertem FIT-Commit. |
| Kanonischer Store (`DatabaseCanonicalObservationStore.appendAtomic`) | Store-Lock (Helper-Lifecycle) → fairer WriteGate → Helper-Monitor | Haupt-DB, atomare Batch-Transaktion; Rollback/Commit/Helper-Retire-Outcomes explizit | Ja, am Gate; fairer Lock lässt Live zwischen Bulk-Transaktionen | Partitions-/Outcome-Vertrag aus 16F; keine Schema-/Ack-Änderung. |
| `UnifiedMeasurements.refresh/ensureSchema` | `REFRESH_LOCK` (vor WriteGate) → bei fehlendem Schema WriteGate+DDL; historische Signaturprüfung vor Gate; danach WriteGate → Transaktion | Haupt-DB: `unified_measurements` DELETE/INSERT in Transaktion; Schema-DDL nur bei fehlendem Objekt unter WriteGate | Ja, während der Transaktion; Signatur-/Projektionsphase kann lang sein, hält aber kein SQLite-Write-Lock | `refreshForRead()` fängt SQLite-Busy ab; Steady-State-`ensureSchema` ist lesend; `Read-Pfade wirklich read-only` (#1341). |
| FIT-Aggregation/Rollups (`FineObservationRollups`, `ObservationRollups`, `LiveRollups`, `AggregationMaintenance.backfillOneDay`) | Maintenance-Slot/Writer-Lease → je Tag/Schritt WriteGate → Helper-Monitor | Haupt-DB, Tag-Transaktionen für Rollups/Checkpoint; `ObservationRollups.update`/`pruneExpired` und Live-Pfad unter WriteGate | Ja, zwischen fairen Tages-/Batch-Transaktionen | Bounded 16-Tage-Pass; Checkpoint im selben Commit; `RetentionSafetyInstrumentedTest`, `FineObservationRollupsTest`. |
| Retention FIT (`FitSelectiveRetention.compactDay` via `applySelectiveRetentionWithReport/Batch`) | Maintenance-Slot/Writer-Lease → pro Serie/Tag WriteGate → Transaktion → Helper-Monitor | Haupt-DB; innerhalb der TX: Kandidatenprüfung, Ledger-Insert, Generation/Observation-Delete, Review-Candidate-Delete, Rehash; Rollup-Prune unter WriteGate | Ja, am Gate; keine Retention-Transaktion hält Queue-/Store-Locks | Fail-closed bei fehlender Kandidaten-/Tier-/Ledger-Beweisführung; Aktivitäts-/Sleep-/GPS-Schutz in `RETENTION_SAFETY_CONTRACT.md`. |
| Retention Live (`LiveRollups.thinWithReport` via `applyLiveRetentionWithReport`) | Maintenance-Slot/Writer-Lease → Verifikation/Projektion (Refresh ggf. eigener Lock) → WriteGate nur für letzte Lösch-Transaktion | Haupt-DB; DELETE `events`/`unified_measurements` + Cursor in einer TX; Rollup-Updates vorher | Ja, nur kurz für die finale Lösch-TX | Schutzfenster `activity-window`; `LiveRetentionProtection`; keine Löschung bei fehlender Projektion/Fine-/Coarse-Abdeckung. |
| Sleep-Retention (`SleepPhaseRetention.apply`) | Maintenance-Slot/Writer-Lease → WriteGate → Transaktion | Haupt-DB; DELETE `sleep_level`-Beobachtungen älterer lokaler Tage | Ja, am Gate | Unabhängig von FIT-Monitoring; explizite Einstellung `sleepDays`; `SleepPhaseRetentionTest`. |
| Aktivitäts-/Gesundheitslöschung (`ActivityDataDeletion.delete`) | Aufrufer/WriteGate → Transaktion | Haupt-DB; DELETE/Update von Observations, Provenienz, Rollups/Rebuild, Marker; Datei-Marker außerhalb DB | Ja, am Gate | Fail-closed ohne Provenienz/Typ 4/Quelloriginal; `ActivityDataDeletionTest`. |
| Kompaktion/VACUUM (`CirqaDatabase.compact()`/`StorageCompaction`) | Kein WriteGate; Aufruf nur aus dem Maintenance-Pfad bei nicht laufender Aufzeichnung, Budgetprüfung (`mayRunAutomaticVacuum`: DB+WAL ≤ 64 MB) und geduldigem Busy-Retry/Defer (`compactOrDefer`) | Haupt-DB: SQLite-`VACUUM` über den Writable-Helper (vollständige Neu-/Kopierphase, kein Zeilen-Row-Lock); braucht exklusiven Zugriff, parallele Leser/Writer können `SQLITE_BUSY` auslösen und werden deferred | Kein Gate-Halten; Live ist bei automatischem VACUUM per Recorder-Status ausgeschlossen; manuelle Aufrufe außerhalb dieses Pfads sind nicht abgesichert | `CirqaDatabase.compact`/`StorageCompaction`; synthetischer Nachweis `vacuumOnSmallSyntheticDatabaseMeasuresDurationAndPreservesRowsAndLiveWrites` (Dauer, Zeilen-/WAL-Erhalt, anschließender Live-Append). Keine Schema-/Durability-Änderung. |
| Backup-Export (`DatabaseBackup.write`) | Writer-Lease (`RestoreQuiescenceGate`) → `restoreLock` → Snapshot-Pfad (`VACUUM INTO` unter `CirqaSqliteBusyRetry.runPatiently`, ab API 30) → lokaler Cache/ZIP | Haupt-/Legacy-Snapshot; `VACUUM INTO` ist konsistenter Lese-Snapshot, kein Bulk-Row-Lock; danach lokales Lesen/Auslesen | Normalerweise indirekt: Snapshot-/Cache-I/O kann Mitbewerber belasten, aber kein Row-Write; bei äußerem Lock greift der Patiently-Retry | Keine Freigabe eines exklusiven Gates nötig; paralleler Live-/FIT-Betrieb durch `WriteGateMixedLoadInstrumentedTest` belegt; Backup-/Restore-Tests prüfen Archiv/Versionen. |
| Restore/Reset (`ExportActivity`/`DatabaseBackup.restore/reset`) | Exklusiver `RestoreQuiescenceGate` (nach `awaitWritersIdle`) → `restoreLock` → Validierung/Journal → `replaceAllStoredRows` (WriteGate+Main-TX) → GPS-/Activity-Restore/TX → Settings | Haupt-DB in einer Transaktion über `replaceAllStoredRows`; GPS-Store eigene TX; Activity-DB `ActivityBackup.restore/clearAll` eigene TX; Rollback-Snapshot bei Fehler | Kein paralleler neuer Writer während exklusivem Token; Recorder/Services werden vorher gestoppt; Live-Writes laufen nicht während Restore | Exklusives Gate verhindert neue Writer-Leases; `DatabaseRestoreJournal`/Rollback; v20–v23-Roundtrips; Restore-Fehler rollen zurück. |
| Activity-DB-Migration (`ActivityMigration.migrateBatch`/Worker) | `MIGRATION_LOCK` (Batch) → Activity-DB-Write-TX → liest Haupt-DB (`CirqaDatabase`-Helper) / GPS-Store; Worker hält zusätzlich Writer-Lease + Maintenance-Slot | Activity-DB: eine TX je Batch (Tracks/Bands/Präferenzen) mit Cursor/State; Haupt-DB nur lesende Statements innerhalb der Activity-TX (WAL-Snapshot) | Kein WriteGate-Halten; Live-Writes auf Haupt-DB werden durch Activity-Leseabfragen in WAL nicht blockiert | Keine Haupt-DB-Schreibtransaktion; `migrateBatch` respektiert kein WriteGate, weil getrennte DB; Worker-Lease koordiniert Restore. |
| Activity-Liste/Detail/Profile (`ActivityRepository.load/points/health/legacySignature`) | kein WriteGate; `legacySignature` nutzt gecachte Read-only-Monitorverbindungen (`PRAGMA data_version`) und Cache-LRU; ansonsten reine Leser | Activity-DB read-only bzw. kurzlebige Helper; Haupt-/GPS-DB read-only (WAL); keine Transaktionen, keine Schreib-DDL | Nein, Leser blockieren R1-Writer in WAL nicht; ein evtl. Stale-Resync aus `load` öffnet Activity-Write-TX und liest Haupt-DB nur lesend | `ActivityRepository.load` fällt bei unvollständiger/fehlerhafter Migration auf Legacy-Read zurück; `ActivityDatabaseInstrumentedTest`, `ActivityRetentionReviewFixInstrumentedTest`. |
| GPS-Store (`PositionTrackStore.start/end/add/delete`) | Writer-Lease nur im PositionTrackingService; Store nutzt SQLiteOpenHelper-/DB-Monitor | `position_tracks.db` eigene TX nur bei Delete; Einzel-Insert Autocommit | Kein WriteGate (separate Datei), daher kein direkter Live-Write-Konflikt; Datei-I/O möglich | Activity-Migration liest GPS-Store; Backup/Restore/Reset nutzen GPS-Backup-TX. |

## Getrennte Messgrößen

- **Queue-Wartezeit**: Zeit von `submit` bis Task-Start; umfasst bewusst Warten auf den fairen WriteGate oder
  SQLite-Busy, nicht die SQL-Ausführung.
- **Store-/Ausführungszeit**: Task-Laufzeit inklusive `CirqaLocalLog.append`, SQLite-Ausführung und ggf. Busy-Retry.
- **Busy-Retry**: Anzahl/Wartezeit der von `CirqaLocalLog`/SQLite gemeldeten BUSY-Wiederholungen; getrennt von
  koordiniertem Gate-Warten (`0` Busy-Retries bei fairem WriteGate-Halter, siehe Mixed-Load-Tests).
- **Haltedauer**: Zeit zwischen Gate-Acquire und Gate-Release einer Bulk-Transaktion; nicht mit der Wartezeit
  eines wartenden Live-Auftrags gleichsetzen. Die S25-Zahlen (22.225 ms aktiver Store-/Writer-Aufruf, drei
  BUSY-Retries mit 750 ms Gesamtwartezeit) belegen nur, dass ein Aufruf lange aktiv war; sie belegen keinen
  konkreten Halter und keine Datenverlustfolge.

## Synthetische Nachweise (API-35-Emulator, keine Hardware)

Die Messungen verwenden ausschließlich isolierte synthetische Datenbanken. Größen- und Laufzeitgrenzen werden
explizit protokolliert; aus kleineren Stufen wird keine Garantie für die produktive ~2,9-GB-Datenbank abgeleitet.

- **Activity-Signatur/Liste**: Vorher (Main `753ed5b7`, Lauf `52612036995`, 30 Aktivitäten/20 Punkte):
  Activity-Liste `16,011 ms` vs. Legacy `23,771 ms` (einzelner Lauf); in der isolierten Phasenprobe mit 100.000
  zusätzlichen Haupt-DB-Beobachtungen (`52619060933`) stieg die Activity-Liste auf `45,046 ms` vs. Legacy
  `44,985 ms`, davon `40,774 ms` für die vollständige Quellensignatur. Nach der Read-only-Monitor-/Cache-
  Optimierung (PR #1460, Lauf `52621744149`) blieb die Signatur warm bei `0,334 ms` und die Activity-Liste
  bei `9,458 ms` (Legacy `63,501 ms`) auf demselben 100k-Bestand; die Kaltberechnung bleibt einmalig.
  Bestätigung auf demselben Fixture (30 Aktivitäten, 20 Punkte, 100k Haupt-DB-Beobachtungen, isolierter
  API-35-Emulator): `ActivitySourceSignatureCacheInstrumentedTest` Lauf `52628728555` (Artefakt `18190936242`)
  XML 3/0/0/0, warme Activity-Liste Median `2,246 ms` vs. Legacy `42,610 ms` (10,3 s Laufzeit inkl. Fixture).
  In der Q2-Stufenmessung (unten) stieg die Kalt-Signatur linear mit der Beobachtungsmenge
  (`5,847 → 35,895 → 107,392 ms` bei 10k/100k/300k), während die warme Signatur bei `0,144–0,185 ms` blieb.
- **Activity-Profilserien**: Auf demselben synthetischen Fixture (30 Bänder, 2 Profilwerte je Band, 100.000
  Archiv-Serien unter `archive-*`, isolierter API-35-Emulator) senkte die gebundene `activity_key IN (...)`-Abfrage
  in PR #1460 die warme `ActivityRepository.load`-p50 von `464,242 ms` (Lauf `52640263556`, Artefakt
  `18194574086`, Plan `SCAN ... + TEMP B-TREE`) auf `7,541 ms` (Lauf `52636049769`, Artefakt `18192209810`,
  Plan `SEARCH ... (activity_key=? AND metric=?)`); Einzelheiten in `ACTIVITY_DATABASE.md`.
- **Gemischte Last (`DatabaseStabilityMixedLoadInstrumentedTest`, Lauf `52628693786` auf Branch mit #1460-Cache,
  Artefakt `18191760601`, XML 3/0/0/0, 108,2 s inkl. Großen Stufe)**: isolierte 60 Live-Angebote (20 Hz, Queue 64) mit gleichzeitigem
  FIT-Commit (120 Beobachtungen), `runPostSyncMaintenance` (Aggregation/Selektiv-Retention), `DatabaseBackup.write`
  und Activity-Lese-/Resync/neuem Track: `accepted=60 rejected=0 persisted=60 failed=0 queuePeak=1`;
  Wartezeit `p50/p95/max = 0,19/0,34/0,66 ms`, Schreibzeit `0,64/2,38/14,47 ms`, Store-Call-Maximum `13 ms`,
  `busyRetries=0`, Busy-Wartezeit `0 ms`; FIT-Commit `39 ms`, Retention/Aggregation `120 ms`, Backup `104 ms`
  (`13.877 B`), Activity-Loads `p50/max = 3,50/50,82 ms`; Haupt-DB/WAL `688.128/453.232 B`, Activity-DB
  `90.112 B` (WAL 0), Track-DB `32.768 B`, Verzeichnis `1.374.832 B`; PSS `96.136 → 103.150 KB` (Android
  Prozess-PSS, nur Orientierung). Alle 60 Live-Events lagen exakt einmal vor, schnelle Quellenprüfung `ok`.
- **Write-Gate-Haltedauer vs. Wartender Live-Append**: `writeGateHoldAndWaitingLiveAppendAreSeparatedAndPreserveExactlyOneRow` in `DatabaseStabilityMixedLoadInstrumentedTest` hält den fairen `CirqaSqliteWriteGate` synthetisch ~150 ms und misst Haltedauer (Gate-Eintritt bis Exit inkl. kurzer Main-TX) getrennt von der Warte-/Ausführungszeit des wartenden `CirqaLocalLog.append`; beide Zeilen (Halter + Live) bleiben exakt einmal erhalten, `busyRetries=0`. Lauf `52726103983` (Artefakt `18231860517`, XML 5/0/0/0 auf Head `7b06a9a9`): `holdApproxMs=163`, `appendElapsedMs=169`, `persistedLive=1`. Log-Tag `DB_STABILITY_WRITE_GATE`.
- **Unified-Projektion**: Der Mixed-Load ergänzt `UnifiedMeasurements.refresh()` parallel zu Live/FIT/Aggregation/Retention/Backup/Activity (Log-Feld `unifiedRefreshMs`, Assertion `>= 0` und Fehlerliste leer); Lockordnung `REFRESH_LOCK` vor WriteGate bleibt unverändert. Messung Lauf `52726103983` (main-basiert, ohne #1460-Cache): `offers=60 accepted=60 persisted=60 failed=0 rejected=0 queuePeak=1`, Wait p50/p95/max `0,13/0,18/1,22 ms`, Write `0,56/1,60/6,80 ms`, Store-Call-Max `6 ms`, `busyRetries=0`, FIT `28 ms`, Retention `95 ms`, Backup `94 ms` (`13.923 B`), Unified-Refresh `14 ms`, Activity-Load p50/max `4,00/42,90 ms`, DB/WAL `689.120→704.512/0 B`, Activity-DB `90.112 B`, Track-DB `32.768 B`, Verzeichnis `622.592→937.984 B`, PSS `95.724→102.970 KB`.
- **VACUUM/Kompaktion**: `vacuumOnSmallSyntheticDatabaseMeasuresDurationAndPreservesRowsAndLiveWrites` prüft das automatische Größenbudget, misst `CirqaDatabase.compact()` auf einer kleinen synthetischen DB, prüft Zeilenerhalt/`quick_check` sowie anschließenden Live-Append und protokolliert DB-/WAL-Größe (`DB_STABILITY_VACUUM`). Messung Lauf `52726103983`: `rows=250 vacuumMs=5 dbBytesAfter=475.136 walBytesAfter=552.112 postVacuumLive=1`. Automatisches VACUUM ist produktiv nur ohne laufende Aufzeichnung und innerhalb des 64-MB-Budgets vorgesehen; ein Live-Blockadeverhalten durch VACUUM wird nicht behauptet.
- **Externe SQLite-Sperre**: `externalHeldWriteLockBlocksOnlyUntilReleaseAndPersistsExactlyOnce` im selben Lauf:
  externer `OPEN_READWRITE`-Halte-Thread hielt 300 ms eine Write-Transaktion (mit Rollback-Marker); der
  Live-Append wartete bis zur Freigabe (`345 ms` ab Start), persistierte danach genau zwei Leseereignisse
  exakt einmal; der Halte-Marker wurde durch Rollback nicht übernommen; `quick_check` `ok`. Damit ist der
  fehlgeschlagene/verzögerte Pfad getrennt vom koordinierten WriteGate reproduziert.
- **Skalierungsstufen im selben Lauf** (synthetische Haupt-DB + Provenienz, isolierter API-35-Emulator,
  freier Speicher vorher/nachher ~5,72/5,72 GB, 5,72/5,65 GB, 5,65/5,45 GB):
  - 10k Beobachtungen + 10k Provenienz: Haupt-DB `6,86 MB`, Signatur kalt `5,847 ms` / warm `0,158 ms`,
    Activity-Load `1,914 ms`, Legacy-Liste `9,499 ms`, Live-Append `4,907 ms`;
  - 100k + 100k: Haupt-DB `65,95 MB`, kalt `35,895 ms` / warm `0,144 ms`, Activity `1,977 ms`,
    Legacy `38,143 ms`, Live-Append `5,010 ms`;
  - 300k + 300k: Haupt-DB `199,36 MB`, kalt `107,392 ms` / warm `0,185 ms`, Activity `2,025 ms`,
    Legacy `97,721 ms`, Live-Append `4,925 ms`.
  Die größte gemessene Stufe umfasst damit 600.000 Zeilen in ~199 MB Verzeichnisgröße; die produktive
  ~2,9-GB-Datenbank (inkl. ~2,48 Mio. Events) wurde auf dem 6-GB-Emulator/Task-Budget nicht erzeugt und
  nicht extrapoliert. Die 300k-Werte zeigen lineares Kalt-Signaturwachstum, aber stabiles warmes Verhalten
  und weiterhin <5 ms Live-Append auf synthetischer Datenbank. Gegenprobe auf dem PR-#1463-Branch ohne den
  #1460-Cache (Lauf `52632044315`, Head `772aa2df`, Artefakt `18190564584`, XML 3/0/0/0): warme Signatur
  `7,973/49,024/137,935 ms` bei 10k/100k/300k (also jeweils volle Neuberechnung), Activity-Load
  `10,035/51,883/141,254 ms`, Legacy-Liste `10,728/49,915/130,636 ms`, Live-Append `6,446/6,620/6,325 ms`,
  Mixed-Load `activityLoadMs p50/max=5,21/78,23 ms`, `retentionMs=158`, `backupMs=153`. Damit ist belegt:
  die Warm-Signatur-Verbesserung stammt aus PR #1460, nicht aus diesem Test-only-PR; empfohlene
  Integrationsreihenfolge bleibt #1460 vor #1463 (danach Rebase und erneute Q2-Messung).
- **Bestehende Lockmatrix-Tests**: `Wave16aLockMatrixInstrumentedTest`, `FitImportLiveWriteIsolationTest`,
  `WriteGateMixedLoadInstrumentedTest` und `RecorderHelperReuseBenchmarkInstrumentedTest` decken Gate-/Busy-
  Trennung, Read-only-Lesepfade unter Lock, externe Locks, parallele Reader und WAL-Wachstum ab. Die
  Q2-Klasse ergänzt die kombinierte Activity-/Maintenance-Runde; alle Tests laufen isoliert auf API-35 und
  behaupten keine Hardware-/S25-Laufzeit.
- **Retention-vor-Bereinigung**: `RetentionSafetyInstrumentedTest` Lauf `52626651985` (Artefakt `18190665728`,
  XML 9/0/0/0) prüft 4-Tage-Spätimport mit 24-h-Rohfrist, aktivierte/abgelaufene/deaktivierte Stufen,
  fehlgeschlagene Aggregation mit Neustart, Reimport/Spätquelle, GPS-/Sleep-Schutz sowie lokale
  Tagesgrenzen/DST; `RETENTION_SAFETY_CONTRACT.md` hält die Regeln fest.

## Offene Grenzen

- Die produktive ~2,9-GB-Datenbank, reale S25-Hardware und echte Geräte-Laufzeiten werden hier nicht kopiert,
  verändert oder simuliert-als-bewiesen dargestellt.
- Keine Aussage über den tatsächlichen Ausgang der 64 offenen Aufträge oder einen bestimmten Lockhalter des
  S25-Vorfalls; dafür wären Build-SHA, unveränderte Logs und Gerätezugriff nötig.
- Der Activity-Signatur-Cache ist prozesslokal (LRU, max. 8 Monitor-/8 Cache-Einträge); nach Prozessneustart
  wird die Signatur beim ersten Bedarf neu berechnet.
