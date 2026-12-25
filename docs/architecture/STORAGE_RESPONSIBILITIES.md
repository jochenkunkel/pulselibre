# Storage-Verantwortlichkeiten und Abhängigkeitsmatrix (AP11.5; historischer Ursprung Welle 9, Evidenzstand Welle 16D)

Evidenzstand: Welle 16D (aufbauend auf Welle 16A/16B/15B.1/15A; Main-/Run-IDs im Abschlussbericht). Die Matrix trennt reine
Query-Spezifikation/Datenmapping von Android-/SQLite-Implementierungen; keine zweite Persistenzarchitektur.
**Fünf getrennte Stufen (Welle 15B.1/16A):** A Architektur vorhanden **ja**; B produktiver Einstieg vorhanden
**ja** (`WearableAdapters.openCanonicalSession` in Recorder/MainActivity); C virtuelle Adapter nutzen produktive
Komponenten **ja, nur Test-Fixtures**; D reale Geräte erzeugen kanonische Beobachtungen **nein (CIRQA)**; E reale
kanonische Persistenz **nein/0 Zeilen (CIRQA; R1-Event-/FIT-Pfad bleibt produktiv)**. Details/Belege:
`DATA_FLOW_COMPARISON.md` Q6-Audit.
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
| `AggregationMaintenance` (`app`) | Administrative Historical-/Live-Rollup-, Retention- und Diagnose-Orchestrierung | ja (SQL über Helper) | ja (Zeilen/Buckets) | `UnifiedMeasurements`/Rollups | ja (Maintenance-Transaktionen) | Helper `.use` pro Lauf (`MainActivity`/Worker) | schützt GPS-Intervalle | indirekt über Rollup-Backup | nein | gezielte `TrendCache.invalidateAfterSuccessfulCommit()` nach erfolgreichen Rollup-/Retention-Commits (S5 Option B) und `SleepStageInvalidation` bei gelöschten Schlafzeilen; keine globale Invalidierung | ja (Retention + Rollups) |
| `SqliteOpen` (`app`) | Locale-Fix (`NO_LOCALIZED_COLLATORS`) für jeden Helper | nein | nein | nein | nein | Open-Param-Konfiguration | nein | nein | nein | nein | nein |
| `MainActivity`-Maintenance/Polling (`app`) | langlebiger `pollDatabase`-Helper für 1-s-Polling; Maintenance-Worker nutzt kurzlebigen Helper | ja (Polling-Port/Read-Only; Maintenance-Pass) | nein (Ports/Adapter) | liest `UnifiedMeasurements`-Projektionen | Maintenance über Helper | `pollDatabase` lazy bis `onDestroy` (close; restoreNoticeOnly baut normalen Screen nicht auf); Maintenance `.use` | `DatabaseFiles` Größencheck | nicht direkt | prüft `PendingRestoreRecovery` | Reset/Restore-Worker invalidiert | startet Retention/Rollup |
| `CirqaDatabaseEventLineStore` (`app`, R1) | Recorder-eigener Closeable-Handle für Event-Appends | nur `insertLine` | nein | nein | Autocommit pro Event unverändert; fairer `CirqaSqliteWriteGate` koordiniert Bulk-TX/Live-Writes | lazy Open beim ersten Append; Close nach Queue-Drain vor Lease-Release; kein Reopen; Fehler/Close fail-closed | nein | kein Zugriff während Restore/Reset (Quieszenz) | ja (Recovery-Gate erst nach verifiziertem Start, vorab persistierter Session-Sicherheitsmarker, physischer Close-Fehler hält Lease) | nein | nein |
| `DatabaseCanonicalObservationStore` (`app`, S1/S2/16B) | SQLite-Adapter für getrennte Live-/History-Schreibverträge auf `observations` + additiver `generic_observation_provenance`; Aufrufer `WearableCanonicalRecorder` (Live `appendOne`, History `appendAtomic` mit `cancelled`-Prüfung vor Commit); **16B-Q1:** je Store-Instanz ein lazy lifecycle-eigener Helper (kein Singleton, getrennte Live-/History-Owner), `OPEN/CLOSING/CLOSED/FAILED`, physischer Close genau einmal, Close wartet auf laufende Writes, keine Writes nach Close/FAILED, Commit-/Rollback-Fehler retiret Helper und nächster Write öffnet frischen; Session-Close schließt Recorder-Owner | ja (SQL in Adapter) | ja (Cursor→Modelle, typisierte Outcomes) | nutzt `CanonicalObservationWriteContract` | History atomar mit vollständigem Rollback; echte SQLite-COMMIT-Fehler als `StorageFailure` bzw. `PersistenceUncertain`, nie als Insert/Duplikat; Lifecycle-Lock → fairer WriteGate → Helper/DB-Monitor → SQLite | Lazy Owner-Helper pro Store (Reuse statt Open/Close pro Aufruf); Owner-Close durch `WearableCanonicalRecorder`/`CanonicalWearableSession` | nein | v22-Backup portiert Provenienz inkl. nullable Unbekannt-Protokoll; v20/v21/v22 lesbar; FIT-Sample-ID-Überlappung wird im Store abgewiesen; Retention/Backup/Restore/Reset-Konsistenz mit Lifecycle-Helper getestet | nein | nein (gezielte Cache-Invalidierung nicht Teil des Stores) | **Pfad verdrahtet** (Welle 15B/15B.1); produktive CIRQA-Ereignisse erzeugen derzeit keine kanonischen Zeilen (Q6, nur Testadapter) |
| `WearableCanonicalIntegration`/`CanonicalWearableSession` (`app`, Welle 15B/15B.1/16D) | Herstellerneutrale Komposition WearableAdapter/Session → kanonische Beobachtung → Live-/History-WritePort; Capability-Prüfung, Provenienz, Cancel/Fehler, Observer-unabhängige counters-only Live-Diagnose, History-Zustandsautomat `COLLECTING`/`COMMITTING`/`TERMINATED` mit Limit 100.000, typisiertem Overflow, Pending-Clear und Cancel-vor-Commit; produktiv erreichbar in `CirqaContinuousRecordingService`/`MainActivity`; tatsächliche CIRQA-Events werden als `cirqa.service.*`/Pair übersprungen (Q6); **16D-Q1:** Session-Tokens/atomare Callback-Admission, In-Flight-Tracking, deferred expliziter Recorder-Close, externe Ports nur bei explizitem Close/Fail-Closed, Release-once, Exception-Erhalt, sauberer Reopen/Failed fail-closed | nein (delegiert an Store/Adapter) | ja (WearableObservation→CanonicalObservationRecord, `MeasurementAnalysisContract`) | nutzt Store-Verträge | keine SQLite-Transaktionen; Recorder-Status-Lock nur für Admission/Release, nie während Store-Write/Delegate-Callback; WriteGate-/Helper-Ordnung des Stores bleibt erhalten; Pending-Batches nur bei Completion commit, laufender Commit liefert echtes Ergebnis; Observer/Listener außerhalb der Locks | Session-Token + Referenzzählung; Default-Stores lazy nach letzter Session/Close, externe Closeable nur explizit/fail-closed; Helper-Lifecycle im Store | nein | nein (Backup über bestehende Tabellen) | nein | nein | R1-Event-/FIT-/Golden-Pfad bleibt unverändert; CIRQA-Service-Marker werden ohne Speicherfehlerdiagnose übersprungen |
| `WearableCanonicalDiagnostics` (`app`, Welle 15B.1/16A) | Non-portable SharedPreferences `wearable_canonical_diagnostics`: atomare saturating feste Zähler je Live-/History-Outcome/Skip-Grund/Exception/Puffer/Cancel/History-Discard, getrennt `lastError*`/`lastSuccess*`; koaleszierte asynchrone Full-Snapshot-Persistenz (150 ms Debounce, begrenzte automatische Retries `MAX_AUTO_RETRIES=3`, expliziter Worker-Flush in `DiagnosticsCollector`; 16D-Q2 exakte Reason-Klassifikation) mit ehrlichem `persistenceUncertain`/`persistFailures`; keine Messwerte/IDs/Exception-Texte, keine Observer-Abhängigkeit; Diagnosefehler ändern Store/Ack/Recovery/Lease nie | nein | feste Statuscodes/Typnamen/Zähler | nein | nein (Diagnose darf Speicherpfad nicht ändern) | nein | nein | nein (NON_PORTABLE_STORES; Verlustgrenze bis letzter erfolgreicher Flush) | nein | nein | nein |
| `MeasurementDeviceDirectory`/`MeasurementDeviceSelectionStore`/`ProjectionOrigin` (`app`/`wearable-core`, Welle 15B/15B.1/16A) | Produktive Geräteauswahl (Settings-UI: CIRQA-Default, gespeicherte/registrierte/gefundene Geräte, getrennte Verbindung `AVAILABLE`/`UNAVAILABLE`/`UNKNOWN`, Capabilities `KNOWN`/`NONE_REPORTED`/`UNKNOWN`, Quellzustände `LOADED`/`PARTIAL`/`FAILED`, stale-Auswahl; Persistenz) und Herkunfts-/Qualitätstransport für `ProjectionPoint`/`SleepStages.Event` | Directory liest `observations`/`generic_observation_provenance` (read-only, keine neue Tabelle) und ruft `WearableAdapterRegistry.discoverAllWithResult()`; DB-/Discovery-Fehler werden als Quellzustand statt bestätigter Abwesenheit gemeldet; UI lädt asynchron außerhalb des Main-Threads; Auswahl-Commit läuft auf seriellem Background-Executor mit Token/Latest-Wins (keine späte Auswahl überschreibt neuere, `commit()==false`/Exception = ehrlicher Fehler ohne Erfolgsmeldung, Reopen/Neustart liest persistierten Wert) | ja (Geräte-ID/Capability/Origin/Qualität) | `ProjectionOrigin`/`SleepStages.Event` optionale Metadaten | keine | keine (kurzlebiges Helper-`.use`) | nein | non-portable UI-Präferenz (nicht im Backup); Daten/Provenienz im bestehenden Backup | nein | gezielte `TrendCache`/`SleepCardCache`-Invalidierung nur nach erfolgreichem Wechsel, keine globale Invalidierung | keine | keine Gerätevermischung; fehlende Capability bleibt leer/transparent; Adapterregistrierung ist keine Verbindung |
| `GenericProvenanceMigrationDiagnostics` + A2-Migration (`CirqaDatabase`, Welle 15B.1/16A/16D) | Non-portable SharedPreferences `generic_provenance_migration_diagnostics` mit Status/Zeilenzahl/5 Feldzählern/Fehlerstufe+Typ plus ehrlicher Diagnose-Persistenzunsicherheit (`recordSuccess/recordFailure` melden `commit()==false`/Exception, Retry clears Marker; produktiver Retry-Punkt `DiagnosticsCollector.collect`; erfolgreiche DB-Migration wird nie als fehlgeschlagen gemeldet); A2-Migration nur des exakten Welle-13C-Fingerprints unter fairem WriteGate/Recheck in einer Transaktion mit Paritäts-/FK-/Schema-Prüfung, Originalschutz und Feldnormalisierung über `GenericObservationProvenance.normalizeOptional`; vor jeder DDL Prüfung unbekannter abhängiger Schemaobjekte (Extra-Indizes/Trigger/Views/eingehende FKs) unter Gate und in TX | nur bei exakt bekanntem Alt-Fingerprint; Wiederöffnen/Reads ohne DDL | nur leere/Whitespace-only-Provenienztexte→NULL; alle anderen Werte verbatim; Unicode-Whitespace an Write-/Restore-/Migrationsgrenzen fail-closed/normalisiert (SQLite-ASCII-CHECK-Grenze ohne DDL dokumentiert und contained) | keine | eine SQLite-Transaktion; Rollback bei jedem Fehler; Drop Alt-Tabelle erst vor Commit | Helper-Open | nein | Backup v22 (v20/v21/v22) | unbekannte Schemata und unbekannte abhängige Objekte fail-closed; kein Export/kein Downgrade-Reparaturpfad | nein | FK-Cascade bleibt erhalten |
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

