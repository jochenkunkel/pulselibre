# Welle 16J – Übergabe an Welle 16K

Stand: 2026-12-28. Auftrag: W3-Transaktionsklassifikation und W8-Cleanup-Fail-Closed reproduzieren,
getrennt beheben, regulär integrieren und auf dem exakten integrierten Main nachweisen. Keine
produktive CIRQA-Umschaltung, keine Welle 17, keine R1-/FIT-/Schema-/Backup-v22-/Hardware-/Lease-/
Recovery-/Release-Aktion. Tickets bleiben offen; dies ist keine unabhängige 16K-Abnahme.

## 1. Ausgangs- und finale Main-SHAs

| Stand | SHA | Bemerkung |
|---|---|---|
| Live-Main zu Beginn | `0a50a492368c000d977065384f72f480fb693842` | Merge PR #1426 (W16H.2 Doku-Nachtrag); Integrationsbasis |
| W3-PR #1432, erwarteter/geprüfter Head | `e35e3853ff8f0f2b7339707c0b4e355b6d695cff` | enthält Fix, Successor und neue `appendOne`-Rollback-/Helper-Close-Regression |
| Merge PR #1432 | `9054c12a9fbdc9acfffb5f2754a739f7965e1d85` | regulärer Merge-Commit auf `0a50a492` |
| W8-PR #1433, ursprünglicher Head | `1430175e059f19fdb10256bb34030accfd306735` | Fix + Successor; auf aktuellem Main geprüft |
| W8-PR #1433, aktualisierter Head | `3a1ff7c83b365014320f2e226b033118554d5834` | regulärer Branch-Update-Merge von `main` (`9054c12a`), kein Force-Push |
| **Integrierter Code-/Test-Main** | **`b07fe86f31823d3407b0f0f61acaa62882a3ed08`** | Merge PR #1433 auf `9054c12a`; exakter SHA für FULL, Dependency Submission und lokale Prüfungen |
| Handoff-Doku (dieser PR) | docs-only Branch `server/wave16j-handoff` | Code-/Testtree identisch zu `b07fe86f`; Merge-SHA im Research-#31-Abschlussbericht |

## 2. PRs, Commits und Integration

| PR | Inhalt | Head / Merge | Pflichtchecks und Nachweise |
|---|---|---|---|
| #1432 (W3) | `DatabaseCanonicalObservationStore.kt`: BEGIN-Lock als recordloser technischer Fehler; Insert-/Provenance- und COMMIT-Klassifikation erhalten. Tests: `Wave16jW3TransactionFailureClassificationInstrumentedTest` (3), `Wave16h1OutcomeIntegrityInstrumentedTest` +1 Regression (14). | Head `e35e3853ff8f0f2b7339707c0b4e355b6d695cff` → Merge `9054c12a9fbdc9acfffb5f2754a739f7965e1d85` | Android QUICK `52188785519` success; Dependency Review `52188785518` success; PR Dependency Graph `52188785485` success; API-35 im PR-QUICK erwartungsgemäß skipped. Neuer H1-Target `52188804487`: XML 14/0/0/0, Artefakt `18008905202`. |
| #1433 (W8) | `WearableCanonicalIntegration.kt`: fehlgeschlagenes Close einer spät geöffneten/abgebrochenen Admission wird terminal `FAILED`, Primärfehler und suppressed Sekundärfehler bleiben erhalten, kein Reopen, Ownership unverändert. Test: `Wave16jW8CleanupFailClosedInstrumentedTest` (2). | Ursprünglich `1430175e059f19fdb10256bb34030accfd306735`; nach regulärem Update `3a1ff7c83b365014320f2e226b033118554d5834` → Merge `b07fe86f31823d3407b0f0f61acaa62882a3ed08` | Am ursprünglichen Head: Android QUICK `52184082555`, Dependency Review `52184082419`, Graph `52184082405` success. Nach Branch-Update auf `3a1ff7c8`: Android QUICK `52192548699`, Dependency Review `52192548710`, Graph `52192548744` success; API-35 im PR-QUICK jeweils skipped. W8-Target `52183241607`: XML 2/0/0/0, Artefakt `18004269074`; Lifecycle-Target auf exaktem PR-Head `52186863881`: 11/0/0/0, Artefakt `18006492965`. |

