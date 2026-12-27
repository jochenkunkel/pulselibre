# Welle 16H.2 – Übergabe an die unabhängige Prüfung 16I

Stand: 2026-12-27. Auftrag: Welle 16H.2 (Q0–Q8): Beseitigung der drei verbliebenen 16G-Lifecycle-Fehler P2-16G-2/3/4
sowie P3-16G-5 (Fehlersichtbarkeit), verbunden mit Regressionen, Performance-Grenzen und Doku. Keine Welle 17, keine
Produktivumschaltung, keine Release-Freigabe.

## 1. Ausgangs- und finaler Main-SHA

| Stand | SHA | Bemerkung |
|---|---|---|
| 16H.1-Ausgangs-/finaler Code-Main | `600178c450794f9fbe881049ae0687ab76a3505f` | verifizierter Live-Main bei Arbeitsbeginn (PR #1422, 16H.1 final) |
| 16G-Review-Referenz | `59ab32b1703377c5c488f4c90962aefe63eb313d` | Archivreferenz 16G (`L3Wave16gReviewInstrumentedTest` SHA `81b0f1c5…`) |
| Merge PR A #1423 | `979297aa5248e8d62901bcd939805e3b73350f2d` | Terminale Session-Admission/Quarantäne/P3-16G-5 |
| Finaler Code-/Test-Main (Merge PR B #1424) | `a83ffd94d71647b806d1847cb2c17a2c01e330a0` | Tree identisch zu `edb9fbc4`; Basis Q5/Q6/Q7 |
| Merge PR C #1425 (Handoff-Doku) | `c3e1833c288c47b7607fc4c1cd29875e23276ab9` | Head `1b01a5ce`; Code-/Testtree identisch zu `a83ffd94` |
| Finaler Main inkl. Doku-Nachtrag (PR D) | Merge-SHA dieses PR (Research #31) | Code-/Testtree weiterhin identisch zu `a83ffd94`; finaler FULL auf D-Merge in Research #31 |

## 2. PRs, Commits und Test-only-Branches

- **PR A #1423** (`server/wave16h2-a-admission`, Head `2c29b1c9b26d174d165981f23f78e7598088b3d1` → Merge
  `979297aa5248e8d62901bcd939805e3b73350f2d`): Q1/Q4 – Terminal-Admission vor Adapter, explizite rejected Wrapper,
  Race-Cleanup, Invalid-Token-Guards; aktive Lifecycle-Tests an die neue Quarantäne-Semantik angepasst.
  - Targeted API-35 `Wave16h2TerminalAdmissionInstrumentedTest` `52024157431`: **5/0/0/0** (Head `fd121af9`;
    Test-Source identisch zu `2c29b1c9`, dort nur aktive Testdateien angepasst; PR-Checks auf `2c29b1c9` grün).
- **PR B #1424** (`server/wave16h2-b-quiescence`, Head `edb9fbc4e6435006e2f5d9c7017bb08fda35e366` → Merge
  `a83ffd94d71647b806d1847cb2c17a2c01e330a0`): Q2/Q3 – Delegate-Exception nach Callback terminal, Quiescence-State-
  Maschine/Locker-Linearisierung, COMPLETED erst nach Release, User-Callback-Fehler vs. Delegate-Fehler.
  - Targeted API-35 `Wave16h2QuiescenceLifecycleInstrumentedTest` `52026179624`: **11/0/0/0** (Head `edb9fbc4`);
    zusätzlich 6 aktive Lifecycle-Suiten gezielt auf `edb9fbc4`: `lc` 16/0, `owner` 10/0, `terminal` 14/0, `gen` 4/0,
    `reentrant` 14/0, `race` 15/0 (jeweils 0 Errors/Skips).
- **PR C #1425** (`server/wave16h2-c-handoff`, Head `1b01a5ce2c97004c39e72db2f73b9aaa0b897260` → Merge
  `c3e1833c288c47b7607fc4c1cd29875e23276ab9`): Handoff `docs/architecture/WAVE16H2_HANDOFF_16I.md`; Checks
  Build/Unit/Lint/APK, Dependency-Review, Graph success; Emulator skipped (docs-only, erwartet).
- **PR D** (`server/wave16h2-d-addendum`): Doku-Nachtrag mit Q5-Zusatzbelegen (OutcomeIntegrity/Store/MixedLoad),
  Dependency-Main-Nachweis und Abschlussstatus; keine Code-/Teständerung.
- Test-only (nicht für Merge): `server/w16h2-q0-orig16g` @ `346ef019`; `server/w16h2-orig16g` @ `e40e8ac6`,
  `server/w16h2-orig16e` @ `2589360d`, `server/w16h2-orig16c` @ `5954c6d4`; `server/w16h2-bench-final` @ `d3480b3e`,
  `server/w16h2-bench-base` @ `29dedd15`; `server/w16h2-check-{lc,owner,terminal,gen,reentrant,race}` @ `edb9fbc4`.

## 3. Q0 – Reproduktion auf `600178c4`

- Byteidentische Sicherung `docs/architecture/evidence/16h1/L3Wave16gReviewInstrumentedTest.kt` verifiziert:
  SHA-256 `81b0f1c5ef21a1ca4b0edee4d96e2b9dc6685fe17e5139a6e668702a1c23f0cb`.
