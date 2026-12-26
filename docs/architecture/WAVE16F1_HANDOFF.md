# Welle 16F.1 – Handoff (Q0–Q2: Lifecycle & Ownership)

**Status:** Teilwelle 16F.1 (Q0–Q2) abgeschlossen; **16F.2 nicht begonnen**. Keine produktive CIRQA-Umschaltung,
keine R1-/FIT-/Recorder-Batch-Änderung, keine Schema-/Backup-Änderung, keine Produktionsdaten-/Hardware-/Lease-/
Recovery-/Release-Aktion. #1341 bleibt Release-Blocker; #496/#1199/#1200 bleiben offen; #1204/AP06.07/S8 bleiben
gesperrt.

## 1. Ausgangs- und finaler Main

| Stand | SHA | Anmerkung |
|---|---|---|
| 16D-Referenz | `b700216641249338bd2bad2d2ad32f707af049fc` | FULL `51843096523` 703/0/0/6; 16E-reviewbranch `3fcb1f0743ec958c6bb5b77eadbbd0cd7d33ec00`, Fehlerlauf `51854149910` XML 8/7/0/0 |
| Main bei Auftragsbeginn | `4117eab5749be14146fca64bf295da120f4ad832` | Gamification G1–G8 bereits integriert; #1389 (`feature/gamification-g9-a11y-fix`) noch offen |
| Arbeitsbasis nach Q0 | `c7d66c32eb711a4f9855c436d9a791d3f7d56510` | Merge #1389 während Q0; Gamification-Änderungen erhalten (Diff `b7002166..c7d66c32` nur Gamification/UI/Resources, keine Berührung von `WearableCanonicalIntegration`/relevanten Tests/Allowlists durch Gamification) |
| Finaler Funktions-Main (Q1+Q2 gemergt) | `9c73cc34d57e02927318610ea177d37cd5728c2b` | Merge-Commit Q2 nach grünen Pflichtchecks auf exaktem Head |
| Finaler Funktions-Main (Q1+Q2 gemergt) | `9c73cc34d57e02927318610ea177d37cd5728c2b` | Merge #1391 (Q1-Merge `a0256ff515a7d8e6b8447d6da046c1f5c4053bde`); Post-Evidence `51867589286` auf diesem Stand |
| Finaler Repository-Main nach Handoff-Dokument | exakter Merge-SHA dieses Handoff-PR, dokumentiert im 16F.1-Abschlussbericht Research #31 | dieses Dokument ändert nur `docs/architecture/WAVE16F1_HANDOFF.md`; danach finaler FULL auf exakt diesem Main |

## 2. PRs, Heads und Merge-SHAs

| PR | Quest | Branch | Head-SHA | Merge-SHA | Pflichtchecks/Tests |
|---|---|---|---|---|---|
| #1390 | Q1 Reentrant Close/Deadlocks | `server/wave16f1-q1-reentrant` | `795c2dff914895ee47fb68374c3f65f5a3708f47` | `a0256ff515a7d8e6b8447d6da046c1f5c4053bde` | PR-Build `51861500538` success, Dep `51861500552` success, Graph `51861500530` success; Targeted `Wave16f1ReentrantLifecycleInstrumentedTest` `51861494025` XML **14/0/0/0** (erster Lauf `51860098064` deckte 2 zu weitgehende Q2-Ownership-Assertions im Q1-Test auf; korrigiert in `795c2dff`) |
| #1391 | Q2 External Port Ownership | `server/wave16f1-q2-ownership` | `8201545c3e1432d2eb3606a9fc76996a63a9fe45` | `9c73cc34d57e02927318610ea177d37cd5728c2b` | Pflichtchecks auf `8201545c`: Build/Unit/Lint/APK `51866262173` success, Dep-Review `51866262270` success, Graph `51866262162` success; Targeted API-35 auf identischem SHA: `Wave16f1OwnerContractInstrumentedTest` `51866282519` XML 10/0/0/0, `Wave16f1LifecycleContractInstrumentedTest` `51866277479` XML 16/0/0/0, `Wave16dLifecycleRaceInstrumentedTest` `51866279893` XML 15/0/0/0 (Zwischen-Head `301e886f` hatte nur einen Testhelfer-Compilefehler, behoben in `8201545c`) |
| Q0 Baseline | Q0 Reproduktion | `server/wave16f1-q0-baseline` | `34ea67ad140a6b80b452eaf9a96e3d5e90083b31` | kein Merge (Test-only Branch auf `b7002166`: `681c022c`/`34ea67ad` = byteidentische 16E-Reviewtests + Allowlist) | Targeted `L3Wave16eAcceptanceInstrumentedTest` `51859781054` XML **8/7/0/0** auf `b7002166` |

