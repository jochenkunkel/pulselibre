# Storage-Verantwortlichkeiten und Abhängigkeitsmatrix (AP11.5, Welle 9)

Evidenzstand: Welle 15A (Dokumentationskorrektur nach L3-Gesamtabnahme `8027819033`; Main-/Run-IDs im
Abschlussbericht/Forschungsnotiz). Die Matrix trennt reine Query-Spezifikation/Datenmapping von Android-/SQLite-
Implementierungen; keine zweite Persistenzarchitektur. **Korrektur:** `DatabaseCanonicalObservationStore` ist weiterhin
nur ein Test-/Auditadapter und nicht produktiv verdrahtet; die Matrix behauptet keine produktive Geräteauswahl-UI und
keine generische Schlaf-Herkunftsanzeige.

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
| `CirqaDatabaseEventLineStore` (`app`, R1) | Recorder-eigener Closeable-Handle für Event-Appends | nur `insertLine` | nein | nein | Autocommit pro Event unverändert; fairer `CirqaSqliteWriteGate` koordiniert Bulk-TX/Live-Writes | lazy Open beim ersten Append; Close nach Queue-Drain vor Lease-Release; kein Reopen; Fehler/Close fail-closed | nein | kein Zugriff während Restore/Reset (Quieszenz) | ja (Recovery-Gate erst nach verifiziertem Start, vorab persistierter Session-Sicherheitsmarker, physischer Close-Fehler hält Lease) | nein | nein |
| `DatabaseCanonicalObservationStore` (`app`, S1/S2) | Typisierter Test-/Auditadapter für getrennte Live-/History-Schreibverträge auf `observations` + additiver `generic_observation_provenance` | ja (SQL in Adapter) | ja (Cursor→Modelle, typisierte Outcomes) | nutzt `CanonicalObservationWriteContract` | History atomar mit vollständigem Rollback; echte SQLite-COMMIT-Fehler als `StorageFailure` bzw. `PersistenceUncertain`, nie als Insert/Duplikat | Helper pro Aufruf `.use` | nein | v21-Backup portiert Provenienz inkl. nullable Unbekannt-Protokoll; FIT-Sample-ID-Überlappung wird im Store abgewiesen | nein | nein | **nicht produktiv verdrahtet** (nur androidTest; Welle 15B/DECISION_REQUEST) |
| `GenericObservationProvenance`/`CirqaDatabase` Schema (app/wearable-core) | Additive Provenienztabelle ohne Backfill, Schema-Version bleibt 12 | Schema/Reader/Codec | Unbekanntes/blankes Protokoll → `null` (keine erfundenen Metadaten, keine Konvertierungs-Exception) | `HistoricalObservationSource.GENERIC` über `source_kind`, FIT-only `readTyped` | Schreib-/Backup-Validierung | Read-only-`sqlite_master`-Prüfung von Spalten/Typen/PK/FK-CASCADE/CHECK/Index pro Helper-Open; DDL nur bei fehlender Tabelle unter fairem Gate | nein | Backup v21 `canonical_generic_observation_provenance.jsonl`; v20 → UNATTRIBUTED | inkompatible Tabelle wird fail-closed abgelehnt, keine destruktive Auto-Reparatur | nein | FK-Cascade bei Löschung/Retention/Reset getestet; produktiver Schreibpfad fehlt noch |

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
  (`CANONICAL_OBSERVATION_STORE_REVIEW.md`). Die alten Befunde „`INSERT OR IGNORE`/stille Identitätskonflikte“ sind
  durch die Wellen 13C/15A-Tests und die getrennten `CanonicalObservationWriteContract`-Outcomes überholt: normale
  Inserts nach PK-Klassifikation, typisierte Konflikte/Duplikate, atomarer History-Rollback und ehrliche
  COMMIT-Fehlerklassifikation sind belegt. **Weiterhin offen:** produktive Verdrahtung/App-Aufrufer (Welle 15B bzw.
  Owner-DECISION_REQUEST), produktive Geräteauswahl-UI und generische Schlaf-Herkunftsanzeige; keine neue DB, kein
  neues Identitäts-/Transaktionsschema, keine Änderung an R1-Recorder-/Backup-Semantik außer den explizit getesteten
  Schema-/Recovery-Härtungen.
- `DatabaseSleepStageReadPort` (nur `BAND`), `DatabaseDashboardSummaryReadPort`/`CirqaDashboardReader` (Service-JSON) und
  `DatabaseTrendCardReadPort` (Mix aus Events/BAND/observations) bleiben quellspezifische Adapter; generische
  `IMPORT`-Sichtbarkeit ist eine offene Origin-Policy-Entscheidung (S4).

## Welle 15A Ergänzung (L3-Korrekturen)
- **WriteGate/Lock-Reihenfolge:** dokumentiert in `CirqaSqliteWriteGate.kt` (Writer-Lease/Exklusivität → Queue-Monitor
  nur für Admission/Snapshot, Task-Callbacks außerhalb des Monitors → Live-Store-Lock → fairer WriteGate →
  Helper-/DB-Monitor → SQLite); Mixed-Load-Test mit >=10.000 Angeboten prüft Wartezeiten/Auslastung/Überläufe/Stop-Drain.
- **S7-Recovery:** `RecorderStorageRecoveryGate` persistiert die Safety-Marker vor Sitzungsbeginn und löscht das Gate
  erst nach erfolgreicher Lease-/Store-Initialisierung; fehlgeschlagene Übernahme/Store-Init erhält Gate+Diagnose.
  Physischer Close-Fehler bleibt fail-closed; kombinierter Close-/Prefs-/Prozessneustart wird über den vorab
  persistierten Session-Marker erkannt. Weitere Crash-Recovery-Semantik bleibt DECISION_REQUEST.
- **Schema-Kompatibilitätsgrenze:** Bestehende vor-15A-`generic_observation_provenance`-Tabellen (NOT NULL-Protokoll,
  alter CHECK) werden fail-closed abgelehnt; keine destruktive Auto-Reparatur, weitere Migration nur DECISION_REQUEST.
  Alt-Schema-12 ohne Tabelle wird weiterhin additiv ergänzt; neue Backups mit unbekanntem Protokoll (`null`) benötigen
  die neue Parser-/Schema-Fassung.
- **Nicht in 15A umgesetzt (bewusst offen):** produktiver kanonischer Store-Pfad, produktive Geräteauswahl-UI,
  Schlaf-UI-Herkunftsetikett (P2-2), Hardware-/Energieabnahme S8/AP06.07, Release #1204.