Branch Protection auf `main` war `strict` mit drei verpflichtenden Checks (`Build, Unit-Tests, Lint, APK`,
`dependency-review`, `Generate Gradle dependency graph (PR)`); keine required Reviews. Beide PRs waren
`CLEAN`/`MERGEABLE`. Die Owner-Freigabe zur regulären Integration von #1432/#1433 wurde am 28.12.2026
erteilt. Es wurde weder Branch Protection umgangen noch force-gepusht.

Die PR-Diffs enthielten keine Änderungen an `.github/workflows/android.yml` oder
`.github/scripts/run-android-instrumentation.sh`; bestehende CI-Allowlists und fremde offene
Workflow-/Gamification-Änderungen blieben unangetastet. Der W3-PR berührt drei Dateien
(`DatabaseCanonicalObservationStore.kt`, W3-Successor, `Wave16h1OutcomeIntegrityInstrumentedTest.kt`);
der W8-PR berührt zwei Dateien (`WearableCanonicalIntegration.kt`, W8-Successor). Die Diffs überlappen
sich nicht. Das Branch-Update von #1433 fügte ausschließlich die bereits gemergten W3-Änderungen hinzu;
gegenüber `b07fe86f` enthält `main` insgesamt nur diese fünf Dateien.

## 3. Befundmatrix und Behebung

| Befund | Ursache / Korrektur | Nachweis |
|---|---|---|
| W3 BEGIN | Konkurrierender SQLite-Writer-Lock ließ `beginTransaction()` fehlschlagen; der Fehler wurde dem ersten Record-Insert als `StorageFailure(index=0, record=..., operation="insert", category=RECORD_OPERATION)` zugeordnet. Der Store führt den Zustand jetzt vor dem Insert als `begin_transaction` und klassifiziert einen Body-Fehler dieser Phase als recordlose technische `TRANSACTION`-Verletzung (`index=null`, `record=null`). | `Wave16jW3TransactionFailureClassificationInstrumentedTest.transactionBeginLockFailureHasNoRecordIdentity`; FULL PASS |
| W3 Insert | Provenance-Insertfehler bleibt an den betroffenen Record gebunden (`index=0`, `record.sampleId`, `insert_provenance`, `RECORD_OPERATION`), Observation-/Provenance-Rollback bleibt atomar. | `provenanceInsertFailureRemainsBoundToItsRecord`; FULL PASS |
| W3 COMMIT | Echter deferred-FK-Commitfehler bleibt recordlos (`index=null`, `record=null`, `operation="commit"`, `TRANSACTION`) und wird nicht als Recordfehler ausgegeben. | `deferredForeignKeyCommitFailureIsTechnicalAndRecordless`; FULL PASS |
| W3 Rollback/Helper-Close | `appendOne`-Rollback- und Helper-Close-Fehler bleiben `PersistenceUncertain` mit Ursache (`rollback_failure` / `helper_close_failure`, `causeOperation=insert_provenance` bzw. `commit`), erzeugen keine Zeile und sind in der Live-Diagnose als `live_persistence_uncertain` sichtbar. | `Wave16h1OutcomeIntegrityInstrumentedTest.appendOneRollbackAndHelperCloseFailuresRemainUncertainAndObservable`; FULL PASS |
| W8 Cleanup-Fail-Closed | Schlägt das Schließen einer während einer laufenden Open-Admission geöffneten Adapter-Session fehl, wird dieser Fehler terminal wirksam; der Recorder bleibt `FAILED` und rotiert/öffnet keine eigenen Ports erneut. | `Wave16jW8CleanupFailClosedInstrumentedTest.explicitCloseRaceCleanupFailureIsTerminalAndNeverReopens`; FULL PASS |
| W8 Primär-/Sekundärfehler | Existiert bereits ein terminaler Fehler, bleibt er primär; der späte Cleanup-Fehler wird als suppressed erhalten. Die späte Session wird genau einmal geschlossen, der eigene History-Store genau einmal zum Close aufgefordert, externe Ports bleiben offen; spätere Opens liefern einen rejected Wrapper ohne Adapteraufruf. | `lateCleanupFailureIsSuppressedUnderEarlierDelegateFailure`; FULL PASS |
| Originaltests | Die unveränderten 16I-Originale bleiben erhalten. Die W3-Originalassertion dokumentiert die alte Fehlklassifikation; die W8-Ausgangsdatei enthält die alte `CLOSED`-/kein-Terminalfehler-Erwartung und war die bekannte Baseline-Failure. Korrigierte Erwartungen stehen ausschließlich in getrennten Successor-Tests; nichts wurde abgeschwächt oder entfernt. | Baseline-/Successor-Nachweise in §4 |