- Test-only-Branch `server/w16h2-q0-orig16g` @ `346ef019` (Basis `600178c4`) mit Originaldatei/Allowlist,
  Run **`52021693317`**: **13 Tests / 3 Failures / 0 Errors / 0 Skips** = 10 PASS / 3 FAIL.
- Exakt reproduziert: **V2** `FAILED recorder must not call adapter.openSession expected:<0> but was:<1>` (plus
  Delegate-Aufrufe); **V3** `delegate exception after callback must still leave recorder FAILED expected:<[FAILED]>
  but was:<[OPEN]>`; **V4** `COMPLETED must not be published before release/quiescence ... expected:<AWAITING_QUIESCENCE>
  but was:<COMPLETED>`. Keine neuen Fehler.

## 4. Ursachenanalyse (Datei-/Aufrufpfad)

1. **P2-16G-2 (V2):** `WearableCanonicalIntegration.kt` `openSession()` wählte Adapter und rief
   `adapter.openSession(identity)` **vor** `acquireSession()`/Zustandsprüfung; `acquireSession()` lieferte bei
   `FAILED` nur einen inaktiven Token, `CanonicalWearableSession` reichte jedoch `bindTransportReservation`,
   `startCollection`, `syncHistory`, `refreshMetadata`, `requestEndActivity`, `close` ungeprüft an den bereits
   geöffneten Delegate weiter. Die Quarantäne war daher nur schreibseitig blockiert, öffnete aber Adapter-/
   Session-/Transport-/Collection-/History-Ressourcen.
2. **P2-16G-3 (V3):** `CanonicalWearableSession.closeWhenQuiescent()` rief im Delegate-Callback zuerst
   `completeQuiescenceWait`, setzte `quiescenceState = COMPLETED`, rief `releaseSession(token)` (inkl. Auto-Close/
   Generationenrotation) und danach `onQuiescent()`. Warf der Delegate **nach** diesem Callback eine Exception, war
   `callbackEntered` bereits true; der äußere Catch reichte die Exception nur weiter (`throw t`) und übersprang
   `releaseSessionAfterDelegateFailure()`. Recorder blieb `OPEN` mit frisch rotierten Default-Stores, neue Sessions/
   Writes waren möglich.
3. **P2-16G-4 (V4):** Derselbe Callback veröffentlichte `COMPLETED` **vor** `releaseSession(token)`. Blockierte ein
   bereits zugelassener Live-Write/History-Commit den Release (Token in-flight), beobachteten Threads
   `quiescenceState == COMPLETED`, obwohl `releaseSession` noch blockiert war und Ressourcen nicht freigegeben waren.
4. **P3-16G-5:** Nach terminalem `FAILED` war `recorder.close()` ein stiller No-op und `openSession()` lieferte einen
   nicht unterscheidbaren non-null Quarantäne-Wrapper; der ursprüngliche Fehler war nur über interne Diagnose/
   `terminalFailureOrNull` sichtbar, während der Wrapper weiter Delegate-Aufrufe ausführte. Ein zweiter Open-Aufruf
   wurde nicht explizit als abgelehnt erkennbar.

## 5. Tatsächliche Produktionsänderungen

Ausschließlich **`app/src/main/java/de/pulselibre/WearableCanonicalIntegration.kt`** (plus Tests/Allowlisten/Doku).
Keine Änderung an `DatabaseCanonicalObservationStore.kt`-Transaktionslogik, `CanonicalObservationWriteContract.kt`,
`WearableCanonicalDiagnostics.kt`, Schema, Backup v22, R1-Recorder/Queue, FIT-Pfad, Readern/Export, Gamification,
Lease/Recovery/Hardware oder Release.

- **Typisierte Ablehnung:** `CanonicalSessionRejectionReason.TERMINAL_FAILURE`,
  `CanonicalSessionRejection(reason, terminalFailure)`; `CanonicalWearableSession.rejection`, `isRejected`,
  `terminalFailureOrNull()`; rejected Wrapper ohne Delegate/Sessionzugriff mit festem sicheren Fehlercode
  `canonical_recorder_terminal_failure_<ThrowableSimpleName>` bzw. `canonical_session_inactive`.
- **Admissionsreihenfolge:** `openSession()` prüft Zustand/Admission unter Lock (`admitSessionLocked()`) **vor**
  Adapter-Auswahl (`registry.adapterFor`) und `adapter.openSession()`; keine Adapteraufrufe unter dem Recorder-Lock.
  `FAILED` liefert explizit rejected Wrapper ohne Registry-/Adapterzugriff. Immer noch non-null, damit bestehende
  Aufrufer/Originaltests (V1/V2) fail-closed weiterarbeiten können; rejected Zustand und Fehler sind explizit sichtbar.
- **Race-Cleanup:** `abortSessionAdmission(token)` gibt aktive Admission frei, führt bei letzter Admission nötige
  Owned-Store-Bereinigung/expliziten Close/FAILED-Cleanup einmal aus und meldet terminal/closing/cleanup-Fehler.
  Wird der Recorder während `adapter.openSession()` terminal oder wird explizit geschlossen, wird die gerade
  geöffnete Adapter-Session außerhalb des Locks geschlossen (Fehler als suppressed erhalten), die Admission
  freigegeben und niemals eine nutzbare Session veröffentlicht; terminale Fälle liefern rejected Wrapper,
  Closing-Fälle `IllegalStateException("canonical recorder is closing")`.
