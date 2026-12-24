# S7: R1 Close-Fehler — Diagnose und Recovery-Entscheidungsvorlage (Welle 12, Stand Welle 15A korrigiert)

**Korrekturhinweis Welle 15A:** Die Abschnitte „Was heute möglich ist“ und die Welle-12-Optionen beschreiben den
historischen Ausgangsstand vor der Owner-Freigabe B. Aktueller Stand: Option B umgesetzt (Welle 13C) und in Welle 15A
(#1345) gehärtet: Der explizite Start löscht Gate+Diagnose erst nach erfolgreicher Writer-Lease-/Store-Initialisierung
(`beginSession(clearRecoveryGate=true)`); fehlgeschlagene Lease-/Store-Übernahme erhält Gate+Diagnose. Ein vorab
persistierter Session-Sicherheitsmarker (Session offen + Prozess-Token) blockiert automatische Starts nach
Prozessneustart auch bei gleichzeitigem SharedPreferences-Commit-Fehler; bei Totalausfall bleibt es beim ehrlichen
In-Process-Fail-Closed ohne erfundene Persistenzgarantie. Physischer Close-Fehler bleibt fail-closed ohne
Lease-Freigabe/Auto-Neustart. Weitere Crash-Recovery-Semantik bleibt DECISION_REQUEST; AP06.07/S8 Hardware offen.

Ausgangslage (`R1_CLOSE_FAILURE_REVIEW.md`): `CirqaDatabaseEventLineStore` ist fail-closed; nach physischem
Close-Fehler bleibt `FAILED`, `append=false`, alle Waiter erhalten denselben Fehler, ein unterbrochener Waiter
bestätigt nichts. Im Service führt die Exception in `publishStopAfterWriterDrain()`/`onDestroy()` dazu, dass
`writerLease` **nicht** freigegeben und `stopSelf()`/`KEY_RUNNING=false` nicht erreicht werden. Der Lease ist
prozesslokal; nach Prozessende/Neustart startet der Gate-Zustand neu.

## Historischer Stand Welle 12 (vor Owner-Freigabe B)
- **Diagnose:** Exception/Stacktrace (Close-Fehler wird geworfen), Zähler `closeState=FAILED`, `closeFailureCount`,
  `closeRequestedCount`, `closeStartedCount` (JVM-/Instrumentierungstest); `RecorderStorageRecoveryGate` wird nur bei
  Storage-Faults via `reportStorageFault()` gesetzt, **nicht** bei Close-Fehler.
- **Recovery-Pfade:** `RecorderStorageRecoveryGate` blockiert automatische Starts bis expliziter Nutzerstart
  (`EXTRA_EXPLICIT_USER_START`); `RestoreQuiescenceGate` verhindert Restore, solange Writer-Lease aktiv ist;
  Service-Neustart im selben Prozess kann den gehaltenen Lease nicht übernehmen; Prozessneustart setzt In-Memory-Gate
  zurück. Kein automatisches Lease-Release nach Fehler.
- **UI:** kein dedizierter Close-Fehler-Hinweis; generischer Service-/Recovery-Zustand kann fehlen.

## Optionen für Owner-Entscheidung — **Owner-Freigabe 23.12.2026: Option B freigegeben und in Welle 13C umgesetzt**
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

## Umsetzung Welle 13C (Option B)
- `CirqaDatabaseEventLineStore` bleibt FAILED fail-closed (keine Appends, kein Reopen, kein erfolgreicher `closeCount`).
- `CirqaContinuousRecordingService.closeOwnedRecorderStore()` persistiert bei physischem Close-Fehler über
  `RecorderStorageRecoveryGate.recordCloseFailure()` required + stabilen Diagnosecode `R1_EVENT_STORE_CLOSE_FAILED` +
  Zeitstempel. Bei fehlgeschlagenem SharedPreferences-Commit hält ein Prozess-Fallback das Gate bis zu einem
  erfolgreichen expliziten Start-Commit fail-closed; die Exception erhält eine unterdrückte Diagnose-Meldung.
- `publishStopAfterWriterDrain()` beendet bei Close-Fehler fail-closed ohne `writerLease.release()` und ohne
  automatischen Neustart; `onDestroy()` schließt weiter, gibt aber niemals den Lease frei.
- **Durch Welle 15A abgelöst:** `authorizeExplicitStart()` wurde entfernt. `beginSession(...)` entfernt Gate+Diagnose
  erst nach verifizierter Lease-/Store-Initialisierung atomar und setzt im selben Commit den neuen Session-Marker;
  fehlgeschlagene Übernahme/Store-Init erhält Gate+Diagnose. Alte automatische Starts bleiben blockiert, expliziter
  Nutzerstart ist der einzige bestätigte Recovery-Pfad.
- Vorhandener UI-Recovery-Hinweis `cirqa_recorder_recovery_diagnostic` zeigt den stabilen Diagnosecode bis zur
  erfolgreichen Freigabe; Texte in en/de/es/fr.
- Nachweise: JVM `RecorderStorageRecoveryGateTest` (inkl. Commit-Fehler fail-closed); UI `CirqaRecorderControlsViewTest`;
  `RecorderProcessCrashInstrumentedTest.closeFailurePersistsRecoveryDiagnosticAndBlocksAutomaticStartAcrossProcessRestart`
  (echter Service-Close-Fehler im isolierten Debug-Prozess, Prefs auf Disk, SIGKILL, frischer Prozess: Auto-Start
  blockiert, expliziter Start räumt Gate+Code); bestehende Close-Konkurrenz-/Lease-/Restore-Quieszenz-Tests in
  `CirqaDatabaseEventLineStoreTest`/`RecorderHelperReuseLifecycleTest` unverändert grün.
