# Storage-Verantwortlichkeiten und Abhängigkeitsmatrix (AP11.5, Welle 9)

Evidenzstand: Welle 15B.1 (aufbauend auf Welle 15A; Main-/Run-IDs im Abschlussbericht). Die Matrix trennt reine
Query-Spezifikation/Datenmapping von Android-/SQLite-Implementierungen; keine zweite Persistenzarchitektur.
**Welle 15B:** `DatabaseCanonicalObservationStore` ist über `WearableCanonicalSession`/`WearableCanonicalRecorder`
verdrahtet (`CirqaContinuousRecordingService` Live, `MainActivity` History); `MeasurementDeviceSelectionStore`
und `MeasurementDeviceDirectory` werden produktiv im `PersonalSettings`-Dialog aufgerufen; `DatabaseSleepStageReadPort`
und `DashboardOverviewView` erhalten/anzeigen Herkunft und Qualität.
**Welle 15B.1/Q6-Korrektur:** Der Pfad ist produktiv erreichbar, aber der reale CIRQA-Adapter liefert Live nur
`cirqa.service.*`-Marker (Pair/Integer, von der kanonischen Schicht als `UNKNOWN_METRIC`/`unsupported_value`
übersprungen) und History nur Progress/Status/SessionEnded ohne `Measurement`-Events. **Produktiv werden daher
derzeit keine kanonischen `observations`+`generic_observation_provenance`-Zeilen aus CIRQA geschrieben**; das ist
nur mit virtuellen/Testadaptern belegt. Die produktive Persistenz bleibt der unveränderte R1-Event- und FIT-Pfad;
keine erfundenen Herstelleradapter/CIRQA-Migration. Die Welle-13C-Migration (Owner-Freigabe A2) und Backup v22
(Owner-Freigabe) sind enge, fail-closed begrenzte Ausnahmen; R1/FIT/Recovery/Lease-Semantik ist unverändert.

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
| `DatabaseCanonicalObservationStore` (`app`, S1/S2) | SQLite-Adapter für getrennte Live-/History-Schreibverträge auf `observations` + additiver `generic_observation_provenance`; Aufrufer `WearableCanonicalRecorder` (Live `appendOne`, History `appendAtomic` mit `cancelled`-Prüfung vor Commit) | ja (SQL in Adapter) | ja (Cursor→Modelle, typisierte Outcomes) | nutzt `CanonicalObservationWriteContract` | History atomar mit vollständigem Rollback; echte SQLite-COMMIT-Fehler als `StorageFailure` bzw. `PersistenceUncertain`, nie als Insert/Duplikat | Helper pro Aufruf `.use` | nein | v22-Backup portiert Provenienz inkl. nullable Unbekannt-Protokoll; v20/v21/v22 lesbar; FIT-Sample-ID-Überlappung wird im Store abgewiesen | nein | nein (gezielte Cache-Invalidierung nicht Teil des Stores) | **Pfad verdrahtet** (Welle 15B/15B.1); produktive CIRQA-Ereignisse erzeugen derzeit keine kanonischen Zeilen (Q6, nur Testadapter) |
| `WearableCanonicalIntegration`/`CanonicalWearableSession` (`app`, Welle 15B/15B.1) | Herstellerneutrale Komposition WearableAdapter/Session → kanonische Beobachtung → Live-/History-WritePort; Capability-Prüfung, Provenienz, Cancel/Fehler, Observer-unabhängige counters-only Live-Diagnose, History-Zustandsautomat `COLLECTING`/`COMMITTING`/`TERMINATED` mit Limit 100.000, typisiertem Overflow, Pending-Clear und Cancel-vor-Commit; produktiv erreichbar in `CirqaContinuousRecordingService`/`MainActivity`; tatsächliche CIRQA-Events werden als `cirqa.service.*`/Pair übersprungen (Q6) | nein (delegiert an Store/Adapter) | ja (WearableObservation→CanonicalObservationRecord, `MeasurementAnalysisContract`) | nutzt Store-Verträge | keine eigenen Transaktionen/Locks; WriteGate-/Helper-Ordnung des Stores bleibt erhalten; Pending-Batches nur bei Completion commit, laufender Commit liefert echtes Ergebnis; Observer/Listener außerhalb der Locks | Session-Lifecycle delegiert an bestehende Adapter-Session | nein | nein (Backup über bestehende Tabellen) | nein | nein | R1-Event-/FIT-/Golden-Pfad bleibt unverändert; CIRQA-Service-Marker werden ohne Speicherfehlerdiagnose übersprungen |
| `WearableCanonicalDiagnostics` (`app`, Welle 15B.1) | Non-portable SharedPreferences `wearable_canonical_diagnostics`: feste Zähler je Live-/History-Outcome/Exception/Puffer/Cancel; keine Messwerte/IDs/Exception-Texte; über bestehendes `DiagnosticsCollector`/`DiagnosticsFormat` sichtbar | nein | feste Statuscodes/Typnamen | nein | nein (Diagnose darf Speicherpfad nicht ändern) | nein | nein | nein (NON_PORTABLE_STORES) | nein | nein | nein |
| `MeasurementDeviceDirectory`/`MeasurementDeviceSelectionStore`/`ProjectionOrigin` (`app`/`wearable-core`, Welle 15B/15B.1) | Produktive Geräteauswahl (Settings-UI: CIRQA-Default, gespeicherte/registrierte/gefundene Geräte, getrennte Verbindung `AVAILABLE`/`UNAVAILABLE`/`UNKNOWN`, Capabilities `KNOWN`/`NONE_REPORTED`/`UNKNOWN`, Quellzustände `LOADED`/`PARTIAL`/`FAILED`, stale-Auswahl; Persistenz) und Herkunfts-/Qualitätstransport für `ProjectionPoint`/`SleepStages.Event` | Directory liest `observations`/`generic_observation_provenance` (read-only, keine neue Tabelle) und ruft `WearableAdapterRegistry.discoverAllWithResult()`; DB-/Discovery-Fehler werden als Quellzustand statt bestätigter Abwesenheit gemeldet; UI lädt asynchron außerhalb des Main-Threads | ja (Geräte-ID/Capability/Origin/Qualität) | `ProjectionOrigin`/`SleepStages.Event` optionale Metadaten | keine | keine (kurzlebiges Helper-`.use`) | nein | non-portable UI-Präferenz (nicht im Backup); Daten/Provenienz im bestehenden Backup | nein | gezielte `TrendCache`/`SleepCardCache`-Invalidierung bei Wechsel, keine globale Invalidierung | keine | keine Gerätevermischung; fehlende Capability bleibt leer/transparent; Adapterregistrierung ist keine Verbindung |
| `GenericProvenanceMigrationDiagnostics` + A2-Migration (`CirqaDatabase`, Welle 15B.1) | Non-portable SharedPreferences `generic_provenance_migration_diagnostics` mit Status/Zeilenzahl/5 Feldzählern/Fehlerstufe+Typ; A2-Migration nur des exakten Welle-13C-Fingerprints unter fairem WriteGate/Recheck in einer Transaktion mit Paritäts-/FK-/Schema-Prüfung, Originalschutz und Feldnormalisierung über `GenericObservationProvenance.normalizeOptional` | nur bei exakt bekanntem Alt-Fingerprint; Wiederöffnen/Reads ohne DDL | nur leere/Whitespace-only-Provenienztexte→NULL; alle anderen Werte verbatim | keine | eine SQLite-Transaktion; Rollback bei jedem Fehler; Drop Alt-Tabelle erst vor Commit | Helper-Open | nein | Backup v22 (v20/v21/v22) | unbekannte Schemata fail-closed; kein Export/kein Downgrade-Reparaturpfad | nein | FK-Cascade bleibt erhalten |
| `GenericObservationProvenance`/`CirqaDatabase` Schema (app/wearable-core) | Additive Provenienztabelle ohne Backfill, Schema-Version bleibt 12 | Schema/Reader/Codec | Unbekanntes/blankes Protokoll → `null` (keine erfundenen Metadaten, keine Konvertierungs-Exception) | `HistoricalObservationSource.GENERIC` über `source_kind`, FIT-only `readTyped` | Schreib-/Backup-Validierung | Read-only-`sqlite_master`-Prüfung von Spalten/Typen/PK/FK-CASCADE/CHECK/Index pro Helper-Open; DDL nur bei fehlender Tabelle oder genehmigter exakter Welle-13C-A2-Migration unter fairem Gate | nein | Backup v22 `canonical_generic_observation_provenance.jsonl`; v20 → UNATTRIBUTED, v21/v22 erhalten JSON-null vs Literal `"null"` | inkompatible/unbekannte Tabellen fail-closed; Originalerhalt bei Fehlern; keine destruktive Auto-Reparatur | nein | FK-Cascade bei Löschung/Retention/Reset getestet; produktiver Schreibpfad verdrahtet, tatsächliche CIRQA-Ereignispersistenz offen (Q6) |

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


