# Datenflussvergleich A–D (historischer Welle-11-Stand, 23.12.2026; aktuelle Einordnung unten)

> **Historische Tabelle (Welle 11).** Die folgende A–D-Tabelle dokumentiert den damaligen Planungsstand und ist
> **keine** aktuelle Produktivitäts- oder Abnahmeaussage. Aktueller Stand: Abschnitte „Welle 15A Korrektur“,
> „Welle 15B.1 Q6-Audit“ (fünf getrennte Stufen) und „Welle 15B Aktualisierung“; verbindliche Abnahme in
> `AP_ACCEPTANCE_MATRIX.md`.

Ziel: gemeinsame Verarbeitung von CIRQA live/FIT und virtuellem Alpha/Beta-Tracker verfolgen; nur risikoarme,
tatsächlich belegte Konsolidierungen umsetzen. Keine zweite Datenbank/Architektur, keine Umschaltung bestehender
CIRQA-Consumer ohne Paritätsnachweis.

| Stufe | A CIRQA Live | B CIRQA FIT History | C Virtuell Live | D Virtuell History |
|---|---|---|---|---|
| Erzeugung | BLE-Probe/Service → `CirqaContinuousRecordingService` → `BoundedLiveWriteQueue` | FIT-Datei → Decoder → `FitObservationCommitter` | `VirtualWearableAdapter`/`Session.emitLive` → `WearableEvent.Measurement` | `VirtualWearableSession.syncHistory`/`advanceHistory` → `WearableEvent.Measurement` |
| Schreiben | `CirqaLocalLog` → `CirqaDatabaseEventLineStore` (R1) → `CirqaDatabase.insertLine` → `events` (JSON-Payload), fairer WriteGate | eine bestehende Commit-Transaktion → `observations` + `fit_observation_provenance` + FIT-Generationen/Quellen | `toCanonicalObservationRecord` (lehnt Missing/NaN/Pair ab; unbekanntes Protokoll → nullable, keine Exception) → `DatabaseCanonicalObservationStore` (getrennte Live-/History-Verträge, typisierte Outcomes, atomarer History-Rollback; **historischer Welle-11-Stand: damals nur Test-/Auditadapter; seit Welle 15B über `WearableAdapters.openCanonicalSession` erreichbar, siehe unten**) → `observations` + additive `generic_observation_provenance` | derselbe Testadapter/dieselbe `observations`-Tabelle; kein produktiver CIRQA-Datenaufrufer (Status unten) |
| Herkunft im Row | kein Provenienzfeld; `events`-JSON + Service-ID | FIT-Provenienz (`source_sha256`, Ordinal, Qualität, Decoder, Zeitbasis) | `deviceId`/`metric`/`unit`/`sampleId`/`receivedAt`, optionale Provenienz (`vendor`, `protocol` nullable = unbekannt, `decoderVersion`, `sourceKind`, Qualität, Zeitbasis); keine erfundenen Metadaten | wie C, additive Provenienz; Live-vs-History nur über vorhandenes `sourceKind`-Feld, keine künstliche Quelle |
| Repository/Query | Live-Rohdaten in `events`; `UnifiedMeasurements` baut Origin `live` | `HistoricalObservationRepository`/`DatabaseFitHistoryReadPort.readTyped` (FIT-only Quellenfilter; FIT/UNATTRIBUTED) + `UnifiedMeasurements` Origin `band` | `HistoricalObservationRepository` liest `GENERIC` über `generic_source_kind` (unbekanntes Protokoll bleibt `null`) bzw. `UNATTRIBUTED`, `UnifiedMeasurements` projiziert nach `import` | wie C |
| Projektion | `UnifiedMeasurements` `live`, Dashboard-Histogramme etc. | `band` + `display_duplicate`/Duplikatflag, FitHistory | `import` (`rebuildHistoricalProjection`: alle Zeilen ohne FIT-Provenienz) | wie C |
| Sportanalyse | `DatabaseSportRecognitionSignalsReadPort` (JSON service 6/7 + BAND/LIVE) | `DatabaseSportRecognitionSignalsReadPort` (BAND aus FIT) | `HistoricalObservationSportSignalsReadPort` (kanonischer Query-Port, explizite Geräteauswahl) + `SportSignalAnalyzer` | wie C |
| Dashboard | `CirqaDashboardReader` → `DatabaseDashboardSummaryReadPort` liest `events`-JSON/Service-IDs; `DashboardOverview`/View | FIT-Einfluss im Dashboard begrenzt auf bestehende Live/Dashboard-Pfade | `UnifiedMeasurements.points(IMPORT)` + Testadapter/isolierte UI-Tests belegt; **historischer Welle-11-Stand: damals nicht im produktiven `CirqaDashboardReader` angebunden und ohne produktive UI-Auswahl** (Welle 15B/15B.1: UI-Auswahl/Read-Pfade umgesetzt, siehe unten) | wie C; generischer Pfad produktiv erreichbar, reale CIRQA-Persistenz 0 (Q6 unten) |
| Historie/UI | `CirqaHistoryReader` → `DatabaseHistoryReadPort` | `DatabaseFitHistoryReadPort`/`FitHistoryReader` + `UnifiedMeasurements.historyChartSeries` | `UnifiedMeasurements.historyChartSeries` (origin-unabhängig) zeigt `IMPORT`-HR in `chartSeries`; `DatabaseSleepStageReadPort` liest nur `BAND`; **historischer Welle-11-Stand: Schlaf-UI zeigte generische Daten als „vom Band (FIT)“; in Welle 15B korrigiert (P2-2), siehe unten** | wie C |
| Backup/Restore | `DatabaseBackup` sichert `events`-JSONL + Prefs | sichert `canonical_observations.jsonl` + FIT-Provenienz/Generationen/Metadaten | sichert v21 `canonical_readings.jsonl` + `canonical_generic_observation_provenance.jsonl` inkl. nullable Protokoll/Validierung; v20-Altbackups → UNATTRIBUTED; FK-/FIT-Sample-ID-Überlappung geprüft; historischer Welle-11-Stand: keine produktive Store-Erreichbarkeit (Welle 15B: erreichbar, reale CIRQA-Persistenz 0) | wie C |

