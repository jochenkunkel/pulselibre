# AP-Abnahmematrix (Welle 11, evidenzbasiert, 23.12.2026)

Keine geschätzten Prozentsätze. Jedes Unterkriterium hat **genau einen** Abschlussstatus:
`erfüllt` · `noch konkret zu implementieren` · `Owner-Entscheidung erforderlich` · `Hardwarevalidierung erforderlich` ·
`bewusst nicht Bestandteil der ursprünglichen Anforderung`.
Quellen: Main `623462b4df05322513f398d0e2f4801b748bd99f`, Welle-11-PRs #1324–#1326, Welle-12-PRs #1327
(Einheiten-/Qualitätsvertrag im generischen Sportpfad + Paging-Sicherheit), #1328 (FitHistory-Typisierung S6), #1329
(Entscheidungsvorlagen S1/S2/S3/S4/S5/S7/S8 + AP-Update), integrierte Tests und Research #31. Aktueller Welle-12-Stand:
`WAVE12_ACCEPTANCE_STATUS.md`.
Offene Tickets bleiben offen, solange ein Unterkriterium nicht `erfüllt` ist.

## AP07 (#1200) – Gemeinsame Datenzugriffs-/Query-Schicht

| Kriterium | Unterkriterium (Originalanforderung) | Code-/Testbeleg | Abschlussstatus | Restarbeit / Owner |
|---|---|---|---|---|
| AP07.01 | Repository-/Read-Port-/DTO-Pfade für Latest/Range/Count/Aggregate/Sleep/Activity/Export; keine konkurrierende Abstraktion | `HistoricalObservationRepository`, `HistoricalObservationQueryPort`, `SleepStageReadPort`, `DashboardSummaryReadPort`, `HistoryReadPort`, `ActivitiesReadPort`, Export-Ports; Contract-/SQLite-Tests | **erfüllt** | — |
| AP07.01 | Produktiver generischer Schreib-/Store-Pfad `DatabaseCanonicalObservationStore` (Konflikt-/Batch-Tx-Semantik) | `CANONICAL_OBSERVATION_STORE_REVIEW.md`, `CanonicalObservationStoreInstrumentedTest`, JVM-Klassifikation | **Owner-Entscheidung erforderlich** | S1; Store bleibt bis Entscheidung test-only |
| AP07.01 | Recorder-/Admin-Schreibadapter (R1-`CirqaDatabaseEventLineStore`, `AggregationMaintenance`, Restore) | `RECORDER_HELPER_REUSE.md`, `DATABASE_LIFECYCLE.md`, Lifecycle-/Restore-Tests | **bewusst nicht Bestandteil der ursprünglichen Anforderung** | eigene Storage-Kriterien AP11.5/AP06 |
| AP07.02 | Typisierte Query-Verträge: Herkunft, Qualität, Einheit, Zeitstempeltyp, IDs, Counter/Gauge, lokale Tage, Availability | `HistoricalObservation*`, `HistoricalObservationPagingTest`, `HistoricalObservationRepositoryTest`, `SNAPSHOT_AND_QUALITY_CONTRACTS.md` | **erfüllt** | — |
| AP07.02 | Explizite Snapshot-Zustände (`TRUNCATED`/`FINAL_UNPINNED`/`FINAL_PINNED`) und nie `null` als konsistent | `HistoricalObservationContractTest.snapshotStateNeverTreatsUnpinnedFinalPage...`, `SNAPSHOT_AND_QUALITY_CONTRACTS.md` | **erfüllt** | — |
| AP07.02 | Storage-gepinnter konsistenter `snapshotVersion` über Seiten | bisher `snapshotVersion=null`/`FINAL_UNPINNED`; keine künstliche Version | **Owner-Entscheidung erforderlich** | S3: Transaktions-/Snapshot-Semantik |
| AP07.02 | FitHistory-Zeilen vollständig qualitäts-/provenienztypisiert | `FitHistoryTypedWindowSnapshot`/`FitHistoryReadPort.readTyped`/`FitHistoryReader.readTyped` + bestehendes `HistoricalObservation` (Device/Sample/Received/Qualität/Provenienz/Zeitbasis/Completeness); `read()`/`ProjectionPoint` bleiben bewusst reduziert; `FIT_HISTORY_TYPING.md` | **erfüllt** | S6 umgesetzt; keine neue SQL im reduzierten Pfad, keine Schemaänderung |
| AP07.02 | Vendor-Protokoll-/Metadatenprovenienz im Schema | nur FIT-Provenienz vorhanden; generische Zeilen `UNATTRIBUTED`/`UNKNOWN` | **Owner-Entscheidung erforderlich** | S2 (nur mit Schema-/Migrationsfreigabe) |
| AP07.03 | Reine Domain ohne Android/SQLite; typisierte Storage-Adapter; Latest/Range-HR-Golden | `wearable-core`/`sportanalysis`/`datenaggregation`; `HistoricalObservation*`, `SportSignalAnalyzer`, `MeasurementAnalysisContract`, `EnergyLevelForecast`, `EnergyBalanceTrend`, `NightStatsCore`; Adapter app-seitig | **erfüllt** | — |
| AP07.03 | Paging-/Cursor-Ressourcengrenzen im generischen Port | `HistoricalObservationSportSignalsReadPortSafetyTest`, `MULTIDEVICE_UNIT_PAGING_CONTRACTS.md` | **erfüllt** | — |
| AP07.04 | FIT-/Backup-/Reset-Invalidierung + typisierte GUI-Ports | `CacheInvalidationExpansionTest`, `InvalidationMatrixTest`, `InvalidationMatrixTest`, `BackupRestoreParityInstrumentedTest` | **erfüllt** | — |
| AP07.04 | Retention-/Rollup-/Aggregation-`TrendCache`-Invalidierung | `TREND_CACHE_RETENTION_DECISION.md` (A/B/C), JVM-Messung + Race-Test + isolierte SQLite-Messung | **Owner-Entscheidung erforderlich** | S5; Semantik B nur nach Freigabe/Messung |
| AP07.05 | Zentrale Messgrößendefinition, Use-/Source-Kontexte, Golden-Migration | `MetricCatalog`, `AggregationMetricPolicy`, `HistoryMetricCatalog`, `METRIC_CATALOG.md`; `MetricCatalogTest`, Golden-Tests | **erfüllt** | — |
| AP07.05 | Explizite Einheiten-/Qualitätsregeln für Analyseübergabe (keine stillschweigende Interpretation/Qualitätserfindung) | `MeasurementAnalysisContract` jetzt im generischen Sport-ReadPort integriert (Normalisierung, reject-Audit, `MEASUREMENT_QUALITY_MATRIX.md`); `MULTIDEVICE_UNIT_PAGING_CONTRACTS.md`; Golden + `SportSpeedUnitNormalizationTest` | **erfüllt** | Qualitätsausschlussregeln bleiben offen (DECISION_REQUEST Q1), keine erfundene Regel |
| AP07.05 | Quellspezifische SQL-/Monitoring-/Fit-Profil-Sonderregeln bleiben in Adaptern | dokumentiert in `METRIC_CATALOG.md`/`AP_INVENTORY.md`; keine erfundene Vereinheitlichung | **bewusst nicht Bestandteil der ursprünglichen Anforderung** | Gerätespezifische Semantik bleibt Adapter |
| AP07.06 | A-Consumer auf Read-Ports umgestellt; `SportRecognizer`/Repository delegieren | Architektur-/Contracttests, `Database*ReadPortTest`, `CirqaDashboardReaderTest` | **erfüllt** | — |
| AP07.06 | Generische IMPORT-Zeilen in produktiven Dashboard-/Sleep-/Trend-Anzeigepfaden | `VirtualTrackerUiPathInstrumentedTest` belegt History/Sport/Sleep-Domain/Trend-Modell; `DIRECT`-Reader noch CIRQA-spezifisch | **Owner-Entscheidung erforderlich** | S4: Anzeige-/Origin-Politik |
| AP07.07 | Fake/in-memory + reale isolierte SQLite-Contracts: Dedupe/Konflikt/Restore/herstellerneutraler E2E | `VirtualWearableAdapter/Session`, `HistoricalObservationRepositoryTest`, `VirtualTrackerEndToEndInstrumentedTest`, `BackupRestoreParityInstrumentedTest` (Alpha/Beta, Config, frische Instanzen) | **erfüllt** | Keine Hardwarebehauptung |
| AP07.07 | Echte S25/S10-Hardware-/Energievalidierung | nur Plan `R1_HARDWARE_ACCEPTANCE_PLAN.md` | **Hardwarevalidierung erforderlich** | S8, Owner-Freigabe + Lease |
| AP07.07 | Konfliktfreie Vendor-Metadatenpersistenz | `PROVENANCE_LOSS_AND_BACKUP_DECISION.md` | **Owner-Entscheidung erforderlich** | S2 |