- **Token-/Ressourcenguards:** `isSessionUsable(token)` (token aktiv/nicht released, Recorder OPEN ohne Close-Request/
  closeFailure); `bindTransportReservation`, `startCollection`, `syncHistory`, `refreshMetadata`,
  `requestEndActivity` prüfen rejected/token usability vor jedem Delegate-Aufruf und liefern typisierte
  `WearableEvent.Failed` (keine Delegate-/Collection-/History-Ressource). `HistorySession.start` prüft denselben
  Zustand zusätzlich gegen Races und beendet ohne Delegate-`syncHistory`.
- **Quiescence-State-Maschine:** private Felder unter `quiescenceLock` (`quiescenceTicket`, `quiescenceCallbackSeen`,
  `quiescenceCallbackReady`, `quiescenceDelegateActive`, `quiescenceDelegateSucceeded`,
  `quiescenceDelegateFailed`, `quiescenceCompletionClaimed`, `quiescenceUserDelivered`,
  `quiescenceUserCallbackFailure`); `quiescenceState` bleibt lock-frei lesbar (volatile) und wird nur unterLock
  geschrieben; `awaitSessionIdle(token)` wartet auf admitted Writes ohne Token-/Generation-Freigabe.
  Callback-Aufruf wird genau einmal angenommen, Timer gecancelt, admitted Arbeit gedraint, User-Callback genau
  einmal nach Drain aufgerufen; Session-Release/Generationenrotation/`COMPLETED` erst **nach** Rückkehr des
  Delegate-Close-Aufrufs. Delegate-Exception vor Callback oder nach Callback führt terminal `FAILED` mit
  Primärfehler; User-Callback-Exception, die durch den Delegate unverändert propagiert, bleibt User-Fehler (kein
  Recorder-FAILED), Release wird dennoch abgeschlossen und User-Fehler propagiert; fängt der Delegate den
  User-Fehler und wirft eine eigene Exception, bleibt diese primär, User-Fehler wird suppressed. Release-/Owned-
  Helper-Fehler beim Abschluss setzen `quiescenceState=FAILED`/Recorder FAILED und propagieren den Release-Fehler;
  Timer bleibt bounded one-shot, Late-/Duplicate-Callbacks zählen exakt, ohne doppelte Freigabe/Benachrichtigung.
- **Offene-Verbesserung / Kompatibilität:** rejected `quiescenceState` startet `FAILED`; `closeWhenQuiescent` auf
  rejected Wrapper ruft weder Delegate noch User-Callback und setzt `FAILED`; `recorder.close()` bleibt auf `FAILED`
  idempotenter No-op (Original V1), Zustand bleibt `FAILED` und `terminalFailureOrNull()` erhält den Primärfehler.

## 6. Terminaler Session-Admission-Vertrag

- Reihenfolge: Zustands-/Fail-Closed-Prüfung → Admission/Token unter Lock → Adapter-Auswahl/-Session-Erzeugung
  außerhalb Lock → Revalidierung der Admission → Veröffentlichung.
- Bei bereits `FAILED`: keine Adapter-/Transport-/Collection-/History-/Metadaten-/Activity-/Close-Ressource; jeder
  neue Aufruf liefert expliziten rejected Wrapper/Fehlerevents; `activeSessions` bleibt unverändert.
- Bei terminalem Wechsel während einer laufenden Open-Admission: geöffnete Adapter-Session wird genau einmal
  geschlossen, Admission freigegeben, Owned-Resources nach activeSessions=0 genau einmal aufgeräumt, kein nutzbarer
  Wrapper veröffentlicht.
- Paralleles explizites `recorder.close()` während Open: Opening wird nach Rückkehr mit `IllegalStateException`
  abgelehnt, geöffnete Session geschlossen, Owned-Stores genau einmal geschlossen, Recorder `CLOSED`.
- Bereits laufende/admitted Sessions nach Terminalfehler: bestehende Callbacks/Writes werden weiter über Token/
  Zustand abgelehnt; Historie-Commits respektieren Zustand; Schließen aktiver Sessions bleibt sicher und führt
  Cleanup erst nach Quieszenz aus. Externe Ports bleiben unberührt im Eigentum des Aufrufers.

## 7. Delegate-Exception-/User-Callback-Vertrag

- Delegate-Exception **vor** Callback: `quiescenceState=FAILED`, Recorder `FAILED`, Primärfehler erhalten, Timer/
  Pending bereinigt, keine späte Callback-Wirkung, Owned-Cleanup nach Quieszenz genau einmal.
- Delegate-Callback erfolgreich, Delegate kehrt erfolgreich zurück: admitted Writes gedraint, User-Callback einmal
  nach Drain, danach Session-Release/Generationenrotation und `COMPLETED` unter Lock.
- Delegate-Callback erfolgreich, danach Delegate-Exception: Callback gilt als eingetreten (User-Callback genau einmal),
  Recorder wird terminal `FAILED`, Primärfehler erhalten, keine Wiederverwendung/neue Ressourcen.
- Externer `onQuiescent`-Callback wirft direkt durch den Delegate: User-Fehler propagiert unverändert, Recorder wird
  nicht wegen User-Fehlers `FAILED`, Session wird freigegeben, `quiescenceState=COMPLETED` (Release erfolgreich).
