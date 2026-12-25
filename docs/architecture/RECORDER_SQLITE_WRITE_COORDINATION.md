# Recorder SQLite Write Coordination (#1341, 24.12.2026)

## Befund
- Fehlerkette: `CirqaLocalLog.append` → `CirqaDatabaseEventLineStore` → `CirqaDatabase.insertLine` → SQLite. Bei
  `SQLiteDatabaseLockedException` sind 6 Versuche mit 250 ms Pause begrenzt; der Android-Busy-Timeout wurde isoliert
  mit ≈2,51 s gemessen, das Gesamtbudget bis `sqlite_busy_exhausted` mit ≈16,3 s. Ein gehaltener Writer-Lock über
  dieses Budget erzeugt reproduzierbar einen nicht gespeicherten Messwert (`persisted=false`, kein Insert) und den
  sichtbaren `sqlite_busy_exhausted`-Zustand; nach Lock-Freigabe wird der nächste Append exakt einmal gespeichert.
- **Versteckte Schreibzugriffe auf Lesepfaden:** `HistoricalObservationRepository.latest()/read()/count()` öffneten
  über `ensureHistoricalStoreCopied()` → `ensureMissingFitGenerations()` bei jedem Lesen eine exklusive
  Schreibtransaktion. `UnifiedMeasurements.refresh()/refreshForRead()` sowie die Rollup-/Retention-`ensureSchema`-Pfade
  führten `CREATE TABLE/INDEX IF NOT EXISTS` aus; `CREATE INDEX IF NOT EXISTS` nimmt auch bei existierendem Index einen
  SQLite-Write-Lock. Bei gehaltenem Writer-Lock warfen Repository-Reads nach ≈2,5 s `SQLiteDatabaseLockedException`,
  `refreshForRead()` lieferte nach ≈2,5 s `false`.
- **Additive S2-DDL im Helper-Open:** `ensureGenericObservationProvenanceAvailable` konnte bei fehlender Tabelle und
  gehaltenem Lock in jedem Retry erneut blockieren; ein Diagnose-Append endete nach 16,29 s mit
  `sqlite_busy_exhausted`, die Tabelle entstand erst nach Lock-Freigabe.
- **Unkoordinierte lange Bulk-Transaktionen:** FIT-Commit, Rollups, Retention und `UnifiedMeasurements`-Refresh
  konnten den Live-Schreiber im SQLite-Busy-Handler warten lassen (z. B. 50k-Refresh 3,36 s, Live-Append-Wartezeit bis
  1,53 s) und bei längerer Dauer das Retry-Budget erschöpfen.

## Fix
- **Read-Pfade wirklich read-only:** `ensureMissingFitGenerations` prüft zuerst lesend, ob Legacy-Quellen ohne aktive
  Generation existieren; nur dann wird migriert. `UnifiedMeasurements`, `ObservationRollups`, `FineObservationRollups`,
  `LiveRollups`, `FitRetentionLedger`, `SleepPhaseRetention` und `ActivityDataDeletion` prüfen Tabellen/Spalten/Indizes
  lesend und führen DDL nur bei tatsächlich fehlendem Schema aus.
- **Fairer prozessweiter Write-Gate:** `CirqaSqliteWriteGate` (`ReentrantLock(fair=true)`) koordiniert das
  R1-Live-Einzel-Autocommit mit den relevanten Write-Transaktionen (FIT-Commit/Inventar, Unified-Refresh, Rollups,
  Aggregation/Retention, Aktivitätslöschung/Schlaf-Retention, Provenienz-/Generationspflege, Canonical Store). Der
  Live-Schreiber wartet dadurch auf einen bekannten In-Prozess-Writer statt SQLite-Busy-Retries zu verbrennen und
  erhält zwischen Bulk-Transaktionen fair den nächsten Zug.
- **Grenzen unverändert:** Keine Erhöhung der Retry-Anzahl, keine Unterdrückung der Warnung, keine stillen Drops.
  R1-Einzel-Autocommit, Ack erst nach bestätigter Persistenz, begrenzte Queue (64), Recovery-Gate und Lease bleiben
  erhalten. Unkoordinierte/äußere Locks (anderer Prozess, rohe SQLite-Verbindung) treffen weiterhin den unveränderten
  begrenzten Busy-Retry-Pfad und enden bei dauerhaftem Lock sichtbar fail-closed (`sqlite_busy_exhausted`).