## Welle 15B Ergänzung (Produktivpfad, Geräteauswahl, Schlaf-Herkunft, Kompatibilitätsgrenze)
- **Produktiver kanonischer Pfad:** `WearableAdapters.openCanonicalSession` ist der produktive Einstieg in
  `CirqaContinuousRecordingService` (Live-Einzel-`appendOne`) und `MainActivity` (History-Sync, atomarer
  `appendAtomic` erst bei Adapter-Completion). `CanonicalWearableSession` prüft Live-/History-/Metadata-/Activity-
  Capabilities vor dem Delegieren, verwirft Pending-Batches bei Cancel/Fehler/SessionEnde, reicht typisierte Outcomes
  inkl. `PersistenceUncertain` durch, gibt Geräteidentität/Provenienz ehrlich weiter und überspringt
  `cirqa.service.*`-Marker. Keine neue DB/Transaktions-/Lease-/Recovery-Semantik; R1-Event-Pfad und FIT-Golden bleiben
  unverändert. Tests: `WearableCanonicalIntegrationInstrumentedTest` (Targeted API35 `51649372091`), Q5-E2E.
- **Geräteauswahl-UI:** `MeasurementDeviceDirectory` listet nur tatsächlich gespeicherte kanonische (Nicht-FIT-)Geräte,
  Discovery-Adapter und die aktuelle Auswahl. `PersonalSettings` zeigt CIRQA-Standard, gespeicherte/discovered Geräte
  mit Capabilities/Verfügbarkeit und ruft produktiv `MeasurementDeviceSelectionStore.select/clear` auf; Persistenz
  und gezielte Cache-Invalidierung/Refresh sind getestet (`PersonalSettingsDialogTest` Targeted `51646088979`).