- Delegate fängt User-Callback-Exception und wirft eigene Exception: Delegate-Exception ist primär/terminal,
  User-Callback-Exception bleibt als suppressed nachvollziehbar; keine Doppelbenachrichtigung.
- Externe Ports werden nie geschlossen; Owned-Ports genau einmal; keine erzwungene Freigabe unter in-flight Writes;
  kein Self-Deadlock (Adapter/User-Callbacks laufen außerhalb der Recorder-/quiescence-Locks, soweit Callback-
  Rückrufe betroffen sind).

## 8. Quiescence-Zustandsmodell und Linearisierungspunkte

Zustände: `NONE → AWAITING_QUIESCENCE → TIMED_OUT → COMPLETED` bzw. `→ FAILED` (kein COMPLETED nach FAILED, kein
TIMED_OUT nach endgültigem COMPLETED/FAILED, keine überholte Callback-Wirkung).

- **Timeout:** Recorder-Lock markiert Ticket `timedOut` atomar (nur wenn weder completed/failed/timedOut und monotone
  Zeitgrenze erreicht), erhöht `timedOutQuiescenceCloses`, diag `quiescence_timeout`; Session-Hook setzt `TIMED_OUT`
  unter `quiescenceLock` nur bei `AWAITING` ohne Callback/Delegate-Fehler. Timer ist one-shot, keine Retries.
- **Callback-Admission:** unter `quiescenceLock` + Recorder-Ticket-Lock: erster Callback setzt `callbackSeen`,
  entnimmt Ticket, `completeQuiescenceWait` dekrementiert Pending/TimedOut, cancelt Task; Late-Callback-Zähler bei
  `wasTimedOut`; weitere Callbacks nur `quiescence_duplicate_callback`. Kein Callback nach Terminalfehler wirkt.
- **Drain:** `awaitSessionIdle` wartet auf Token-inFlight (Live-Write/History-Commit) unter Recorder-Condition,
  ohne Token freizugeben.
- **Release/Rotation:** erst nach erfolgreicher Rückkehr von `delegate.closeWhenQuiescent()`; `releaseSession`
  unter Recorder-Lock (wartet in-flight, dekrementiert activeSessions, schließt Owned-Store/rotiert Generation beim
  letzten Session-Ende). Fehler setzt FAILED und propagiert.
- **COMPLETED:** wird unter `quiescenceLock` erst nach erfolgreichem `releaseSession` gesetzt; `FAILED` bei
  Delegate-/Release-Fehler. Beobachtung liest volatile State ohne Blockade; widersprüchliche Übergänge werden durch
  Prüfung unter Lock verhindert.

## 9. Fehlersichtbarkeit und Produktionskonsumenten

- Auditierte Konsumenten: `WearableCanonicalRecorder`/`WearableAdapters.openCanonicalSession`,
  `CirqaRecorderLink` (`start*` leitet `WearableEvent.Failed.safeMessage` an `startResult` weiter; `close`/
  `closeWhenQuiescent`), `CirqaContinuousRecordingService` (Recorder je Open; Start-/History-Fehlerpfade),
  `MainActivity` (Session-Open/Callback), `DatabaseCanonicalObservationStore`, `WearableCanonicalDiagnostics`,
  `DiagnosticsCollector`. Keine größere API-Umstellung; bestehende Rückgabetypen/Signaturen erhalten.
- Späte Aufrufer erkennen Terminalzustand über `recorder.technicalDiagnostics().state == "FAILED"`,
  `recorder.terminalFailureOrNull()` (Originalfehler identisch), `session.isRejected`,
  `session.rejection.terminalFailure`, `session.terminalFailureOrNull()`, feste Fehlerevents. `close()` bleibt auf
  `FAILED` no-op (idempotent), setzt aber nie `CLOSED`/wiederverwendbar und erhält den Primärfehler; rejected Session-Close ist
  no-op ohne Delegate. `quiescenceState` rejected = `FAILED`; erfolgreicher Close vs. terminaler Close bleiben
  unterscheidbar. Keine personenbezogenen Daten/Messwerte in Meldungen; nur fester Code + Exception-SimpleName.

## 10. Vollständige neue Testmatrix (Q4)

- **`Wave16h2TerminalAdmissionInstrumentedTest` (5 Tests, PR A, Targeted `52024157431` 5/0/0/0):**
  1. `failedRecorderRejectsOpenBeforeAdapterAndQuarantineDelegatesNothing` (FAILED vor Open, null Adapter-/Delegate-
     Aufrufe, explizite rejected Events, Originalfehler erhalten, qstate FAILED, später Close/Open unverändert).
  2. `terminalFailureDuringInFlightOpenClosesOpenedSessionAndCleansOwnedResourcesOnce` (FAILED während laufender
     Open-Admission; Adapter-Session genau einmal geschlossen, Owned-Stores genau einmal, keine nutzbare Session).
  3. `terminalFailureAndAdapterOpenExceptionReturnsRejectedWithoutLeakingResources` (FAILED während
     Adapter-Erzeugung + Adapter-Exception; rejected Wrapper, Cleanup einmal, Primärfehler erhalten).
  4. `concurrentOpenAndExplicitRecorderCloseNeverPublishesUsableSession` (Open/Close-Race: Session geschlossen,
     `IllegalStateException`, CLOSED, keine aktive Session).
  5. `inactiveTokenRejectsStartCollectionAndSyncHistoryWithoutDelegateCalls` (ungültiger Token vor Start/Sync/
     Metadata/Bind/Activity; keine Delegate-Aufrufe, typisierte Failed-Events, keine Writes).