## 3. Q0 – Ausgangsstand, Sicherung und Reproduktion

- **16E-Berichte gelesen:** Research #31 `8077760108` (Teil 1/2) und `8077760465` (Teil 2/2, 11 Befunde: P1-16E-1,
  P2-16E-2..7, P3-16E-8/9/10/12). Forschungs-Checkpoint 16F.1: `8078873947`.
- **Byteidentisch gesicherte unabhängige Originale** unter `docs/architecture/evidence/16f1/` mit
  `SHA256SUMS` (`sha256sum -c` OK):
  - `L3Wave16cLifecycleAcceptanceInstrumentedTest.kt`: `922a7d12ee0be0d80da8d01743d1f96185f8429f7680b64e8501e96d17a7928d` (Ausgang `c8133f14`/`b7002166`)
  - `L3Wave16eAcceptanceInstrumentedTest.kt`: `c2d758f291d5db203e0c9b5530c8b802bde7040b83e3e5f617b0034b090086b8` (Reviewbranch `3fcb1f07`)
- **Sieben Fehler auf 16D-Referenz selbst reproduziert:** Baseline-Branch `server/wave16f1-q0-baseline` Head
  `34ea67ad` (nur Testdateien/Allowlist auf `b7002166`, Produktionscode unverändert), Run `51859781054`:
  XML `tests=8 failures=7 errors=0 skipped=0`. FAIL: `reentrantRecorderCloseFromLiveObserverDoesNotSelfDeadlock`,
  `explicitRecorderCloseKeepsCallerOwnedExternalPortsOpen`, `closedPortsRegistryRetainsEveryClosedDefaultPortAcrossCycles`,
  `sessionSequencePrototypeIssuesUniqueIdsForParallelProducers`, `fitFileCreationTimeIsNotAcceptedAsMeasurementTime`,
  `helperCloseFailureDoesNotInflateUncommittedRecordCount`, `delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose`;
  PASS: `unknownMetricIsClassifiedExactly`.
- **Archiv/Ersatz der 16C-Lebenszyklus-Originaldatei:** Die byteidentische Originaldatei bleibt unter
  `docs/architecture/evidence/16f1/` erhalten. Da der neue Owner-Vertrag vier ihrer Assertions fachlich überholt,
  ist sie nicht mehr als aktive androidTest-Quelle kompiliert; die aktive Suite `Wave16f1LifecycleContractInstrumentedTest`
  enthält weiterhin alle 16 Szenarien, mit den vier explizit korrigierten Vertragsprüfungen (Abschnitt 7). Keine
  stillen Teststreichungen; Allowlists wurden entsprechend aktualisiert (Workflow-Struktur 14/14 OK).
- **Gamification-Erhalt:** Diff `b7002166..c7d66c32` enthält ausschließlich unabhängige Gamification-Module/-UI/
  Resources/Einstellungen; Q1/Q2 ändern nur `WearableCanonicalIntegration.kt`, Lifecycle-Tests, Allowlists und
  Evidenz-/Handoff-Dokumente. Keine Gamification-Datei verändert.

## 4. Quellcodekorrekturen