Produktionsänderungen insgesamt: `DatabaseCanonicalObservationStore.kt` (W3) und
`WearableCanonicalIntegration.kt` (W8), plus Tests. Keine Änderung an Schema, Backup v22, R1-/FIT-Pfad,
Recovery-/Lease-Logik, Medizinregeln, Gamification oder Release-Gates.

## 4. Q1/Q2 – Nachweise vor der Integration

Alle Instrumentierungsergebnisse sind als `Tests/Failures/Errors/Skipped` angegeben.

- **W3-Baseline `52175019377`**, Head `59c087ced3e7dc3747bfc6377f38ef284a562eab`:
  `Wave16iFinalAcceptanceInstrumentedTest` **14/0/0/0**, Artefakt `18002402187`. Der Lauf bestätigte
  die damalige Originalerwartung an die falsche W3-Klassifikation.
- **W8-Baseline `52175022436`**, derselbe Head: `Wave16i1LifecycleWatchpointsInstrumentedTest`
  **19/1/0/0**, Artefakt `18003170292`; einzige Failure `w8CleanupFailureDuringAbortedAdmissionMustNotReopen`.
- **W3-Successor `52182911317`**, Quellcommit `84a30a28d6b782a88574dd5026922d1579659ece`:
  `Wave16jW3TransactionFailureClassificationInstrumentedTest` **3/0/0/0**, Artefakt `18006061326`.
- **W8-Successor `52183241607`**, Quellcommit `7fc78f8b4365e23848fbb346929b17fe5837eef5`:
  `Wave16jW8CleanupFailClosedInstrumentedTest` **2/0/0/0**, Artefakt `18004269074`.
- **W3 neue Regression auf exaktem PR-Head `e35e3853`:** Run `52188804487`,
  `Wave16h1OutcomeIntegrityInstrumentedTest` **14/0/0/0**, Artefakt `18008905202`; der neue Test
  `appendOneRollbackAndHelperCloseFailuresRemainUncertainAndObservable` ist im XML enthalten und PASS.
- **W8-Lifecycle-Regression auf exaktem PR-Head `1430175e`:** Run `52186863881`,
  `Wave16h2QuiescenceLifecycleInstrumentedTest` **11/0/0/0**, Artefakt `18006492965`.

## 5. Q3 – Integrierter Nachweis auf `b07fe86f`

### 5.1 Pflichtläufe auf dem exakten Main