## AP11 (#496) – Modulgrenzen

| Kriterium | Unterkriterium | Code-/Testbeleg | Abschlussstatus | Restarbeit / Owner |
|---|---|---|---|---|
| AP11.5 | Storage-/Datei-/Diagnose-/R1-Lifecycle-Kapselung | `DatabaseFiles`, `DatabaseDiagnosticsReadPort`, `CirqaDatabaseEventLineStore`, `R1_CLOSE_FAILURE_REVIEW.md`, Lifecycle-/Diagnose-/Restore-Tests | **erfüllt** | — |
| AP11.5 | `CirqaDatabase`/`UnifiedMeasurements`/`DatabaseBackup` vollständig in kleine Einheiten zerlegen | bewusst nicht Selbstzweck; große Adapter dokumentiert in `DATABASE_LIFECYCLE.md` | **bewusst nicht Bestandteil der ursprünglichen Anforderung** | keine kosmetische Zerlegung |
| AP11.5 | Kanonischer Store produktiv freigeben | Store test-only, Batch-Tx-Frage offen | **Owner-Entscheidung erforderlich** | S1 (und ggf. S3) |
| AP11.6 | Reine Analyse-/Aggregationskerne ohne Android/SQLite/UI-Imports; numerische Golden-Tests; ungeklärte Semantik nicht erfunden | `TrendAnalysis`/`PairedCorrelation`/`FitnessOverview`/`RelationshipHypotheses`/`SleepStages`/`RestingPulseDaily`/`NightStatsCore`/`EnergyLevelForecast`/`EnergyBalanceTrend`/`SportSignalAnalyzer` in `wearable-core`/`sportanalysis`; Architekturtests; Core-JVM-Golden | **erfüllt** | Android-`NightStats.read`/UI sind explizit Kompositionsadapter, keine fehlende reine Berechnung; #1185-RR/IBI bleibt außerhalb dieses Kriteriums |
| AP11.6 | Analyseübergabe mit Einheiten-/Qualitätsverträgen | `MeasurementAnalysisContract` + Golden-Tests | **erfüllt** | — |
| AP11.7 | Herstellerneutraler Fake-Tracker bis Storage/Query/Analyse inkl. Capability-Matrix, Fehler/Reconnect/Cancel/Quieszenz | `VirtualWearableAdapter/Session`, `VirtualTrackerEndToEndInstrumentedTest` (API35), `VirtualWearableTrackerTest` | **erfüllt** | — |
| AP11.7 | Backup-/Restore-Parität mehrerer virtueller Geräte/Config/frische Instanzen | `BackupRestoreParityInstrumentedTest.virtualDevicesBackupRestore...FreshInstances`, `VIRTUAL_TRACKER_BACKUP_PARITY.md` | **erfüllt** | ausdrücklich kein echter Prozessneustart behauptet |
| AP11.7 | Virtueller Tracker bis zu produktiven UI-Pfaden (History/Sport/Sleep/Trend/Dashboard-Modell) | `VirtualTrackerUiPathInstrumentedTest` (Android-View/Model, History-Reader, Sleep-Domain, Trend-Loader, Sport) | **erfüllt** für vorhandene generische Pfade; Lücken in `UNIVERSAL_UI_PATH_REVIEW.md` | — |
| AP11.7 | Sichtbarkeit unprovenanzierter IMPORT-Daten in produktivem Dashboard/Sleep/Trend | CIRQA-spezifische Reader | **Owner-Entscheidung erforderlich** | S4 |
| AP11.7 | Vendor-Metadaten/Provenienz persistent | nicht im Schema | **Owner-Entscheidung erforderlich** | S2 |
| AP11.8 | Modulgrenzen, keine Zyklen, Android-freie Core-Module, Architektur-/Workflow-Tests, Doku | `test_wearable_module_boundaries.py`, `test_workflow_structure.py`, Gradle-Module, `AP_INVENTORY.md`, `STORAGE_RESPONSIBILITIES.md`, `DATABASE_LIFECYCLE.md` | **erfüllt** | — |
| AP11.8 | Gesamtabnahme/Release #1204 | Hardware- und Owner-Gates offen; kein Release autorisiert | **Hardwarevalidierung erforderlich** | S8 + Owner-Release-Freigabe |

