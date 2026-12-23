# S7: R1 Close-Fehler — Diagnose und Recovery-Entscheidungsvorlage (Welle 12)

Ausgangslage (`R1_CLOSE_FAILURE_REVIEW.md`): `CirqaDatabaseEventLineStore` ist fail-closed; nach physischem
Close-Fehler bleibt `FAILED`, `append=false`, alle Waiter erhalten denselben Fehler, ein unterbrochener Waiter
bestätigt nichts. Im Service führt die Exception in `publishStopAfterWriterDrain()`/`onDestroy()` dazu, dass
`writerLease` **nicht** freigegeben und `stopSelf()`/`KEY_RUNNING=false` nicht erreicht werden. Der Lease ist
prozesslokal; nach Prozessende/Neustart startet der Gate-Zustand neu.

## Was heute möglich ist
- **Diagnose:** Exception/Stacktrace (Close-Fehler wird geworfen), Zähler `closeState=FAILED`, `closeFailureCount`,
  `closeRequestedCount`, `closeStartedCount` (JVM-/Instrumentierungstest); `RecorderStorageRecoveryGate` wird nur bei
  Storage-Faults via `reportStorageFault()` gesetzt, **nicht** bei Close-Fehler.
- **Recovery-Pfade:** `RecorderStorageRecoveryGate` blockiert automatische Starts bis expliziter Nutzerstart
  (`EXTRA_EXPLICIT_USER_START`); `RestoreQuiescenceGate` verhindert Restore, solange Writer-Lease aktiv ist;
  Service-Neustart im selben Prozess kann den gehaltenen Lease nicht übernehmen; Prozessneustart setzt In-Memory-Gate
  zurück. Kein automatisches Lease-Release nach Fehler.
- **UI:** kein dedizierter Close-Fehler-Hinweis; generischer Service-/Recovery-Zustand kann fehlen.

## Optionen für Owner-Entscheidung — **Owner-Freigabe 23.12.2026: Option B freigegeben** (Umsetzung Welle 13C)
- **A Status quo fail-closed:** Lease bleibt bis Prozessende gehalten; Exception/Log ist Diagnose; Nutzer muss Prozess
  neu starten. Sicherste Datenhaltung, aber schlechte Diagnose/Verfügbarkeit.
- **B Diagnose ohne Lease-Freigabe:** `RecorderStorageRecoveryGate.require()` auch bei Close-Fehler persistieren,
  einen stabilen Fehlercode/Diagnoseeintrag (ohne Eventinhalte) schreiben und im bestehenden Recovery-Hinweis anzeigen;
  `writerLease` bleibt gehalten, kein automatischer Start. Benötigt UI-/Recovery-Semantik-Freigabe.
- **C Kontrollierter Recovery-Pfad:** nach expliziter Nutzerfreigabe/`ACTION_EXIT` den Service beenden und erst nach
  Prozessneustart bzw. bestätigtem Close-Retry neu starten; niemals automatische Lease-Freigabe. Höherer Aufwand,
  braucht klare Zustands-/Testmatrix (Destroy, Restart, Restore).
- **D Prozess-Kill/Abort:** nicht empfohlen als Produktpfad; nur Notfall.

## Test-/Diagnoseverbesserungen im bestehenden Rahmen (Welle 12)
- Bestehende Tests: `interruptedCloseWaiter...`, `failedPhysicalCloseDoesNotReleaseLease...`,
  `blockingPhysicalCloseCannotBeConfirmed...`, `concurrentCloseWaitersReceiveSameFailure`.
- Neu/geprüft: `R1_CLOSE_RECOVERY_DECISION.md` + keine Änderung an Lease-/Quieszenz-/Persistenzsemantik; Optionale
  Diagnose-API/Service-Logführung erst nach Entscheidung B/C.
- DECISION_REQUEST S7: A/B/C/D wählen; bis dahin fail-closed bleiben.
