# Architektur-Inventar (Stand Welle 8, AP07 / AP11 / AP06)

Evidenzbasierte Übersicht ohne geschätzte Fertigstellungsprozente. Details und Testnachweise stehen in Research #31
sowie in den jeweiligen Modul- und Golden-Tests.

## Vollständig Android-freie fachliche Berechnungen

- **Schlafanalyse:** `SleepStages` in `wearable-core` (Segmente, Dauern, Nächte, Kalenderzuordnung, typisierte
  `ProjectionPoint`-Auswertung); Android-View/Cache getrennt in `app`.
- **Ruhepuls-Tageswert:** `RestingPulseDaily` in `wearable-core` (Quellenpriorität, Tageswertwahl, Live-Tage);
  Speicherschlüssel in `app/RestingPulseSources` aus `MetricCatalog`.
- **Sportanalyse:** `sportanalysis` (Android-freies JVM-Modul) mit Java-Kern `SportRecognition`,
  `SportFeatureExtractor`, `BandStepPatterns`, `PhoneGpsContext`, `SportIntelligence` und Kotlin
  `SportSignalAnalyzer`; `SportRecognizer` in `app` bleibt Android-Persistenz-/Adapterhülle. Welle 9:
  Pre-Start-Step-Snapshots werden vor der Samplebildung ausgeschlossen (negative relative Sekunden bleiben im
  puren `BandStepPatterns`-Vertrag ungültig), Fensteranalyse über einmaliges Bucketing statt Filter je 30 s
  (golden-parität inkl. 8 h/Reset/Lücken/GPS).
- **Tages-Trends/Korrelationen:** `TrendAnalysis`, `PairedCorrelation`, `FitnessOverview`,
  `RelationshipHypotheses` sind Android-frei nach `wearable-core` verschoben; `TrendCardDataLoader`/UI bleiben app.
- **Recorder-Helper (R1):** `CirqaDatabaseEventLineStore` ist service-eigener Closeable-Helper für den
  Recorder-Lifecycle (lazy Open, Reuse, Close nach Drain vor Lease-Release; keine Batch-Transaktion).
- **Messgrößenregeln:** `MetricCatalog` + `AggregationMetricPolicy` in `datenaggregation` mit expliziten
  `Use`-/`MetricSource`-Kontexten; Golden-Tests für History/Science/Dashboard/FIT-History.
- **Beobachtungsverträge:** `HistoricalObservation` mit Provenienz-/Qualitäts-/Metadatenverfügbarkeit,
  `ProjectionPoint`, `SleepStageReadPort`, `SportRecognitionSignals` in `wearable-core`; Query-/Paging- und
  Projektions-Merge-Funktionen (`historicalObservationPage`, `mergeProjectionBuckets`) rein in `wearable-core`.
- **Test-Fixtures:** `SyntheticWearableData` samt Providern in `wearable-core/src/testFixtures` (nicht im
  produktiven Core-Artefakt), mit deterministischer FIT-/LIVE-Herkunft.

## Formal ausgelagert, aber weiterhin quell-/gerätespezifisch geprägt

- `wearable-cirqa` enthält FIT-/Band-spezifische Verträge (`BandSeries`, `BandRecordKind`,
  `FitHistoryReadPort`-Snapshot), bewusst **nicht** in `wearable-core`: FIT-Profilmetriken, Einheiten,
  Plausibilitätsbereiche und globale FIT-Nachrichtennummern 55/20.
- `MetricCatalog` ist Android-frei, modelliert aber FIT-/LIVE-Quellschlüssel, Geräte-Skalen und
  Garmin-Profilgrößen (z. B. `current_day_resting_heart_rate`, `device_scale`).
- `HistoricalObservation` bildet FIT-Provenienz/Qualitätscodes ab; `HistoricalObservationSource` kennt nur
  `FIT` und `UNATTRIBUTED` (Live-Daten werden in `UnifiedMeasurements`/`events` separat geführt).
- `SyntheticWearableData` ist Test-Fixture, die FIT-/LIVE-/IMPORT-Herkunft und Geräte-IDs simulieren darf.

## Produktive Adapter / Entkopplung

