# Welle 16D – Übergabe an die unabhängige Prüfung 16E

**Status:** reine Übergabe-/Prüfanleitung (Welle 16D, Nachprüfung der 16C-Befunde); **keine** Welle-17-Implementierung,
keine produktive CIRQA-Umschaltung, keine Änderung am R1-Recorder-Schreibpfad, keine neuen Schema-/Backup-Versionen,
keine Hardware-/Lease-/Produktionsdaten-Aktion, kein Release. Exakte finale Main-/PR-Hashes, CI-Run-IDs, Merge-SHAs und
die finalen Benchmark-Reproduktionen stehen im 16D-Abschlussbericht in Research #31 und in den PRs; diese Datei
beschreibt geprüfte Einstiegspunkte, Befundmatrix und Grenzen.

## 1. Geänderte Quelldateien/Bereiche (Q0–Q8)

| Quest | Dateien / Änderungen |
|---|---|
| Q1 Session-/Helper-Lifecycle (P1-16C-1/2, P2-16C-3/4/5) | `app/src/main/java/de/pulselibre/WearableCanonicalIntegration.kt` (`WearableCanonicalRecorder`, `CanonicalWearableSession`), minimaler `UNKNOWN_METRIC`-Fix in `WearableCanonicalDiagnostics.kt`; Originaltest `app/src/androidTest/java/de/pulselibre/L3Wave16cLifecycleAcceptanceInstrumentedTest.kt` byteidentisch aus `c8133f148330c4a7bfdcb19c736ae6809d8bbaf6`; neuer `Wave16dLifecycleRaceInstrumentedTest.kt` (15 deterministische Race-/Fehler-/Reopen-/FD-Tests); Allowlists |
| Q2 Diagnose/Persistenz (P2-16C-6, P3-16C-8/9) | `WearableCanonicalDiagnostics.kt` (exakte Reason-Token-/Legacy-Text-Map, `MAX_AUTO_RETRIES=3`, lineare Backoff-Kette, Reset bei Erfolg/neuem Event), `DiagnosticsCollector.kt` (Produktions-Flush-Punkt auch für `GenericProvenanceMigrationDiagnostics.retryPendingPersistence`), `GenericProvenanceMigrationDiagnostics.kt` (Produktionsaufrufer/Doku), `DatabaseCanonicalObservationStore.kt` (`appendAtomic` meldet `helper_close_failure` als zusätzliche StorageFailure ohne bewiesenen Rollback zu verwässern), neuer `Wave16dDiagnosticsPersistenceInstrumentedTest.kt` (5 Tests); Allowlists |
| Q3 Tagesgrenzen (P2-16C-7) | `app/src/main/java/de/pulselibre/DashboardSummaryReadPort.kt` (`step_goal` wie `steps` über `readRange(dayStartMs, cutoffMs)`); Originaltest `L3Wave16cExtendedShadowParityInstrumentedTest.kt` byteidentisch aus `c8133f14`; neuer `Wave16dDashboardDayBoundaryInstrumentedTest.kt` (4 Tests); Allowlists |
| Q4 Mapping/Reader/Export/Reset (P3-16C-11 u. Shadow) | `wearable-cirqa/.../CirqaCanonicalMapping.kt` (explizit `MetricCatalog.Use.RAW_VALIDATION`, `REPEATED_DAILY_VALUE` für `resting_heart_rate`, `calories_active_live` getrennt), `CirqaCanonicalMappingTest.kt`, neues `wearable-core/.../ActiveCaloriesSourceContract.kt` + Test, `app/src/test/.../DailyCounterResetContractTest.kt`, `Wave16dMappingReaderContractInstrumentedTest.kt` (3 Tests über tatsächlichen `DatabaseUnifiedExportReadPort`), `docs/architecture/WAVE16D_MAPPING_READER_CONTRACTS.md`; Allowlists |
| Q5 Zeitbasis/Sample-ID (P3-16C-10) | `wearable-cirqa/.../CirqaTimeAndSampleIdentity.kt` (typisierte `CirqaDeviceClockEvidence`/`CirqaConfirmedProtocolTimestamp` mit Enum-Protokoll/Feld statt freiem String; `CirqaSessionSequencePrototype` mit Ordinal/Nonce/Device-Scope/Overflow-Grenze), `CirqaTimeAndSampleIdentityTest.kt`, `docs/architecture/WAVE16D_TIME_AND_SAMPLE_IDENTITY.md` |
| Q6/Q7 Writer-Vertrag und Reader-Inventar (P3-16C-12/13) | `docs/architecture/WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` (Abschnitte 13/14: persistenter Modus-/Epochen-Datensatz, Transitionstabelle, Append-Gate/Quieszenz, Crash-Matrix, Backup/Restore/Retention/Cutover, realistische Downgrade-Grenze, vollständige direkte/indirekte Consumer-Matrix inkl. `TileWeekTimeReadPort`, `TileActiveCaloriesReadPort`, `TileInsights`, Rollback/Tests/Entscheidungen); `app/src/test/java/de/pulselibre/Wave17WriterStateMachineModelTest.kt` (isolierter Modelltest, keine Produktionsimplementierung); Doku-Bereinigung `WAVE16B_CIRQA_MAPPING_TIME_IDENTITY.md`, `AP_ACCEPTANCE_MATRIX.md`, `DATA_FLOW_COMPARISON.md`, `S1_CANONICAL_STORE_WRITE_CONTRACT.md`, `WAVE11_REMAINING_SLICES.md`, `STORAGE_RESPONSIBILITIES.md` (A–E getrennt, historische Stände markiert) |
| Q8 Benchmark-Erhalt | `app/src/androidTest/java/de/pulselibre/L3Wave16cLive10kBenchmarkInstrumentedTest.kt` byteidentisch aus `c8133f14` + Allowlists; Reproduktion auf finalem 16D-Main über bestehende `Wave16bCanonicalStoreBenchmarkInstrumentedTest`, `Wave16aHistoryPerformanceInstrumentedTest`, `WriteGateMixedLoadInstrumentedTest`, `RecorderHelperReuseBenchmarkInstrumentedTest`, `L3Wave16cLive10kBenchmarkInstrumentedTest` |
| Q9 Handoff | diese Datei |
| Ausdrücklich unverändert | R1-Recorder-Schreibpfad (`CirqaContinuousRecordingService`/`CirqaLocalLog`/`events`-Schema), FIT-Pfad, `DatabaseBackup`-Version v22, Lease-/Recovery-Semantik, Hardware/Produktionsdatenbanken, medizinische Bewertungsregeln, Release/#1204; Welle-17 wird nur spezifiziert/getestet, nicht implementiert |

