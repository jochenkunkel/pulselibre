# Datenflussvergleich A–D (Welle 11, 23.12.2026)

Ziel: gemeinsame Verarbeitung von CIRQA live/FIT und virtuellem Alpha/Beta-Tracker verfolgen; nur risikoarme,
tatsächlich belegte Konsolidierungen umsetzen. Keine zweite Datenbank/Architektur, keine Umschaltung bestehender
CIRQA-Consumer ohne Paritätsnachweis.

| Stufe | A CIRQA Live | B CIRQA FIT History | C Virtuell Live | D Virtuell History |
|---|---|---|---|---|
| Erzeugung | BLE-Probe/Service → `CirqaContinuousRecordingService` → `BoundedLiveWriteQueue` | FIT-Datei → Decoder → `FitObservationCommitter` | `VirtualWearableAdapter`/`Session.emitLive` → `WearableEvent.Measurement` | `VirtualWearableSession.syncHistory`/`advanceHistory` → `WearableEvent.Measurement` |
| Schreiben | `CirqaLocalLog` → `CirqaDatabaseEventLineStore` (R1) → `CirqaDatabase.insertLine` → `events` (JSON-Payload) | eine bestehende Commit-Transaktion → `observations` + `fit_observation_provenance` + FIT-Generationen/Quellen | `toCanonicalObservationRecord` (lehnt Missing/NaN/Pair ab) → `DatabaseCanonicalObservationStore` (nur Testpfad, INSERT OR IGNORE + Batch-Tx) → bestehende `observations` | derselbe Store/dieselbe `observations`-Tabelle |
| Herkunft im Row | kein Provenienzfeld; `events`-JSON + Service-ID | FIT-Provenienz (`source_sha256`, Ordinal, Qualität, Decoder, Zeitbasis) | `deviceId`/`metric`/`unit`/`sampleId`/`receivedAt`, Provenienz null | wie C, Live-vs-History-Ursprung geht verloren |
| Repository/Query | Live-Rohdaten in `events`; `UnifiedMeasurements` baut Origin `live` | `HistoricalObservationRepository` (FIT/UNATTRIBUTED) + `UnifiedMeasurements` Origin `band` | `HistoricalObservationRepository` liest kanonische Zeilen (`UNATTRIBUTED`) + `UnifiedMeasurements` projiziert nach `import` | wie C |
| Projektion | `UnifiedMeasurements` `live`, Dashboard-Histogramme etc. | `band` + `display_duplicate`/Duplikatflag, FitHistory | `import` (`rebuildHistoricalProjection`: alle Zeilen ohne FIT-Provenienz) | wie C |
| Sportanalyse | `DatabaseSportRecognitionSignalsReadPort` (JSON service 6/7 + BAND/LIVE) | `DatabaseSportRecognitionSignalsReadPort` (BAND aus FIT) | `HistoricalObservationSportSignalsReadPort` (kanonischer Query-Port, explizite Geräteauswahl) + `SportSignalAnalyzer` | wie C |
| Dashboard | `CirqaDashboardReader` → `DatabaseDashboardSummaryReadPort` liest `events`-JSON/Service-IDs; `DashboardOverview`/View | FIT-Einfluss im Dashboard begrenzt auf bestehende Live/Dashboard-Pfade | `UnifiedMeasurements.points(IMPORT)` + `DashboardOverview`/View im Test belegt; **nicht** im produktiven `CirqaDashboardReader` angebunden | wie C |
| Historie/UI | `CirqaHistoryReader` → `DatabaseHistoryReadPort` | `DatabaseFitHistoryReadPort`/`FitHistoryReader` + `UnifiedMeasurements.historyChartSeries` | `UnifiedMeasurements.historyChartSeries` (origin-unabhängig) zeigt `IMPORT`-HR in `chartSeries`; `DatabaseSleepStageReadPort` liest nur `BAND` | wie C |
| Backup/Restore | `DatabaseBackup` sichert `events`-JSONL + Prefs | sichert `canonical_observations.jsonl` + FIT-Provenienz/Generationen/Metadaten | sichert `canonical_observations.jsonl` (alle Felder der `observations`-Zeile) + Prefs; Vendor-Metadaten/Provenienz nicht vorhanden | wie C |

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