## Gemeinsame Pfade / Duplikate / Kopplungen
- **Gemeinsam:** kanonische `observations`-Tabelle, `HistoricalObservationRepository`/`HistoricalObservationQueryPort`,
  `UnifiedMeasurements`-Refresh und `historyChartSeries`, `DatabaseBackup`-Kanonical-JSONL, generische Analysekerne in
  `wearable-core`.
- **Doppelt/parallel:** (1) `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort` + `DatabaseDailyValueReadPort`
  lesen Service-JSON direkt, während `UnifiedMeasurements` die Projektion hält; (2) `DatabaseSportRecognitionSignalsReadPort`
  liest JSON/BAND/LIVE, während `HistoricalObservationSportSignalsReadPort` kanonisch liest; (3)
  `DatabaseSleepStageReadPort`/`DatabaseTrendCardReadPort` wählen Origins quellenspezifisch, `historyChartSeries`
  dagegen alle Origins.
- **Herstellerspezifische Mappings:** `CirqaDashboardReader` Service-IDs/`DashboardMeasurement`, `CirqaDatabase`
  FIT-Decoder/Generationen, `FitHistoryReader` FIT-Marker, CIRQA-Protokoll `GarminRealtime`.
- **Implizite Service-IDs/JSON-Abhängigkeit:** `events.payload_json` in `DatabaseDashboardSummaryReadPort`,
  `DatabaseDailyValueReadPort`, `CirqaDashboardReader`, `DatabaseSportRecognitionSignalsReadPort`;
  `DatabaseTrendCardReadPort` nutzt `DashboardMeasurement.RESTING_PULSE/STEPS` für JSON und daneben `observations`
  für Minuten/`UnifiedMeasurements` für Stress.
- **FIT-spezifische Annahmen:** Provenienz/Qualität/Zeitbasis werden nur für FIT-Zeilen befüllt; alle unprovenzten
  `observations` (auch fremde Hersteller) landen als `import`/`UNATTRIBUTED`; FIT-Historie erwartet Manifest/Generationen.