- **API-35-FULL `52193221038`** auf `b07fe86f31823d3407b0f0f61acaa62882a3ed08`,
  Event `workflow_dispatch`, Status `completed/success`, 2026-12-28T00:12:49Z bis 00:39:22Z.
  - Job `Build, Unit-Tests, Lint, APK` (`161397603581`): success; beinhaltet Build, Unit-Tests,
    Lint/Test-APK, Public-Boundary-Schritt, Python-Regressionstests und Artefakt-Upload.
  - Job `Emulator-Instrumentationstests (API 35)` (`161400217026`): success.
  - XML `outputs/androidTest-results/connected/debug/TEST-test(AVD) - 15.xml`:
    **809 Tests / 0 Failures / 0 Errors / 6 Skipped**, 192 Testsuites, Timestamp `2026-12-28T00:38:38`.
  - Artefakte: `pulselibre-instrumentation-coverage` `18010980624`,
    `pulselibre-combined-jacoco` `18009199018`, `pulselibre-jvm-jacoco` `18009253637`,
    `pulselibre-signed-release-update-apk` `18009293472` (alle unexpired).
- **Main-QUICK `52193202151`** auf `b07fe86f`: success (Push-Trigger; API-35 dort erwartungsgemäß
  skipped, kein FULL-Ersatz).
- **Dependency Submission `52193202144`** auf `b07fe86f`: `Gradle Dependency Submission`,
  Push-Trigger, `completed/success`, 2026-12-28T00:12:40Z bis 00:13:27Z.