- **`Wave16h2QuiescenceLifecycleInstrumentedTest` (11 Tests, PR B, Targeted `52026179624` 11/0/0/0):**
  Delegate-Exception vor Callback; Callback-dann-Delegate-Exception terminal; User-Callback-Exception als User-Fehler;
  Delegate fängt User-Exception und wirft eigene (primary/secondary); blockierter Live-Write (Callback/COMPLETED
  erst nach Drain/Release); blockierter History-Commit (Cancel-/Atomaritätsvertrag, Drain vor Callback/COMPLETED);
  Timeout-vor-Callback mit Late-Callback/duplicate; Callback-vor-Timeout mit gecanceltem Timer/duplicate;
  paralleler Callback/Timeout-Race über 10 Wiederholungen (Timeout/Late konsistent 0/0 oder 1/1, final COMPLETED,
  Tasks0, delivered1); Callback während Recorder-Close (CLOSE_REQUESTED, Owned-Close erst bei Quieszenz einmal);
  Helper-Cleanup-Fehler während Quieszenz (FAILED, Release-Fehler propagiert, kein COMPLETED).
- **Aktive Testvertragskorrekturen (gleiche Testzahlen, keine Entfernung/Abschwächung; PR A):**
  `Wave16f1LifecycleContractInstrumentedTest` (16), `Wave16f1OwnerContractInstrumentedTest` (10),
  `Wave16f2TerminalQuiescenceInstrumentedTest` (14) prüfen nach terminalem Fehler nun explizit rejected Wrapper,
  keine Delegate-Collection, typisierte Failed-Events und unveränderte Port-/Cleanup-Grenzen statt des alten
  Delegate-delegierenden Quarantäneverhaltens. Gezielte Läufe auf `edb9fbc4`: 16/0, 10/0, 14/0; außerdem
  `Wave16f2GenerationRetention` 4/0, `Wave16f1ReentrantLifecycle` 14/0, `Wave16dLifecycleRace` 15/0.

## 11. Q5 – Originaltests und Regressionen

- **16G-Original (13 Tests, byteidentisch SHA `81b0f1c5…`)** Test-only `server/w16h2-orig16g` @ `e40e8ac6`, Run
  **`52027925377`**: XML **13 Tests / 1 Failure / 0 Errors / 0 Skips** = **12 PASS / 1 FAIL**.
  - PASS: `v2QuarantineSessionMustNotOpenAdapterOrDelegateResources` (alle Zähler 0),
    `v4QuiescenceStateMustNotBeCompletedBeforeReleaseFinishes`, `v4TimeoutCallbackRaceIsAtomicAndBounded`,
    `v3OnQuiescentCallbackExceptionRemainsUserErrorAndDoesNotReleaseTwice`, `v1FailedCloseVisibility...`,
    `reentrantSessionCloseFromLiveObserver...`, `bUncertainRollback...`, `aOutcomePartition...`,
    `combinedCommitAndHelperRetire...`, `realCommitErrorRollsBack...`, `cSequence...`, `dPublicTime...`.
  - **FAIL (struktureller Harness-Konflikt, P2/V2 vs. V3):** `v3DelegateExceptionAfterQuiescenceCallbackMustBeTerminal`:
    nach dem terminalen Failure öffnet der Test eine neue `FakeSession` und ruft
    `freshCanonical.startCollection(...)` und danach **direkt** `fresh.emitLive(...)`; `emitLive` erwartet, dass der
    alte Quarantäne-Wrapper `fresh.startCollection` am Delegate aufruft (setzt `liveListener`). H2/V2 verlangt
    jedoch nach FAILED **null** Adapter-/Delegate-Ressourcenaufrufe (V2 prüft `startCount == 0`). Der Test endet in
    `FakeSession.emitLive` mit `NullPointerException` (liveListener null), bevor die Contract-Assertions (die
    dahinterliegende Eigenschaften FAILED/Primary/delivered=1/no write sind in den neuen/aktiven Tests PASS)
    erreicht werden. Unveränderte Originaldatei belassen; **DECISION_REQUEST** siehe §16.
- **16E-Original (8 Tests, byteidentisch SHA `c2d758f2…`)** `server/w16h2-orig16e` @ `2589360d`, Run **`52027928201`**:
  XML **8 Tests / 1 Failure / 0 Errors / 0 Skips** = **7 PASS / 1 FAIL**.
  - **FAIL (gleicher struktureller Harness-Konflikt):** `delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose`
    ruft nach FAILED `c2.startCollection(...)` und `s2.emit("dfr-direct")` auf der ungeöffneten `FakeSession` (NPE
    `FakeSession.emit`, liveListener null). Die Eigenschaft (keine neuen Writes/kein Reopen) ist durch aktive
    korrigierte Tests und `Wave16h2TerminalAdmissionInstrumentedTest` abgedeckt; Original unverändert.
  - Übrige 7 PASS (inkl. Port-Ownership, Zyklen, Reentrant, Unknown-Metric, Time, Helper-Uncommitted).
