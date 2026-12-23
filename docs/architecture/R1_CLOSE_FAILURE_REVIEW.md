# R1 Close-Fehler, Writer-Lease und Diagnostizierbarkeit (Welle 11 Abschlussprüfung)

## Verhalten der State Machine
`CirqaDatabaseEventLineStore.close()`:
- erster Aufruf `OPEN → CLOSING`, gibt `ReentrantLock` frei, führt physischen Close aus;
- konkurrierende/zweite Close-Aufrufer warten auf `closeDone` und erhalten bei Erfolg normalen Abschluss, bei Fehler
  denselben Fehler (`closeFailure`) oder bei Thread-Unterbrechung `IllegalStateException("Interrupted while waiting for
  store close")` mit erhaltenem Interrupt-Flag; ein unterbrochener Waiter bestätigt nie Close und ändert den Zustand nicht;
- physischer Close-Fehler → `FAILED`, `closeFailure` gespeichert, `closeFailureCount++`, alle Waiter geweckt; kein
  späterer `close()`-Aufruf startet einen neuen Versuch, `appendLine` bleibt `false`.
- `closeCount` zählt nur erfolgreiche physische Closes; `openCount`/`closeRequestedCount`/`closeStartedCount` getrennt.

## Zusammenspiel mit Service/Lease
`CirqaContinuousRecordingService.publishStopAfterWriterDrain()` ruft `closeOwnedRecorderStore()` **vor**
`RecorderStorageRecoveryGate`-Prüfung/Lease-Release/`stopSelf()`. Wirft der physische Close, propagiert die Exception:
- `ownedLineStore` bleibt gesetzt (FAILED), `ownedLogClosed` bleibt false;
- `writerLease` wird **nicht** freigegeben → Restore-Quieszenz bleibt fail-closed blockiert;
- `KEY_RUNNING=false`/`stopSelf()` werden nicht erreicht; bei `onDestroy()` versucht `writer.shutdown { closeOwnedRecorderStore() }`
  erneut zu schließen und wirft erneut (Lease bleibt gehalten).
- `RecorderStorageRecoveryGate` wird nur von `reportStorageFault()` gesetzt, **nicht** vom Close-Fehler; ein späterer
  expliziter Start im selben Prozess kann den Lease nicht übernehmen, solange er gehalten ist. Nach Prozessende/Neustart
  sind `RestoreQuiescenceGate` und der Store prozesslokal neu; der dauerhafte Recovery-/Bestätigungszustand bleibt
  getrennt zu bewerten.

## Bewertung
Fail-closed ist sicherer als vorzeitige Lease-Freigabe/Persistenzbestätigung. Ein dauerhaft fehlgeschlagener Close kann
aber einen dauerhaft blockierten Writer-Lease im laufenden Prozess verursachen; die Diagnose ist über die werfende
Exception (Stacktrace/Log) und die Test-/Diagnosezähler (`closeState=FAILED`, `closeFailureCount>0`,
`closeRequestedCount>=1`, `closeStartedCount=1`) möglich. Es gibt derzeit keinen separaten UI-/Notification-Hinweis
für Close-Fehler; das ist eine bewusst dokumentierte Lücke, keine stille Lease-Freigabe.

## Tests
- `CirqaDatabaseEventLineStoreTest.closeFailureStillMarksStoreFailedAndNeverRetriesReopensOrCountsSuccess`
- `...concurrentCloseWaitersReceiveTheSamePhysicalCloseFailure`, `blockingPhysicalCloseCannotBeConfirmed...`
- neu: `RecorderHelperReuseLifecycleTest.interruptedCloseWaiterDoesNotConfirmCloseAndPhysicalCloseCanStillFinish`
- `failedPhysicalCloseDoesNotReleaseLeaseOrConfirmQuiescence`, `leaseReleaseAndQuiescenceWaitForBlockingPhysicalClose`
- wiederholte gezielte Tests: Pipeline-Timeout-Test `RecorderDashboardPipelineInstrumentedTest` wird im finalen
  FULL/zusätzlich targeted wiederholt; keine deterministische Reproduktion der Ursache aus Welle 9, Root Cause bleibt
  offen dokumentiert.

## DECISION_REQUEST (klein, optional)
Soll ein dauerhafter Close-Fehler zusätzlich (a) `RecorderStorageRecoveryGate.require()` setzen und/oder (b) eine
sichtbare Fehlermeldung/Diagnose-ID persistieren, damit ein expliziter Neustart nach Prozessneustart kontrolliert bleibt?
Das ändert Recovery-/UI-Semantik und ist nicht ohne Owner-Freigabe umgesetzt.

## Welle 13C — S7 Option B umgesetzt
Physischer Close-Fehler setzt das persistente `RecorderStorageRecoveryGate` mit stabilem Diagnosecode
`R1_EVENT_STORE_CLOSE_FAILED`; bestehender UI-Recovery-Hinweis zeigt den Code. `FAILED` bleibt fail-closed, keine
weiteren Appends, keine automatische Lease-Freigabe, kein automatischer Neustart; Restore-Quieszenz bleibt blockiert.