### Q1 (P1-16E-1) – Reentrante Close-Deadlocks (`WearableCanonicalIntegration.kt`)
- **Trennung Persistenz / Operationsabschluss / externe Callbacks:** `liveListener` führt unter `lock` nur Admission
  (`token.inFlight++`, `inFlightOperations++`, Port-Capture) aus, ruft danach die reine Persistenz-/Diagnosefunktion
  `persistLive` (keine Callbacks, kein Lock) auf, beendet die Operation im `finally` (`endOperation`: Dekremente +
  `signalAll` unter `lock`) und erst danach werden Observer und Forward-Listener außerhalb von `lock` und außerhalb der
  In-Flight-Zählung aufgerufen. Ergebnisse (`Inserted`, `StorageFailure`, `Skipped`) werden unverändert in das
  Observer-Event übernommen; unerwartete Exception-Pfade bleiben als `Skipped(integration_exception_*)` erhalten.
- **History-Pfad:** `completeHistory` beendet `appendAtomic`-In-Flight in `finally`, bevor Diagnose/Observer/Forward
  laufen; der Exception-Pfad puffert die Exception und führt `endOperation` vor `notifyForward` aus (vorher lief
  Forward im `catch` vor `finally`). Committed-, RolledBack- und PersistenceUncertain-Reports werden unverändert
  beobachtet/geforwardet.
- **Erhaltene Wartebedingungen:** `recorder.close()` wartet weiterhin (unter `lock` über `changed`) auf
  `inFlightOperations == 0`; `releaseSession`/`releaseSessionAfterDelegateFailure` warten über `awaitTokenIdleLocked`
  auf `token.inFlight == 0`. Entfernt wurde nur die Selbstblockade durch Callback-Ausführung innerhalb der eigenen
  In-Flight-Operation.
- **Wirksame Close-Anforderungen / alte Generationen:** `CanonicalWearableSession.close/closeWhenQuiescent`
  deaktivieren das Session-Token vor Delegate-Callbacks; `recorder.close()` setzt `explicitCloseRequested`/verweigert
  neue Sessions (`CLOSE_REQUESTED`/`CLOSED`/`FAILED`). Late Callbacks alter Generationen werden als
  `Skipped(SESSION_CLOSED)` verworfen und nicht persistiert.

### Q2 (P2-16E-2) – Externe Port-Ownership (`WearableCanonicalIntegration.kt`)
- **Owner-Entscheidung:** Extern injizierte `CanonicalObservationLiveWritePort`/`CanonicalObservationHistoryWritePort`
  (inkl. `Closeable`) bleiben Eigentum des Aufrufers und werden vom Recorder **nie** geschlossen.
- `closePortsLocked(includeExternal)` wurde durch `closeOwnedPortsLocked()` ersetzt; diese schließt ausschließlich
  `ownsDefaultLive`/`ownsDefaultHistory`-Default-Stores (dedupliziert über `closedPorts`, exakt einmal).
- Angepasste Pfade: `performExplicitCloseLocked()` (auch deferred nach letzter Session), `performAutoCloseOwnedLocked()`
  (letzte Session normal), `releaseSessionAfterDelegateFailure()` (Delegate-/Quiescence-Fehler) sowie alle
  `open`/Reopen-Pfade (`ensureReusableLocked()` erzeugt nur Default-Ports frisch; externe Instanzen bleiben unverändert
  und nach Recorder-/Session-Close/Fehler weiterverwendbar).
- `releaseSessionAfterDelegateFailure` erhält die primäre Delegate-Exception; nur ein Fehler eines **eigenen**
  Default-Ports wird als suppressed angehängt und führt zu `FAILED`. Caller-eigene Close-Fehler werden nicht aufgerufen.
- Bekannte, nicht in Q2 behandelte 16E-Punkte bleiben unverändert offen (u. a. `closedPorts`-Retention P2-16E-3,
  Delegate-Fehlerterminalität P2-16E-7; siehe Matrix).

