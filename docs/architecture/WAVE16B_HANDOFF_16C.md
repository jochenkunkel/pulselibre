# Welle 16B – Übergabe an die unabhängige Prüfung 16C

**Status:** reine Übergabe-/Prüfanleitung (Welle 16B); keine Welle-17-Implementierung, keine produktive
CIRQA-Umschaltung, keine Änderung am R1-Recorder, keine neuen Schema-/Backup-Versionen, keine Hardware-/Lease-/
Produktionsdaten-Aktion. Exakte finale Main-/PR-Hashes, CI-Run-IDs und Merge-SHAs stehen im 16B-Abschlussbericht
(Research #31) und in den PRs; diese Datei beschreibt reproduzierbare Einstiegspunkte.

## 1. Geänderte Quelldateien/Bereiche (16B)

| Quest | Dateien |
|---|---|
| Q1 Lifecycle-Helper | `app/src/main/java/de/pulselibre/DatabaseCanonicalObservationStore.kt`, `app/src/main/java/de/pulselibre/WearableCanonicalIntegration.kt`, `app/src/androidTest/java/de/pulselibre/Wave16bCanonicalStoreLifecycleInstrumentedTest.kt`, `app/src/androidTest/java/de/pulselibre/Wave16bCanonicalStoreBenchmarkInstrumentedTest.kt`, `app/src/androidTest/java/de/pulselibre/CanonicalObservationStoreInstrumentedTest.kt`, `docs/architecture/WAVE16B_CANONICAL_HELPER_LIFECYCLE.md` |
| Q2/Q3 Mapping/Zeit/ID | `wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaCanonicalMapping.kt`, `wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaTimeAndSampleIdentity.kt`, `wearable-cirqa/src/test/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaCanonicalMappingTest.kt`, `wearable-cirqa/src/test/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaTimeAndSampleIdentityTest.kt`, `docs/architecture/WAVE16B_CIRQA_MAPPING_TIME_IDENTITY.md` |
| Q4 Shadow-Parität | `app/src/androidTest/java/de/pulselibre/Wave16bShadowParityInstrumentedTest.kt`, `docs/architecture/WAVE16B_SHADOW_PARITY.md` |
| Q5 Welle-17-Plan | `docs/architecture/WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` |
| Q6 Doku/Allowlists | `docs/architecture/AP_ACCEPTANCE_MATRIX.md`, `docs/architecture/DATA_FLOW_COMPARISON.md`, `docs/architecture/STORAGE_RESPONSIBILITIES.md`, `.github/workflows/android.yml`, `.github/scripts/run-android-instrumentation.sh`, `tools/test_workflow_structure.py`, diese Datei |
| Unverändert | produktiver CIRQA-R1-Recorder (`CirqaContinuousRecordingService`-R1-Schreibpfad), `events`-Schema, FIT-Pfad, `DatabaseBackup`-Version, Hardware-/Lease-/Recovery-Semantik, produktoberflächen-Release |

## 2. Relevante Regressionstests (16B + angrenzende 16A-Basis)

- **Q1 Lifecycle:** `Wave16bCanonicalStoreLifecycleInstrumentedTest` (6 Tests): Lazy-Open/Reuse pro Owner, getrennte
  Live-/History-Helper, kein Singleton, Close ohne Open, paralleler Close-Race (physischer Close genau einmal),
  Close wartet auf In-Flight-Transaktion, Writes nach Close/FAILED typisiert abgelehnt, Close-Fehler fail-closed,
  echter Deferred-FK-COMMIT-Fehler retiret Helper und nächster Write öffnet frischen Helper,
  Retention/Backup/Restore/Reset-Konsistenz. Bestehende `CanonicalObservationStoreInstrumentedTest` und
  `WearableCanonicalIntegrationInstrumentedTest` bleiben als Regressionsschutz aktiv.
- **Q1 Benchmark:** `Wave16bCanonicalStoreBenchmarkInstrumentedTest`: 1k/10k/50k History-Chunks (100er) alt
  (Helper pro Aufruf) vs. neu (Owner-Helper), 1k Live-Einzelwrites alt/neu, 10k Diagnose-Record/Flush; loggt
  `W16B_HELPER_BENCH` inkl. Opens/Closes, Laufzeit/Durchsatz, P50/P95/P99/max, WriteGate-Haltedauer, Heap/GC/CPU/
  PSS/AvailMem/API, DB-/WAL-Größen. Synthetisch/Emulator; keine Energie-/Hardwareaussage.
- **Q2/Q3 pure JVM:** `CirqaCanonicalMappingTest`, `CirqaTimeAndSampleIdentityTest` decken alle 9 realen
  `GarminRealtime.Reading`-Typen, fehlende optionale Werte (nie 0), Tageszähler vs. Momentanwert, Pair-Semantik,
  Einheiten/MetricCatalog, Zeitbasis-Trennung (Empfangs-/Verarbeitungs-/Gerätezeit/unbekannt) und Sample-ID-
  Alternativen (same-ms, mehrere Metriken, identische Werte, Retransmission, Neustart, Uhrzeitkorrektur,
  Gerätewechsel, FIT-/Generic-Überlappung) ab.
- **Q4 Shadow-Parität:** `Wave16bShadowParityInstrumentedTest` (1 Test): getrennte isolierte A/B-Datenbanken,
  synthetisches 27-Proposal-/13-Event-Fixture, prüft Dashboard/History/Trend/Sport/Tageswerte/Export/Sleep sowie
  dokumentierte Differenzen (`Ruhepuls`-Latestverlust, `active_calories`-Key-Lücke, Trend-Live-Stress/Intensität,
  Export-Feldnamen/SpO₂-Einheiten-Alias); keine Doppelschreibung, keine Produktionszeit-/ID-Entscheidung.
- **Workflow-/Allowlist-Struktur:** `python3 -m unittest tools.test_workflow_structure` (14 Tests) prüft kombinierte
  Allowlists (Q1 Lifecycle/Benchmark + Q4 Shadow) ohne unbeabsichtigte Ausweitung/Skips.
- **Angrenzende Bestandstests:** `WriteGateMixedLoadInstrumentedTest`, `Wave16aLockMatrixInstrumentedTest`,
  `BackupRestoreParityInstrumentedTest`, `GenericObservationProvenanceInstrumentedTest`,
  `HistoricalObservationRepositoryTest`; für FULL bleiben die 6 bekannten Bestands-Skips
  (`CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning`, `HistoryReadBenchmarkTest.historyReadTimings`,
  2× `Issue628S10RecoveryTest`, 2× `LiveImportPipelineBenchmarkTest`).

## 3. Synthetische Fixtures/Isolation (keine Produktions-/Gesundheitsdaten)

- `IsolatedContext` in Q1/Q4-Tests: temporäres Cache-/DB-Verzeichnis, eigene SharedPreferences-Namen, Cleanup nach
  Test; keine Verbindung zu produktiven DBs/Dateien/Servern.
- Q4-Fixture: fixer lokaler Referenztag `2026-12-25 12:00` in `ZoneId.systemDefault()`, 13 GarminRealtime-Events
  (3× HeartRate, 3× Steps, 2× Vortage HeartRate+Steps, Calories, Intensity, Hrv, Stress, SpO2, BodyBattery,
  Respiration) → 27 kanonische Vorschläge; A=R1-Event-`events` + `UnifiedMeasurements.refreshForRead()`,
  B=kanonische `observations` in getrennter DB mit testweiser Empfangszeit-Alignierung und synthetischen Sample-IDs
  (`SHADOW_TEST_RECEPTION_ALIGNED`); **keine produktive Zeit-/ID-Regel**.
- Q1-Benchmark: synthetische `CanonicalObservationRecord`s (`w16b-bench-device`, Zeitbasis 1_800_000_000_000 +
  Index·1000 ms), isolierte DBs je Lauf, Heap-Sampler nur im Test; keine Hardware-/Akkulaufzeitbehauptung.

## 4. Reproduzierbare Befehle (Toolchain-Annahmen)

Voraussetzungen: JDK 21, Gradle 9.6.x, Android SDK 35/37; GitHub-`gh` mit Repo-Zugriff; lokaler Emulator nur mit KVM
(auf dem CI-Runner ist API-35-CLOUD der Standardweg).

```bash
# Reine JVM-Mapping-/Zeit-/ID-Tests (kein Emulator)
cd pulselibre
gradle :wearable-cirqa:test --tests '*CirqaCanonicalMappingTest' --tests '*CirqaTimeAndSampleIdentityTest'
python3 -m unittest tools.test_workflow_structure

# Gezielte API-35-Tests als CLOUD-Dispatch (exakter Ref/Head; QUICK + eine Klasse)
gh workflow run android.yml --repo jochenkunkel/pulselibre --ref <ref-or-branch> \
  -f run_environment=CLOUD -f test_scope=QUICK \
  -f instrumentation_class=de.pulselibre.Wave16bCanonicalStoreLifecycleInstrumentedTest \
  -f history_summary_lookup_benchmark=false
gh workflow run android.yml --repo jochenkunkel/pulselibre --ref <ref-or-branch> \
  -f run_environment=CLOUD -f test_scope=QUICK \
  -f instrumentation_class=de.pulselibre.Wave16bCanonicalStoreBenchmarkInstrumentedTest \
  -f history_summary_lookup_benchmark=false
gh workflow run android.yml --repo jochenkunkel/pulselibre --ref <ref-or-branch> \
  -f run_environment=CLOUD -f test_scope=QUICK \
  -f instrumentation_class=de.pulselibre.Wave16bShadowParityInstrumentedTest \
  -f history_summary_lookup_benchmark=false

# Vollständiger Pflicht-FULL auf exaktem Main-SHA (nicht targeted)
gh workflow run android.yml --repo jochenkunkel/pulselibre --ref <final-main-sha> \
  -f run_environment=CLOUD -f test_scope=FULL -f instrumentation_class=ALL \
  -f history_summary_lookup_benchmark=false

# Artefakt/XML auswerten (Run-ID ersetzen)
gh run download <run-id> --repo jochenkunkel/pulselibre \
  --name pulselibre-instrumentation-coverage --dir /tmp/w16b-art
python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
for f in glob.glob('/tmp/w16b-art/outputs/androidTest-results/connected/debug/TEST-*.xml'):
    r = ET.parse(f).getroot()
    print(r.attrib)
    for tc in r.iter('testcase'):
        bad = tc.find('failure') if tc.find('failure') is not None else tc.find('error')
        if bad is not None: print('FAIL', tc.attrib.get('name'), (bad.text or '')[:1000])
PY
```

Hinweis: Workflow-Dispatches auf demselben Ref/`run_environment` teilen sich eine Concurrency-Gruppe; gezielte
Läufe sequenziell starten. Dependency-Review braucht einen Main-Dependency-Snapshot; nach reinen Docs-Merges
(`paths-ignore`) ggf. `gh workflow run "Gradle Dependency Submission" --ref main` nachreichen und Review neu starten
(kein Umgehen/Überspringen von Pflichtchecks).

## 5. Prüf-Checkliste für 16C

1. **Grenzen:** Keine produktive CIRQA-Umschaltung, kein R1-Recorder-Eingriff, keine Doppelschreibung, keine
   Schema-/Backup-Version, keine Hardware-/Lease-/Produktionsdatenaktion in 16B-Diffs.
2. **Q1:** Lifecycle-Lock-Ordnung (Lifecycle → WriteGate → Helper/DB → SQLite), Close-Fehler/Close-Races,
   COMMIT-Retry/Retire, typisierte Outcomes/`PersistenceUncertain`; Benchmark-Zahlen gegen Logcat/Messwerte prüfen
   (synthetisch, keine Energiebehauptung).
3. **Q2/Q3:** Vollständige Mapping-Matrix gegen `GarminRealtime.kt`/`MetricCatalog` prüfen; fehlende Werte/Einheiten
   nie erfunden; Zeitbasis-/Sample-ID-Entscheidungen sind Owner-Gates (Option A bis Freigabe).
4. **Q4:** Shadow-Test ist schreibfrei; Differenzen (Ruhepuls, aktive Kalorien, Trend-Live-Stress/Intensität,
   Export-Namen/Einheiten) sind entweder dokumentiert/akzeptiert oder offen — keine stillen Gleichbehauptungen.
5. **Q5/Welle 17:** Nur Planung; Rollback-Verfügbarkeit kanonischer Daten (explizite Gerätesicht/optional
   `CanonicalEpochReadView`, kein Löschen/Umschreiben), persistente Modus-/Epochenregel ohne neue Schema-/Backup-
   Version (D5), Owner-Gates D1–D8 prüfen. Keine Welle-17-Implementierung.
6. **CI:** Exakte finale PR-Heads mit Pflichtchecks (Build/Unit/Lint/APK, dependency-review, PR-Graph) und finaler
   API-35-FULL auf exaktem Main; XML-Rohdaten auf Failures/Errors/Skips (nur die 6 bekannten Bestands-Skips) prüfen;
   Allowlists nur um die drei 16B-Klassen erweitert, keine neuen Skips/Testabschwächungen.

## 6. Offene Entscheidungen/Risiken (unverändert)

- D1 Zeitbasis (CIRQA-Realtime ohne Gerätezeitstempel; Option A Status quo), D2 Sample-ID (keine erfundene ID),
  D3 Mapping-/Consumer-/Export-Key (`calories_active_live` vs. `active_calories`, RR vs. FIT-HRV, Einheiten),
  D4 Geräteidentität/Multi-Device, D5 persistenter Modus/Epoche/Recovery, D6 hist. R1-Events/Rollback-Sichtbarkeit,
  D7 Schema-/Backup-Freigabe, D8 Hardware/Energie/Lease/Release.
- #496, #1199, #1200 bleiben offen; #1341 bleibt fachlicher Release-Blocker trotz formal geschlossenem Ticket;
  #1204/Release, AP06.07/S8 Hardware und produktive CIRQA-Umschaltung bleiben gesperrt.