## Welle 11 Ergänzung (historischer Stand; durch Welle 15B/15B.1/16A abgelöst)
> **Historisch:** Die folgenden Aussagen („Test-/Audit-Adapter“, „nicht produktiv verdrahtet“, offene UI-Auswahl,
> S4-Entscheidung) beschreiben Welle 11. Aktueller Stand siehe oberhalb und `AP_ACCEPTANCE_MATRIX.md`: Store ist
> über `WearableAdapters.openCanonicalSession` produktiv erreichbar, Auswahl-UI/Schlaf-Herkunft sind umgesetzt;
> reale CIRQA-Ereignisse erzeugen weiterhin **0** kanonische persistierte Zeilen (Stufe D/E).
- `DatabaseCanonicalObservationStore` war damals ein **Test-/Auditadapter** auf der bestehenden `observations`-Tabelle
  (`CANONICAL_OBSERVATION_STORE_REVIEW.md`). Die alten Befunde „`INSERT OR IGNORE`/stille Identitätskonflikte“ sind
  durch die Wellen 13C/15A-Tests und die getrennten `CanonicalObservationWriteContract`-Outcomes überholt: normale
  Inserts nach PK-Klassifikation, typisierte Konflikte/Duplikate, atomarer History-Rollback und ehrliche
  COMMIT-Fehlerklassifikation sind belegt. Keine neue DB, kein neues Identitäts-/Transaktionsschema, keine Änderung
  an R1-Recorder-/Backup-Semantik außer den explizit getesteten Schema-/Recovery-Härtungen.
