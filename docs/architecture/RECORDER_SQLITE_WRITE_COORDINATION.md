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