- SQLite-/Context-Adapter in `app`: u. a. `DatabaseSportRecognitionSignalsReadPort`,
  `DatabaseSleepStageReadPort`, `DatabaseDayTimelineStripsReadPort`, `DatabaseFitHistoryReadPort`,
  `DatabaseDashboardSummaryReadPort`, `DatabaseHistoryReadPort`, `DatabaseDashboardPollingReadPort`,
  `DatabaseWearableStatusReadPort`, `DatabaseSqliteDiagnosticsReadPort`, `DatabaseDeviceBatteryReadPort`,
  `DatabaseBandProjectionReadPort`, `DatabaseCommunicationTraceReadPort`, `DatabaseHrvSummaryProjectionReadPort`,
  `DatabaseBandSleepAssessmentReadPort`, `DatabaseFitSourceShaReadPort`, `DatabaseFitStorageSizesReadPort`,
  `DatabaseTileActiveCaloriesReadPort`, `DatabaseUnknownFieldsInventoryReadPort`, `HistoricalObservationRepository`.
- `UnifiedMeasurements` bleibt Storage-/Projektionskern in `app`; Lesezugriffe werden über typisierte Ports
  konsumiert, Schreib-/Backup-/Restore-/Retention-Pfade bleiben bewusst im Storage-Adapter.
- `DatabaseBackup`, `DatabaseRestoreJournal`, `PendingRestoreRecovery`, `AggregationMaintenance`,
  `FitSelectiveRetention` u. a. bleiben transaktions-/integritätskritische C-Admin-Pfade (nicht künstlich
  abstrahiert). `CirqaLocalLog`/`CirqaContinuousRecordingService` bleiben D-Recorderpfad (nur mit Freigabe).
- Sport-Persistenz (`SportRecognizer` Context/Preferences/Modelldatei, `SportModelBackup`) bleibt in `app`;
  Modell-/Referenzverträge (`SportRecognition.Learner`, `Vector`, `save/load`, `match`) sind rein in
  `sportanalysis`.

## Datenverträge: vollständig vs. lückenhaft

- **Vollständig für ihren Zweck:** `ProjectionPoint` (Zeit/Wert/Einheit, absichtlich ohne Metadaten),
  `SleepStageReadPort`, `SportRecognitionSignalsReadPort`, FIT-History-Port/Snapshot,
  `HistoricalObservationQuery`/`LatestHistoricalObservationQuery`/Count-Query, `HistoricalObservation` +
  Provenienz + Qualität + `ObservationMetadataAvailability`.
- **Bewusst unvollständig / Verluststellen:** `ProjectionPoint` und alle `UnifiedMeasurements.points`-Konsumenten
  verlieren Qualität, Provenienz, Sample-ID, Geräte-ID und Empfangszeit; `FitHistoryReader` liefert pro Zeile
  nur `HistoryPoint` (Zeit/Wert) plus Snapshot-Metadaten (`kinds`, `duplicates`, `newest`), keine
  Zeilen-Qualität/-Provenienz; `SleepStages.of` nutzt `profile_code`/Wert und verwirft übrige Metadaten;
  `ScienceSeriesLoader` setzt Qualität metrikweit (`UNVERIFIED` z. B. SpO2/HRV), nicht als Provenienznachweis je
  Beobachtung; `SportRecognizer`/`SportSignalAnalyzer` konsumieren `ProjectionPoint` ohne Geräte-/Qualitätsbezug;
  `HistoricalObservationSource` unterscheidet kein LIVE von UNATTRIBUTED; `HistoricalObservationRepository`
  kann Live-Events nicht als kanonische Beobachtungen mit derselben Herkunftstypisierung liefern.
- **Backup-/Restore-Abdeckung:** Roh-Events, FIT-Quellen/Provenienz/Generationen, Geräte-Metadaten,
  Rollups, Positionen, Einstellungen und Sportmodell sind im versionierten Backup; abgeleitete Projektionen
  werden beim Restore neu aufgebaut. End-to-End-Parität über isolierte DBs prüft Beobachtungen, Schlaf,
  Ruhepuls, Sport-Features und gelernte Referenzen; Welle 9 erweitert um reale diskbasierte
  SharedPreferences-Konfigurationsparität (inkl. ausgeschlossener geräte-lokaler Marker), ältere On-Disk-
  Modellversion v3→v5, fehlende Modelle (Marker löscht Altmodell) und beschädigte Modelle (Backup verweigert).
  Nicht abgedeckt sind bewusst flüchtige UI-/Diagnose-/Runtime-Stores (siehe `AppSettingsBackup.NON_PORTABLE_STORES`)
  und beliebige zukünftige Metadatenfelder ohne Schemaänderung; PositionTrack-Restore setzt eine aktive lokale
  Session zurück (bestehende Semantik).

## AP-Kriterien (Evidenzstand)