## Nachweise
`FitImportLiveWriteIsolationTest` (API-35) deckt ab: Read-Only-Verhalten von Repository/Unified/Rollups/History unter
gehaltenem Writer-Lock, echte RAW-SQLite-BUSY-Retries ohne Duplikate, dauerhaften unkoordinierten Lock mit
Fail-Closed und exakt einem Insert nach Freigabe, koordinierte FIT-Transaktion ohne Busy-Retries, S2-DDL-Migration
unter koordiniertem Writer, Legacy-Generationsmigration und einen längeren synthetischen Mischlastlauf
(Live-Queue + Reader + Backup + Rollups/Refresh + gecoatete Bulk-Transaktionen) mit exakten
accepted/persisted/failed/rejected-Zählungen und ohne Duplikate. Zusätzlich gelten die bestehenden JVM-/API-35-Suiten
für R1, Backup/Restore, S1/S2-Provenienz und FULL. Keine Hardware-/Produktionsdatenbank-Aktion.
Der exakt im Feld um 09:51 wirkende Lockhalter ist ohne Build-SHA/Logs nicht rekonstruierbar; reproduzierbar und
behoben sind die oben belegten Schreib-Lesepfad- und Koordinationsursachen.

## Welle 16A: tatsächliche onOpen-/WriteGate-Aufrufmatrix (deterministisch geprüft)

| Aufruf / Situation | Gehaltene Sperren | Tatsächliches Verhalten | Nachweis |
|---|---|---|---|
| `CirqaDatabase.onOpen` bei vollständigem Schema | SQLiteOpenHelper-/DB-Monitor | Prüfungen (`sqlite_master`/Spalten/Tabellen) sind read-only und nehmen **keinen** WriteGate; laufen nicht auf einem gehaltenen WriteGate-Writer | `Wave16aLockMatrixInstrumentedTest.completeSchemaOnOpenIsReadOnlyWhileMissingDdlOnOpenWaitsForWriteGate` |
| `onOpen` bei fehlender additiver Tabelle/DDL | Helper-/DB-Monitor → fairer `CirqaSqliteWriteGate` | Wartet auf den Gate-Inhaber, führt **keine** DDL vor Gate-Freigabe aus; nach Freigabe transaktionale additive DDL; keine Datenlöschung | derselbe Test |
| `onOpen`-DDL auf demselben Thread, der das Gate bereits hält | ReentrantLock (fair) | Re-entry desselben Threads ohne Deadlock; DDL bleibt unter dem äußeren Gate | `Wave16aLockMatrixInstrumentedTest.onOpenMigrationReentersWriteGateOnSameThreadWithoutDeadlock` |
| A2-Migration im `onOpen`/Helper-Pfad | Helper-/DB-Monitor → fairer WriteGate (inkl. Recheck in TX) | Exakter Welle-13C-Fingerprint migriert transaktional; unbekannte Schemata/abhängige Objekte fail-closed ohne Mutation | `GenericObservationProvenanceInstrumentedTest`, `FitImportLiveWriteIsolationTest.genericTableMigrationWaitsForCoordinatedWriterAndPersistsFirstReading` |
| R1-Live `CirqaLocalLog` → `CirqaDatabase.insertLine` | fairer WriteGate → Helper-/DB-Monitor → SQLite-Autocommit | Wartet am Gate (nicht im SQLite-Busy-Retry), persistiert nach Freigabe genau einmal, Ack/`true` erst nach Persistenz, 0 Busy-Retries bei koordiniertem Halter | `Wave16aLockMatrixInstrumentedTest.r1LiveAutocommitWaitsOnWriteGateWithoutBusyRetriesAndAcksOnlyAfterPersistence` |
| Langlebiger R1-Store vs. Bulk-TX | Recorder-Store-Lock (nur Append/Close) → fairer Gate (nur Append) | Queue-Admission/Snapshot nie während Task-Ausführung; Callbacks außerhalb Queue-Monitor; Close physisch nach Drain/fail-closed; keine Store-/Queue-/Callback-Sperre während `onOpen`-Gate-Wartezeit | `CirqaRecorderQueueIntegrationTest`, `RecorderProcessCrashInstrumentedTest`, `FitImportLiveWriteIsolationTest` |
| Unkoordinierte/äußere SQLite-Locks | kein Gate | Unveränderter begrenzter Busy-Retry endet sichtbar fail-closed (`sqlite_busy_exhausted`), kein stiller Drop/keine Retry-Erhöhung | `FitImportLiveWriteIsolationTest`, `#1341` bleibt fachlicher Release-Blocker |

Keine Lockordnungs-/Queue-/Retry-/Timeout-/Lease-/Recovery-/Close-Semantik wurde in Welle 16A geändert; die Matrix
dokumentiert das tatsächliche Verhalten der bestehenden Pfade.