### Lock-Reihenfolge und Linearization Points (Q1/Q2)
- **Lock-Ordnung (nie umgekehrt):** `WearableCanonicalRecorder.lock` (Zustand, Tokens, `inFlightOperations`,
  `activeSessions`, Port-Referenzen) → bei physischem Owned-Close `CanonicalObservationStoreLifecycle.lock`; Storage-
  Writes laufen **ohne** Recorder-Lock und nehmen `CanonicalObservationStoreLifecycle.lock` → fairer
  `CirqaSqliteWriteGate` → SQLite. `HistorySession.lock` und `CanonicalWearableSession.historyLock` sind Blatt-Locks
  und werden vor jedem Delegate-/Observer-/Forward-/Cancel-Aufruf freigegeben. Externe Callbacks (Observer,
  Forward-Listener, Delegate-Methoden, `onQuiescent`) laufen ohne Recorder-/Session-/History-Lock.
- **Linearization Points:** (1) Live-Admission = Zähler-Inkrement + Port-Capture unter `recorder.lock`; (2) Live-
  Abschluss = `endOperation`-Dekrement + `signalAll` unter `lock`, **vor** jedem externen Callback; (3) History-
  Commit-Admission = `beginHistoryCommit` unter `lock`, Abschluss = `endOperation` im `finally` vor Diagnose/Observer/
  Forward; (4) Session-Ungültigkeit = `deactivateSession` (`token.active=false`) vor Delegate-Close; (5) Session-Release
  = unter `lock` nach `awaitTokenIdleLocked`, `activeSessions--` und ggf. Owned-Close/expliziter Close; (6) expliziter
  Recorder-Close = `explicitCloseRequested=true` + Warten auf `inFlightOperations==0`, danach bei `activeSessions>0`
  `CLOSE_REQUESTED` oder Owned-Close + `CLOSED`/`FAILED` (erste Exception primär, weitere suppressiert).

## 5. Test- und CI-Nachweise

- **Q1:** PR #1390 Pflichtchecks auf `795c2dff` grün (Android CI Build/Unit/Lint/APK `51861500538`, Dependency Review
  `51861500552`, Gradle Dependency Submission `51861500530`); Targeted API-35 `Wave16f1ReentrantLifecycleInstrumentedTest`
  Run `51861494025`: XML **14/0/0/0**.
- **Q2:** PR #1391 Pflichtchecks auf finalem Head `8201545c` grün (Build/Unit/Lint/APK `51866262173`, Dependency
  Review `51866262270`, Gradle Dependency Submission `51866262162`); Targeted API-35 (auf temporären Refs mit
  identischem SHA `8201545c`, danach gelöscht): `Wave16f1OwnerContractInstrumentedTest` `51866282519` XML 10/0/0/0,
  `Wave16f1LifecycleContractInstrumentedTest` `51866277479` XML 16/0/0/0, `Wave16dLifecycleRaceInstrumentedTest`
  `51866279893` XML 15/0/0/0.
- **Q0 Baseline:** Run `51859781054` XML 8/7/0/0 (siehe §3).
- **Post-Q1/Q2 16E-Evidenz:** separater Test-only-Branch `server/w16f1-post-evidence` Head
  `3e1a3bfd0ccdc9fe467f2175f3ede2d9e58e9d51` auf `9c73cc34` (byteidentisches 16E-Original + Allowlist, kein Merge),
  Run `51867589286`: XML **8/5/0/0**. **PASS (neu behoben):** `reentrantRecorderCloseFromLiveObserverDoesNotSelfDeadlock`
  (P1-16E-1), `explicitRecorderCloseKeepsCallerOwnedExternalPortsOpen` (P2-16E-2) + `unknownMetricIsClassifiedExactly`.
  **FAIL (bekannte, nicht in Q0–Q2 bearbeitete 16F.2-Befunde, unverändert):**
  `closedPortsRegistryRetainsEveryClosedDefaultPortAcrossCycles` (P2-16E-3),
  `sessionSequencePrototypeIssuesUniqueIdsForParallelProducers` (P2-16E-4),
  `fitFileCreationTimeIsNotAcceptedAsMeasurementTime` (P2-16E-5),
  `helperCloseFailureDoesNotInflateUncommittedRecordCount` (P2-16E-6),
  `delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose` (P2-16E-7). **0 neue Fehler.**
