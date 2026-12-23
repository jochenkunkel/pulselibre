# Storage-Verantwortlichkeiten und Abhängigkeitsmatrix (AP11.5, Welle 9)

Evidenzstand: Main `74e46ad0` (Welle 8 + #1314) plus R1-Slice #1313 nach Integration. Die Matrix trennt reine
Query-Spezifikation/Datenmapping von Android-/SQLite-Implementierungen; keine zweite Persistenzarchitektur.

| Komponente | Rolle / Verantwortung | Query-Ausführung | Datenmapping | Projektionen | Transaktionssteuerung | DB-Lifecycle | Dateiverwaltung | Backup/Restore | Recovery | Cache-Invalidierung | Retention/Aggregation |
|---|---|---|---|---|---|---|---|---|---|---|---|
| `CirqaDatabase` (`app`) | SQLiteOpenHelper + Schema v12, Event-/FIT-/Observation-Tabellen; ein konkreter Store | ja (SQL im Adapter/Helper) | ja (Cursor→Modelle, JSON) | Schema/View-Aufbau u. a. `unified_measurements`-Hilfen | ja (`insertLine` Autocommit, FIT/Import-/Restore-Transaktionen) | Aufrufer öffnet/schließt (`use`); langlebige Helper nur `MainActivity.pollDatabase` und R1 `CirqaDatabaseEventLineStore` | nutzt `DatabaseFiles`/`context.getDatabasePath` | wird von `DatabaseBackup` genutzt | `cleanup/backfill` auf Schema/Recovery | FIT-Commit invalidiert `TrendCache`/`SleepStageInvalidation` | keine eigene Retention |
| `HistoricalObservationRepository` (`app`) | Read-Adapter für `.observations`/FIT-Generationen; implementiert `HistoricalObservationQueryPort` | ja (`read`/`latest`/`count`/`scienceProjection`) | Cursor→`HistoricalObservation` inkl. Provenienz/Qualität | reine Page-/Bucket-Funktionen in `wearable-core` (`historicalObservationPaging`, `mergeProjectionBuckets`) | nein (nur Reads, `ensureHistoricalStoreCopied` löst Legacy-Kopie aus) | pro Aufruf neuer Helper `.use` | nein | liest wiederhergestellte DB | nein | nein | nein |
| `UnifiedMeasurements` (`app`) | Storage-/Projektionskern: LIVE/BAND-Punkte, Rollups/Fine-Buckets, Refresh-Signaturen | ja (SQL in App) | ja (Cursor→`ProjectionPoint`/Buckets) | ja (BAND/LIVE-Projektionen, Historical-Signaturen) | ja (Refresh-/Rebuild-Transaktionen, `invalidateHistorical`) | Helper vom Aufrufer geliefert | nein | Projektionen werden nach Restore neu aufgebaut | Signatur-/Kopierhilfen | nein (Cache-Invalidierung liegt bei Aufrufern) | Rollup-/Retention-Grundlage |
| `DatabaseBackup` (`app`) | Backup-/Restore-/Reset-Orchestrierung inkl. Journal/Before-Image | ja (Archive lesen/schreiben Tabellen) | ja (JSONL-Codec, Byte-/Werte-Validierung) | nutzt `UnifiedMeasurements`/Schema nach Restore | ja (Restore-Snapshot/Transaktionen) | pro Schritt Helper `.use`; exklusive Quieszenz über `RestoreQuiescenceGate` | `DatabaseFiles`/Cache-Temp-Dateien; Original-Löschung | ja | `PendingRestoreRecovery`/Journal-Rollback | `finally TrendCache.invalidate(); SleepStageInvalidation.invalidate()` in Restore/Recovery/Reset | keine Semantikänderung |
| `DatabaseFiles` (`app`) | Pfad-/Größenauflösung DB/WAL | nein | nein | nein | nein | nein | ja (zentraler Pfad/WAL-Größe) | Größenprüfung in Backup | nein | nein | nein |
| `AggregationMaintenance` (`app`) | Administrative Historical-/Live-Rollup-, Retention- und Diagnose-Orchestrierung | ja (SQL über Helper) | ja (Zeilen/Buckets) | `UnifiedMeasurements`/Rollups | ja (Maintenance-Transaktionen) | Helper `.use` pro Lauf (`MainActivity`/Worker) | schützt GPS-Intervalle | indirekt über Rollup-Backup | nein | nur `SleepStageInvalidation` bei gelöschten Schlafzeilen; **TrendCache nicht invalidiert** (dokumentierter Befund) | ja (Retention + Rollups) |
| `SqliteOpen` (`app`) | Locale-Fix (`NO_LOCALIZED_COLLATORS`) für jeden Helper | nein | nein | nein | nein | Open-Param-Konfiguration | nein | nein | nein | nein | nein |
| `MainActivity`-Maintenance/Polling (`app`) | langlebiger `pollDatabase`-Helper für 1-s-Polling; Maintenance-Worker nutzt kurzlebigen Helper | ja (Polling-Port/Read-Only; Maintenance-Pass) | nein (Ports/Adapter) | liest `UnifiedMeasurements`-Projektionen | Maintenance über Helper | `pollDatabase` lazy bis `onDestroy` (close; restoreNoticeOnly baut normalen Screen nicht auf); Maintenance `.use` | `DatabaseFiles` Größencheck | nicht direkt | prüft `PendingRestoreRecovery` | Reset/Restore-Worker invalidiert | startet Retention/Rollup |
| `CirqaDatabaseEventLineStore` (`app`, R1) | Recorder-eigener Closeable-Handle für Event-Appends | nur `insertLine` | nein | nein | Autocommit pro Event unverändert | lazy Open beim ersten Append; Close nach Queue-Drain vor Lease-Release; kein Reopen | nein | kein Zugriff während Restore/Reset (Quieszenz) | nein | nein | nein |

## Reine vs. implementierungsnahe Verantwortlichkeiten

- **Rein (Android-frei):** `MetricCatalog`/`AggregationMetricPolicy` (`datenaggregation`), `SleepStages`,
  `RestingPulseDaily`, `HistoricalObservation`/Query-/Page-/Projection-Verträge + `historicalObservationPaging`/
  `mergeProjectionBuckets`, `ProjectionPoint`, `SportRecognition`/`SportFeatureExtractor`/`BandStepPatterns`/
  `PhoneGpsContext`/`SportSignalAnalyzer` (`sportanalysis`), `TrendAnalysis`/`PairedCorrelation`/`FitnessOverview`/
  `RelationshipHypotheses` (`wearable-core`, Welle 9), `SyntheticWearableData` (testFixtures).
- **Query-Spezifikation vs. Ausführung:** Request-Datenklassen (`HistoricalObservationQuery`, `FitHistorySeriesReadRequest`,
  `SportRecognitionSignalsRequest`, `SleepStageReadRequest`, `Dashboard…Request`) sind reine Verträge; SQL/`Cursor`/
  `SQLiteOpenHelper` bleiben in `Database*ReadPort`/`HistoricalObservationRepository`/`CirqaDatabase`.
- **Datenmapping vs. Speicher:** Cursor-/JSON-Mapping bleibt im App-Adapter; `HistoricalObservation`-Metadaten werden
  nicht erfunden, sondern aus vorhandenen Spalten/Qualitäten abgeleitet.
- **Nicht extrahiert (bewusst):** `CirqaDatabase`-Monolith (Schema/Transaktionen), `DatabaseBackup`/Journal/Recovery,
  `AggregationMaintenance`/Retention als transaktions-/integritätskritische Admin-Pfade; keine bloße Klassenverschiebung.

## Welle 11 Ergänzung
- `DatabaseCanonicalObservationStore` bleibt ein **Test-/Audit-Adapter** auf der bestehenden `observations`-Tabelle
  (Kommentar/`CANONICAL_OBSERVATION_STORE_REVIEW.md`): kompiliertes Statement wird auf Erfolg/Fehler geschlossen;
  Konfliktverhalten (`INSERT OR IGNORE`, stille Identitätskonflikte) und Batch-Transaktionsgrenze sind nicht für den
  produktiven Einsatz freigegeben (DECISION_REQUEST). Keine neue DB, kein Schema, keine Änderung an R1/Recorder/Backup.
- `DatabaseSleepStageReadPort` (nur `BAND`), `DatabaseDashboardSummaryReadPort`/`CirqaDashboardReader` (Service-JSON) und
  `DatabaseTrendCardReadPort` (Mix aus Events/BAND/observations) bleiben quellspezifische Adapter; generische
  `IMPORT`-Sichtbarkeit ist eine offene Origin-Policy-Entscheidung (S4).