- **Konsequenz (historischer Welle-11-Stand):** Kanonische Schreib-/Leseadapter sind gemeinsam nutzbar; die sichtbaren
  Dashboard-/Sleep-/Trend-Pfade waren damals noch CIRQA-spezifisch, weil eine Öffnung ihrer Origin-Politik bestehende
  Anzeige-/Analyseergebnisse verändern kann. Die S4-Entscheidung wurde in Welle 15B umgesetzt (siehe unten).

## Umgesetzte risikoarme Konsolidierungsslices (Welle 11)
- explizite Sport-Geräteauswahl + Paging-Guards + Einheiten-/Qualitätsvertrag (`MULTIDEVICE_UNIT_PAGING_CONTRACTS.md`);
- kanonischer Store-Konflikt-/Transactional-Befund + Statement-Lifetime-Fix (`CANONICAL_OBSERVATION_STORE_REVIEW.md`);
- produktive Android-Tests für History-/Sport-/Sleep-Domain-/Trend-/Dashboard-Model-Pfade mit virtuellen Geräten
  (`UNIVERSAL_UI_PATH_REVIEW.md`); keine virtuelle Sonder-UI.

## Welle 15A Korrektur (L3-Befunde 8027819033; historischer Zwischenstand, durch 15B/15B.1 abgelöst)
- Die frühere Aussage „produktive Dashboard-/History-/Trend-Pfade zeigen Herkunft/Qualität“ ist für generische Daten
  **nicht belegt**: `MeasurementDeviceSelectionStore.select/clear` und `DatabaseCanonicalObservationStore` werden nur
  in `androidTest` genutzt; `DatabaseSleepStageReadPort` verliert Herkunft/Qualität und `DashboardOverviewView` zeigt
  weiterhin `sleep_band_title` „Schlafstufen vom Band (FIT)“. Welle 15B bzw. Owner-DECISION_REQUEST.