- **16C-Original (16 Tests, byteidentisch SHA `922a7d12…`)** `server/w16h2-orig16c` @ `5954c6d4`, Run **`52027931062`**:
  XML **16 Tests / 4 Failures / 0 Errors / 0 Skips** = 12 PASS + exakt die 4 genehmigten Q2/Q4-Ownership-
  Abweichungen (`sameExternalPortForLiveAndHistoryClosesExactlyOnce`, `recorderCloseFailureIsRetainedAndBlocksReopen`,
  `delegateCloseFailureIsPreservedWhenPortCloseAlsoFails`, `closeWhenQuiescentDelegateThrowMustStillReleaseSession`),
  0 unerwartete Fehler. Unverändert.
- **Aktive Lifecycle-Suiten (jeweils 0 Failures / 0 Errors / 0 Skips, Tree `a83ffd94` == `edb9fbc4`):**
  `Wave16f1LifecycleContract` 16/16 (`52026250297`); `Wave16f1OwnerContract` 10/10 (`52026252861`);
  `Wave16f2TerminalQuiescence` 14/14 (`52026255452`); `Wave16f2GenerationRetention` 4/4 (`52026258097`;
  `reuseCycles20_100_1000KeepResourcesBoundedAndReleaseOldGenerations`: 20 geschriebene reale SQLite-Zyklen
  (20 Zeilen/20 distinct, helperOpens/Closes 20, keine Duplikate/Verluste), 80+900 No-Write-Zyklen = 100/1000 Zyklen,
  parallele Leser (`parallelReadersStayConsistentDuringGenerationRotations`), 100 gemischt Owned/External-Zyklen
  (`mixedOwnershipCyclesKeepExternalPortsOpenAndCloseOwnedDefaultsOnce`), `heapDelta100to1000` < 4 MiB, WAL bounded,
  0 offene Helper-FDs, WeakRef-Generationen garbage-collectible, Fehlerfall-Rotation geprüft);
  `Wave16f1ReentrantLifecycle` 14/14 (`52026260769`); `Wave16dLifecycleRace` 15/15 (`52026263753`).
  `Wave16h2TerminalAdmission` 5/5 (`52024157431`, `fd121af9`, Source identisch `2c29b1c9`); `Wave16h2QuiescenceLifecycle`
  11/11 (`52026179624`, `edb9fbc4`).