## 2. Befundmatrix aller 13 16C-Befunde

| 16C-Befund | Schwere | Umsetzung 16D | Tests / Belege |
|---|---|---|---|
| **P1-16C-1** `WearableCanonicalRecorder.close()` ignorierte `activeSessions` und schloss Stores unter aktiven Sessions | P1 | Q1: explizites Recorder-Close wird deferred terminal (`CLOSE_REQUESTED`, neue Sessions abgelehnt, wartet auf in-flight/aktive Sessions, schließt Default-Ports erst nach letzter Session); Session-Release schließt nur eigene Default-Ports | Original `L3Wave16cLifecycleAcceptanceInstrumentedTest` (unverändert, inkl. `explicitRecorderCloseWhileDefaultSessionActiveMustNotBreakIt`, `explicitRecorderCloseWhileSessionActiveMustNotCloseUnderSession`, `recorderCloseWaitsForInFlightHistoryCommit`, `recorderCloseFailureIsRetainedAndBlocksReopen`) 16/0/0/0 Run `51832727963` auf `606f1606`; neuer `Wave16dLifecycleRaceInstrumentedTest` 15/0/0/0 Run `51835380895` auf `18b043b5` |
| **P1-16C-2** Späte Live-Callbacks aus geschlossener Session schrieben in wiederverwendeten Recorder | P1 | Q1: Session-Token-/Generation-Admission + in-flight-Zähler; Callback nach Session-Ende wird typisiert verworfen, kein Close-under-Write | Original `lateLiveCallbackAfterSessionCloseMustNotWriteIntoReopenedRecorder` (Run `51832727963`); neue Late-Callback-/Race-Tests in `Wave16dLifecycleRaceInstrumentedTest` (Run `51835380895`) |
| **P2-16C-3** Extern injizierte Closeable-Ports wurden geschlossen und nicht neu erzeugt | P2 | Q1: Ownership-Vertrag getrennt (`ownsDefault*`); normale Session-Ende schließt nur eigene Default-Ports; extern übergebene Closeable-Ports nur bei explizitem Recorder-Close/Delegate-Fehler einmal; sauberer Close erlaubt frische Default-Stores | Original `externalCloseablePortsAreNotOwnedByRecorder`, `sameExternalPortForLiveAndHistoryClosesExactlyOnce`, `defaultRecorderReopensFreshDefaultStoresForSecondSession`, `twoParallelSessionsKeepDefaultStoreOpenUntilLastCloses` (Run `51832727963`); neue Race-/Reopen-/FD-Tests (Run `51835380895`) |
| **P2-16C-4** `closeWhenQuiescent` verlor Session-Referenz bei synchroner Delegate-Exception | P2 | Q1: `try/finally`-Freigabe mit atomarem Release-once, auch bei Delegate-Exception | Original `closeWhenQuiescentDelegateThrowMustStillReleaseSession` (Run `51832727963`); neue Fehler-/Quieszenz-Tests (Run `51835380895`) |
| **P2-16C-5** Ursprünglicher Delegate-Close-Fehler wurde durch Port-Close-Fehler überschrieben | P2 | Q1: Original-Exception bleibt primär, sekundärer Port-Close-Fehler wird suppressed | Original `delegateCloseFailureIsPreservedWhenPortCloseAlsoFails` (Run `51832727963`); neue Exception-/Close-Tests (Run `51835380895`) |
| **P2-16C-6** `UNKNOWN_METRIC` als `INVALID_METRIC` klassifiziert, `skip_unknown_metric` unerreichbar | P2 | Q2: exakte Token-/Legacy-Text-Map ohne Substring-Raten (`UNKNOWN_METRIC` ≠ `INVALID_METRIC`, überlappungsfrei) | Original `unknownMetricDiagnosticReasonIsClassifiedAsUnknownMetric` (Run `51832727963`); `Wave16dDiagnosticsPersistenceInstrumentedTest` 5/0/0/0 Run `51836772916` (exakte Klassifikation, unbekannter Freitext fällt kontrolliert zurück) |
| **P2-16C-7** Kanonisches Dashboard zeigte gestriges `step_goal` nach Tageswechsel | P2 | Q3: `step_goal` wird wie `steps` über `readRange(dayStartMs, cutoffMs)` gelesen | Original `L3Wave16cExtendedShadowParityInstrumentedTest` (unverändert) 5/0/0/0 Run `51832922392` (inkl. `dayRolloverDoesNotShowPreviousDayStepGoal`, DST-Fälle); neuer `Wave16dDashboardDayBoundaryInstrumentedTest` 4/0/0/0 Run `51835404690` |
| **P3-16C-8** `appendAtomic` ignorierte Rückgabe von `retireOpenHelper()` nach COMMIT-/Rollback-Fehler | P3 | Q2: Retire-Fehler wird als zusätzliche `StorageFailure(null, "helper_close_failure")` im Report sichtbar; bewiesener Rollback bleibt RolledBack, unklarer COMMIT bleibt `PersistenceUncertain`/FAILED | Original `appendAtomicRetireFailureAfterCommitErrorIsNotSilentlyTreatedAsSuccess` (Run `51832727963`); Q2-Tests `Wave16dDiagnosticsPersistenceInstrumentedTest` (Run `51836772916`) |
| **P3-16C-9** Diagnose-Durabilitätsfenster / Migrationsdiagnose-Retry ohne Produktionsaufrufer | P3 | Q2: begrenzte automatische Retries (`MAX_AUTO_RETRIES=3`), neues Event/Erfolg startet Kette neu; `DiagnosticsCollector.collect` ist Produktions-Flush-/Retry-Punkt für kanonische und Migrationsdiagnose; unflushed Fenstergrenze bleibt explizit dokumentiert (keine synchrone Disk-I/O pro Messung) | Q2-Tests in `Wave16dDiagnosticsPersistenceInstrumentedTest` (Run `51836772916`) + `DiagnosticsCollector`-Flush/Retry-Fälle; keine Produktionsdaten |
| **P3-16C-10** Freier String als bestätigte Gerätezeitbasis akzeptiert | P3 | Q5: freier String ersetzt durch sealed `CirqaDeviceClockEvidence`/`CirqaConfirmedProtocolTimestamp` mit Enum-Protokoll/Feld; nur FIT-Evidenz möglich (CIRQA-Realtime liefert keinen Gerätezeitstempel); Empfangs-/Verarbeitungs-/Gerätezeit getrennt | `CirqaTimeAndSampleIdentityTest` (JVM, `wearable-cirqa`), PR-Build/Unit Run `51839530318` (auf synchronisiertem Q5-Head `66263f1f`) |
| **P3-16C-11** `SCIENCE_ANALYSIS`-Fallback, Ruhepuls als `REALTIME_GAUGE`, Counter-Reset unmodelliert | P3 | Q4: explizit `RAW_VALIDATION` (technische Speicherzulassung, getrennt von wissenschaftlicher Analyse), `resting_heart_rate` = `REPEATED_DAILY_VALUE`, Counter-Reset nur dokumentiert/getestet (Legacy-Max unverändert), `ActiveCaloriesSourceContract` formalisiert getrennte Quellen | `CirqaCanonicalMappingTest`, `ActiveCaloriesSourceContractTest`, `DailyCounterResetContractTest` (JVM); `Wave16dMappingReaderContractInstrumentedTest` 3/0/0/0 Run `51835380916` (tatsächlicher `DatabaseUnifiedExportReadPort`, CSV-Parität, getrennte Live-/FIT-Kalorien) |
| **P3-16C-12** Welle-17-Reader-Inventar fehlte `TileWeekTimeReadPort` | P3 | Q6/Q7: vollständige direkte/indirekte Consumer-Matrix inkl. `TileWeekTimeReadPort`, `TileActiveCaloriesReadPort`, `TileInsights` mit Datenquelle, Rollback-Verhalten, geforderten Tests und offenen Entscheidungen | `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` Abschnitt 14; `Wave17WriterStateMachineModelTest` (JVM) |
| **P3-16C-13** Doku-Reste/Widersprüche (DATA_FLOW/S1/WAVE11/STORAGE/AP; A–E-Behauptungen) | P3 | Q7: historische Stände markiert, aktuelle Evidenz in 16A/16B/16D-Abschnitten, `AP07.01/AP11.5`-Unterkriterien getrennt (Pfad/Verträge ≠ reale CIRQA-Persistenz); `WAVE16B_CIRQA_MAPPING_TIME_IDENTITY.md` auf typisierte Zeit/`RAW_VALIDATION` aktualisiert | Doku-Prüfung + Workflow-Struktur 14/14 lokal; 16D-PR-Builds grün |

