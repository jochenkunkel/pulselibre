# Welle 16F.2 – Handoff (Q3–Q4: Store-Retention, terminale Fehler und Quiescence)

**Status:** Teilwelle 16F.2 (Q3–Q4) abgeschlossen; **16F.3 nicht begonnen**. Keine produktive CIRQA-Umschaltung,
keine R1-/FIT-Änderung, keine Recorder-Batches, keine Schema-/Backup-Änderung, keine Produktionsdatenbank, keine
Hardware, keine Lease-/Recovery-/R1-Recovery-Gate-Änderung, kein Release. #1341 bleibt fachlicher Release-Blocker;
#496/#1199/#1200 bleiben offen; #1204/AP06.07/S8 bleiben gesperrt.

## 1. Ausgangs- und finaler Main

| Stand | SHA | Anmerkung |
|---|---|---|
| Ausgangs-Main (16F.1 final) | `aa7b9921c54ae98384ac28a40d91f1a396ce0949` | 16F.1 Q0–Q2 (PRs #1390/#1391/#1392); FULL `51869019185` XML 741/0/0/6; Gamification G1–G9 integriert und erhalten |
| Zwischen-Main nach Q3 | `bfd896c5e9fc944d2cb188be843fe17d36909f55` | Merge #1395 (Q3) |
| Finaler Funktions-Main (Q3+Q4) | `425b572f25693f7c536675fa5c446ae1cdd52135` | Merge #1397 (Q4); Post-Evidence `server/w16f2-post-evidence` Head `6d9a252b42d34014afaf32547fbff4e122311fb7` auf diesem Stand |
| Finaler Repository-Main nach diesem Handoff-Dokument | exakter Merge-SHA dieses Handoff-PR, dokumentiert im 16F.2-Abschlussbericht Research #31 | dieses Dokument ändert nur `docs/architecture/WAVE16F2_HANDOFF.md`; danach finaler API-35-FULL auf exakt diesem Main |

Parallele Gamification-PRs #1393/#1394 wurden nicht berührt; alle Gamification-Dateien bleiben unverändert.

## 2. PRs, Heads und Merge-SHAs

| PR/Quest | Branch | Head-SHA | Merge-SHA | Pflichtchecks / gezielte Nachweise |
|---|---|---|---|---|
| #1395 Q3 Store-Objektretention | `server/wave16f2-q3-retention` | `d109a8b59b4772d5dc45134b61ea9d8cd930bbf5` | `bfd896c5e9fc944d2cb188be843fe17d36909f55` | Android CI `51920816504` success, Dep-Review `51920816517` success, Graph `51920816505` success; Targeted `Wave16f2GenerationRetentionInstrumentedTest` `51920827521` XML **4/0/0/0**; Owner-Regression `Wave16f1OwnerContractInstrumentedTest` `51918780318` XML 10/0/0/0 (erster Retention-Lauf `51918778105` scheiterte nur an paralleler Schema-Initialisierung im Test, behoben durch initialisierte Read-Only-Handles; Produktionscode unverändert) |
| #1397 Q4 terminale Fehler/Quiescence/Callback-Fenster | `server/wave16f2-q4-terminal` | `30ecc63a584d76ae5f7c92358b4904f4130b388a` | `425b572f25693f7c536675fa5c446ae1cdd52135` | Android CI `51923977752` success, Dep-Review `51923977742` success, Graph `51923977726` success; Targeted API-35 auf Head `30ecc63a`: `Wave16f2TerminalQuiescenceInstrumentedTest` `51924005664` XML **14/0/0/0**, `Wave16f1ReentrantLifecycleInstrumentedTest` `51924000517` XML **14/0/0/0**, `Wave16f1LifecycleContractInstrumentedTest` `51924003154` XML **16/0/0/0**, `Wave16f1OwnerContractInstrumentedTest` `51924010583` XML **10/0/0/0**, `Wave16dLifecycleRaceInstrumentedTest` `51924008211` XML **15/0/0/0** (erster Zwischen-Head `d29885d3` hatte nur einen Testhelfer-Compilefehler, behoben in `30ecc63a`) |
| Q3+Q4 Post-Evidence (Test-only, kein Merge) | `server/w16f2-post-evidence` | `6d9a252b42d34014afaf32547fbff4e122311fb7` | — | Targeted `L3Wave16eAcceptanceInstrumentedTest` `51925609581` XML **8/5/0/0** auf `425b572f` |

## 3. Tatsächliche Produktionsänderungen

### Q3 – Generationenbezogene Default-Port-Verwaltung (`WearableCanonicalIntegration.kt`)
- `closedPorts` ist nur noch die **generationenlokale** Registry der aktuell geschlossenen eigenen Ports (maximal 2
  Einträge). Nach erfolgreichem Auto-Close (`performAutoCloseOwnedLocked`) oder explizitem Clean-Close
  (`performExplicitCloseLocked`) rotiert `rotateOwnedDefaultsLocked()` die eigenen Default-Stores auf frische
  `DatabaseCanonicalObservationStore`-Instanzen, leert `closedPorts` und erhöht `generationOrdinal`.
- `ensureReusableLocked()` legt im Zustand `CLOSED` keine weiteren Default-Stores mehr an (die Rotation hat frische
  Instanzen bereits vorbereitet), sondern öffnet nur den Recorder-Zustand. Geschlossene Default-Stores werden nie
  wiederverwendet; `ownsDefaultLive`/`ownsDefaultHistory` und caller-eigene externe Ports bleiben unverändert.
- Fehlgeschlagener Owned-Close rotiert **nicht**, setzt `FAILED`/`terminalCleanupDone` und lässt die Registry
  generationenbounded (≤2); externe Ports werden nie geschlossen. Parallele Sessions derselben Generation teilen die
  Default-Ports bis zur letzten Session (`activeSessions`-Guard); eine Rotation erfolgt ausschließlich bei
  `activeSessions == 0` und nach In-Flight-Abschluss.

### Q4 – Terminaler Fehler, Quiescence-Diagnose, Callback-Fenster (`WearableCanonicalIntegration.kt`, `WearableCanonicalDiagnostics.kt`)
- **Terminales FAILED:** `releaseSessionAfterDelegateFailure()` und fehlgeschlagene Owned-Closes setzen den Recorder
  dauerhaft auf `FAILED`; der erste primäre Fehler bleibt in `closeFailure` erhalten, weitere Delegate-/Cleanup-Fehler
  werden als `suppressed` angehängt oder separat erhalten. `close()` auf `FAILED` ist ein idempotentes No-op (setzt
  weder Zustand zurück noch öffnet Default-Stores). Eigene Default-Ports werden erst geschlossen, nachdem alle aktiven
  Sessions freigegeben und `inFlightOperations == 0` ist (`finalizeFailedCleanupLocked`); externe Ports bleiben offen.
- **Keine Writes/kein Reopen im FAILED-Zustand:** Admission (`liveListener`, `beginHistoryCommit`) prüft `FAILED`
  (auch bei geöffneten externen Ports); `openSession()` liefert auf `FAILED` einen nicht gezählten Quarantäne-Wrapper
  mit inaktivem/released Token, der keinerlei Writes/History-Commits zulässt und keine Timer/Ressourcen öffnet
  (`activeSessions` bleibt unverändert); `syncHistory`/`startCollection`/`emit` bleiben fail-closed; `close()` des
  Wrappers ist idempotent. Bereits zugelassene In-Flight-Writes laufen unter dem bestehenden In-Flight-Guard zu Ende.
- **Bounded Quiescence-Diagnose:** `QuiescenceCloseState` (`NONE`, `AWAITING_QUIESCENCE`, `TIMED_OUT`, `COMPLETED`,
  `FAILED`), `CanonicalWearableRecorder.technicalDiagnostics()` (`state`, `activeSessions`, `inFlightOperations`,
  `pendingQuiescenceCloses`, `timedOutQuiescenceCloses`, `terminalFailureType`, `generationOrdinal`; keine Messwerte/IDs)
  und injizierbare `quiescenceScheduler`/`monotonicTimeMs`/`quiescenceTimeoutMs` (`QUIESCENCE_TIMEOUT_MS = 5_000L`).
  Produktion nutzt genau einen geteilten Daemon-Thread (`SharedQuiescenceScheduler`, `removeOnCancelPolicy=true`),
  keine per-Session-Threads; Timeout ist ein **einmaliger** Task (keine Retries), setzt bei fehlendem Callback
  `TIMED_OUT`, erhöht den festen Diagnosezähler `quiescence_timeout` (Fehlercode, keine persönlichen Daten), bestätigt
  keine Quiescence, schließt nichts physisch und öffnet nichts automatisch. Später Callback nach Timeout setzt
  `quiescence_late_callback`, gibt die Session frei und schließt eigene Defaults erst dann; doppelte Callbacks erhöhen
  `quiescence_duplicate_callback` und werden ignoriert; synchroner Delegate-Fehler bricht den Timer ab, setzt `FAILED`
  und den Recorder terminal.
- **Diagnose:** Drei feste Zähler `quiescence_timeout` (Fehler, lastErrorCode `quiescence_timeout`/Typ
  `QuiescenceTimeout`), `quiescence_late_callback`, `quiescence_duplicate_callback`; bestehende Diagnose-Schema-Version
  bleibt unverändert (keine Schema-/Backup-Version geändert); keine Werte, Geräte-IDs oder Messzeitpunkte.

## 4. Generationenbezogener Ressourcenvertrag

1. **Eine aktive Port-Generation:** owned Default-Stores gehören genau einer Generation (`generationOrdinal`).
   Interne Defaults werden nur beim Recorder-Konstruktor und nach erfolgreichem Close-Rotation als frische Instanzen
   erzeugt (lazy, ohne Helper/FD zu öffnen); alte Generationen werden nie reaktiviert.
2. **Ownership:** ausschließlich `ownsDefaultLive`/`ownsDefaultHistory`-Instanzen werden geschlossen (via
   generationenlokaler `closedPorts` exakt einmal); extern injizierte Ports werden in keinem Pfad geschlossen und
   bleiben nach Session-/Recorder-/Fehler-Close weiterverwendbar.
3. **Bounded State:** `closedPorts` ≤2 aktuelle Einträge und nach Rotation leer; keine Sammlung alter Tokens, Stores,
   Futures oder Exceptions; terminale Recorder halten höchstens einen primären Fehler (mit begrenzten Suppressed) und
   ihre letzten ≤2 geschlossenen Stores. Normale Zyklen halten **keine** alten Store-Referenzen.
4. **Quieszenz/Parallelität:** Rotation/Close nur bei `activeSessions == 0`; parallele Sessions derselben Generation
   nutzen gemeinsame Defaults, letzte Session schließt exakt einmal; In-Flight-Guard bleibt unverändert. Fehlgeschlagener
   Close rotiert nicht und bleibt terminal fail-closed.

## 5. Retention- und 1.000-Zyklen-Nachweise (Q3)

`Wave16f2GenerationRetentionInstrumentedTest` auf `d109a8b5`, Run `51920827521` XML 4/0/0/0:
- `reuseCycles20_100_1000KeepResourcesBoundedAndReleaseOldGenerations`: 20/100/1.000 Zyklen; 20 echte SQLite-Writes
  (20er-Zyklus), danach 80 + 900 schreibfreie Zyklen; Log:
  `W16F2_GENERATION_RETENTION cycles20=20 cycles100=100 cycles1000=1000 rows=20 distinct=20 weakRefs=2000
  heapBaseline=3364896 heapAfter20=3254304 heapAfter100=3258400 heapAfter1000=3299360
  heapAfter20Delta=-110592 heapDelta100to1000=40960 walBytesAfterClose=0 openFds=0
  helperLiveOpens=20 helperLiveCloses=20`;
  `W16F2_GENERATION_GC weakStores=2000 remainingAfterGc=0 attempts=0`.
  Deterministisch geprüft (nicht GC-only): nach jedem Zyklus keine geschlossenen Store-Referenzen in **irgendeinem**
  Recorder-Feld, alle Map-/Collection-Felder ≤2, frische Default-Stores, `closedPorts` leer, alte Stores CLOSED,
  exakt 1 Close-Request je Store, Helper 20/20, 0 offene FDs, WAL 0 nach Close, 20 eindeutige Zeilen ohne Duplikate.
- `parallelReadersStayConsistentDuringGenerationRotations`: 2 parallele Read-Only-SQLite-Leser über 50 Zyklen mit
  echten Writes; 0 Reader-Fehler, 50 Zeilen/50 eindeutige Sample-IDs, Reader beendet.
- `mixedOwnershipCyclesKeepExternalPortsOpenAndCloseOwnedDefaultsOnce`: 100 Zyklen externe Live- + eigene History-
  Stores; jede Owned-History-Generation exakt einmal geschlossen und rotiert, externer Port 0 Closes/offen/weiter
  nutzbar (auch durch neuen Recorder), 100 Zeilen/100 eindeutige IDs.
- `ownedCloseFailureDuringGenerationTransitionDoesNotRotateOrRetainHistory`: injizierter Owned-Helper-Close-Fehler;
  Fehler propagiert, Store FAILED/1 Close-Fehler, keine Rotation/frischer Store, Registry ≤2, keine neuen Zeilen.
- Originaler unabhängiger 16E-Reflection-Test `closedPortsRegistryRetainsEveryClosedDefaultPortAcrossCycles` bleibt
  byteidentisch in `docs/architecture/evidence/16f1/` und wird im Post-Evidence-Lauf ausgeführt; da `closedPorts`
  generationenlokal geleert wird, bleibt `map.size == 0` über 20/100/1000 Zyklen (≤4). Keine bloße Feldumbenennung:
  die Retention ist durch die Generationenrotation und die deterministische Feldprüfung beseitigt.

## 6. Terminaler Fehlerzustandsvertrag (Q4.1)

- **Auslöser:** synchroner/asynchroner Delegate-Close-Fehler (`close()`/`closeWhenQuiescent`), fehlgeschlagener Close
  eines eigenen Default-Stores. **Zustand:** `FAILED` ist sticky und terminal für die Recorder-Instanz; kein späteres
  `close()` setzt zurück oder öffnet Defaults; `openSession()` liefert nur den fail-closed Quarantäne-Wrapper.
- **Exception-Erhalt:** primärer Fehler bleibt primär und wird dem Aufrufer der fehlgeschlagenen Session geworfen;
  Cleanup-/weitere Fehler werden an denselben primären Fehler als `suppressed` angehängt (kombinierter Delegate-/
  Owned-Helper-Fehler getestet) bzw. im Recorder gehalten; terminaler Fehlertyp ist in `technicalDiagnostics()`
  sichtbar.
- **Admission:** kein neuer Live-/History-Write, keine History-Commit-Admission, kein Open/Reopen, auch wenn extern
  injizierte Ports weiter geöffnet und technisch verwendbar sind (explizite #1391-Architekturprüfung); bereits
  zugelassene In-Flight-Writes werden nicht abgebrochen und beenden sich unter dem In-Flight-Guard.
- **Ressourcen:** eigene Default-Ports werden exakt einmal erst nach `activeSessions == 0` + `inFlight == 0`
  geschlossen; externe Ports bleiben unberührt/nutzbar; Quarantäne-Wrapper zählt nicht als aktive Session;
  `close()` auf FAILED ist No-op. Callback nach terminalem Fehler wird ignoriert (keine Freigabe-/Notify-Dopplung,
  Diagnosezähler), Ressourcen einer anderen noch aktiven Session werden erst nach deren Quieszenz geschlossen.
- **Tests:** 16 neue-spezifische Tests in `Wave16f2TerminalQuiescenceInstrumentedTest` (default/external/mixed/
  kombiniert/multi-session/parallel-close/terminal-callback/pending-callback), Original 16E
  `delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose` im Post-Evidence-Lauf; 16F.1-Regressionen alle
  grün.

## 7. Quiescence-Zustandsmatrix (Q4.2)

| Zustand/Ausgang | Übergang/Aktion | Timer/Diagnose | Ressourcen/Notify |
|---|---|---|---|
| `NONE` | `closeWhenQuiescent` startet, Token deaktiviert | Ticket `AWAITING_QUIESCENCE`, ein One-Shot-Task (Timeout+1 ms) auf injiziertem/Shared-Scheduler, `pendingQuiescenceCloses++` | keine Freigabe, kein Close |
| `AWAITING_QUIESCENCE` + Callback rechtzeitig | `COMPLETED` | Task gecancelt (`removeOnCancel`), `pending--` | `releaseSession` einmal, `onQuiescent` einmal; bei letzter Session Auto-Close/Rotation bzw. terminaler Cleanup |
| `AWAITING_QUIESCENCE` + Callback fehlt, Zeit ≥ `quiescenceTimeoutMs` | `TIMED_OUT` | einmaliger Timeout-Task markiert `timedOut=true`, `timedOutQuiescenceCloses++`, Zähler `quiescence_timeout`, `lastErrorCode=quiescence_timeout`; keine Retries | **keine** Freigabe, **kein** physisches Close, **keine** künstliche Bestätigung, **kein** Auto-Reopen; sichtbar in `technicalDiagnostics()`/`quiescenceState`; `recorder.close()` bleibt deferred/blockiert neue Sessions |
| `TIMED_OUT` + später Callback | `COMPLETED` | `quiescence_late_callback++`, `pending--`, `timedOut--`, Task bereits beendet | Freigabe/Notify genau einmal jetzt; erst jetzt Default-Close/Rotation; danach doppelter Callback → `quiescence_duplicate_callback`, ignoriert |
| beliebig + doppelter Callback | Zustand bleibt | `quiescence_duplicate_callback++` | keine zweite Freigabe, kein zweites `onQuiescent`, kein zweiter Close |
| `AWAITING_QUIESCENCE` + synchroner Delegate-Fehler | `FAILED` | Task gecancelt, `pending--`/`timedOut--`, kein Timeout | Recorder terminal FAILED, primäre Exception propagiert, Cleanup nach Quieszenz/activeSessions=0, kein Retry |
| Callback nach terminalem Fehler | bleibt | Duplicate-Zähler (keine Aktion) | keine Freigabe-/Notify-Änderung, Recorder bleibt FAILED |
| Timeout + anderer Session-Fehler | `FAILED` (Recorder), pending Session bleibt `AWAITING`/`TIMED_OUT` sichtbar | Timeout der anderen Session unabhängig; Cleanup erst nach deren Callback | keine Freigabe vor Callback; nach Callback einmalige Freigabe/Cleanup, Recorder bleibt FAILED |

`onQuiescent`-Nutzer-Callback wird nur bei tatsächlichem Delegate-Callback genau einmal aufgerufen (nicht bei Timeout,
nicht bei Duplikat, nicht nach synchronem Delegate-Fehler). `QuiescenceTimeout` ist reiner Fehlernachweis.

## 8. Callback-Reihenfolge und Lock-Invarianten (Q4.3 / Q1-Erhalt)

- **Reihenfolge:** Live-Admission unter `recorder.lock` → Persistenz/Diagnose ohne Lock → `endOperation` im `finally`
  unter Lock → Observer/Forward außerhalb Lock und In-Flight; derselbe Grundsatz gilt für History-Commits und den
  History-Exception-Pfad. Damit ist das Zeitfenster zwischen Operationsabschluss und Callback deterministisch testbar.
- **Generationenfenster:** Ein anderer Thread kann in diesem Fenster die alte Session schließen, die Defaults rotieren
  und eine neue Generation öffnen. Der alte Observer/Forward-Listener wird danach noch genau einmal mit dem
  tatsächlichen Persistenzresultat aufgerufen; ein alter Token kann keine Writes mehr auslösen, alte Session-Close ist
  idempotent, kein Self-Deadlock, keine doppelte Terminal-Benachrichtigung, kein unterdrücktes/erfundenes Ergebnis.
- **Dokumentierter Vertrag „recorderweiter Close":** `recorder.close()` ist bewusst ein Recorder-weiter expliziter
  Close und darf auch aus einem alten Callback aufgerufen werden (API-Vertrag). Sicherheit: er zielt auf den aktuellen
  Recorder-Zustand, wird bei aktiven Sessions deferred (`CLOSE_REQUESTED`), wartet auf In-Flight, lehnt neue Sessions
  ab, verändert keine alten Tokens/Ergebnisse, schließt eigene Ports erst nach letzter Session und lässt externe Ports
  unberührt; aktive neue Sessions dürfen ihre bereits offene Arbeit beenden. Tests beweisen dies für alten
  Live-Observer, alten History-Observer (Report trifft nach Generationswechsel ein) und alten Forward-Listener.
- **Lock-Invarianten:** `recorder.lock` schützt Zustand/Tokens/In-Flight/Counts; Owned-Close nimmt danach die
  Store-Lifecycle-/WriteGate-Ordnung; Storage-Writes laufen ohne Recorder-Lock; HistorySession-/historyLock werden vor
  jedem Delegate-/Observer-/Forward-/Cancel-Aufruf freigegeben; Quiescence-Timeout-Task nimmt nur kurz `recorder.lock`
  für Zustands-/Ticket-Update und ruft danach nur feste Diagnose (kein Callback, kein Close); keine externen Callbacks
  unter unsicheren Locks. Shared Quiescence-Scheduler ist ein einzelner Daemon-Thread; Tasks sind one-shot und werden
  bei Callback/Failure gecancelt; keine per-Session-Threads/Timer-Leaks.

## 9. Originaltests und Regressionen

- **Unabhängige Originale byteidentisch** unter `docs/architecture/evidence/16f1/` (`SHA256SUMS`):
  `L3Wave16eAcceptanceInstrumentedTest.kt` `c2d758f291d5db203e0c9b5530c8b802bde7040b83e3e5f617b0034b090086b8`
  (8 Tests), `L3Wave16cLifecycleAcceptanceInstrumentedTest.kt` `922a7d12…`.
- **Post-Evidence auf Q3+Q4:** Test-only-Branch `server/w16f2-post-evidence` Head
  `6d9a252b42d34014afaf32547fbff4e122311fb7` auf `425b572f`, byteidentisches 16E-Original + Allowlist, Run
  `51925609581`: XML **8/5/0/0**. **PASS (5):** `unknownMetricIsClassifiedExactly`,
  `reentrantRecorderCloseFromLiveObserverDoesNotSelfDeadlock` (P1-16E-1), `explicitRecorderCloseKeepsCallerOwnedExternalPortsOpen`
  (P2-16E-2), `closedPortsRegistryRetainsEveryClosedDefaultPortAcrossCycles` (P2-16E-3 via generationenlokales
  `closedPorts`, Reflection bleibt funktionsfähig), `delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose`
  (P2-16E-7); **FAIL (3, bekannte 16F.3-Befunde, 0 neue Fehler):** P2-16E-4
  `sessionSequencePrototypeIssuesUniqueIdsForParallelProducers` (`expected:<10000> but was:<9953>`), P2-16E-5
  `fitFileCreationTimeIsNotAcceptedAsMeasurementTime` (`expected:<RECEPTION_CLOCK_ONLY> but was:<DEVICE_CLOCK_CONFIRMED>`),
  P2-16E-6 `helperCloseFailureDoesNotInflateUncommittedRecordCount` (`expected:<2> but was:<4>`) → **8 Tests, 5 PASS,
  3 bekannte FAILs**.
- **16F.1-Regressionen auf Q4-Head `30ecc63a`:** `Wave16f1ReentrantLifecycleInstrumentedTest` 14/0 (`51924000517`),
  `Wave16f1LifecycleContractInstrumentedTest` 16/0 (`51924003154`), `Wave16f1OwnerContractInstrumentedTest` 10/0
  (`51924010583`), `Wave16dLifecycleRaceInstrumentedTest` 15/0 (`51924008211`), `Wave16f2GenerationRetentionInstrumentedTest`
  4/0 (`51920827521`), `Wave16f2TerminalQuiescenceInstrumentedTest` 14/0 (`51924005664`).
- **Explizite Testvertragskorrekturen (keine stillen Abschwächungen):** Zwei 16F.1-Assertions wurden auf das strengere
  Q4-Vertragsverhalten angepasst (nur wo Q4 FAILED terminal erzwingt; Szenario-/Testanzahl unverändert):
  1. `Wave16f1OwnerContractInstrumentedTest.callerOwnedPortCloseFailureIsIgnoredOnCloseAndDelegateFailurePaths`:
     Nach Delegate-Close-Fehler einer Session wird ein Write einer anderen aktiven Session jetzt abgelehnt
     (`liveRecords` leer) und `technicalDiagnostics().state == FAILED`/`terminalFailureOrNull() === primary` geprüft;
     externe Ports bleiben offen/unberührt.
  2. `Wave16f1LifecycleContractInstrumentedTest.closeWhenQuiescentDelegateThrowMustStillReleaseSession`:
     Synchroner `closeWhenQuiescent`-Fehler führt jetzt terminal zu FAILED; geprüft werden aktive Sessions 0, pending
     Quiescence 0, `terminalFailureOrNull() === thrown`; eine neue Session liefert nur den fail-closed Quarantäne-Wrapper
     (kein Write trotz nutzbarer externer Ports); externe Ports bleiben offen.
  Keine Allowlist-Entfernung, keine neuen Skips, keine gelöschten Tests.

## 10. CI-Run-IDs und XML-Rohdaten

| Nachweis | Run | XML/Ergebnis |
|---|---|---|
| Q3 PR-Checks `d109a8b5` | Android CI `51920816504`, Dep-Review `51920816517`, Graph `51920816505` | alle success |
| Q3 Retentionstest | `51920827521` | `tests=4 failures=0 errors=0 skipped=0` |
| Q3 Owner-Regression | `51918780318` | `tests=10 failures=0 errors=0 skipped=0` |
| Q4 PR-Checks `30ecc63a` | Android CI `51923977752`, Dep-Review `51923977742`, Graph `51923977726` | alle success |
| Q4 Terminal/Quiescence | `51924005664` | `tests=14 failures=0 errors=0 skipped=0` |
| Q4 Reentrant-Regression | `51924000517` | `tests=14 failures=0 errors=0 skipped=0` |
| Q4 LifecycleContract-Regression | `51924003154` | `tests=16 failures=0 errors=0 skipped=0` |
| Q4 OwnerContract-Regression | `51924010583` | `tests=10 failures=0 errors=0 skipped=0` |
| Q4 Wave16dRace-Regression | `51924008211` | `tests=15 failures=0 errors=0 skipped=0` |
| Post-Evidence 16E `6d9a252b` | `51925609581` | **8/5/0/0** |
| Finaler API-35-FULL auf finalem Main (Merge dieses Handoff-PR) | im 16F.2-Abschlussbericht Research #31 | erwartet: 741 + 4 (Q3) + 14 (Q4) = **759 Tests**, 0 Failures/Errors, 6 bekannte Bestandsskips (keine neuen Skips) |
| Main-Dependency-Submission nach Handoff-Merge | im 16F.2-Abschlussbericht Research #31 | success |

## 11. Aktualisierte Matrix aller elf 16E-Befunde (Stand nach 16F.2)

| # | 16E-Befund | Stand | Nachweis / Rest |
|---|---|---|---|
| 1 | P1-16E-1 Reentrant-Close-Deadlock | **BEHOBEN (16F.1 Q1)** | Post-Evidence PASS; 16F.1/16F.2 Regressionen grün |
| 2 | P2-16E-2 Externe Port-Ownership | **BEHOBEN (16F.1 Q2)** | Post-Evidence PASS; Mixed/Shared-Regressionen grün |
| 3 | P2-16E-3 `closedPorts`-Retention | **BEHOBEN (16F.2 Q3)** | Generationenrotation + `closedPorts` geleert; 20/100/1000-Zyklen, 20 Writes, Heap/GC/WAL/FD/Reader/Mixed/Failed-Close; Original-Reflection-Test PASS im Post-Evidence |
| 4 | P2-16E-4 `CirqaSessionSequencePrototype` Thread-Sicherheit | **OFFEN (16F.3)** | Post-Evidence FAIL (bekannt); nicht Teil Q3–Q4 |
| 5 | P2-16E-5 `FIT_FILE_CREATION_TIME` als Messzeit | **OFFEN (16F.3)** | Post-Evidence FAIL (bekannt) |
| 6 | P2-16E-6 `history_uncommitted_records` zählt synthetische Outcomes | **OFFEN (16F.3)** | Post-Evidence FAIL (bekannt) |
| 7 | P2-16E-7 Delegate-Close-Fehler nicht terminal | **BEHOBEN (16F.2 Q4)** | FAILED sticky, kein Write/Reopen auch externe Ports, primäre Exception/Suppressed, Quieszenz-Cleanup; Originaltest PASS im Post-Evidence; 14 neue Tests |
| 8 | P3-16E-8 Diagnose-Durabilitätsfenster | **OFFEN/DOKUMENTIERT (16F.3/Doku)** | Unverändert dokumentierte Grenze; keine Schema-Änderung |
| 9 | P3-16E-9 `outcomes` nicht 1:1 Eingabezeilen | **OFFEN/DOKUMENTIERT (16F.3/Doku)** | KDoc-/Vertragsdoku offen |
| 10 | P3-16E-10 Restliche Doku-Snapshots | **OFFEN (16F.3)** | Historische Snapshots bereinigen |
| 11 | P3-16E-12 Ausbleibender Quiescence-Callback | **TEILWEISE (16F.2 Q4.2)** | Ausbleiben jetzt sichtbar (`AWAITING_QUIESCENCE`/`TIMED_OUT`, pending/timedOut counts, `quiescence_timeout` Diagnose, ein One-Shot-Timer, keine Retry-/per-Session-Threads); **keine** unsichere Freigabe/kein erzwungenes Close/kein Auto-Reopen; verbleibende Liveness-Grenze dokumentiert, ggf. 16F.3 Doku/Entscheidung |

## 12. Offene Risiken und Aufgaben für 16F.3

1. **P2-16E-4:** `CirqaSessionSequencePrototype` thread-sicher machen (AtomicLong/Lock oder expliziter Guard) + Parallel-Test 8×1250 ohne Duplikate/verlorene Ordinale.
2. **P2-16E-5:** Messzeit-Evidenz von Dateierstellungszeit trennen (nur `FIT_RECORD_TIMESTAMP`, Parser-/Typbindung, nicht öffentlich konstruierbar).
3. **P2-16E-6:** `WearableCanonicalDiagnostics.recordHistoryReport` auf Eingabe-Datensätze (`record != null`) statt `outcomes.size` umstellen; Regression 2 statt 4.
4. **P3-16E-8/9/10:** Diagnose-Durabilitäts-/Outcome-Vertrag in AP-/Doku-Snapshots nachziehen; historische Snapshots bereinigen.
5. **P3-16E-12:** Verbleibende Quiescence-Liveness-Grenze dokumentieren/entscheiden (Timeout ist nur Fehlernachweis; kein sicheres erzwungenes Close); optionale Owner-Entscheidung zu Diagnose-Sichtbarkeit in UI/Export.
6. Risiko dokumentiert: Ein alter Callback kann `recorder.close()` aufrufen; das ist als recorderweiter deferred Close vertraglich zulässig und getestet (keine Korruption/Deadlock; aktive neue Session darf auslaufen, neue Sessions werden abgelehnt). Keine automatische Ressourcenfreigabe bei fehlendem Callback (bewusst).
7. Danach 16F.3 abschließen, vollständigen 16E-Originaltest (Ziel 8/8) und finalen FULL auf exaktem Main.

## 13. DECISION_REQUEST und SAFE_NEXT

- **Keine neue Owner-Entscheidung für Q3/Q4 erforderlich** (Owner-Freigabe 16F lag vor; Q2-Owner-Vertrag externer Ports
  bleibt erhalten).
- **DECISION_REQUEST (unverändert an Owner):** D1 Zeitbasis (Option A Status quo), D2 Sample-ID (Geräte-Event-ID
  abwarten; P2-16E-4 vor Fallback), D3 Mapping-/Consumer-/Export-Key (`calories_active_live` vs. `active_calories`,
  Ruhepuls, Reader-Prioritäten), D4 Geräteidentität, D5 persistenter Writer-Modus/Epoche/Recovery, D6 Rollback-Sichtbarkeit,
  D7 Schema/Backup v23 (bleibt v22), D8 Hardware/Energie/Lease/Release (#1341 Feldabnahme, #1204 Release, AP06.07/S8
  gesperrt).
- **SAFE_NEXT:** 16F.3 nur für die drei verbleibenden fachlichen P2-Befunde (P2-16E-4/5/6) und P3-Doku; keine Welle 17,
  keine produktive CIRQA-Umschaltung, kein Cutover/Release/Hardware/Lease/Recovery-Eingriff. Nach 16F.3: erneuter
  vollständiger 16E-Originaltest (Ziel 8/8 PASS), finaler FULL auf exaktem Main, Handoff 16F.3.