- **JVM/Python/Workflow:** `python3 -m unittest tools.test_workflow_structure` 14/14 OK (Q1/Q2); Cloud-PR-Builds
  führen die JVM-/Unit-Suites aus; gezielte neue Tests sind API-35-Instrumentierung. Keine neuen Skips.
- **Finaler API-35-FULL auf finalem Main:** exakter Merge-SHA dieses Handoff-PR und XML-Rohdaten des finalen
  API-35-FULL werden nach dem Handoff-Merge im 16F.1-Abschlussbericht Research #31 dokumentiert (Baseline 16D FULL
  `51843096523` 703/0/0/6; erwartete Änderung: −16 archivierte 16C-Originaltests, +16 Vertragsfortsetzung, +14 Q1,
  +10 Q2 = **727** Tests + unveränderte 6 Bestandsskips; keine neuen Skips).

## 6. Befundmatrix aller elf 16E-Befunde (Stand nach 16F.1 Q0–Q2)

| # | 16E-Befund | Schwere | Stand 16F.1 | Umsetzung/Evidenz | Offen für 16F.2 |
|---|---|---|---|---|---|
| 1 | **P1-16E-1** Reentrantes Observer-`recorder.close()`/Session-Close verklemmt sich selbst | P1 | **BEHOBEN (Q1)** | Observer/Forward nach `endOperation` außerhalb Lock/In-Flight; History-Exception-Forward nach `finally`; `Wave16f1ReentrantLifecycleInstrumentedTest` 14/0 (`51861494025`); Baseline-Repro `51859781054` FAIL | — |
| 2 | **P2-16E-2** Explizites Close/Delegate-Failure schließt caller-eigene externe Ports | P2 | **BEHOBEN (Q2)** | Nur `ownsDefault*`-Ports werden geschlossen; `Wave16f1OwnerContractInstrumentedTest` + vertragskorrigierte Suiten; Baseline-Repro `51859781054` FAIL | — |
| 3 | **P2-16E-3** `closedPorts` hält alle geschlossenen Default-Ports stark (O(Sessions)-Retention) | P2 | **OFFEN** | Nicht Teil Q0–Q2; `L3Wave16e...closedPortsRegistryRetainsEveryClosedDefaultPortAcrossCycles` weiter FAIL im Post-Evidence-Lauf | 16F.2: Registry generation-lokal/entfernbar machen; Zyklus-/Heap-Test |
| 4 | **P2-16E-4** `CirqaSessionSequencePrototype.issueSampleId()` nicht thread-sicher (Duplikate/verlorene Ordinale) | P2 | **OFFEN** | Nicht Teil Q0–Q2; Parallelprobe weiter FAIL | 16F.2: Atomik/Lock oder explizit single-threaded-Guard + Parallel-Test |
| 5 | **P2-16E-5** `FIT_FILE_CREATION_TIME` wird als bestätigte Messzeit akzeptiert | P2 | **OFFEN** | Nicht Teil Q0–Q2; Probe weiter FAIL | 16F.2: Evidenztyp trennen/Parserbindung, nur `FIT_RECORD_TIMESTAMP` als Messzeit |
| 6 | **P2-16E-6** `history_uncommitted_records` zählt synthetische Outcome-Einträge mit (4 statt 2) | P2 | **OFFEN** | Nicht Teil Q0–Q2; Probe weiter FAIL | 16F.2: Eingabe-Record-Zähler statt `outcomes.size`; Regressionstest |
| 7 | **P2-16E-7** Delegate-Close-Fehler bleibt nach explizitem Close nicht terminal (Reopen schreibt) | P2 | **OFFEN** | Nicht Teil Q0–Q2; Q2 hat Default-Fail-closed-Verhalten absichtlich nicht umgebaut; Probe weiter FAIL | 16F.2: terminales FAILED-/Non-Reopen-Verhalten nach Delegate-Fehler |
| 8 | **P3-16E-8** Diagnose-Durabilitätsfenster / Flush nur Worker-Punkt; unflushed Events bei Prozess-Kill verloren | P3 | **OFFEN/DOKUMENTIERT** | Keine Q0–Q2-Änderung; Code-KDoc/16D-Bericht dokumentieren Grenze | 16F.2: Doku in AP-Matrix/Diagnose-Vertrag, ggf. Retry-/Flush-Punkt schärfen |
| 9 | **P3-16E-9** `CanonicalObservationWriteReport.outcomes` nicht mehr 1:1 zu Eingabezeilen | P3 | **OFFEN/DOKUMENTIERT** | Keine Q0–Q2-Änderung; KDoc-Erweiterung offen | 16F.2: KDoc/Report-Vertrag explizit dokumentieren |
| 10 | **P3-16E-10** Restliche Doku-Widersprüche in älteren Snapshots (`CANONICAL_OBSERVATION_STORE_REVIEW`, `S4_GENERIC_READER_INTEGRATION_MATRIX`, `VIRTUAL_TRACKER_BACKUP_PARITY`) | P3 | **OFFEN** | Nicht Teil Q0–Q2 | 16F.2: Snapshots als historisch markieren/bereinigen |
| 11 | **P3-16E-12** Ausbleibender Quiescence-Callback lässt `activeSessions`/Default-Stores offen (Liveness-/Ressourcengrenze) | P3 | **OFFEN/DOKUMENTIERT** | Keine Q0–Q2-Änderung; Q1/Q2 ändern keine Callback-Timeouts | 16F.2: Doku/Entscheidung zu Timeout/Fallback |