- Zusätzlich bestand `9054c12a` (nach #1432) Push-QUICK `52192501878` und Dependency Submission
  `52192501906`; finale Nachweise beziehen sich auf `b07fe86f`.

### 5.2 Vollständige Skip-Auswertung (6, keine neuen Skips)

1. `CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning` – bestehende
   Bluetooth-`Assume`-Umgebungsbedingung des Emulators.
2. `Issue628S10RecoveryTest.restoredS10SnapshotAcceptsV3ReimportWithoutChangingExistingRows` –
   private S10-Fixture-/Backup-Argumente nicht übergeben.
3. `Issue628S10RecoveryTest.recoveredS10FilesPersistAndReimportIdempotently` – private
   S10-Fixture-Argumente nicht übergeben.
4. `HistoryReadBenchmarkTest.historyReadTimings` – opt-in Benchmark-Argumente fehlen.
5. `LiveImportPipelineBenchmarkTest.smallFitQueueBatchThroughput` – opt-in Benchmark-Argumente fehlen.
6. `LiveImportPipelineBenchmarkTest.liveEventPersistenceDuringPausedFitQueueImport` – opt-in
   Benchmark-Argumente fehlen.

Es gibt keine Failures oder Errors; die Skip-Menge entspricht der bestehenden Umgebungs-/Opt-in-Gruppe
(1× Bluetooth, 2× private S10, 3× Benchmark-Argumente) und enthält keine W3/W8-/Store-/Lifecycle-Skips.

### 5.3 Relevante Instrumentierungs-Suiten im FULL

| Klasse | Tests | Failures/Errors/Skips |
|---|---:|---:|
| `Wave16jW3TransactionFailureClassificationInstrumentedTest` | 3 | 0/0/0 |
| `Wave16jW8CleanupFailClosedInstrumentedTest` | 2 | 0/0/0 |
| `Wave16h1OutcomeIntegrityInstrumentedTest` | 14 | 0/0/0 |
| `Wave16h2QuiescenceLifecycleInstrumentedTest` | 11 | 0/0/0 |
| `Wave16h2TerminalAdmissionInstrumentedTest` | 5 | 0/0/0 |
| `Wave16f1LifecycleContractInstrumentedTest` | 16 | 0/0/0 |
| `Wave16f1OwnerContractInstrumentedTest` | 10 | 0/0/0 |
| `Wave16f2TerminalQuiescenceInstrumentedTest` | 14 | 0/0/0 |
| `Wave16f2GenerationRetentionInstrumentedTest` | 4 | 0/0/0 |
| `Wave16f1ReentrantLifecycleInstrumentedTest` | 14 | 0/0/0 |
| `Wave16f3OutcomeDiagnosticsInstrumentedTest` | 8 | 0/0/0 |
| `Wave16f4ReaderContractMatrixInstrumentedTest` | 5 | 0/0/0 |
| `CanonicalObservationStoreInstrumentedTest` | 23 | 0/0/0 |
| `WearableCanonicalIntegrationInstrumentedTest` | 11 | 0/0/0 |

### 5.4 Lokale Prüfungen auf exakt `b07fe86f`

Ausgeführt im Produkt-Checkout nach Fast-Forward auf `b07fe86f`:

- `TMPDIR=/dev/shm python3 -m unittest discover -s tools -p 'test_*.py' -q`:
  **183 Tests OK**. Hinweis: Der erste Lauf mit Standard-`/tmp` scheiterte an der
  Benutzerquota des tmpfs (`Disk quota exceeded`) in `test_runner_installer`/`test_gradle_retry`;
  die Wiederholung mit `TMPDIR=/dev/shm` auf exakt demselben SHA war vollständig grün.
- Workflow-Struktur: `tools.test_workflow_structure` **14/14 OK**;
  `tools.test_public_boundary_check` **OK**; `python3 tools/public_boundary_check.py`
  „Public research-boundary check passed.“; `bash -n .github/scripts/run-android-instrumentation.sh`
  OK; `git diff --check` OK.
- Der FULL-Job auf GitHub führte im selben SHA zusätzlich `Public research-boundary check` und
  `Python regression tests (validators, workflow structure, runner safety)` erfolgreich aus.

### 5.5 Synthetische Mixed-Load- und Performance-Nachweise

Alle Werte stammen aus dem FULL-Artefakt `18010980624` (Emulator/isolierte synthetische SQLite-Daten;
keine Hardware-, Energie-, Medizin- oder Produktionsdatenaussage).

- **`WriteGateMixedLoadInstrumentedTest`** (4/0):
  - 10.000 Live-Angebote: `accepted=9122 rejected=878 persisted=9122 failed=0 duplicates=0`,
    History `400`/1 Duplikat, FIT `250`, Retention `40`, Backup `313` Events/`14284` B/`114.75` ms;
    `maxQueue=64 peakQueue=64`; Wait p50/p95/p99/max `6.52/19.05/85.95/186.16` ms,
    Write `0.16/1.28/1.57/184.77` ms, End-to-End `6.77/19.60/86.31/186.59` ms.
  - Realistisches Profil: `offers=40 accepted=40 rejected=0 persisted=40 failed=0`,
    History `80`, Backup `5` Events/`80` kanonisch/`53.00` ms/`7769` B, `peakQueue=1`;
    Wait `0.13/0.19/10.13/10.13` ms, Write `0.47/1.69/38.10/38.10` ms.
  - Produktive Session unter fair WriteGate/Recovery-Gate und Cancel beim Warten: PASS.
- **`Wave16aHistoryPerformanceInstrumentedTest`** (2/0):
  - 50.000 History-Zeilen mit paralleler R1-Live-Last: `accepted=40 rejected=0 persisted=40
    failed=0 completed=40`, `historyElapsedMs=3839.1`, `peakQueue=40/64`.
  - History-Profil 5k/25k/50k/100k (3 Wiederholungen): Median-`completeMs` `183.31`/`898.04`/
    `1803.91`/`3606.31`; retained Buffer `770048`/`3751936`/`7507968`/`14852096` B;
    sampled peak delta `4.10`/`17.73`/`27.33`/`51.73` MB.
- **`Wave16bCanonicalStoreBenchmarkInstrumentedTest`** (1/0): 10k atomare Writes alt/neu
  `826.09`/`290.21` ms, 50k `4055.59`/`1427.60` ms, 1k Live alt/neu `5591.58`/`711.70` ms;
  Diagnose 10.000 Events `2.161 µs`/Event, Flush `1.029` ms.
- **`RecorderHelperReuseBenchmarkInstrumentedTest`** (4/0): 10.000 persistierte R1-Writes
  legacy/reuse `50907`/`2468` ms; Mixed-Load mit parallelen Readern `persisted=2000`,
  `readerReads=179`, `readerErrors=0`; 20.000er WAL-Lauf `persisted=20000` mit einem Helper-Open,
  WAL nach Close `0`.
- **`L3Wave16cLive10kBenchmarkInstrumentedTest`** (1/0): 10k Einzel-Live-Writes alt/neu
  `59613.90`/`7145.28` ms (`167.75`/`1399.53` obs/s).
- **`WearableCanonicalIntegrationInstrumentedTest`** (11/0): u. a. große synthetische History
  `5000` Records in `237` ms mit `maxLimit=100000`; alle Typed-Outcome-/Cancel-/Terminalpfade PASS.
- Die drei opt-in Benchmark-Direktwerte `HistoryReadBenchmarkTest` (1) und
  `LiveImportPipelineBenchmarkTest` (2) sind wie oben dokumentiert mangels Argumenten geskippt; sie
  wurden weder als bestanden noch als Messwerte behauptet. Die nicht übersprungenen synthetischen
  Benchmarks und Mixed-Load-Pfade liefen im selben FULL erfolgreich.

## 6. Q4 – Restrisiken, Grenzen und nächster Schritt

- **W16J ist auf exakt `b07fe86f31823d3407b0f0f61acaa62882a3ed08` integriert und der FULL ist grün.**
  Dies ist kein unabhängiges 16K-Urteil und keine Release-Freigabe.
- Die Findings bleiben generische Canonical-Contract-Befunde; eine produktive CIRQA-Umschaltung oder
  reale CIRQA-Kanonikzeilen sind nicht nachgewiesen und nicht freigegeben.
- Original-16I-Reproducer bleiben unverändert; ihre historischen Assertions dokumentieren den alten
  Fehler. Die korrigierten Erwartungen liegen getrennt in den Successor-Tests vor.
- D1–D8 einschließlich D6-Sichtbarkeit, #1341 als Feld-/Release-Blocker, #1204/AP06.07/S8,
  Release, produktives CIRQA, Welle 17, R1/FIT/Schema/Backup-v22/Medizinregeln sowie Hardware/
  Lease/Recovery bleiben offen bzw. gesperrt; Tickets wurden nicht geschlossen.
- Nächster Besitzer: unabhängige Welle 16K. Für den Handoff-PR selbst ist der Merge-SHA im
  Research-#31-Abschlussbericht nachzutragen; der Code-/Testtree bleibt `b07fe86f`.

## 7. Nachtrag 2026-12-28 – Abschluss Welle 16 innerhalb Option A

- **Unabhängige W16K-Abnahme:** ACCEPTED ausschließlich innerhalb **Option A/no-cutover** für die
  geprüfte W16J-Basis `e1d8293167f1a3d541156004f4ddc2b3167a94be` (Code-/Testtree
  `b07fe86f31823d3407b0f0f61acaa62882a3ed08`) und den Review-Head
  `906a539833bbce326ff99a7646f5e9ed9dfe08cc`; Research #31 `8152493286`. **Der Owner hat den
  Abschluss von Welle 16 innerhalb Option A freigegeben.**
- **Abschließender Live-Main:** `9f1c49f7b32258bc36c75ff8bd8a3dac636371e5` (Merge PR #1431;
  alle W16J-relevanten Dateien gegenüber `e1d82931` unverändert; #1431 war nicht Teil der
  W16K-Abnahme).
- **Finaler Main-API-35-FULL `52313589152`** auf exakt `9f1c49f7`: `completed/success`; Jobs
  Build/Unit/Lint/APK `161790050886` und API-35 `161793790771`; XML **880/0/0/6** (205 Suites,
  Timestamp `2026-12-28T14:44:37`); Instrumentierungsartefakt `18058718222`, Combined-JaCoCo
  `18059586798`, JVM-JaCoCo `18057986636`, signiertes Release-Update-APK `18058406793`.
  `RecorderProcessCrashInstrumentedTest` **5/0/0/0** (8,1 s), inklusive der zuvor fehlgeschlagenen
  Methode. Die 6 Skips sind unverändert die bestehenden 1× Bluetooth-, 2× private-S10- und
  3× opt-in-Benchmark-Skips.
- **Gamification-Integration:** Main-QUICK `52285283073` und Dependency Submission `52285283087`
  auf exakt `9f1c49f7` erfolgreich.
- **Erster FULL `52308008054` auf demselben SHA:** Build/Unit/Lint/APK success, Emulator failure;
  XML **880/1/0/6**. Einzige Failure:
  `RecorderProcessCrashInstrumentedTest.closeFailurePersistsRecoveryDiagnosticAndBlocksAutomaticStartAcrossProcessRestart`
  (`Crash-test child did not publish its atomic PID marker within 30s`, Testzeit 30,026 s; Artefakt
  `18056738648`). Die Produktassertionen des Close-Failure-Falls kamen nicht zur Ausführung.
  - **Logcat/Testablauf:** Teststart 14:09:15.178; im 30-s-Fenster kein `Zygote`-Fork und kein
    Kindprozessstart; Timeout 14:09:45.202. Der verspätete Kindprozess `4050` erschien 14:09:45.214
    (12 ms nach Timeout) und lehnte den Auftrag ab, weil der Test-Finally-Root bereits bereinigt
    war. Der vorherige Test hatte 16,020 s auf seinen Kindprozessstart gewartet. Dieselbe
    Timeout-Signatur ist historisch für einen anderen Stand in FULL `51600615396` (24.12.2026)
    belegt (`RecorderProcessCrash` ebenfalls 1 Failure mit demselben Atomic-PID-Marker-Timeout).
  - **Einordnung:** kein Produktfehler; der Befund liegt im Debug-Test-Harness/Emulator vor dem
    Start des isolierten Crash-Test-Prozesses. Die tiefere Ursache der Android-Prozessstart-Latenz
    ist aus den vorhandenen Artefakten (keine `system_server`/AMS-Logs) nicht abschließend belegt;
    daher wird der Lauf nicht pauschal als „Flake“ abgetan. Es gab keinen Code-/Testdelta zwischen
    `52308008054` und `52313589152`.
- **Gezielte Wiederholungen auf exakt `9f1c49f7`:** `52342660385` success, XML **5/0/0/0**,
  Artefakt `18070187081`; `52343730850` success, XML **5/0/0/0**, Artefakt `18069733491`.
- **Ergebnis:** **Welle 16 ist innerhalb Option A abgeschlossen.** Keine Produkt-/Testcodeänderung
  war für den Abschluss erforderlich; die bestehende Crash-Test-Sicherheitsprüfung bleibt
  unverändert (keine neuen Skips, keine abgeschwächten Assertions). Restrisiko: Der Emulator-
  Harness-Test setzt für den Kindprozessstart 30 s an; wiederholte SIGKILL-/Prozessstart-Zyklen
  können in seltenen Emulatorläufen länger dauern. Eine spätere separate Harness-Härtung wäre
  möglich, ist aber nicht Teil dieses Abschlusses.
- **Grenzen unverändert:** Option A/no-cutover bleibt bestehen; keine produktive CIRQA-Umschaltung,
  Welle 17, Schema-/Backup-v22-/Lease-/Recovery-/Hardware-/Release-Aktion. D1–D8 inklusive
  D6-Sichtbarkeit, #1341 (Feld-/Release-Blocker), #1204, AP06.07/S8 und alle Tickets bleiben offen
  bzw. gesperrt.