- **16H.1 / Store / MixedLoad Regressionen auf Tree `a83ffd94` (`c3e1833c` Doku-Tree identisch):**
  `Wave16h1OutcomeIntegrityInstrumentedTest` Run `52031940353` **13/0/0/0** (Artefakt `17945246365`);
  `CanonicalObservationStoreInstrumentedTest` Run `52031943101` **23/0/0/0** (Artefakt `17944597354`);
  `WriteGateMixedLoadInstrumentedTest` Run `52031945623` **4/0/0/0** (Artefakt `17944982881`). JVM-/Build-Unit-Tests
  in jedem PR-/Target-Run grün (inkl. #1423/#1424/#1425 Build-Jobs).
- **API-35-FULL auf `c3e1833c` (C-Merge, Code-/Testtree = final):** Run **`52032660450`** (Build/Unit/Lint/APK
  success; Emulator success) XML **803 Tests / 0 Failures / 0 Errors / 6 bekannte Bestandsskips** (erwartet 787
  Bestand + 5 A + 11 B), Artefakt `pulselibre-instrumentation-coverage` **`17945888333`**; weitere Artefakte
  `pulselibre-combined-jacoco` `17946625918`, `pulselibre-jvm-jacoco` `17945243021`,
  `pulselibre-signed-release-update-apk` `17944604130`. Finaler FULL auf exakt finalem D-Merge (Doku-only, gleicher
  Code-/Testtree) mit Run-ID/XML/Artefakt im Abschlussbericht Research #31.

## 12. Q6 – Performance- und Ressourcenmessungen (3 Wiederholungen)

- Test-only-Hülle `Wave16h2ControlledBenchmarkSuiteInstrumentedTest` (nicht gemergt), synthetische isolierte
  SQLite-/Preferences-Wurzeln im API-35-Emulator, keine Hardware-/Energiebehauptung. Baseline `600178c4`
  (`server/w16h2-bench-base` @ `29dedd15`, Run **`52029348702`**, XML 6/0/0/0) vs. Final `a83ffd94`
  (`server/w16h2-bench-final` @ `d3480b3e`, Run **`52029346110`**, XML 6/0/0/0), jeweils 3 Wiederholungen je Szenario.
  Rohlogs (System.out der Emulator-Läufe, nicht als Repo-Evidenz committet): `/tmp/opencode/w16h2_bench_base.txt`
  und `/tmp/opencode/w16h2_bench_final.txt` (Artefakte `17944591439`/`17944044385`). Alle Szenarien 3/3 ohne
  Fehler/Lecks; Zahlen sind Emulator-/Host-abhängig (Hostvarianz ±~1–6 %).
- **Atomare History-Commits (W16A_HISTORY_PROFILE, 5k/25k/50k/100k Records, 3 Reps):** Median `completeMs`
  Base→Final: 5k 552→543 ms; 25k 2498→2508 ms; 50k 5014→5019 ms; 100k 10081→9976 ms (im Rahmen der Hostvarianz).
  `commitPhaseMs`-Median 5k ~9.9→10.0; 25k ~36.0→36.6; 50k ~71.3→72.7; 100k ~141.9→141.2; GC je Lauf 2/5/8/10
  unverändert; `retainedBufferBytes` ≤ 14.85 MB bei 100k, `afterCommitResidualBytes` ~188–263 KB (keine
  Wachstumsretention). `W16A_LIVE_DURING_HISTORY` (50k History + 40 Live-Writes, 3 Reps): Base/Final jeweils
  accepted=40, rejected=0, persisted=40, failed=0, completed=40, `peakQueue=40` (max 64), Median `historyElapsedMs`
  6950→6916 ms, keine Verluste/Duplikate.
- **Session-Zyklen (W16F4_SESSION_CYCLES, 20/100/1000 Zyklen, je 3 Reps):** Final: rows=cycles, distinct=cycles,
  duplicates=0, rejected=0, failed=0; helperOpens=helperCloses=20/100/1000; `openFds=0`, `walBytes=0`; Median
  `elapsedMs` Base→Final: 20: 232.7→235.95 ms; 100: 1082→1053 ms; 1000: 10393→10202 ms (cyclesPerSec Base→Final
  85.95→84.76; 91.92→94.96; 96.22→99.37). Heap-Delta je 20/100/1000 Lauf stets wenige KB bis ~172 KB (keine
  monotone Retention; Generator-Retention-Test prüft < 4 MiB zwischen 100 und 1000 Zyklen).
- **Helper-/Live-/Diagnose-Benchmarks (W16B_HELPER_BENCH, je 3 Reps):** `old_per_call` vs `new_owner` unverändert:
  atomar 1k/10k/50k `obsPerSec` Base 5.5–6.4k / 10.9–11.2k vs Final 5.6–6.4k / 10.3–11.2k im jeweiligen Modus;
  10k/50k `new_owner` 14.0–15.0k; `opens`/`closes` unverändert 10/100/500 (old) bzw. 1/1/1 (new_owner);
  `peakWalBytes` new_owner stabil 457–486 KB. Live 1k: `old_per_call` ~102 obs/s, `new_owner` ~751–766 obs/s,
  1000 vs. 1 open/close. Diagnose 10k Events: `recordMs` 7.6–17.0 ms, `flushMs` 1.2–1.8 ms, `single_flush`
  coalesced; keine Änderung am Produktionspfad.
- **Parallele Lifecycle-Quieszenz (W16H2_LIFECYCLE_QUIESCENCE, 120 Sessions, 4 Threads, 3 Reps):** Final 3/3
  delivered=120, writes=120, rows=120, distinct=120, failed=0, `gcCount=0`, `walBytes=0`; `elapsedMs`
  230.19/232.72/227.85 (Base 219.28/216.19/213.37; Median +~6 % durch Admission-/Quiescence-Prüfungen),
  `sessionsPerSec` ~515–527 (Base ~547–562), `cpuMs` 237–243 (Base 223–227), `heapDeltaBytes` identisch 217–246 KB.
  Keine neuen globalen Locks im normalen Messwertpfad; Quiescence-Lock nur Lifecycle-Close/Callback/Timeout.

## 13. Ressourcen-/Retention-Grenzen

- Bestehende Helper-Reuse-/Generationenrotation bleibt erhalten; keine neuen globalen Locks im normalen
  Messwertpfad (Quiescence-Lock nur Lifecycle-Close/Callback/Timeout, Adapter/Delegate nie unter Recorder-Lock).
- Keine neuen Hintergrunddienste/Retries/synchronen Disk-I/Os; bounded one-shot Timeout unverändert
  (`QUIESCENCE_TIMEOUT_MS=5000`, SharedQuiescenceScheduler ein Daemon); unflushed-Diagnose-Durabilitätsgrenze
  unverändert. Offene FDs/WAL/Heap/Session-Zyklen 20/100/1000 werden in Q6/Existing-Suiten gemessen; keine
  Produktivdaten/Health-Rohdaten verwendet.

## 14. Q7 – Finale Pflichtchecks

- Finaler API-35-FULL auf exakt finalem Main: C-FULL `52032660450` auf `c3e1833c` **803/0/0/6** (Artefakt
  `17945888333`); finaler FULL auf D-Merge (Doku-only-Nachtrag, gleicher Code-/Testtree) in Research #31 mit
  Run-ID/XML/Artefakt.
- Dependency Submission auf finalem Main: Main-Dispatch **`52033122411`** auf exakt `c3e1833c` (Head-SHA
  `c3e1833c288c47b7607fc4c1cd29875e23276ab9`) **success**; PR-Dependency-Reviews/Graph für A/B/C grün; D-Doku-Nachtrag
  auf gleichem Code-/Testtree.
- Python `python3 -m unittest discover -s tools -p 'test_*.py'`: **183 Tests OK** auf C-Branch/`a83ffd94`-Tree;
  Workflow-Struktur 14/14 OK; `python3 tools/public_boundary_check.py`: **PASS**.
- 6 bekannte Bestandsskips unverändert: `CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning`,
  `HistoryReadBenchmarkTest.historyReadTimings`, `Issue628S10RecoveryTest` (2), `LiveImportPipelineBenchmarkTest` (2).
  Keine neuen Skips, keine Testentfernungen, keine Allowlist-Entfernung; nur additive Klassen `Wave16h2TerminalAdmission`,
  `Wave16h2QuiescenceLifecycle`.

## 15. Q7 – Prüfvormerkungen W1–W3 für 16I (nicht in 16H.2 bearbeitet)

- **W1 – Datensatzidentität innerhalb der Outcome-Partition:** `hasCompleteRecordPartition` prüft Anzahl/Kategorien,
  nicht die Übereinstimmung der Outcome-Identitäten mit der tatsächlichen eingereichten Record-Liste; denkbar bleibt
  ein doppelter Outcome für denselben Record bei fehlendem anderen Record mit rechnerisch stimmiger Summe. Keine
  Änderung in 16H.2; unabhängige Prüfung/Test in 16I.
- **W2 – Planungsreport vs. Ergebnisreport:** Trennung ist dokumentiert/getestet, aber nicht vollständig typseitig
  erzwungen; ein hypothetischer `classify()`-Planungsreport könnte theoretisch als Port-Ergebnis verwendet werden.
  Keine vorsorgliche große API-Umstellung in 16H.2; Prüfung in 16I.
- **W3 – Generische Live-Fehlerklassifikation:** Die 16H.1-Änderungen an StorageFailure-Kategorien/Record-
  Zuordnungen im generischen Live-Pfad wurden nicht umgebaut; unabhängige Kontrolle der tatsächlichen
  Live-Konsumenten/Diagnosen/Statusweiterleitungen in 16I (16H.2 prüft nur die Lifecycle-Konsumenten).
- Kein konkreter neuer Datenintegritätsfehler im Rahmen der 16H.2-Arbeiten nachgewiesen; falls in 16I reproduzierbar,
  DECISION_REQUEST + Test statt eigenmächtiger Umbau.

## 16. Risiken, akzeptierte Grenzen und DECISION_REQUEST

- **DECISION_REQUEST (struktureller Originaltest-Konflikt, kein Produktionsfehler):**
  - Entscheidung: Wie sollen die byteidentischen archivierten Originale 16G `v3DelegateExceptionAfterQuiescenceCallbackMustBeTerminal`
    und 16E `delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose` mit H2/V2 in Einklang gebracht
    werden? Beide rufen nach terminalem FAILED `startCollection` + direktes `FakeSession.emit` auf der nie
    geöffneten Session und setzen damit voraus, dass der Quarantäne-Wrapper den Delegate kontaktiert; H2/V2 verbietet
    genau dies (V2 prüft alle Delegate-Zähler ==0).
  - Optionen: A) Owner bestätigt H2 strikt; die zwei historischen Test-Harnesses werden als bekannte strukturelle
    Abweichung akzeptiert (aktive Suiten + neue Tests prüfen die Eigenschaften mit korrektem Fixture: 16G 12/1, 16E
    7/1). B) Owner genehmigt kontrollierte Fixture-Anpassung der archivierten Tests (nicht eigenmächtig; Original
    bliebe als Evidenz erhalten, neue Kopie würde Fail-Closed-API nutzen). C) H2 zurücknehmen/zulassen, dass
    Quarantäne-Sessions weiter Delegate-Ressourcen öffnen — widerspricht V2/Owner-Freigabe, nicht empfohlen.
  - Empfehlung: Option A (H2/V2 unangetastet lassen; Eigenschaften sind durch aktive/neue Tests belegt; Originale
    unverändert auf Test-only-Branch dokumentiert). Risiko: Q5-Originalziel 13/13 bzw. 8/8 wird wegen Harness-NPE
    nicht erreicht; kein Datenintegritäts-/Sicherheitsverlust.
  - Keine Änderung an Originaldateien; kein Produktivcode betroffen.