- **AP07.01 (teilw.):** viele Consumer über Ports; Rest-Adapters im Storage-Kern/Admin bewusst dort.
- **AP07.02 (teilw.):** typisierte Punkte/Beobachtungen/Query-Verträge; vollständige Snapshot-/Paging-/Qualitäts-
  felder über alle Metriken noch offen.
- **AP07.03 (teilw.):** reine Verträge und Sport-/Schlaf-/Ruhepulsanalyse Android-frei; `UnifiedMeasurements`,
  `HistoricalObservationRepository`, Admin-/Recorderpfade bleiben app-/SQLite-Adapter.
- **AP07.04 (teilw.):** Invalidierungsmatrix erstellt; FIT/Backup/Reset/Schlafpfade getestet; offener Befund
  Retention/Rollup → `TrendCache` ohne direkte Invalidierung (keine unbelegte Änderung).
- **AP07.05 (teilw.):** zentrale `MetricCatalog`-Kontexte migriert; einige hartcodierte Schlüssel/SQL-Sonderregeln
  (z. B. Monitoring-Tagesregeln, Fit-Profile) bleiben quellspezifisch.
- **AP07.06 (teilw.):** viele Consumer migriert; `SportRecognizer`-Hülle/Sportmodell-Persistenz und Admin/Recorder
  bleiben app-seitig.
- **AP07.07 (teilw.):** Fake-/SQLite-Parität, Core-Golden-Tests und Backup-/Restore-Parität für isolierte Daten;
  vollständige Matrix über alle Metriken/Hardwareneutralität/Restore-Schema offen.
- **AP11.5 (teilw.):** Vertrags-/Analysekern getrennt; Storage-/Backup-/Repository-Kapselung und weitere AP11-Teile
  offen. **AP11.7:** deterministische hardwareunabhängige Fixtures bereitgestellt; breite Abdeckung offen.
- **AP06.01/02/04/05/06:** synthetisch/isoliert belegt (siehe #1199); **AP06.03 R1:** Owner-Freigabe 23.12.2026,
  implementiert/emulatorisch synthetisch validiert in PR #1313 (Merge `0c69b906`; 526 Tests/0 Fehlern/6 bekannte
  Skips im FULL, R1-Helper 1 Open/1 Close, SIGKILL-Prefix, WAL/Parallelreader, Restore/Reset); keine Batch-Transaktion;
  **AP06.07:** reale Hardware-/Energieabnahme offen.

## Benötigte Owner-Freigaben

1. AP06.03 R1 (Helper-Reuse/Recorder-Write-Pfad) – **Owner-Freigabe 23.12.2026 erteilt**, PR #1313 umgesetzt;
   AP06.07 Hardware-/Energieabnahme bleibt bis gesonderter Freigabe offen.
2. Jede Änderung an bestehenden medizinischen/sportwissenschaftlichen Grenzwerten, Anzeige- oder
   Qualitätssemantiken (z. B. Vereinheitlichung der dokumentierten Kontextunterschiede).
3. Jede Änderung an Retention/Rollup-Invalidierungssemantik oder Backup-/Restore-/Transaktionsregeln.
4. Hardware-/Geräte-/Produktionsdatenbank-/Schema-/Release-Aktionen.

## Welle 11 Abschlussstand (23.12.2026)
Die früheren Welle-9/10-Kurzstatus sind historische Zwischenstände. Verbindlicher, kriterienweiser Abschlussstatus ist
`AP_ACCEPTANCE_MATRIX.md` (je Unterkriterium genau `erfüllt` / `noch konkret zu implementieren` /
`Owner-Entscheidung erforderlich` / `Hardwarevalidierung erforderlich` / `bewusst nicht Bestandteil`).
Wesentliche neue Nachweise: `CANONICAL_OBSERVATION_STORE_REVIEW.md` (Konfliktmatrix, Batch-Tx-Befund, Statement-Fix),
`MULTIDEVICE_UNIT_PAGING_CONTRACTS.md` (Geräteauswahl, Cursor-/Ressourcenlimits, Einheiten-/Qualitätsvertrag),
`DATA_FLOW_COMPARISON.md` (A–D), `UNIVERSAL_UI_PATH_REVIEW.md` (virtuelle UI-Pfade + Grenzen),
`PROVENANCE_LOSS_AND_BACKUP_DECISION.md`, `R1_CLOSE_FAILURE_REVIEW.md`, `WAVE11_REMAINING_SLICES.md` (endliche Liste S1–S8).
AP11.6 reine Analysekerne sind abgeschlossen (`erfüllt`); AP06.07 Hardwareabnahme bleibt offen; keine Schema-/Hardware-
oder Release-Aktion.