- `DatabaseSleepStageReadPort`, `DatabaseDashboardSummaryReadPort`/`CirqaDashboardReader` und
  `DatabaseTrendCardReadPort` sind quellspezifische Adapter; die damalige offene S4-Entscheidung ist in Welle 15B
  umgesetzt (Produktivpfad/UI/Herkunft), der CIRQA-Golden-Pfad bleibt unverändert.

## Welle 15A Ergänzung (L3-Korrekturen; historischer Zwischenstand, teilweise durch Welle 15B.1 abgelöst)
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


## Welle 15B Ergänzung (Produktivpfad, Geräteauswahl, Schlaf-Herkunft, Kompatibilitätsgrenze; damaliger Stand vor 15B.1-A2/v22)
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

## Welle 16A Ergänzung (technische Stabilisierung, 25.12.2026)
- **Q1/P1-15C-1:** `CirqaDatabase` prüft vor jeder migrationsbedingten DDL alle unbekannten abhängigen Schemaobjekte
  (Extra-Indizes, Trigger, Views, eingehende FKs) unter fairer WriteGate und erneut in der Transaktion; unbekannte
  Objekte/Schemata werden fail-closed ohne Mutation abgewiesen; exakter Welle-13C-Fingerprint migriert weiter.
- **Q2/P2-15C-2/3/4/6:** `WearableCanonicalDiagnostics` nutzt atomare saturating Zähler und koaleszierte asynchrone
  Persistenz mit explizitem Flush; letzter Fehler und letzter Erfolg sind getrennt, erwartete `cirqa.service.*`-Marker
  bleiben von echten ungültigen Beobachtungen/Skip-Gründen und History-Discards unterscheidbar; Diagnosefehler ändern
  Store/Ack/Recovery/Lease nicht.