**Zusätzliche 16D-Härtung jenseits der Einzelbefunde:** deterministische Race-/Fehler-/Reopen-/FD-Tests für Q1,
Retry-/Flush-/Helper-Retire-Persistenztests für Q2, DST-/Grenz-/Mehrgeräte-/Out-of-order-Tests für Q3,
Export-Parität mit echtem Reader und getrennte Quellenverträge für Q4, typisierte Zeit-/Sequenzprototypen ohne
Produktivaktivierung für Q5, implementierbare Writer-Zustandsmaschine/Crash-Matrix/Downgrade-Grenze und vollständige
Consumer-Inventur für Q6/Q7, unveränderter Live-10k-Benchmark für Q8.

## 3. Synthetische Fixtures/Isolation (keine Produktions-/Gesundheitsdaten)

- Alle neuen Instrumentierungstests nutzen isolierte temporäre DB-/SharedPreferences-Verzeichnisse
  (`IsolatedContext`/Temp-Roots), synthetische Beobachtungen (`w16d-*`, `l3w16c-*`) und räumen nach dem Test auf; keine
  Verbindung zu produktiven DBs/Dateien/Servern/Hardware.
- Q4-Exporttest nutzt ausschließlich temporäre `events`/`observations`/`unified_measurements` über den echten
  `DatabaseUnifiedExportReadPort`; keine manuell nachgebauten Exportlisten.