**Bereits bearbeitete 16C-Befunde bleiben grün:** 16D FULL `51843096523` 703/0/0/6 (UNKNOWN_METRIC, step_goal-Tagesgrenze,
appendAtomic helper-Retire-Sichtbarkeit, RAW_VALIDATION/REPEATED_DAILY_VALUE, typisierte Zeitbasis, Tile-Reader-Inventar,
Doku-Kernkorrekturen). Q2 änderte kein `events`/`observations`-Schema, keine Backup-Version, keine R1-/FIT-Pfade.

## 7. Genehmigte Testvertragskorrekturen (keine stillen Abschwächungen)

**Owner-Entscheidung Q2** hebt frühere Erwartungen auf, dass der Recorder caller-eigene Closeable-Ports bei
Session-/Recorder-/Fehler-Close schließt.

- **Explizit korrigierter Entwicklertest:** `Wave16dLifecycleRaceInstrumentedTest.externalLivePortAndOwnedHistoryStoreHaveIndependentOwnership`
  erwartet jetzt nach `recorder.close()` `closeCount == 0`, offenen external Live-Port und anschließende
  Weiterverwendung durch eine neue Session (inkl. frischem Owned-Default-History-Store).
- **Weitere betroffene Entwicklertests in derselben Datei (gleiche Owner-Ursache, dokumentiert):**
  - `synchronousDelegateQuiescenceFailurePreservesPrimaryAndReleases`: primäre Delegate-Exception bleibt; caller-eigener
    Port wird nicht geschlossen, sein Close-Fehler nicht suppressed, Port bleibt offen.
  - `delegateCloseFailurePreservesPrimaryAndSuppressesPortFailure` → **umbenannt**
    `delegateCloseFailurePreservesPrimaryAndDoesNotCloseCallerOwnedPort`: primäre Exception erhalten; external Port
    bleibt offen/closeCount 0; kein suppressed.
  - `cleanExplicitCloseAllowsFreshDefaultReopenAndFailedCloseFailsClosed` → **umbenannt**
    `cleanExplicitCloseAllowsFreshDefaultReopenAndCallerOwnedFailureIsIgnored`: Clean-Reopen-Fall unverändert; im
    Caller-Owned-Fall wird der konfigurierte Close-Fehler nie aufgerufen, Close wirft nicht, Port bleibt nutzbar.
