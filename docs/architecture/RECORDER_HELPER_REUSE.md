# Recorder Helper-Reuse (AP06.03 R1, Welle 9)

## Owner-Freigabe und Umfang

Owner Jochen Kunkel erteilte am 23.12.2026 ausdrücklich die Freigabe für Option R1 unter den vereinbarten
Sicherheits-/Testauflagen („Keine Batch-Transaktionen“). Umgesetzt in PR #1313
(`server/1199-ap06-03-r1-helper-reuse`, Commits `12e6f881`, `cf1c054b`, `e68cce0e`, Merge
`0c69b9065c47861ca629411177716446648c3c44`). Keine Schema-/Format-/Migrations-/Durability-/Journal-/Backup-/
Restore-/Retention-/BLE-/Provider-/Release-/Hardwareänderung; kein globaler Singleton; keine Weitergabe an
Reader/FIT-Importer.

## Lifecycle vorher/nachher

- **Vorher:** `CirqaLocalLog.append` rief je Zeile `CirqaDatabase(context).use { it.insertLine(line) }` auf –
  Helper-Open/Close pro Event (200 Events: 200 Helper, 200 Autocommit-Transaktionen).
- **Nachher:** `CirqaDatabaseEventLineStore` gehört dem Recorder-Lifecycle. `CirqaLocalLog` nutzt ihn; er öffnet
  genau einen `CirqaDatabase`-Helper lazy beim ersten Append, nutzt ihn für alle weiteren Appends und schließt
  ihn nach `BoundedLiveWriteQueue.shutdown`-Drain, bevor `writerLease.release()` oder ein Neustart folgt.
  `onDestroy` schließt nach Queue-Drain; ein Neustart erzeugt einen frischen Store/Helper; Append nach Close
  liefert `false`/`store_returned_false` und öffnet nicht wieder. `CirqaLocalLog(context)` bleibt für
  Nicht-Recorder-Aufrufer unverändert.

Reihenfolge (auch bei Drain-Fehlern): keine neuen Recorder-Aufträge annehmen → akzeptierte Queue abarbeiten →
Recorder-Helper schließen → Writer-Lease freigeben → Restore/Reset erst unter bestehender Quieszenz.
Jede Zeile bleibt eine eigene Autocommit-Transaktion; `PERSISTED`/`NOT_PERSISTED`/`FAILED`/`REJECTED`,
Busy-Retrys, Fehler-Codes, Recovery-Gate und Bestätigungszeitpunkt sind unverändert.

## Nachweise (exakte Hashes)

- `12e6f881` Baseline (Service unverändert): API-35 isoliert `51272613639`; 200 Events legacy 592–648 ms Wall /
  456–545 ms CPU vs R1 33–42 ms / 26–36 ms; 1000 Events 3153–3236 vs 182–185 ms; 10000 Events 31526 vs
  1679 ms (18,8×); jeweils alle Events eindeutig persistiert, R1 1 Open / 1 Close.
- `e68cce0e` (inkl. Main #1314): PR-Checks QUICK `51278189400`, Dependency Review `51278189292`, Graph
  `51278189225` PASS; gezielt `CirqaRecorderQueueIntegrationTest` `51274728514` XML 12/0/0/0 (inkl. Service-
  Lifecycle, Neustart, exklusives Restore/Reset), `RecorderProcessCrashInstrumentedTest` `51276751341` XML
  3/0/0/0 (SIGKILL: nur bestätigte 101 bleibt, 102–105 nicht persistiert, keine Duplikate; frischer Prozess
  persistiert 106 → [101,106]).
- **FULL vor Merge** `51278503169` auf `e68cce0e`: **526 Tests / 0 Failures / 0 Errors / 6 Skips**. Skips sind
  dieselben sechs bestehenden (Bluetooth-off-Assume, 2× private S10-Fixture-Argumente, 3× opt-in Benchmark-Args).
  Keine neuen Skips. FULL-Messwerte (stärker belasteter Runner): 200 legacy 1343–1536 ms vs R1 76–86 ms;
  1000 6903–6981 vs 374–379 ms; 10000 69323 vs 3921 ms (17,7×); alle eindeutig, 1 Open/1 Close.
- **WAL/Dauerlast** im FULL: 20.000 kontinuierliche R1-Events: max WAL 490.312 B, DB 10,77 MB, nach Close
  WAL 0; 2.000 Events mit 2 parallelen Readern: 0 Reader-Fehler, 192 Reads, max beobachteter WAL 865.232 B,
  nach Close 0; 20 Start-/Stop-Zyklen: je 1 Open/1 Close, 2000 Events erhalten. Keine PRAGMA-/Checkpoint-
  Einstellungsänderung.
- **Isolation:** FIT-Import/Reader nutzen eigene Helper (`FitImportLiveWriteIsolationTest` im FULL);
  R1-Helper bleibt ausschließlich im Recorder-Writer-Pfad.
- **API-35 / Tests:** `CirqaDatabaseEventLineStoreTest` (lazy/reuse/close/no-reopen/open-write-close-error/
  parallel/independence), `RecorderHelperReuseLifecycleTest` (Drain→Close→Lease-Release, Fehlerpfad,
  laufender Append vs Stop, Zyklen), Queue-/Crash-/Benchmark-Tests allowlistet.
- **Rollback:** Revert des Service- und Store-Commits bzw. Rückbau auf Helper-pro-Append über den bestehenden
  `CirqaEventLineStore`-Konstruktor; keine Schema-/Format-/Datenmigration nötig, bereits persistierte Events
  bleiben unverändert. Kein dauerhaftes Feature-Flag.

## Statusgrenzen

| Ebene | Status |
|---|---|
| R1 implementiert | ja (PR #1313) |
| R1 synthetisch/JVM/API-35 validiert | ja (Tests, FULL, Benchmark, WAL, Crash) |
| R1 im Emulator validiert | ja (API-35 FULL 526/0/0/6) |
| R1 in Main integriert | ja (Merge `0c69b906`; post-merge FULL siehe Abschlussbericht) |
| Hardwareperformance validiert | nein (AP06.07, gesonderte Hardwarefreigabe) |
| Energieeffizienz auf realer Hardware validiert | nein (keine Energie-/Akkubehauptung) |
