# Datenflussvergleich A–D (Welle 11, 23.12.2026)

Ziel: gemeinsame Verarbeitung von CIRQA live/FIT und virtuellem Alpha/Beta-Tracker verfolgen; nur risikoarme,
tatsächlich belegte Konsolidierungen umsetzen. Keine zweite Datenbank/Architektur, keine Umschaltung bestehender
CIRQA-Consumer ohne Paritätsnachweis.

| Stufe | A CIRQA Live | B CIRQA FIT History | C Virtuell Live | D Virtuell History |
|---|---|---|---|---|
| Erzeugung | BLE-Probe/Service → `CirqaContinuousRecordingService` → `BoundedLiveWriteQueue` | FIT-Datei → Decoder → `FitObservationCommitter` | `VirtualWearableAdapter`/`Session.emitLive` → `WearableEvent.Measurement` | `VirtualWearableSession.syncHistory`/`advanceHistory` → `WearableEvent.Measurement` |
| Schreiben | `CirqaLocalLog` → `CirqaDatabaseEventLineStore` (R1) → `CirqaDatabase.insertLine` → `events` (JSON-Payload), fairer WriteGate | eine bestehende Commit-Transaktion → `observations` + `fit_observation_provenance` + FIT-Generationen/Quellen | `toCanonicalObservationRecord` (lehnt Missing/NaN/Pair ab; unbekanntes Protokoll → nullable, keine Exception) → `DatabaseCanonicalObservationStore` (getrennte Live-/History-Verträge, typisierte Outcomes, atomarer History-Rollback; **nur Test-/Auditadapter, nicht produktiv verdrahtet**) → `observations` + additive `generic_observation_provenance` | derselbe Testadapter/dieselbe `observations`-Tabelle; kein produktiver Aufrufer |
| Herkunft im Row | kein Provenienzfeld; `events`-JSON + Service-ID | FIT-Provenienz (`source_sha256`, Ordinal, Qualität, Decoder, Zeitbasis) | `deviceId`/`metric`/`unit`/`sampleId`/`receivedAt`, optionale Provenienz (`vendor`, `protocol` nullable = unbekannt, `decoderVersion`, `sourceKind`, Qualität, Zeitbasis); keine erfundenen Metadaten | wie C, additive Provenienz; Live-vs-History nur über vorhandenes `sourceKind`-Feld, keine künstliche Quelle |
| Repository/Query | Live-Rohdaten in `events`; `UnifiedMeasurements` baut Origin `live` | `HistoricalObservationRepository`/`DatabaseFitHistoryReadPort.readTyped` (FIT-only Quellenfilter; FIT/UNATTRIBUTED) + `UnifiedMeasurements` Origin `band` | `HistoricalObservationRepository` liest `GENERIC` über `generic_source_kind` (unbekanntes Protokoll bleibt `null`) bzw. `UNATTRIBUTED`, `UnifiedMeasurements` projiziert nach `import` | wie C |
| Projektion | `UnifiedMeasurements` `live`, Dashboard-Histogramme etc. | `band` + `display_duplicate`/Duplikatflag, FitHistory | `import` (`rebuildHistoricalProjection`: alle Zeilen ohne FIT-Provenienz) | wie C |
| Sportanalyse | `DatabaseSportRecognitionSignalsReadPort` (JSON service 6/7 + BAND/LIVE) | `DatabaseSportRecognitionSignalsReadPort` (BAND aus FIT) | `HistoricalObservationSportSignalsReadPort` (kanonischer Query-Port, explizite Geräteauswahl) + `SportSignalAnalyzer` | wie C |
| Dashboard | `CirqaDashboardReader` → `DatabaseDashboardSummaryReadPort` liest `events`-JSON/Service-IDs; `DashboardOverview`/View | FIT-Einfluss im Dashboard begrenzt auf bestehende Live/Dashboard-Pfade | `UnifiedMeasurements.points(IMPORT)` + Testadapter/isolierte UI-Tests belegt; **nicht** im produktiven `CirqaDashboardReader` angebunden und keine produktive Geräteauswahl-UI | wie C; generischer Pfad nicht produktiv erreichbar |
| Historie/UI | `CirqaHistoryReader` → `DatabaseHistoryReadPort` | `DatabaseFitHistoryReadPort`/`FitHistoryReader` + `UnifiedMeasurements.historyChartSeries` | `UnifiedMeasurements.historyChartSeries` (origin-unabhängig) zeigt `IMPORT`-HR in `chartSeries`; `DatabaseSleepStageReadPort` liest nur `BAND`; **Schlaf-UI zeigt generische Daten weiterhin als „vom Band (FIT)“** (offene Korrektur Welle 15B, L3 P2-2) | wie C |
| Backup/Restore | `DatabaseBackup` sichert `events`-JSONL + Prefs | sichert `canonical_observations.jsonl` + FIT-Provenienz/Generationen/Metadaten | sichert v21 `canonical_readings.jsonl` + `canonical_generic_observation_provenance.jsonl` inkl. nullable Protokoll/Validierung; v20-Altbackups → UNATTRIBUTED; FK-/FIT-Sample-ID-Überlappung geprüft; keine produktive Store-Erreichbarkeit | wie C |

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
- **Konsequenz:** Kanonische Schreib-/Leseadapter sind gemeinsam nutzbar; die sichtbaren Dashboard-/Sleep-/Trend-Pfade
  sind noch CIRQA-spezifisch, weil eine Öffnung ihrer Origin-Politik bestehende Anzeige-/Analyseergebnisse verändern
  kann. Das ist eine Owner-Entscheidung (siehe `AP_ACCEPTANCE_MATRIX.md`, Slice D2) und keine verdeckte Implementierung.