- **Schlaf-Herkunft/-Qualität:** `ProjectionPoint`/`SleepStages.Event` tragen optionale `ProjectionOrigin`,
  `qualityCode`, `originDetail`; `DatabaseSleepStageReadPort` erhält FIT-/Generic-/unattributierte Herkunft und
  gespeicherte Qualität; `DashboardOverviewView` nutzt Band-Titel/-Bewertung nur für FIT-Daten und zeigt unbekannte
  Herkunft, Qualität „nicht gespeichert“ und fehlende Schlaf-Capability transparent (4 Sprachen). CIRQA-Golden bleibt
  unverändert (`DatabaseSleepStageReadPortTest` `51647817275`, `DashboardOverviewViewTest` `51647375509`).
- **Q0-Kompatibilitätsgrenze (fail-closed):** Welle-13C-Provenienztabellen (`protocol NOT NULL`, alte Checks) werden
  beim Helper-Open weiter abgelehnt; es wird nichts gelöscht/rewritten. Regressionstests nutzen die DDL aus dem echten
  Welle-13C-APK (leer/befüllt, Recorder/Dashboard/Repository/Backup/Restore, paralleles Helper-Open/WriteGate) und
  belegen die Literal-`null`-Koerzion des alten v21-Parsers. Empfohlener sicherer Migrations-/Backup-v22-Entwurf in
  `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md`; Umsetzung nur nach Owner-Freigabe (Targeted `51647355950`).
- **Q6/Q5:** Realistisches WriteGate-Profil und Interaktionstest produktiver kanonischer Live-/History-Writes mit
  gehaltenem fairer WriteGate/Recovery-Gate (keine vorzeitige Gate-Löschung, keine Lock-Ordnungsänderung, keine
  Queue-/Retry-/Timeout-Erhöhung; Targeted `51652802171`: 4/0); Alpha/Beta-E2E über dieselbe produktive Schicht inkl.
  UI-Auswahl, Read-Pfaden, Capability-Lücken, Backup/Restore/Parität und kontrolliertem Session-Ende
  (`WearableProductiveEndToEndInstrumentedTest` Targeted `51655277887`: 2/0). Keine Hardware-/Produktions-DB-/
  Release-Behauptung; #1199/#1200/#496 bleiben offen, #1341 formal CLOSED/fachlich Release-Blocker, S8/AP06.07 gesperrt.