- **Unabhängige Originaltests bleiben byteidentisch erhalten** (archiviert §3, SHA256SUMS). Konfliktfälle mit dem
  neuen Owner-Vertrag wurden separat dokumentiert und durch neue Vertragstests ersetzt:
  - `L3Wave16cLifecycleAcceptanceInstrumentedTest` (Baseline `b7002166` 16/0/0/0; FULL `51843096523`):
    `sameExternalPortForLiveAndHistoryClosesExactlyOnce` erwartete 1 Close für caller-eigenen Shared-Port;
    `recorderCloseFailureIsRetainedAndBlocksReopen`, `delegateCloseFailureIsPreservedWhenPortCloseAlsoFails` und
    `closeWhenQuiescentDelegateThrowMustStillReleaseSession` nutzten caller-eigene Close-Fehler/CloseCounts als
    Fail-closed-Nachweis. Neuer aktiver Vertrag (alle 16 Szenarien in `Wave16f1LifecycleContractInstrumentedTest`):
    Shared-Port wird **nie** geschlossen (`sameExternalPortForLiveAndHistoryIsNeverClosedByRecorder`, 0/offen/reusable);
    Caller-Close-Fehler werden nicht invoked (`callerOwnedPortCloseFailuresAreNotInvokedAndRecorderStaysUsable`,
    `delegateCloseFailureIsPreservedAndCallerOwnedPortFailureIsNotInvoked`); Quiescence-Release wird über
    anschließendes `recorder.close()` + neue Session mit Write über den offenen caller-eigenen Port nachgewiesen
    (`closeWhenQuiescentDelegateThrowMustStillReleaseSession`). Die übrigen 12 Originaltests bleiben inhaltlich
    unverändert.
  - **16E-Original** `L3Wave16eAcceptanceInstrumentedTest` (8 Tests, SHA c2d758…, Baseline-Lauf `51859781054`
    8/7/0/0): bleibt byteidentisch gesichert; P1/P2-Fix-Nachweis über Post-Evidence-Lauf (Test-only Branch) und die
    neuen deterministischen Lifecycle-/Owner-Vertragstests.

## 8. Offene Aufgaben für 16F.2 (nicht in diesem Auftrag)

1. P2-16E-3 `closedPorts`-Retention beheben (generation-local/entfernbar; 20/100/1000-Zyklus-/Heap-Nachweis).
2. P2-16E-4 `CirqaSessionSequencePrototype` thread-sicher machen (keine Duplikate/verlorenen Ordinale unter 8×1250).
3. P2-16E-5 `FIT_FILE_CREATION_TIME` von Messzeit-Evidenz trennen (nur `FIT_RECORD_TIMESTAMP`; Parser-/Typbindung).
4. P2-16E-6 `history_uncommitted_records` auf Eingabe-Records korrigieren (2 statt 4; synthetische StorageFailure
   nicht als Record zählen).
5. P2-16E-7 Delegate-Close-Fehler terminal/non-reopenable machen (auch nach explicit Close).
6. P3-16E-8/9/10/12: Diagnose-Durabilitäts-/Outcome-Vertrag dokumentieren/KDoc, historische Doku-Snapshots bereinigen,
   Quiescence-Liveness-Grenze/Entscheidung dokumentieren.
7. Danach erneute 16E-Post-Evidence (alle 8 Tests grün), finaler FULL auf exaktem Main, Handoff 16F.2.

## 9. Sicherheitsgrenzen / unveränderte Gates

- Keine produktive CIRQA-Umschaltung, keine Änderung an R1-/FIT-Schreibpfaden, keine Recorder-Batches, keine
  Schema-/Backup-Änderung, keine Produktionsdatenbank, keine Hardware, keine Lease-/Recovery-Änderung, kein Release.
- `#1341` bleibt fachlicher Release-Blocker; `#496/#1199/#1200` bleiben offen; `#1204`/AP06.07/S8 bleiben gesperrt.
- Fünf Stufen A–E unverändert: A–C ja; D (reale CIRQA-Messwerte kanonisch erzeugt) nein; E (reale kanonische
  Persistenz) nein/0 Zeilen; Welle 17 weiterhin nur Spezifikation/Modelltest, keine Implementierung.