## AP06 (#1199)

| Kriterium | Unterkriterium | Nachweis | Abschlussstatus | Restarbeit / Owner |
|---|---|---|---|---|
| AP06.03 | R1 Helper-Reuse/Close/Ownership software- und emulatorisch umgesetzt + Close-Härtung | #1313/#1319, `CirqaDatabaseEventLineStore`, Lifecycle-/Queue-/Crash-/FULL-Tests | **erfüllt** | keine weitere Recorder-Optimierung |
| AP06.03 | Dauerhafter Close-Fehler: Diagnose/Recovery-Gate-Erweiterung | `R1_CLOSE_FAILURE_REVIEW.md`, Test `interruptedCloseWaiter...`, `failedPhysicalCloseDoesNotReleaseLease...` | **Owner-Entscheidung erforderlich** | S7; Lease bleibt fail-closed |
| AP06.07 | Reale Hardware-/Energieeffizienzabnahme R1 (CPU/PSS/WAL/Akku/Reconnect/Restore) | nur `R1_HARDWARE_ACCEPTANCE_PLAN.md` | **Hardwarevalidierung erforderlich** | S8; gesperrt bis Owner-Freigabe + exklusive Geräte-Lease |

## Owner-Entscheidungen (gebündelt)
1. **S1:** Konflikt-/Batch-Tx-Option A/B/C für `DatabaseCanonicalObservationStore` (`CANONICAL_OBSERVATION_STORE_REVIEW.md`).
2. **S2:** Vendor-Provenienz/Metadaten-Schema vNext oder Status quo (`PROVENANCE_LOSS_AND_BACKUP_DECISION.md`).
3. **S3:** Storage-gepinnter Snapshot/`snapshotVersion` (Transaktions-/Snapshot-Semantik, `SNAPSHOT_AND_QUALITY_CONTRACTS.md`).
4. **S4:** Sollen unprovenanzierte IMPORT-Zeilen Dashboard/Schlaf/Trend speisen (`UNIVERSAL_UI_PATH_REVIEW.md`)?
5. **S5:** TrendCache-Entscheidung B (gezielte Invalidierung + Generation Token) (`TREND_CACHE_RETENTION_DECISION.md`).
6. **S7:** Close-Fehler-Diagnose/Recovery-Gate (`R1_CLOSE_FAILURE_REVIEW.md`).
7. **S8:** Hardware-Lease/Freigabe für AP06.07 (`R1_HARDWARE_ACCEPTANCE_PLAN.md`).

Endliche Umsetzungsliste: `WAVE11_REMAINING_SLICES.md` (S1–S8). Kein Release, keine Hardware-, Schema-, Migrations- oder
ungenemigte Transaktionsaktion.