## Welle 15B.1 Ergänzung (Q1–Q7, Owner-Freigaben A2/v22/Diagnose)
- **Q1/A2-Migration:** Exakter Welle-13C-Fingerprint aus Build `79045c88` (Tabelle + Index); Migration unter fairem
  `CirqaSqliteWriteGate`, Recheck nach Sperre/in Transaktion, eine SQLite-Transaktion, Rename→neue DDL/Index→
  zeilenweise Übernahme aller Spalten mit `GenericObservationProvenance.normalizeOptional` nur für die fünf
  optionalen Provenienztexte (Unicode-`isBlank`, führende/nachfolgende Leerzeichen bleiben erhalten)→vollständige
  Zeilen-/Wertparität→`PRAGMA foreign_key_check`→Schema-Recheck→Drop Alt-Tabelle→Commit. Jeder Fehler rollt zurück
  und lässt Originaltabelle/-zeilen unverändert; Diagnose speichert nur Zähler/Status/Fehlerstufe/-typ
  (`generic_provenance_migration_diagnostics`, NON_PORTABLE). Wiederöffnen ist read-only (keine DDL). Debug-only
  SIGKILL-Test belegt Rollback nach Copy vor Commit und erfolgreiche Wiederholung. Unbekannte Schemata bleiben
  fail-closed; kein Altprovenienz-Export, keine unkontrollierte Downgrade-Reparatur (alte Builds lehnen v22 ab;
  Downgrade auf nullable Protokollzeilen ist kein unterstützter Pfad).
- **Q2/Backup v22:** `BACKUP_VERSION=22` mit identischem Eintragssatz wie v21; `prepareRestore` akzeptiert v20/v21/v22,
  v20→`UNATTRIBUTED`, v21/v22 mit `canonical_generic_observation_provenance.jsonl`; JSON-`null` bleibt `null`,
  Literalstring `"null"` bleibt `"null"` (nicht pauschal umgeschrieben), Prüfsummen/Manifest/Entries/FK werden vor
  Restore validiert. Echte Altarchive der Builds `79045c88` (v21 inkl. Profil/Modell) und `2d197cd1` (v20) sind
  Testassets; alte Builds lehnen ein v22-Archiv an der Version vor dem Provenienzparser ab. Geräteauswahl bleibt
  non-portable; portable Konfiguration/gelernter Modellesatz bleiben erhalten.
- **Q3/Q4:** `WearableCanonicalDiagnostics` speichert feste Zähler ohne Werte/IDs/Texte und ist über
  `DiagnosticsCollector`/`DiagnosticsFormat` sichtbar; Live-Outcomes (`Inserted`/`IdenticalDuplicate`/`Invalid`/
  `IdentityConflict`/`StorageFailure`/`PersistenceUncertain`) und Exceptions werden auch ohne Observer gezählt,
  `cirqa.service.*` nicht als Speicherfehler. History-Pufferlimit 100.000 (an `CanonicalDeviceObservationReader`
  orientiert, unter `FitHistoryTypedPager` 150k), typisierter Overflow mit Pending-Clear/Cancel und ohne
  Teilbestätigung; Zustandsautomat `COLLECTING`/`COMMITTING`/`TERMINATED`, Cancel-vor-Commit über Store-Callback,
  laufender Commit liefert echtes Ergebnis, Observer-/Listener-Aufrufe außerhalb der Locks, deterministische
  Race-/Reentrancy-/Großmengentests.
- **Q5:** `MeasurementDeviceDirectory.snapshot` trennt gespeichert/registriert/gefunden, Verbindung
  (`AVAILABLE`/`UNAVAILABLE`/`UNKNOWN`), Capabilities (`KNOWN`/`NONE_REPORTED`/`UNKNOWN`), Quellzustände
  (`LOADED`/`PARTIAL`/`FAILED`) und stale-Auswahl (nur bei geladenen Quellen). `WearableAdapterRegistry.discoverAllWithResult`
  meldet Adapterfehler; `PersonalSettings` lädt asynchron und zeigt Lade-/Fehler-/Stale-/Capability-Hinweise in
  DE/EN/ES/FR. CIRQA-Default, gezielte Cache-Invalidierung und non-portable Auswahl bleiben erhalten.
- **Q6/Q7:** Tatsächliche kanonische Persistenz produktiver CIRQA-Ereignisse ist 0 (siehe Korrektur oben); bestehende
  R1/FIT-Pfade unverändert. Keine Queue-/Retry-/Timeout-/Recorder-TX-/WriteGate-/Recovery-Semantikänderung;
  Mixed-Load/Recovery/WriteGate/Recovery-Gate-Regressionen und 10k/realistische Last werden auf dem finalen Stand
  wiederholt (Werte im Abschlussbericht). Die A2-Migration nutzt dasselbe bereits seit #1341/15A bestehende Muster
  `Helper-onOpen → fairer CirqaSqliteWriteGate → SQLite-TX`: sie hält keine Store-/Queue-/Callback-Locks und öffnet
  keine neue Sperrreihenfolge; andere Threads mit gehaltenem WriteGate verwenden eigene Helper-Instanzen, sodass kein
  Zyklus entsteht. Migration ist einmalig; Reads/Wiederöffnen bleiben read-only und unterliegen demselben
  Read-Only-Precheck wie der übrige Helper-Open.