## Umgesetzte risikoarme Konsolidierungsslices (Welle 11)
- explizite Sport-Geräteauswahl + Paging-Guards + Einheiten-/Qualitätsvertrag (`MULTIDEVICE_UNIT_PAGING_CONTRACTS.md`);
- kanonischer Store-Konflikt-/Transactional-Befund + Statement-Lifetime-Fix (`CANONICAL_OBSERVATION_STORE_REVIEW.md`);
- produktive Android-Tests für History-/Sport-/Sleep-Domain-/Trend-/Dashboard-Model-Pfade mit virtuellen Geräten
  (`UNIVERSAL_UI_PATH_REVIEW.md`); keine virtuelle Sonder-UI.

## Welle 15A Korrektur (L3-Befunde 8027819033)
- Die frühere Aussage „produktive Dashboard-/History-/Trend-Pfade zeigen Herkunft/Qualität“ ist für generische Daten
  **nicht belegt**: `MeasurementDeviceSelectionStore.select/clear` und `DatabaseCanonicalObservationStore` werden nur
  in `androidTest` genutzt; `DatabaseSleepStageReadPort` verliert Herkunft/Qualität und `DashboardOverviewView` zeigt
  weiterhin `sleep_band_title` „Schlafstufen vom Band (FIT)“. Welle 15B bzw. Owner-DECISION_REQUEST.
- Behobene L3-Befunde in 15A: FIT-only `readTyped`-Filter (#1343), echte COMMIT-Fehlerklassifikation/`PersistenceUncertain`
  (#1343), Unknown-Protocol/`NULL`-Modellierung + FIT-Sample-ID-Schutz + strikte Schema-Validierung (#1344),
  Recovery-Gate/Session-Sicherheitsmarker (#1345), WriteGate-Mixed-Load-Messung (#1346). Keine Hardware-/Release-Aktion.

## Welle 15B.1 Q6-Audit: produktiv erreichbare Schicht vs. tatsächlich persistierte Ereignisse
Die Welle-15B-Tabelle beschreibt die **verdrahteten Komponenten**, nicht eine tatsächliche kanonische Persistenz
produktiver CIRQA-Ereignisse. Unabhängige Prüfung auf `5e986cb3` + Welle 15B.1:

| Ebene | Befund | Evidenz/Wirkung |
|---|---|---|
| Produktiv erreichbare Schicht | `CirqaContinuousRecordingService.sample()` und `MainActivity` History öffnen `WearableAdapters.openCanonicalSession` (ohne Observer); `CanonicalWearableSession`/`WearableCanonicalRecorder` sind aktiv, Diagnostics und History-Limit greifen | Code-Pfad + Instrumentierungstests mit virtuellen/Testadaptern |
| CIRQA Live (produktiv) | `CirqaWearableSession`/`toWearableObservation` liefert `metricId="cirqa.service.*"` mit `Pair` (HR/Steps/Calories/Intensity) oder Integer; `WearableCanonicalRecorder` überspringt alle als `UNKNOWN_METRIC`/`unsupported_value` **vor** jedem Store-Aufruf. Persistenz bleibt ausschließlich `CirqaLocalLog`→`CirqaDatabaseEventLineStore` (R1-Event-JSONL) | Keine `observations`/`generic_observation_provenance`-Zeilen aus CIRQA Live; R1 unverändert |
| CIRQA History/FIT (produktiv) | `CirqaWearableSession.syncHistory` startet nur den historischen Download und emittiert Progress/Status/SessionEnded, keine `Measurement`-Events; FIT-Dateien werden über den bestehenden FIT-Decoder in `observations` + FIT-Provenienz/Generationen geschrieben | Keine kanonischen Generic-Provenienz-Zeilen aus CIRQA History; FIT-Golden unverändert |
| Virtuelle/Testadapter | `VirtualWearableAdapter`/`VirtualWearableSession` und Controlled-Test-Sessions liefern `heart_rate`/`steps`/`sleep_level` etc. und sind die einzige Quelle tatsächlich kanonisch persistierter `observations`+`generic_observation_provenance`-Zeilen | `WearableCanonicalIntegrationInstrumentedTest`, `WearableProductiveEndToEndInstrumentedTest`, `GenericDeviceUiIntegrationInstrumentedTest`; Fixtures bleiben `testFixtures` |
| Backup v22 / Migration | A2 migriert bekannte Welle-13C-Provenienztabellen; Backup v22 sichert kanonische Zeilen/Provenienz unabhängig von ihrer Herkunft; echte Altarchive v20/v21 werden lesbar/restauriert | Keine neue Herstellerquelle; bestehende Persistenzpfade bleiben getrennt |

**Konsequenz:** Die Aussagen „produktiver kanonischer Schreibpfad“ sind als **verdrahtete, erreichbare Schicht** zu lesen;
eine produktive kanonische Persistenz aus realen CIRQA-/Hardware-Ereignissen ist nicht belegt und derzeit nicht
implementiert. Es wurden keine Herstelleradapter erfunden und keine CIRQA-Konvertierung ohne Owner-Freigabe ergänzt.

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
| Kompatibilitätsgrenze | Q0: Welle-13C-Tabelle (`protocol NOT NULL`) führt bei Helper-Open fail-closed zum Abbruch; keine Datenlöschung; Recorder/Dashboard/Backup/Restore betroffen | Q0-Tests mit echter Welle-13C-APK-DDL (leer/befüllt), paralleles Helper-Open/WriteGate; v21-`protocol=null` wird vom alten Parser zu Literal `"null"` koerziert | Entscheidungsvorlage `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md`: enge transaktionale Migration (Empfehlung A1) + Backup-Version 22 (Empfehlung); keine Umsetzung ohne Owner-Freigabe |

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