- **Weitere Grenzen:** P3-16G-5 Verbesserung bleibt klein/kompatibel (non-null rejected Wrapper wegen V1/V2; kein
  neues öffentliches Interface); terminale Recorder werden in Produktion meist nicht über mehrere `openCanonicalSession`
  hinweg wiederverwendet (jeder Produktivaufruf erzeugt neuen Recorder), Verhalten ist dennoch fail-closed und über
  Session/Recorder-Properties und Fehlerevents sichtbar. Keine Akku-/Hardware-/Energiebehauptung; Hostvarianz bei
  Benchmarks. Keine vollständige Welle-16-/Release-Abnahme; #1341 bleibt Release-Blocker; #1204/AP06.07/S8 gesperrt;
  D1–D8 außerhalb des Auftrags; Architektur A–C ja, D–E nein (CIRQA 0 kanonische Zeilen); keine Welle 17.

## 17. SAFE_NEXT

- Keine Welle 17/16I-Implementierung, keine produktive CIRQA-Umschaltung, keine R1-/FIT-/Schema-/Backup-/
  Hardware-/Lease-/Recovery-/Release-Änderung. Nach unabhängiger Prüfung von 16H.2: Owner-Entscheidung zum
  Originaltest-Harness-Konflikt (A/B/C) und zu W1–W3 für 16I; anschließend unabhängige 16I-Kontrolle der drei
  Lifecycle-Fixes und der 16H.1-Verträge. Tickets #496/#1199/#1200 bleiben offen; Research #31 aktualisiert.