- **Q3/P2-15C-5:** History-Puffer wird beim Complete per Swap statt Kopie übergeben; Batch-Klassifikation/Fundabfrage
  vermeiden vermeidbare String-Keys/Kopien/Doppelklassifikation; 100k-Messung und realistische R1-Live-Last während
  Import belegt (Semantik, Atomarität, 100k-Limit, `PersistenceUncertain` unverändert; Zahlen im Abschlussbericht).
- **Q4/P3-15C-7/8 + Auswahl:** Migrationsdiagnose meldet Diagnose-Persistenzfehler ehrlich, ohne erfolgreiche Migration
  als fehlgeschlagen zu melden; Unicode-Whitespace-Tests an Write-/Restore-/Migrationsgrenzen; SQLite-ASCII-CHECK-
  Grenze ohne Schemaänderung contained; Geräteauswahl-Commit läuft off-main mit Latest-Wins-Token, honest failure,
  Wiederöffnen/Persistenz und gezielter Cache-Invalidierung.
- **Q5/#1341:** deterministische Matrix/Tests für `SQLiteOpenHelper.onOpen` vs. `CirqaSqliteWriteGate` (Read-only-
  Precheck, gated DDL, Reentrancy, R1-Autocommit/Ack-nach-Persistenz/0 Busy-Retries); keine Queue-/Retry-/Timeout-/
  Lease-/Recovery-/Close-Semantikänderung. #1341 bleibt fachlicher Release-Blocker; #1199/#1200/#496 bleiben offen;
  S8/AP06.07 Hardware, #1204 Release und produktive CIRQA-Umschaltung bleiben gesperrt.