- Q5/Q6/Q7-Tests sind reine JVM-/Modelltests ohne Android/Hardware (`wearable-cirqa`, `app/src/test`); keine
  Produktionszeit-/ID-/Modus-Entscheidung.
- Q1/Q2-Race-/Fehlertests verwenden synthetische Delegate-/Port-/Schließfehler-Hooks (nur Test-Hooks, keine
  Produktionskonfiguration).

## 4. Getrennte Originaltests (unverändert aus 16C-Reviewbranch `c8133f14`)

- `L3Wave16cLifecycleAcceptanceInstrumentedTest.kt` (16 Tests) — Run `51832727963`: **16/0/0/0**.
- `L3Wave16cExtendedShadowParityInstrumentedTest.kt` (5 Tests) — Run `51832922392`: **5/0/0/0**.
- `L3Wave16cLive10kBenchmarkInstrumentedTest.kt` (1 Test) — auf finalem 16D-Main reproduziert (Run-ID im
  Abschlussbericht Research #31).
- Nachweis der Unverändertheit: `git diff c8133f148330c4a7bfdcb19c736ae6809d8bbaf6 -- app/src/androidTest/java/de/pulselibre/L3Wave16cLifecycleAcceptanceInstrumentedTest.kt`
  bzw. analog für Shadow/Live10k ist leer (byteidentisch). Allowlists enthalten die Klassen; keine Testabschwächung,
  keine neuen Skips.

## 5. Reproduzierbare Befehle (Toolchain-Annahmen)

Voraussetzungen: JDK 21, Gradle 9.6.x, Android SDK 35/37; GitHub-`gh` mit Repo-Zugriff; lokaler Emulator nur mit KVM
(API-35-CLOUD ist der Standardweg).

```bash
# Reine JVM-/Modultests (kein Emulator)
cd pulselibre
gradle :wearable-cirqa:test --tests '*CirqaCanonicalMappingTest' --tests '*CirqaTimeAndSampleIdentityTest'
gradle :wearable-core:test --tests '*ActiveCaloriesSourceContractTest'
gradle :app:testDebugUnitTest --tests '*DailyCounterResetContractTest' --tests '*Wave17WriterStateMachineModelTest'
python3 -m unittest tools.test_workflow_structure

# Gezielte API-35-Tests als CLOUD-Dispatch (exakter Ref; QUICK + eine Klasse)
gh workflow run android.yml --repo jochenkunkel/pulselibre --ref <ref-or-sha> \
  -f run_environment=CLOUD -f test_scope=QUICK \
  -f instrumentation_class=de.pulselibre.L3Wave16cLifecycleAcceptanceInstrumentedTest \
  -f history_summary_lookup_benchmark=false
# analog: Wave16dLifecycleRaceInstrumentedTest, Wave16dDiagnosticsPersistenceInstrumentedTest,
# L3Wave16cExtendedShadowParityInstrumentedTest, Wave16dDashboardDayBoundaryInstrumentedTest,
# Wave16dMappingReaderContractInstrumentedTest, L3Wave16cLive10kBenchmarkInstrumentedTest,
# Wave16aHistoryPerformanceInstrumentedTest, Wave16bCanonicalStoreBenchmarkInstrumentedTest,
# WriteGateMixedLoadInstrumentedTest, RecorderHelperReuseBenchmarkInstrumentedTest

# Vollständiger Pflicht-FULL auf exaktem finalen Main-SHA (nicht targeted)
gh workflow run android.yml --repo jochenkunkel/pulselibre --ref <final-main-sha> \
  -f run_environment=CLOUD -f test_scope=FULL -f instrumentation_class=ALL \
  -f history_summary_lookup_benchmark=false

# Artefakt/XML auswerten (Run-ID ersetzen)
gh run download <run-id> --repo jochenkunkel/pulselibre \
  --name pulselibre-instrumentation-coverage --dir /tmp/w16d-art
python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
for f in glob.glob('/tmp/w16d-art/outputs/androidTest-results/connected/debug/TEST-*.xml'):
    r = ET.parse(f).getroot()
    print(r.attrib)
    for tc in r.iter('testcase'):
        bad = tc.find('failure') if tc.find('failure') is not None else tc.find('error')
        if bad is not None: print('FAIL', tc.attrib.get('name'), (bad.text or '')[:1000])
PY
```

Hinweis: Workflow-Dispatches auf demselben Ref/`run_environment` teilen sich eine Concurrency-Gruppe; gezielte Läufe
sequenziell starten. Dependency-Review braucht einen Main-Dependency-Snapshot; nach reinen Docs-Merges
(`paths-ignore`) ggf. `gh workflow run "Gradle Dependency Submission" --repo jochenkunkel/pulselibre --ref main`
nachreichen (kein Umgehen/Überspringen von Pflichtchecks). 6 bekannte Bestands-Skips bleiben unverändert
(`CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning`,
`HistoryReadBenchmarkTest.historyReadTimings`, 2× `Issue628S10RecoveryTest`, 2× `LiveImportPipelineBenchmarkTest`).

## 6. Q8-Benchmark-Reproduktion (synthetisch, Emulator; keine Hardware-/Energieaussage)

- **Live 1k/10k:** `L3Wave16cLive10kBenchmarkInstrumentedTest` (alt Helper-pro-Aufruf vs. neuer Owner-Helper,
  10k Einzelwrites, loggt `L3_16C_LIVE10K` mit Laufzeit/Durchsatz/P50/P95/P99/max, `gateWaitTotal/P95` getrennt von
  `gateHoldTotal/P95`, Heap/GC/CPU, DB-/WAL-/Peak-WAL-Größen, Opens/Closes) und `Wave16bCanonicalStoreBenchmarkInstrumentedTest`
  (1k/10k/50k History-Chunks alt/neu, Live-1k, Diagnosekosten; loggt `W16B_HELPER_BENCH`).
- **History 5k/25k/50k/100k:** `Wave16aHistoryPerformanceInstrumentedTest` (3 Wiederholungen je Größe, loggt
  `W16A_HISTORY_PROFILE` mit `completeMs`, `preparedBeforeGateMs`, `gateWaitMs`, `gateHeldMs`,
  `preCommitInsideGateMs`, `commitPhaseMs`, `endTransactionMs`, retained/peak Heap, GC-Zählern/-Zeit) plus
  `realisticR1LiveLoadDuringLargeCanonicalHistoryImport` (50k History + 40 Live-Angebote; loggt `W16A_LIVE_DURING_HISTORY`).
- **Mischlast/Überlast & WriteGate-Warte-/Haltedauer:** `WriteGateMixedLoadInstrumentedTest` (10k Live-Angebote,
  realistisches Profil, Cancel-vor-Commit, produktive kanonische Session unter WriteGate/Recovery-Gate; loggt
  accepted/rejected/persisted/failed/peakQueue/Warte-/Schreibzeiten getrennt) und `RecorderHelperReuseBenchmarkInstrumentedTest`
  (Legacy-vs-Helper-Profile, parallele Leser, WAL-Wachstum/Auto-Checkpoint, Session-Zyklen).
- **Gegenüberstellung/Abnahme:** final reproduzierte Rohlogs, Wiederholungen (mindestens 3, soweit verfügbar), Run-IDs
  und Tabellen stehen im Abschlussbericht Research #31 und in den privaten Notizen; die Werte sind synthetisch/Emulator
  und ausdrücklich keine Akku-/Hardware-/Release-Behauptung.

## 7. Architekturstufen A–E und Welle-17-Grenze (unverändert)

- **A Herstellerneutrale Verträge:** JA (`WearableAdapter`/`Session`/`Event`, `MeasurementAnalysisContract`,
  `MetricCatalog`, `ActiveCaloriesSourceContract`, typisierte Zeit-/Sequenzprototypen, reine Module).
- **B Produktive Einstiegspunkte:** JA (`WearableAdapters.openCanonicalSession` in
  `CirqaContinuousRecordingService`/`MainActivity`, `DatabaseCanonicalObservationStore` erreichbar; R1/FIT bleiben
  Default/produktiv).
- **C Virtuelle Adapter:** JA, nur Test-Fixtures (laufen über produktive Ports/Store; keine Produktion).
- **D Reale CIRQA-Messwerte kanonisch erzeugt:** **NEIN** (`cirqa.service.*`/Pair/fehlende Messzeit werden
  übersprungen; Mapping/Zeit/ID sind reine, nicht angeschlossene Prototypen).
- **E Reale CIRQA-Messwerte kanonisch persistiert:** **NEIN/0 Zeilen**; R1-`events`/FIT bleiben produktiv.
- **Welle 17:** nur Spezifikation (Writer-Modus/Epoche, Quieszenz, Read-back, Crash-Matrix, Backup v22 ohne Modus,
  Retention, Rollback-Erhalt, realistische Downgrade-Grenze) und isolierte Modelltests
  (`Wave17WriterStateMachineModelTest`); **keine** Produktivimplementierung, kein Auto-Fallback, keine Schema-/Backup-
  Version, kein Feature-Flag als Ersatz für den exklusiven Writer-Modus.

## 8. Offene Entscheidungen/Risiken und Tickets

- Owner-Gates unverändert: **D1** Zeitbasis (CIRQA-Realtime ohne Gerätezeitstempel, Option A Status quo), **D2**
  Sample-ID (keine erfundene ID; Retransmission ohne Geräte-Event-ID nicht stabil dedupbar), **D3** Mapping-/Consumer-/
  Export-Key (`calories_active_live` ≠ `active_calories`, Ruhepuls-Latest-/Tageswertregel, RR vs. FIT-HRV, Reader-
  Prioritäten, Counter-Reset/Epoch), **D4** Geräteidentität/Multi-Device, **D5** persistenter Modus/Epoche/Recovery,
  **D6** historische R1-Events/Rollback-Sichtbarkeit/Retention, **D7** Schema-/Backup-Freigabe, **D8** Hardware/
  Energie/Lease/Release.
- `#496`, `#1199`, `#1200` bleiben offen; `#1341` bleibt fachlicher Release-Blocker trotz formalem Ticketstatus;
  `#1204`/Release, AP06.07/S8 Hardware/Lease und produktive CIRQA-Umschaltung bleiben gesperrt.
- Restrisiken: reale Hardware-/Energieabnahme nicht durchgeführt; Benchmark-Streuung je Emulator-Runner; Q2-Retry-Kette
  ist bewusst begrenzt (Prozess-Kill vor erfolgreichem Flush bleibt nicht durable, dokumentiert); Q4 Mapping/Export-
  Unterschiede sind bewusst offen/dokumentiert; Q6/Q7 spezifizieren nur, implementieren keine Welle 17.

## 9. Prüf-Checkliste für 16E

1. **Grenzen:** Keine produktive CIRQA-Umschaltung, keine R1-/Recorder-/Schema-/Backup-/Hardware-/Lease-/Produktions-
   daten-/Release-Änderung in 16D-Diffs; Welle 17 nur Spezifikation/Modelltest.
2. **Q1:** Lock-/Close-/Session-Token-/In-Flight-/Ownership-Semantik, Exception-Erhalt, Release-once, Reopen/
   Fail-closed, Originaltest + neue Race-Tests auf exaktem Head/XML prüfen.
3. **Q2:** exakte Reason-/Legacy-Map (keine Substring-Mehrdeutigkeit), Retry-Begrenzung/Reset, Produktions-Flush-Punkt,
   `appendAtomic`-Helper-Retire-Sichtbarkeit, keine synchrone Disk-I/O pro Event; Originaltest + Q2-Tests prüfen.
4. **Q3:** `step_goal`-Tagesfenster (DST 23/25h, Grenzen, Vortag, Out-of-order, Mehrgeräte) gegen Original-/neue Tests
   prüfen.
5. **Q4/Q5:** Mapping `RAW_VALIDATION`/`REPEATED_DAILY_VALUE`/getrennte Kalorienquellen, tatsächlicher
   Export-Reader, Counter-Reset nur dokumentiert/getestet; typisierte Zeitbasis ohne freien String; keine
   Produktivaktivierung; Reader-Prioritäten/Grenzen dokumentiert.
6. **Q6/Q7:** Writer-Zustandsmaschine/Crash-Matrix/Read-back/FAIL_CLOSED/Quieszenz/Backup v22/Downgrade-Grenze und
   vollständige Consumer-Matrix inkl. Tile-Ports/TileInsights prüfen; A–C ja, D/E nein (CIRQA 0 Zeilen); Doku-
   Widersprüche bereinigt.
7. **Q8/Q9:** Benchmarks auf finalem Main reproduziert und dokumentiert (mind. 3 Wiederholungen, soweit verfügbar;
   WriteGate-Warte-/Haltedauer getrennt, Heap/GC/CPU/WAL), Pflichtchecks auf exakten PR-Heads, finaler API-35-FULL
   auf exaktem finalem Main inkl. XML-Rohdaten (nur 6 bekannte Bestands-Skips, 0 Failures/Errors), Dependency-
   Submission/Review geprüft, exakte PR-Heads/Merge-SHAs/Run-IDs im Abschlussbericht Research #31.