- Behobene L3-Befunde in 15A: FIT-only `readTyped`-Filter (#1343), echte COMMIT-Fehlerklassifikation/`PersistenceUncertain`
  (#1343), Unknown-Protocol/`NULL`-Modellierung + FIT-Sample-ID-Schutz + strikte Schema-Validierung (#1344),
  Recovery-Gate/Session-Sicherheitsmarker (#1345), WriteGate-Mixed-Load-Messung (#1346). Keine Hardware-/Release-Aktion.

## Welle 15B.1 Q6-Audit: fünf getrennt zu bewertende Stufen (Evidenzstand Welle 16A)

Die folgenden fünf Stufen werden ausdrücklich getrennt; „produktiv erreichbar“ ist nicht gleich „reale Geräte
erzeugen kanonische Beobachtungen“ oder „reale Daten werden kanonisch persistiert“:

| Stufe | Befund | Evidenz/Wirkung |
|---|---|---|
| A Architektur vorhanden | **JA** | `WearableAdapter`/`WearableSession`/`WearableEvent`, `HistoricalObservationQueryPort`, `MeasurementAnalysisContract`, Android-freie Module `wearable-core`/`wearable-cirqa`/`datenaggregation`/`sportanalysis`; Boundary-/Contract-Tests |
| B Produktiver Einstieg vorhanden | **JA** | `WearableAdapters.openCanonicalSession` ist in `CirqaContinuousRecordingService` (Live) und `MainActivity` (History) aufgerufen; `CanonicalWearableSession`/`WearableCanonicalRecorder`/`DatabaseCanonicalObservationStore` sind erreichbar, Observer optional `null`; R1-Event-/FIT-Pfade bleiben unverändert |
| C Virtuelle Adapter nutzen produktive Komponenten | **JA, nur Test-Fixtures** | `VirtualWearableAdapter`/`VirtualWearableSession` (in `wearable-core/src/testFixtures`) durchlaufen `CanonicalObservationLiveWritePort`/`CanonicalObservationHistoryWritePort` → `DatabaseCanonicalObservationStore`; Tests `WearableCanonicalIntegrationInstrumentedTest`, `VirtualTrackerEndToEndInstrumentedTest`, `VirtualTrackerUiPathInstrumentedTest`, `WearableProductiveEndToEndInstrumentedTest`; Fixtures bleiben aus dem Produktionsartefakt |
| D Reale Geräte erzeugen kanonische Beobachtungen | **NEIN (CIRQA)** | Der produktive CIRQA-Adapter liefert Live `metricId="cirqa.service.*"` mit `Pair`/unvollständiger Messzeit und History nur Progress/Status/SessionEnded; `WearableCanonicalRecorder.canonicalDecision` überspringt diese als `UNKNOWN_METRIC`/`unsupported_value`. Keine erfundenen Herstelleradapter/keine CIRQA-Konvertierung |
| E Reale kanonische Persistenz | **NEIN / 0 Zeilen (CIRQA)** | Produktiv werden derzeit **keine** `observations` + `generic_observation_provenance`-Zeilen aus realen CIRQA-Ereignissen geschrieben; die tatsächliche kanonische Zeilenpersistenz ist nur mit virtuellen/Test-Controlled-Adaptern belegt. Produktive Persistenz bleibt der unveränderte R1-Event- (`events`-JSONL) und FIT-Pfad |

**Backup/Migration getrennt davon:** A2 migriert ausschließlich den exakten Welle-13C-Fingerprint; Backup v22 sichert
kanonische Zeilen/Provenienz unabhängig von ihrer Herkunft und liest v20/v21/v22. Das belegt keine produktive
CIRQA-konische Persistenz. Keine neuen Herstelleradapter, keine CIRQA-Migration.

## Welle 15B Aktualisierung (produktive kanonische Integration, UI-Auswahl, Schlaf-Herkunft, Q0-Grenze)

Die Tabellen oben beschreiben den historischen Stand bis Welle 15A. Für Welle 15B gilt ergänzend:

| Stufe | A/B CIRQA Live/FIT | C Virtuell Live | D Virtuell History |
|---|---|---|---|
| Einstieg | unverändert: `CirqaContinuousRecordingService` → `CirqaRecorderLink` → `CirqaWearableSession`; `MainActivity` History über `WearableAdapters.openCanonicalSession` | `WearableAdapters.openCanonicalSession` (produktiv in `CirqaContinuousRecordingService`/Session-Wrapper) → `CanonicalWearableSession.startCollection` → `WearableCanonicalRecorder.liveListener` | `CanonicalWearableSession.syncHistory` → `WearableCanonicalRecorder.HistorySession`; Commit nur bei Adapter-`Completed(HISTORICAL_SYNC)` |
| Schreiben | R1-Event-JSONL-Pfad unverändert; `cirqa.service.*` wird von der kanonischen Schicht als `UNKNOWN_METRIC` übersprungen, nie in `observations` geschrieben | Live-`WearableEvent.Measurement` → `toCanonicalObservationRecord` → `MeasurementAnalysisContract` → `CanonicalObservationLiveWritePort.appendOne` (Einzel-Autocommit) → `DatabaseCanonicalObservationStore` auf `observations` + `generic_observation_provenance` | History-Sammlung → bei Completion `CanonicalObservationHistoryWritePort.appendAtomic` (eine SQLite-Transaktion, WriteGate); Cancel/Fehler/SessionEnde verwerfen Pending-Batch ohne Teilschreiben; typisierte Outcomes inkl. `PersistenceUncertain` |
| Geräte/Capabilities | CIRQA bleibt Default; Profil unverändert | `CanonicalWearableSession` prüft `LIVE_METRICS` (und `ACTIVITY_DETECTION` für Watch) vor Delegation, `DEVICE_METADATA` vor Metadata-Refresh; fehlende Capability → typisiertes `Failed(UNAVAILABLE)` ohne Delegation | `HISTORICAL_SYNC`-Prüfung; Beta ohne Sleep/Metadata/Activity bleibt leer/abgewiesen, keine erfundenen Daten |
| Geräteauswahl | Default `CanonicalDeviceSelection.CirqaDefault` unverändert | `PersonalSettings`-Dialog → `MeasurementDeviceDirectory` (gespeicherte kanonische Geräte + Discovery + aktuelle Auswahl) → `MeasurementDeviceSelectionStore.select/clear`; non-portable Präferenz, gezielte Cache-Invalidierung | Persistenz nach Neustart, sofortiger Refresh; keine automatische Vermischung mit CIRQA |
| Lesen/Projektion | Dashboard/History/Sleep/Trend-Default (CIRQA JSON/BAND/FIT) und Golden-Tests unverändert | Bei Auswahl lesen `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort`, `CirqaHistoryReader`/`DatabaseHistoryReadPort`, `DatabaseTrendCardReadPort`, `DatabaseSleepStageReadPort` ausschließlich das gewählte Gerät über `CanonicalDeviceObservationReader`; Herkunft/Qualität sichtbar | `DatabaseSleepStageReadPort` trägt `ProjectionOrigin`/`qualityCode`/`originDetail` in `SleepStages.Event`; `DashboardOverviewView` nutzt Band-Titel/-Assessment nur bei FIT, zeigt sonst ehrliche Herkunft/Qualität und fehlende Sleep-Capability; Strings DE/EN/ES/FR |
| Analyse | CIRQA-Sportport unverändert | `HistoricalObservationSportSignalsReadPort` mit expliziter Geräteauswahl/`readByDevice`, Contract-/Paging-Guards | Q5-E2E prüft Alpha/Beta-Signale (HR/Steps vs. Speed), fehlende Metriken leer |
| Backup/Restore | v20→UNATTRIBUTED, v21 inkl. Provenienz; FIT/R1 unverändert | v21 `canonical_readings.jsonl` + `canonical_generic_observation_provenance.jsonl` inkl. nullable Protokoll; Q5-E2E prüft Alpha/Beta-Daten, Provenienz und portable Konfiguration in frischer isolierter Instanz | Auswahlpräferenz ist non-portable und wird nicht mitgesichert; nach Restore explizite Auswahl nötig |
| Kompatibilitätsgrenze | Q0: Welle-13C-Tabelle (`protocol NOT NULL`) führt bei Helper-Open fail-closed zum Abbruch; keine Datenlöschung; Recorder/Dashboard/Backup/Restore betroffen | Q0-Tests mit echter Welle-13C-APK-DDL (leer/befüllt), paralleles Helper-Open/WriteGate; v21-`protocol=null` wird vom alten Parser zu Literal `"null"` koerziert | Entscheidungsvorlage `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md`: enge transaktionale Migration (A1) + Backup-Version 22 in Welle 15B.1 umgesetzt (historischer Welle-15B-Stand: damals noch Freigabe offen) |

**Nicht geändert:** medizinische/Schlaf-Algorithmen, R1-Recorder-Queue/WriteGate-/Retry-/Timeout-Parameter,
Recovery-Gate-/Lease-Regeln, FIT-Decoder/Golden, CIRQA-Default-Anzeigen (ohne explizite Auswahl). Die virtuelle
Testinfrastruktur bleibt in `wearable-core/src/testFixtures` und gelangt nicht ins Produktionsartefakt.

## Welle 15B.1 Nachtrag zu den Tabellen
- Die kanonische Generic-Persistenz in Spalten C/D bleibt Test-/Virtuelladapter-basiert; produktive CIRQA live/FIT
  nutzt weiterhin `events`/FIT-Tabellen. `CirqaWearableSession` liefert keine akzeptierten kanonischen Messwerte
  (`cirqa.service.*`/Pair), History keine `Measurement`-Events.
- A2-Migration (nur exakter Welle-13C-Fingerprint, atomar, Paritäts-/FK-Prüfung, Originalerhalt, Diagnosezähler) und
  Backup v22 (v20/v21/v22 lesbar, JSON-null vs Literal `"null"`, alte Builds lehnen v22 vor Datenmutation ab) ändern
  nichts an den bestehenden CIRQA-R1-/FIT-Pfaden.
- Geräteauswahl-UI (`PersonalSettings`) ist produktiv und lädt DB/Discovery asynchron; sie trennt gespeichert/
  registriert/gefunden, Verfügbarkeit und Capability-Wissensstand und zeigt Quellfehler/stale Auswahl statt falscher
  Abwesenheit. Die Auswahl ist non-portable; portable Konfiguration/Modelle bleiben im Backup.

## Welle 16B Nachweis (25.12.2026, Synthetik/Emulator; keine Produktivumschaltung)
- **Fünf Stufen bleiben unverändert:** A Architektur ja; B produktiver Einstieg ja; C virtuelle Adapter ja/nur
  Test-Fixtures; D reale Geräte erzeugen kanonische Beobachtungen nein (CIRQA); E reale kanonische Persistenz nein/0
  Zeilen (CIRQA). Neue reine Mapping-/Zeit-/Sample-ID-Konzepte (`CirqaCanonicalMapping`, `CirqaObservationTimeEvidence`,
  `CirqaSampleIdentityPrototypes`) sind **nicht** an den produktiven CIRQA-Schreibpfad angeschlossen; endgültige
  Zeitbasis-/ID-/Mapping-Entscheidungen bleiben beim Owner.
- **Shadow-Parität (synthetisch, getrennte A/B-DBs):** A=R1-Event-Projektion, B=kanonische Mapping-Projektion;
  Test `Wave16bShadowParityInstrumentedTest` (Details `WAVE16B_SHADOW_PARITY.md`). Belegte Differenzen sind konkret
  dokumentiert: Dashboard-Ruhepuls-Latestverlust im R1-JSON, `calories_active_live` vs. `active_calories`, Trend-Live-
  Stress/Intensitätsminuten nur kanonisch, Export-Metriknamen/SpO₂-Unit-Alias; kompatible Dashboard-/History-/Daily-/
  Sport-Werte sowie fehlende Schlafdaten (keine Erfindung) stimmen überein. Keine Doppelschreibung.
- **Q1 Lifecycle-Helper:** `DatabaseCanonicalObservationStore` besitzt einen lazy, per Store-Owner getrennten
  SQLite-Helper (OPEN/CLOSING/CLOSED/FAILED, Close genau einmal, Close wartet auf Write, keine Writes nach Close,
  Commit-Fehler-Retire); Atomarität/Outcomes/Lockordnung bleiben erhalten. Messwerte/Benchmarkdetails in
  `WAVE16B_CANONICAL_HELPER_LIFECYCLE.md` und Abschlussbericht.
- **Welle 17 nur Plan:** `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` (Inventar, Exklusiv-Writer, Rollback, Historie,
  Backup/Retention/Export, Gates, Owner-Freigaben); keine Implementierung.

## Welle 16D Nachweis (25.12.2026, unabhängige 16C-Nachprüfung adressiert; keine Produktivumschaltung)
- **Historische Abschnitte:** Die Welle-11/15A/15B-Tabellen bleiben historisch gekennzeichnet; aktuelle
  Evidenz/Abgrenzung steht in den Welle-16A/16B/16D-Abschnitten und `AP_ACCEPTANCE_MATRIX.md`. Die dortigen früheren
  Aussagen „nur Test-/Auditadapter" bzw. „keine produktive Auswahl" sind keine aktuelle Aussage.
- **Fünf Stufen A–E:** unverändert A Verträge ja; B produktiver Einstieg ja; C virtuelle Adapter ja/nur
  Test-Fixtures; D reale CIRQA-Messwerte kanonisch erzeugt nein; E reale kanonische Persistenz nein/0 Zeilen.
  Der produktive CIRQA-Adapter erzeugt weiterhin keine akzeptierten kanonischen Measurement-Events; R1-`events`/
  FIT bleiben produktiv.
- **Q1 Lifecycle:** `WearableCanonicalRecorder`/`CanonicalWearableSession` besitzen getrennte Session-Tokens,
  atomare Callback-Admission, In-Flight-Write-Abschluss und Port-Ownership (default vs. extern; explizit vs.
  automatisch). Kein Produktionsschreibpfad konvertiert CIRQA; nur Test-/Virtuelladapter nutzen die gehärtete
  Komponente.
- **Q4/Q5 Verträge:** `CirqaCanonicalMapping` nutzt explizit `RAW_VALIDATION` und repetierten Tages-Ruhepuls;
  `ActiveCaloriesSourceContract` trennt `calories_active_live`/`active_calories`; typisierte Zeitbasis-Evidenz und
  Session-Sequenz-Prototyp sind nicht angeschlossen; tatsächliche Export-Parität über
  `DatabaseUnifiedExportReadPort` dokumentiert in `WAVE16D_MAPPING_READER_CONTRACTS.md`.
- **Q6/Q7:** Writer-Zustandsmaschine/Crash-Matrix und vollständige Consumer-Matrix inkl. `TileWeekTimeReadPort`,
  `TileActiveCaloriesReadPort`, `TileInsights` in `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md`; keine Welle-17-
  Implementierung.