## Welle 16B Ergänzung (Lifecycle-Helper, reine Mapping-/Zeitkonzepte, Shadow-Parität, Welle-17-Plan)
- **Q1:** `WAVE16B_CANONICAL_HELPER_LIFECYCLE.md`; Tests `Wave16bCanonicalStoreLifecycleInstrumentedTest` und
  `Wave16bCanonicalStoreBenchmarkInstrumentedTest` (synthetische Benchmarks 1k/10k/50k + 1k Live + 10k Diagnose inkl. WriteGate-Haltedauer;
  keine Hardware-/Energiebehauptung).
- **Q2/Q3:** reine, Android-freie Konzepte `CirqaCanonicalMapping.kt`/`CirqaTimeAndSampleIdentity.kt` in
  `wearable-cirqa`; vollständige Mapping-/Zeit-/Sample-ID-Matrix in `WAVE16B_CIRQA_MAPPING_TIME_IDENTITY.md`; keine
  Verbindung zum produktiven CIRQA-Schreibpfad, keine neuen medizinischen Grenzwerte.
- **Q4:** schreibfreie synthetische Shadow-Parität `Wave16bShadowParityInstrumentedTest`; Differenzbericht in
  `WAVE16B_SHADOW_PARITY.md`; keine Doppelschreibung/FIT-Änderung.
- **Q5:** Welle-17-Vorbereitung `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` (Inventar/Exklusiv-Writer/Rollback/Gates;
  nur Planung). **Fünf Stufen bleiben unverändert** (CIRQA reale Geräte: nein; reale kanonische Persistenz: 0).

## Welle 16D Ergänzung (Nachprüfung 16C; Evidenzstand 16D)
- **Q1:** Recorder/Session-Lifecycle gehärtet (Session-Token-Admission, In-Flight-Tracking, deferred/explicit Close,
  externe vs. eigene Ports, Release-once, Exception-Erhalt, fail-closed) in `WearableCanonicalIntegration.kt`; Tests
  `L3Wave16cLifecycleAcceptanceInstrumentedTest` + `Wave16dLifecycleRaceInstrumentedTest`. Keine Änderung an
  R1-Recorder/Schema/Backup/Lease/Recovery.
- **Q2:** `WearableCanonicalDiagnostics` exakte Reason-Klassifikation + begrenzte Auto-Retries, Worker-Flush-Punkt
  `DiagnosticsCollector.collect` für Canonical- und Migration-Diagnose, `appendAtomic` liefert
  `helper_close_failure` transparent; proven rollback bleibt RolledBack, unklarer COMMIT bleibt
  `PersistenceUncertain`/FAILED. Keine synchrone Disk-I/O pro Beobachtung.
- **Q3:** Kanonisches Dashboard-`step_goal` auf lokalen Kalendertag begrenzt (DST-/Grenz-/Multi-Device-Tests).
- **Q4/Q5:** explizite Mapping-/Active-Calories-/Zeitbasis-/Sample-ID-Verträge als nicht-produktive Vorbereitung;
  reale CIRQA-konische Persistenz bleibt 0 Zeilen (Stufen A–C ja, D–E nein).
- **Q6/Q7:** Writer-State-Machine/Crash-Matrix und vollständige Consumer-Matrix inkl. Tile-Ports im Welle-17-Plan;
  Doku-Widersprüche historisch gekennzeichnet. Keine Welle-17-Implementierung.
