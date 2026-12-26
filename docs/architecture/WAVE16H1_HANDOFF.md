# Welle 16H.1 – Übergabe an die unabhängige Abnahme (P1-16G-1, P3-16G-6)

Stand: 2026-12-26. Auftrag: ausschließlich Welle 16H.1 (Q0–Q7): P1-16G-1 (Rollback-/Persistenzklassifikation) und
P3-16G-6 (Outcome-Partition/Konsumentenverträge) reproduzieren, beheben, abtesten und abschließend belegen. **Nicht**
Teil dieser Welle: Welle 16H.2, 16I, Welle 17, Lifecycle-P2-Fehler P2-16G-2/3/4, Produktivcutover/Release.

## 1. Ausgangs-, Referenz- und finaler Main-SHA

| Stand | SHA | Bemerkung |
|---|---|---|
| 16F-Referenz für 16G-Review (Q0) | `59ab32b1703377c5c488f4c90962aefe63eb313d` | 16F-Main vor #1414; Basis des Q0-Repro-Testbranches und des 16G-Reviewbranches `23fccd34` |
| Live-Main zu Beginn 16H.1 | `9fff26d09e8ce957a20e5f082f96aca321285dd4` | enthält #1414 (`fix: distinguish live writer queue rejection causes`), bleibt vollständig erhalten |
| Finaler Code-/Test-Main nach PR A/B | `10e5f1e42537e75f22a3dc1a822b2c0ea226a40f` | Merge PR #1416 (B) auf Merge PR #1415 (A); Grundlage der Q5/Q6/Q7-Nachweise |
| Funktions-/Handoff-Main (PR C) | `f6b84223a56ccad85769a599726bcc0911778a06` | Merge PR #1420 (C) auf `10e5f1e4`; Code-/Produktionstree identisch |
| Finaler Repository-Main nach Doku-/Fixture-Nachtrag (PR D) | Merge-SHA des Nachtrags (im Abschlussbericht Research #31) | nur `docs/architecture/WAVE16H1_HANDOFF.md` + Reihenfolge-Fix der neuen Live-Testfixture (keine Produktionsänderung); finaler FULL auf exakt diesem SHA im Abschlussbericht Research #31 |

## 2. Alle PRs aus 16H.1

| PR | Inhalt | Branch / Commits | Merge-SHA | Pflichtchecks / Nachweise |
|---|---|---|---|---|
| #1415 (A) | P1-16G-1 Rollback-/Persistenzklassifikation, technische Metadaten, Q0-Evidenz + Testallowlist | `server/wave16h1-a-rollback`: `00737e71`→`66165f27`→`171d64ab` | `917b1e2c3824ff3c4cb9b9b6e12db128d69db042` | Build/Unit/Lint/APK `52002557681` success; Dependency-Review `52002557726` success; Graph `52002557727` success; Targeted API-35 `Wave16h1OutcomeIntegrityInstrumentedTest` Run `52002553054`: XML 7/0/0/0 |
| #1416 (B) | P3-16G-6 Partitionsvalidierung, fail-closed Konsumenten, Diagnose-/Integrationstests | `server/wave16h1-b-partition`: `e38abc65`→`98436c3d`→`735982c3`→`250c54bb` | `10e5f1e42537e75f22a3dc1a822b2c0ea226a40f` | Build/Unit/Lint/APK `52005857141` success; Dependency-Review `52005857074` success; Graph `52005857086` success; JVM `Wave16h1PartitionContractTest` 5/0 im Build; API-35-Klasse final 13 Tests im finalen FULL validiert |
| #1420 (C) | Abschluss-Handoff, Q4-Matrix, Q5/Q6/Q7-Nachweise | `server/wave16h1-c-handoff` @ `73b6297f` | `f6b84223a56ccad85769a599726bcc0911778a06` | Build/Unit/Lint/APK `52009722421` success; Dependency-Review `52009722353` success; Graph `52009722385` success; lokaler Python 183 OK/Public Boundary PASS |
| D (Nachtrag) | finaler API-35-FULL/Artefakt/Dependency auf exakt finalem Main + Testfixture-Reihenfolge (keine Produktion) | `server/wave16h1-d-addendum` | Merge-SHA des Nachtrags (im Abschlussbericht Research #31) | Pflichtchecks auf exaktem Head + finaler FULL auf Merge-SHA im Abschlussbericht Research #31 |

Test-only Branches (nicht für Merge bestimmt, byteidentische Originale bzw. synthetische Messläufe):
- `server/w16h1-q0-repro` @ `ca054183` (Basis `59ab32b1`) – Q0-Reproduktion.
- `server/w16h1-orig16g` @ `29e141f5` (Basis `250c54bb`), `server/w16h1-orig16e` @ `5a699dc5`, `server/w16h1-orig16c` @ `28ca674a` – Q5-Originaltests.
- `server/w16h1-bench-baseline` @ `85b804b9` (Basis `9fff26d0`), `server/w16h1-bench-final` @ `fba49ad0` (Basis `10e5f1e4`) – Q6-Messläufe.

## 3. Q0-Referenz, Reproduktion und Evidenzsicherung

- Unveränderte 16G-Originaltestdatei `L3Wave16gReviewInstrumentedTest.kt` (681 Zeilen, 13 `@Test`) byteidentisch
  in `docs/architecture/evidence/16h1/` gesichert; SHA-256
  `81b0f1c5ef21a1ca4b0edee4d96e2b9dc6685fe17e5139a6e668702a1c23f0cb` (`SHA256SUMS`).
- Q0-Reproduktion auf unverändertem 16F-Referenzstand `59ab32b1` (Test-only-Branch `server/w16h1-q0-repro` @
  `ca054183`), Workflow-Run `51999619816` (API 35, QUICK-targeted, CLOUD):
  **13 Tests / 4 Failures / 0 Errors / 0 Skips** = 9 PASS / 4 FAIL.
- Bestätigte 4 FAILs: `bUncertainRollbackMustNotClassifyIndexedRecordAsConfirmedNotPersisted` (P1-16G-1, in Q1
  behoben) sowie die drei bekannten Lifecycle-P2-Fehler `v2QuarantineSessionMustNotOpenAdapterOrDelegateResources`,
  `v3DelegateExceptionAfterQuiescenceCallbackMustBeTerminal`,
  `v4QuiescenceStateMustNotBeCompletedBeforeReleaseFinishes` (P2-16G-2/3/4, **nicht Teil 16H.1**).
- Kein nicht belegter Datenverlust wird behauptet; die Repro zeigt die Vertrags-/Klassifikationsverletzung bei
  ungewissem Rollback, nicht einen nachgewiesenen Zeilenverlust.

## 4. Befunde, Ursachenkette und Behebung

| Befund | Ursache | Behebung in 16H.1 | Bewertung |
|---|---|---|---|
| **P1-16G-1** `uncertainReport` klassifiziert bei fehlgeschlagenem Rollback die indizierte Zeile als `StorageFailure(RECORD_OPERATION)`/bestätigt nicht persistiert | `DatabaseCanonicalObservationStore.appendAtomic` rief bei `rollbackFailure` `uncertainReport(plan,"rollback_failure",failedIndex,failedOperation)`; `CanonicalObservationWriteContract.uncertainReport` erzeugte für `failedIndex` einen record-gebundenen Fehler statt Ungewissheit; bei `insert_provenance` ist die Observation-Zeile bereits eingefügt; Rollback-Fehler war nicht als eigenständig technischer Fehler sichtbar | `uncertainReport` lässt alle **versuchten** Inserts `PersistenceUncertain` werden (nie `RolledBack`/record-`StorageFailure`), behält nicht begonnene Indizes als bestätigt `RolledBack`, bestätigte `IdenticalDuplicate`/Konflikt/Invalid unverändert; `PersistenceUncertain.causeOperation` erhält die primäre Operation; Store führt `lastAttemptedIndex`, hängt technische `rollback_failure`-/sekundäre `rollback_failure`-/`helper_close_failure`-Outcomes separat an und behält `commit_failure`. Technische Fehler zählen nie als Records | **BEHOBEN** (JVM + API-35 + 16G-B-Original PASS) |
| **P3-16G-6** Outcome-Partition nicht erzwungen/validiert; `unaccountedRecordCount` kann positiv/negativ sein | Konstruktor prüfte nur `submittedRecordCount >= 0`; kein Produktionskonsument prüfte die Partitionssumme; `recordStorageFailureCount`/Default-Submitted zählten auch record-lose `StorageFailure`; Planungs- und Ergebnisreport waren nicht fachlich getrennt | Kompatible `hasCompleteRecordPartition`/`hasConsistentResultPartition`-Prüfungen (kein Konstruktor-Bruch, kein Clamping); Produktion `recordHistoryReport` und `WearableCanonicalIntegration.completeHistory` lehnen inkonsistente Ergebnisreports fail-closed ab; neuer fester Diagnose-Code `history_invalid_report`/`InvalidReportPartition`; Planungsreport (`classify`, hypothetischer Commit) vs Ergebnisreport (nur Port-Ergebnis = Persistenznachweis) dokumentiert und getestet | **BEHOBEN** (JVM + API-35, fail-closed geprüft; 16G-A-Original bleibt als Ist-Doku des permissiven Konstruktors PASS) |
| P2-16G-2/3/4 | Lifecycle-Quarantäne/Delegate-Exception/COMPLETED-Zeitpunkt | **nicht in 16H.1 bearbeitet**; bleiben bekannte Bestandsfehler außerhalb des Auftrags | **OFFEN (außerhalb 16H.1)** |
| P3-16G-5/7/8 | FAILED-Close-Sichtbarkeit, Zeit-Evidenz-Parserprototyp, Diagnose-Durabilitätsfenster | nicht Teil 16H.1; unverändert dokumentiert | **OFFEN (außerhalb 16H.1)** |

## 5. Tatsächliche Produktionsänderungen

- **`wearable-core/src/main/kotlin/de/pulselibre/CanonicalObservationWriteContract.kt`**
  - `PersistenceUncertain` erhält optional `causeOperation: String? = null` (informativ, nie record-gebundener Verlust).
  - `defaultStorageFailureCategory`: bekannte Transaktions-/Helper-Operationen (`commit`, `commit_failure`, `rollback`,
    `rollback_failure`, `begin_transaction`, `open_or_migrate`, `storage_failure`, `helper_close_failure`, `closed`)
    haben Vorrang vor dem Index-Fallback; technische Fehler bleiben `record == null`/`category != RECORD_OPERATION`.
  - `defaultSubmittedRecordCount` zählt nur record-gebundene Outcomes; `recordStorageFailureCount` nur
    `StorageFailure(record != null, category == RECORD_OPERATION)`.
  - `uncertainReport(..., firstUnattemptedIndex: Int? = failedIndex?.plus(1))`: versuchte Inserted → `PersistenceUncertain`
    (mit `causeOperation` am primären Index bzw. bei transaktionsweitem Fehler an allen), nicht begonnene Inserted →
    `RolledBack`; übrige Outcomes unverändert; transaktionsweiter Primärfehler bleibt als technischer `StorageFailure`
    (`record == null`) erhalten.
  - `hasCompleteRecordPartition` (recordOutcome == accounted == submitted, `unaccounted == 0`, Record-/Technik-Bindung
    von `StorageFailure` konsistent) und `hasConsistentResultPartition`
    (`submitted == persisted + identicalDuplicate + confirmedNotPersisted + persistenceUncertain`, committed nur ohne
    rollbackbedürftige Outcomes/Cancel, non-committed ohne `Inserted`) – reine Prüfungen ohne Exception/Clamping.
  - KDoc trennt Planungsreport (`classify`: hypothetischer Commit) vom Ergebnisreport eines Write-Ports.
- **`app/src/main/java/de/pulselibre/DatabaseCanonicalObservationStore.kt`**
  - `appendAtomic`: `lastAttemptedIndex`, `uncertainReport(firstUnattemptedIndex = lastAttemptedIndex + 1)` bei
    Rollback-Fehler; technische Outcome-Fabrik `withTechnicalFailure`; bei Commit-Fehler mit zusätzlichem
    Rollback-Fehler wird `rollback_failure` als sekundärer technischer Fehler erhalten; Rollback-Pfad fügt
    `rollback_failure` (TRANSACTION) technisch hinzu; Helper-Retire-Fehler bleibt separat; frühe Fehlerpfade
    (`insert`/`insert_provenance == -1`) behalten `failedIndex`/`failedOperation` für Rollback-Fehler.
  - `appendOne`: record-gebundene Fehler tragen ihr `record` (Insert/Provenance/Write); technische Fehler
    (`commit`, `closed`, `open_or_write`) sind `StorageFailure(null, ...)`; `PersistenceUncertain` trägt
    `causeOperation` (bei Helper-Fehler Primäroperation zuerst).
  - Neuer ausschließlich testinterner Seam `rollbackEndTransactionForTest: ((SQLiteDatabase) -> Unit)? = null`
    (produktiv null) an der bestehenden Rollback-Cleanup-Grenze; keine Änderung an Transaktionsatomarität,
    Teilcommits, Retries, Recovery, Schema, Backup v22, R1-Recorder oder FIT-Pfad.
- **`app/src/main/java/de/pulselibre/WearableCanonicalDiagnostics.kt`**
  - Fester neuer Counter/Fehlercode/Label `history_invalid_report`/`InvalidReportPartition`/„History ungültiger Report“
    (COUNTERS jetzt 40, weiterhin ≤ 40-er-Grenze).
  - `recordHistoryReport` prüft `report.hasConsistentResultPartition` vor jeder Erfolgs-/Zählerlogik; ungültige
    Reports erhöhen nur `history_invalid_report`, nie `history_committed`, nie `history_uncommitted_records`.
  - `history_uncommitted_records` bleibt dokumentiert `confirmedNotPersistedCount + persistenceUncertainCount`
    (bestätigte Nichtpersistenz + Ungewissheit; keine falsche Verlustbehauptung, technische Fehler und
    Identical-Duplicates zählen nicht).
- **`app/src/main/java/de/pulselibre/WearableCanonicalIntegration.kt`**
  - `completeHistory` lehnt Reports ohne konsistente Ergebnispartition fail-closed ab: kein History-Observer-Event,
    kein `Completed`-Forward, Diagnose `history_invalid_report`, Pending-Discard-Zähler, Forward
    `Failed(HISTORICAL_SYNC, STORAGE, "canonical_history_result_invalid")`.
- **Keine Änderung** an `CirqaDatabase`-Schema, `DatabaseBackup` v22, produktivem R1-Recorder/Queue,
  Recorder-Batch-Transaktionen, FIT-Pfad, medizinischen Regeln, Reader-/Export-Semantik, Recovery-Lease/Hardware,
  Release-Gates, Gamification. Keine neuen Hintergrunddienste, Retries, synchronen Disk-I/Os oder Änderung der
  unflushed-Durabilitätsgrenze.

## 6. Outcome-, Partition- und Konsumentenvertrag (Q1–Q3)

- Zustände klar getrennt: bestätigt neu persistiert (`committed && Inserted`), bestätigt identisches Duplikat,
  bestätigt nicht durch diesen Vorgang persistiert (Konflikt/Invalid/`RolledBack`/record-gebundener
  `StorageFailure(RECORD_OPERATION)`), ungewiss (`PersistenceUncertain`), technischer Transaktions-/Lifecycle-Fehler
  (`StorageFailure(record == null, category != RECORD_OPERATION)` in `technicalFailures`-Views).
- `submittedRecordCount = persistedCount + identicalDuplicateCount + confirmedNotPersistedCount +
  persistenceUncertainCount` für jeden konsistenten Ergebnisreport; technische Fehler stehen separat in `outcomes`
  und ändern weder `submittedRecordCount` noch Record-Zähler.
- Versuchte vs. nicht begonnene Writes: Store verfolgt den letzten versuchten Insert-Index; fehlgeschlagener Rollback
  macht nur versuchte Inserts ungewiss, spätere nie gestartete bleiben bestätigt `RolledBack`; bereits bestätigte
  Duplikate/Konflikte/Invalids bleiben unverändert.
- Konsumenten-Audit Produktion: `WearableCanonicalDiagnostics.recordHistoryReport` (Diagnose/Formatierung),
  `WearableCanonicalIntegration.completeHistory` (History-Observer, Forward/Status, Pending-Discard),
  `WearableCanonicalIntegration.persistLive`/`recordLiveOutcome` (Live-Observer, typisierte Outcomes),
  `DiagnosticsCollector` (nur bestehende Flush-/Summary-Pfade) – keine weiteren Produktionskonsumenten von
  `CanonicalObservationWriteReport`-Feldern gefunden. Keine personenbezogenen Daten/Messwerte in Diagnosen,
  feste Codes/Typen; keine neuen Retries/Flush-/Durabilitätsänderungen.
- API-Kompatibilität: Konstruktor-/`copy()`-Semantik bleibt quellkompatibel (kein Werfen/Clamping); ungültige
  Partitionen werden über die expliziten Prüfproperties erkannt und von Produktionskonsumenten fail-closed abgelehnt.
  Eine strikte Typentrennung `Plan`/`Result` oder ein werfender Konstruktor wäre eine größere Breaking-API-Änderung
  und wurde bewusst nicht eingeführt (kleine kompatible Lösung); als optionale Folgeentscheidung dokumentiert.

## 7. Testmatrix A–R (Q4, JVM + API-35, echte SQLite wo möglich, Fehlergrenzen markiert)

| Punkt | Szenario | Nachweis (JVM `wearable-core` / API-35 `app`) | Ergebnis |
|---|---|---|---|
| A | Erfolg | `Wave16h1OutcomeContractTest`, `Wave16h1PartitionContractTest`; `Wave16h1OutcomeIntegrityInstrumentedTest.success...`/Store-Real-SQLite | PASS (JVM Build grün; API-35 im finalen FULL) |
| B | Duplikate (IdenticalDuplicate) | `Wave16f4OutcomeReviewTest`, `Wave16h1PartitionContractTest`; API-35 `success...`, `cancelled...` | PASS |
| C | Konflikt | `Wave16h1OutcomeContractTest`; API-35 `success...` (echte SQLite + Constraint) | PASS |
| D | Invalid | `Wave16h1OutcomeContractTest`; API-35 `success...` (blank deviceId) | PASS |
| E | Schreibfehler mit bestätigtem Rollback | API-35 `observationInsertFailureWithConfirmedRollback...`, `provenanceInsertFailureAfterObservationInsertWithConfirmedRollback...`; `CanonicalObservationStoreInstrumentedTest` | PASS |
| F | Schreibfehler mit unklarem Rollback | API-35 `provenanceFailureWithRollbackFailure...`, `observationInsertFailureWithRollbackFailure...` (injizierter Rollback-Seam nach tatsächlichem Rollback, klar synthetisch) | PASS |
| G | Observation-Insert-Fehler | API-35 beide Observation-Insert-Fälle (bestätigt/ungewiss); echte SQLite-Trigger | PASS |
| H | Provenance-Insert-Fehler nach Observation-Insert | API-35 beide Provenance-Fälle; Observation+Provenance atomar, 0 Zeilen/Provenienz bei bestätigtem Rollback | PASS |
| I | Commit-Fehler mit bestätigtem Rollback | API-35 `commitFailureWithProvenRollback...` (echter SQLite DEFERRABLE-FK-Commit-Fehler); Bestandstests `actualSqliteCommitFailure...` | PASS |
| J | Commit-Fehler mit unklarem Zustand | API-35 `ambiguousCommitFailure...` (injizierte Exception nach echtem Commit, synthetischer Seam); Zeilen sichtbar, 2 ungewiss, 0 bestätigter Verlust | PASS |
| K | Kombinierter Transaktions-/Helper-Close-Fehler | API-35 `combinedRollbackAndHelperCloseFailure...`, `multipleTechnicalFailures...`; 16G-Original `combinedCommitAndHelperRetireFailure...` | PASS |
| L | Mehrere technische Fehler bei gleicher Record-Anzahl | API-35 `multipleTechnicalFailures...` (3 Records + 2 technische Outcomes = 5 Outcomes, Record-Zähler 3) | PASS |
| M | Gemischter Batch | API-35 `successDuplicateConflictInvalidAndMixedBatch...` (Erfolg+Duplikate, Konflikt+Rollback, Invalid, gemischter Konflikt-Batch) | PASS |
| N | Cancellation | API-35 `cancelledHistoryImportsKeepConfirmedRolledBackPartition`; bestehender Cancel-Test | PASS |
| O | Ungültige Partition per Konstruktion/`copy()` | JVM `Wave16h1PartitionContractTest` (unaccounted ±1, recordloser Record-Fehler, technischer Fehler mit Record, geplanter Insert non-committed, committed mit Ungewissheit, copy-Varianten); API-35 `invalidReportPartitionsFromConstructorAndCopyAreRejectedByDiagnostics` + `invalidHistoryReportFromPortFailsClosed...` | PASS |
| P | Diagnosezählung | API-35 `invalidReportPartitions...` (history_invalid_report, keine Record-Zähler), `Wave16f3OutcomeDiagnosticsInstrumentedTest` 8 Bestandstests, `Wave16dDiagnosticsPersistenceInstrumentedTest` | PASS |
| Q | Primäre Fehlerursache | JVM `Wave16h1OutcomeContractTest.transactionLevelCommitFailure...`; API-35 `PersistenceUncertain.causeOperation=insert_provenance/insert/commit` in F/H/J; technische Liste `[rollback_failure, helper_close_failure]` | PASS |
| R | Live-Write-Vertrag | API-35 `liveWriteContractSeparatesRecordFailuresTechnicalFailuresAndUncertainty` (Insert/Duplicate/Conflict/Invalid, recordgebundener Provenance-Fehler, technischer Commit-Fehler, ungewisser Rollback mit causeOperation); `WearableCanonicalIntegrationInstrumentedTest` | PASS (Fixture-Fix `250c54bb`; finale Live-Fixture-Reihenfolge in PR D ohne Produktionsänderung, finaler FULL) |

## 8. Q5 – Originaltests und Regressionen

- **16G-Original (13 Tests, byteidentisch SHA `81b0f1c5…`)** auf Test-only `server/w16h1-orig16g` @ `29e141f5`
  (Basis finaler Code-/Testtree `250c54bb`), Run **`52005962342`**: XML **13 Tests / 3 Failures / 0 Errors /
  0 Skipped** = **10 PASS / 3 FAIL**. PASS u. a. `bUncertainRollbackMustNotClassifyIndexedRecordAsConfirmedNotPersisted`,
  `aOutcomePartitionIsNotEnforcedByConstructor` (permissiver Konstruktor), `combinedCommitAndHelperRetireFailure...`,
  `realCommitErrorRollsBackAndRetiresHelperBeforeNextWrite`, V1-Doku, V3-Callback-Exception, V4-Timeout-Race,
  Reentrant-Close, D, C. Die 3 FAILs sind exakt die bekannten Lifecycle-P2-Fehler
  `v2QuarantineSessionMustNotOpenAdapterOrDelegateResources`, `v3DelegateExceptionAfterQuiescenceCallbackMustBeTerminal`,
  `v4QuiescenceStateMustNotBeCompletedBeforeReleaseFinishes`; **keine neuen Fehler**, nicht in 16H.1 zu beheben.
- **16E-Original (8 Tests, byteidentisch SHA `c2d758f2…`)** Test-only `server/w16h1-orig16e` @ `5a699dc5`, Run
  **`52005964847`**: XML **8/0/0/0**.
- **16C-Original (16 Tests, byteidentisch SHA `922a7d12…`)** Test-only `server/w16h1-orig16c` @ `28ca674a`, Run
  **`52005967857`**: XML **16 Tests / 4 Failures / 0 Errors / 0 Skipped** = 12 PASS + die 4 genehmigten
  Q2/Q4-Ownership-Abweichungen (`sameExternalPortForLiveAndHistoryClosesExactlyOnce`,
  `recorderCloseFailureIsRetainedAndBlocksReopen`, `delegateCloseFailureIsPreservedWhenPortCloseAlsoFails`,
  `closeWhenQuiescentDelegateThrowMustStillReleaseSession`); 0 unerwartete Fehler.
- **Aktive `Wave16f1LifecycleContractInstrumentedTest` 16/16:** Targeted CLOUD-Lauf `52008537244` auf Main `10e5f1e4` (Head `10e5f1e4`) success, XML **16/0/0/0** (0 Errors/Skips); im finalen FULL zusätzlich enthalten.
- **Regressionen Outcome/Diagnostics/COMMIT/Rollback/Storage/Mixed-Load:** der finale API-35-FULL auf finalem
  Main umfasst u. a. `Wave16f3OutcomeDiagnosticsInstrumentedTest` (8), `Wave16dDiagnosticsPersistenceInstrumentedTest`
  (5), `CanonicalObservationStoreInstrumentedTest`, `Wave16h1OutcomeIntegrityInstrumentedTest` (13) und
  `WriteGateMixedLoadInstrumentedTest`; exakte XML-/Run-Zählung siehe §11/Abschlussbericht Research #31.
- Die absichtlich fehlschlagenden Review-/Originaltests bleiben ausschließlich auf separaten Test-only-Branches;
  keine Testentfernung, keine neuen Skips, keine Allowlist-Entfernung.

## 9. Q6 – Performance-Rohdaten (3 Wiederholungen je Szenario)

- Methode: bestehende Benchmarkklassen über die Test-only-Hülle `Wave16h1ControlledBenchmarkSuiteInstrumentedTest`
  (nicht gemergt), synthetische isolierte SQLite-/Preferences-Wurzeln im API-35-Emulator (CLOUD); keine Hardware-/
  Energiebehauptung. Baseline: `server/w16h1-bench-baseline` @ `85b804b9` auf `9fff26d0`, Run **`52003460244`**
  (XML 4/0/0/0). Final: `server/w16h1-bench-final` @ `fba49ad0` auf `10e5f1e4`, Run **`52007557955`**
  (XML 4/0/0/0). Je Szenario 3 Wiederholungen (teilweise interne 3er-Wiederholung der bestehenden Klasse);
  Median [min–max], rohe Laufzeit inkl. Hostvarianz.
**Finaler Lauf `52007557955` (Head `fba49ad0` auf Code-Main `10e5f1e4`) – Median [min–max] über 3 Wiederholungen, Baseline `52003460244` (`9fff26d0`) → Final (`10e5f1e4`):**

- **Live 1k (`W16B_HELPER_BENCH`)**: new_owner totalMs 1291,77 [1251,37–1333,30] → 723,40 [720,12–749,59]; obs/s 774,1 → 1382,4; p50/p95/p99 ms 1,13/1,87/3,02 → 0,62/1,00/1,75; CPU ms 1312 → 753; GC count/ms 3/56 → 3/52; retained/peakDelta Bytes 110.592–208.896/9.265.152 → 102.400–147.456/9.265.152; Helper-Opens/Closes 1/1 → 1/1. old_per_call 9568,64 → 5601,82 ms (Opens/Closes 1000/1000). **Live 10k (`L3_16C_LIVE10K`)**: new_owner totalMs 11634,53 [11632,35–11717,73] → 6648,65 [6617,63–6699,49]; obs/s 859,5 → 1504,1; p50/p95/p99/max ms 1,06/1,78/2,71/23,72 → 0,60/0,92/1,67/13,86; CPU ms 11800 → 6939; GC 19/519 → 19/463; retained/peakDelta Bytes 643.072/16.961.536 → 569.344/17.076.224; peakWAL 444.992 B unverändert; Opens/Closes 1/1. old_per_call 93.197,95 → 55.191,51 ms (10.000/10.000).
- **Atomare History-Importe (`W16A_HISTORY_PROFILE`, 3 interne/explizite Reps)**: 5k completeMs 519,55 [494,46–566,82] → 218,66 [186,91–287,67]; 25k 2386,63 [2362,55–2400,13] → 893,67 [890,88–908,75]; 50k 4772,18 [4754,87–4840,03] → 1771,31 [1754,02–1837,92]; 100k 9587,90 [9581,75–9795,05] → 3547,86 [3513,55–3698,29]. commitPhaseMs 9,72/35,77/70,72/138,04 → 6,73/21,97/44,04/82,59; emitMs 70,3/127,8/256,8/502,1 → 45,5/110,8/200,7/400,8; Gate-Hold jeweils nahe completeMs (100k 9511,47 → 3444,51); retainedBufferBytes 770.048/3.751.936/7.512.064/14.852.096 unverändert; sampledPeakDelta 5k 3,97M→4,10M, 25k 14,64M→15,43M, 50k 28,35M→28,86M, 100k 51,19M→50,67M; GC count/ms 5k 2/18→2/13, 25k 5/77→5/71, 50k 8/163→8/143, 100k 10/336→10/242; blocking GC je 2. Diagnose 10k Events: recordMs 28,56 [14,71–46,26] → 18,11 [7,48–35,76], recordPerEventUs 2,86 → 1,81, flushMs 1,56 → 0,98 (jeweils single coalesced Flush, keine synchrone Persistenz pro Event).
- **Realistische Mischlast (`W16A_LIVE_DURING_HISTORY` 50k History + 40 Live-Angebote)**: historyElapsedMs 6709,20 → 3724,30; accepted/persisted 40/40 → 40/40; rejected/failed 0/0 → 0/0; peakQueue 40/maxQueue 64 unverändert; 0 stille Verluste/Duplikate. **Überlast-Queue (`WRITEGATE_MIXED_LOAD` 10k Angebote)**: accepted 6268 [6016–6295] → 9119 [8781–9126]; rejected 3732 [3705–3984] → 881 [874–1219]; persisted=accepted; failed 0/0; duplicates 0/0; historyPersisted 400, historyDuplicates 1, peakQueue/maxQueue 64/64; backupEvents 212→304, backupMs 242,31→173,22. **Realistisches Profil (`WRITEGATE_REALISTIC_PROFILE` 40)**: accepted/persisted 40/40, rejected/failed 0/0, historyPersisted 80, backupCanonical 80, backupMs 76,0→55,0, peakQueue 1/maxQueue 64.
- **Einordnung:** Der finale Lauf lief auf einer deutlich schnelleren/anders belasteten Host-Instanz (auch unveränderte R1-/Recorder- und History-Pfade ~1,4–2,7× schneller); absolute Unterschiede sind Hostvarianz, keine bewiesene 16H.1-Beschleunigung. Innerhalb des Laufs bleiben Variantenverhältnisse und Speicher-/WAL-Größen konsistent (Helper-Reuse 1/1 vs per-call 1000/10000/50000; 0 failed/duplicates in gemischten Läufen; retained Bytes unverändert). Keine neuen Vollscans/Kopien im Erfolgspfad; keine Akku-/Hardware-/Energiebehauptung.
- Keine neuen teuren Vollscans/Kopien im Erfolgspfad: die neuen Prüfungen sind reine Report-Property-Berechnungen
  (O(outcomes) bei Konsumentenaufruf/Diagnose, kein zusätzlicher SQLite-Scan, keine Kopie im Insert-Pfad); `uncertainReport`
  und Fehlerpfade arbeiten weiterhin linear in der Batch-Größe; keine neuen Hintergrunddienste/Retries/I/O.

## 10. Diagnose-/Durabilitätsgrenzen (Q3)

- `history_uncommitted_records` zählt bestätigte Nichtpersistenz und Ungewissheit zusammen; die Bedeutung ist in
  KDoc und Handoff dokumentiert. `history_persistence_uncertain` bleibt separat sichtbar; eine ungewisse Zeile wird nie
  als bestätigter Verlust/erfolgreicher Commit klassifiziert.
- Technische Fehler erhöhen keinen Record-Zähler; `history_invalid_report` ist ein separater fester Fehlercode/Label
  ohne Record-Zählung. Formatierung über bestehende `failureLabels`/Summary, keine Rohdaten/Texte/IDs.
- Keine neue synchrone Speicherung pro Messwert, keine unbegrenzten Retries, keine neuen Hintergrunddienste,
  keine Änderung der unflushed-Durabilitätsgrenze (unflushed Events bleiben bei Prozess-Kill verloren; bounded
  Retries/Flushpunkte unverändert). `DiagnosticsCollector`/Flush/Retry-Pfade unverändert.

## 11. Q7 – Finale Pflichtchecks, FULL, Dependencies und Struktur

- **API-35-FULL auf C-Merge `f6b84223`:** Run **`52010162559`** (Build/Unit/Lint/APK success, Emulator failure):
  XML **787 Tests / 1 Failure / 0 Errors / 6 Skips**; einziger Fehler war die Reihenfolge der neuen Testfixture
  `liveWriteContractSeparatesRecordFailuresTechnicalFailuresAndUncertainty` (ein nach simuliertem Commit-Fehler
  absichtlich offener synthetischer Handle sperrte den darauffolgenden `CREATE TRIGGER` derselben Fixture:
  `SQLITE_BUSY`), **kein Produktionsfehler**. Der Fixture-Reihenfolge-Fix (Trigger vorher anlegen, ungewisses
  Rollback vor dem simulierten Commit-Fehler injizieren) ist in PR D enthalten; keine Produktionsdatei geändert.
  Der erwartete finale Zähler ist **787 Tests = 774 Bestand (inkl. #1414) + 13
  `Wave16h1OutcomeIntegrityInstrumentedTest`**, 0 Failures, 0 Errors, 6 bekannte Bestandsskips.
- **Finaler API-35-FULL auf exakt finalem D-Merge:** Run-ID/XML/Artefakt-ID im Abschlussbericht Research #31;
  erwartet/validiert 787/0/0/6 (6 bekannte Skips unverändert).
- **6 bekannte Skips unverändert:** `CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning`,
  `HistoryReadBenchmarkTest.historyReadTimings`, `Issue628S10RecoveryTest` (2), `LiveImportPipelineBenchmarkTest` (2).
- **Dependency Submission:** Main-Push/Graph auf `10e5f1e4` (`52007252311` success), auf C-Merge `f6b84223`
  Workflow-Dispatch `52010937642` success (Push ignoriert reine Docs-Änderungen); PR-Graph/Review-Checks für A/B/C/D
  grün; finale Main-Dependency-Run-ID auf D-Merge im Abschlussbericht Research #31.
- **Python-Tests:** `python3 -m unittest discover -s tools -p 'test_*.py'` **183 Tests OK** (inkl. Workflow-Struktur
  14/14) und `python3 tools/public_boundary_check.py` **PASS** lokal auf C-Branch/`10e5f1e4`; Python/Workflow-Checks
  laufen zusätzlich in jedem PR-/Full-Run.
- **Öffentliche Grenze/Regeln:** keine Secrets/PII/Health-Rohdaten in Diagnosen/Doku; keine Änderung an R1/FIT/Schema/
  Backup v22/Hardware/Lease/Recovery/Release/Gamification; #1414-Änderungen erhalten; keine Testentfernung/neue Skips.
- **Rohdaten Q6:** lokale Referenzen `/tmp/opencode/bench16h1-base.txt`, `/tmp/opencode/bench16h1-final.txt`,
  `/tmp/opencode/bench16h1-compare.txt` (synthetische Emulator-/Hostlogs, nicht als Repo-Evidenz committet).
- **Q4-API-35-Zählung:** `Wave16h1OutcomeIntegrityInstrumentedTest` 13 Tests (7 Q1 + 6 Q2/Q3); JVM neu:
  `Wave16h1OutcomeContractTest` 4, `Wave16h1PartitionContractTest` 5, `Wave16f4OutcomeReviewTest` aktualisiert (5);
  Targeted Q1-Run `52002553054` 7/0/0/0; B-Build `52005857141` inkl. JVM-Tests grün; Q5-Targeted
  `Wave16f1LifecycleContract` `52008537244` 16/0/0/0; 16G/16E/16C-Originale Runs `52005962342`/`52005964847`/`52005967857`;
  C-FULL `52010162559` 787/1 (nur Fixture-Reihenfolge, Fix PR D); finaler D-FULL im Abschlussbericht Research #31.

## 12. Sicherheitsgrenzen und Architekturstatus

- Keine produktive CIRQA-Umschaltung, keine Welle 17, keine Änderung am R1-Recorder/produktiven FIT-Pfad, keine
  Recorder-Batch-Transaktionen, keine Schema-/Backup-v22-Änderung, keine Produktionsdatenbank/Hardware/Lease-/
  Recovery-Änderung, keine medizinischen Regeln/produktive Reader-Semantik/Release, keine Gamification-Änderung.
- Architektur A–C weiterhin ja, D–E nein (CIRQA-Realpfad unverändert, 0 reale kanonische Zeilen); Cutover/Release
  nicht erreicht; D1–D8/D6-/Owner-Entscheidungen offen (D6-Sichtbarkeitsanforderung unverändert verbindlich);
  #1341 bleibt Release-Blocker; #1204/AP06.07/S8 gesperrt; P2-16G-2/3/4 und P3-16G-5/7/8 außerhalb 16H.1 offen.

## 13. Offene Risiken, Annahmen und Grenzen

- Rollback-Fehler sind auf Android/SQLite nicht deterministisch natürlich injizierbar; F/J nutzen den klar
  gekennzeichneten testinternen Seam an der tatsächlichen EndTransaction-Grenze (produktiv null) und einen echten
  COMMIT-Fehler via DEFERRABLE-FK-Trigger. Der Seam ändert keine Produktionssemantik.
- P1-16G-1/P3-16G-6 sind behoben; die 3 Lifecycle-P2-Fehler (V2/V3/V4) bleiben als bekannte, nicht in 16H.1 zu
  behebende Fehler bestehen. Die 16G-Gesamtabnahme „Welle 16F nicht bestanden“ bleibt bis zur separaten Lifecycle-
  Nachbesserung/Neubewertung gültig; 16H.1 behauptet keine vollständige Abnahme der Welle 16/Release.
- Benchmarkzahlen sind Emulator-/Hostabhängig (frühere Läufe zeigten 1,4–2,9× Hostvarianz auf unveränderten Pfaden);
  keine Akku-/Hardware-/Feldbehauptung. Keine Produktivdaten/Health-Daten verwendet.
- Eine strikte Trennung von Planungs- und Ergebnisreport-Typen bzw. ein werfender Konstruktor bleibt eine optionale
  größere API-Änderung (nicht in 16H.1); aktuelle Lösung ist kompatibel und fail-closed an den Produktionsgrenzen.

## 14. DECISION_REQUEST

- Kein blockierender DECISION_REQUEST für 16H.1: P1-16G-1/P3-16G-6 waren eindeutig beauftragt und sind behoben.
- Weiter offen (nicht durch 16H.1 zu entscheiden): V1/V2-Quarantäne-API, B-alt/Outcome-Vertrag sind mit 16H.1 Q1/Q2
  adressiert, aber die Lifecycle-P2-Fixes P2-16G-2/3/4 sowie P3-16G-5/7/8 benötigen separate Wellen/Freigaben;
  D1–D8, `CanonicalEpochReadView`/Cutover, #1341-Feldabnahme, #1204/AP06.07/S8 bleiben Owner-/Release-Gates.
  Optionale Folgeentscheidung: strengere Plan/Result-Typentrennung oder werfender Report-Konstruktor (Breaking-API).

## 15. SAFE_NEXT

- Keine Welle 16H.2, 16I oder Welle 17 beginnen; keine Produktivumschaltung/Release; keine Hardware-/Produktivdaten-
  oder Lease-/Recovery-Aktion.
- Nächster zulässiger Schritt nach unabhängiger Prüfung: separate Lifecycle-P2-Fixwelle (P2-16G-2/3/4) und
  Owner-Entscheidungen D1–D8/#1341/#1204 gemäß bestehender Gates; 16H.1-Ergebnisse in Research #31 und Tickets
  #496/#1199/#1200 referenzieren, Tickets offen lassen.
