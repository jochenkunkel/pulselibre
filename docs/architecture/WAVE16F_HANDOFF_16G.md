# Welle 16F – Gesamt-Handoff für die unabhängige Welle 16G (16F.1–16F.4, Q0–Q9)

**Status:** Welle 16F.4 (Q8–Q9) abgeschlossen; **Welle 16G/16F.5/Welle 17 nicht begonnen**. Dieser Handoff ist
vollständig für die unabhängige 16G-Abnahme ohne zusätzliche Rückfragen. Keine produktive CIRQA-Umschaltung, keine
R1-/FIT-/Recorder-Batch-/Teiltransaktions-Änderung, keine Schema-/Backup-v22-Änderung, keine Produktionsdatenbank,
keine Hardware, keine Lease-/Recovery-/Release-Änderung, keine produktive Reader-Semantikänderung, kein Release.
#1341 bleibt fachlicher Release-Blocker; #496/#1199/#1200 bleiben **OPEN**; #1204/AP06.07/S8 bleiben gesperrt;
D1–D8 bleiben offen (außer der ausdrücklich entschiedenen D6-Rollback-Sichtbarkeitsanforderung, s. §11/§14).

## 1. Ausgangs- und finaler Main-SHA

| Stand | SHA | Anmerkung |
|---|---|---|
| 16D-Referenz (Benchmark-Basis) | `b700216641249338bd2bad2d2ad32f707af049fc` | 16D-Abschluss; FULL `51843096523` 703/0/0/6; 16E-Reviewbranch `3fcb1f07` Lauf `51854149910` 8/7/0/0 |
| 16F.1 Ausgang | `4117eab5749be14146fca64bf295da120f4ad832` | nach Q0-Arbeitsbasis `c7d66c32` (Gamification erhalten); 16F.1 final `aa7b9921c54ae98384ac28a40d91f1a396ce0949` (FULL `51869019185` 741/0/0/6) |
| 16F.2 Ausgang | `aa7b9921c54ae98384ac28a40d91f1a396ce0949` | 16F.2 final `5c4cab15a2978ee21adb1b536268a16a0469ad77` (FULL `51927269465` 759/0/0/6; Dependency `51927272328`) |
| 16F.3 Ausgang | `5c4cab15a2978ee21adb1b536268a16a0469ad77` | 16F.3 final `a0b5ba788e71e748034b315f40cf30fca4e583b2` (FULL `51941140283` 767/0/0/6; Dependency `51941142725`) |
| **16F.4 Ausgang** | `a0b5ba788e71e748034b315f40cf30fca4e583b2` | 16F.3-Gesamtstand; Research #31 `8092398525` |
| **Finaler Funktions-Main (Q8 alle gemergt)** | `6d64dff103f2e9ab52e893528a9b81d9939a36ed` | Merge #1409; Funktions-/Teststand für Q9-Benchmarks/Originaltests/FULL |
| **Finaler Funktions-/Test-Main (16F.4 inkl. Handoff-Doku #1411)** | `986051d253197060b7022075d71e52c245d21432` | Merge #1411 auf `6d64dff1`; finaler API-35-FULL `51959752876` auf exakt diesem SHA: XML **772/0/0/6**, Artefakt-ID `17916879989`; Main-Dependency `51959755768` success |
| **Finaler Repository-Main nach Doku-Nachtrag (dieser Commit)** | Merge-SHA dieses Doku-Nachtrags (im Abschlussbericht Research #31) | ändert nur `docs/architecture/WAVE16F_HANDOFF_16G.md` um die tatsächlichen FULL-/Dependency-Rohdaten; Code-/Testtree byteidentisch zu `986051d2`; finaler FULL auf exakt diesem SHA im Abschlussbericht Research #31 |

Parallele Gamification-Arbeiten (#1393/#1394/#1396/#1399/#1401/#1405 etc.) wurden nicht berührt und bleiben erhalten.

## 2. Alle PRs aus 16F.1–16F.4

| PR | Welle/Quest | Branch | Head-SHA | Merge-SHA | Pflichtchecks / Nachweise |
|---|---|---|---|---|---|
| #1390 | 16F.1 Q1 Reentrant-Close/Deadlock (P1-16E-1) | `server/wave16f1-q1-reentrant` | `795c2dff914895ee47fb68374c3f65f5a3708f47` | `a0256ff515a7d8e6b8447d6da046c1f5c4053bde` | PR-Checks `51861500538`/`51861500552`/`51861500530` success; Targeted `Wave16f1ReentrantLifecycleInstrumentedTest` `51861494025` 14/0/0/0 (Zwischenlauf `51860098064` nur Q2-Test-Assertionfehler) |
| #1391 | 16F.1 Q2 External Port Ownership (P2-16E-2) | `server/wave16f1-q2-ownership` | `8201545c3e1432d2eb3606a9fc76996a63a9fe45` | `9c73cc34d57e02927318610ea177d37cd5728c2b` | PR-Checks `51866262173`/`51866262270`/`51866262162` success; Targeted Owner `51866282519` 10/0, LifecycleContract `51866277479` 16/0, Wave16dRace `51866279893` 15/0 |
| #1392 | 16F.1 Handoff (Q0–Q2) | `server/wave16f1-handoff` | `d8bbac49` | `aa7b9921c54ae98384ac28a40d91f1a396ce0949` | 16F.1-Abschluss, FULL `51869019185` 741/0/0/6 |
| #1395 | 16F.2 Q3 `closedPorts`-Retention (P2-16E-3) | `server/wave16f2-q3-retention` | `d109a8b59b4772d5dc45134b61ea9d8cd930bbf5` | `bfd896c5e9fc944d2cb188be843fe17d36909f55` | PR-Checks `51920816504`/`51920816517`/`51920816505` success; Retention `51920827521` 4/0/0/0; Owner-Regression `51918780318` 10/0 |
| #1397 | 16F.2 Q4 Terminaler Fehler/Quiescence/Callback (P2-16E-7) | `server/wave16f2-q4-terminal` | `30ecc63a584d76ae5f7c92358b4904f4130b388a` | `425b572f25693f7c536675fa5c446ae1cdd52135` | PR-Checks `51923977752`/`51923977742`/`51923977726` success; Quiescence `51924005664` 14/0; Reentrant `51924000517` 14/0; LifecycleContract `51924003154` 16/0; Owner `51924010583` 10/0; Race `51924008211` 15/0 |
| #1398 | 16F.2 Handoff (Q3–Q4) | `server/wave16f2-handoff` | `e644c1e9` | `5c4cab15a2978ee21adb1b536268a16a0469ad77` | 16F.2-Abschluss, FULL `51927269465` 759/0/0/6 |
| #1400 | 16F.3 Q5 Outcome-/Diagnoseverträge (P2-16E-6, P3-16E-8/9) | `server/wave16f3-q5-outcomes` | `4f3142e525175e527512c6041f5144909c4842f7` | `86405a1110376765e18aab41f50808f93e1cc274` | Checks `51933083747`/`51933083738`/`51933083757` success; `Wave16f3OutcomeDiagnosticsInstrumentedTest` `51933097707` 8/0/0/0; `Wave16dDiagnosticsPersistenceInstrumentedTest` `51933100151` 5/0/0/0 |
| #1402 | 16F.3 Q6 Sample-ID-Threadsicherheit (P2-16E-4) | `server/wave16f3-q6-sampleid` | `80c98a66470ffc824a8b0a43436e53c369448dc6` | `a79bfe28c78ea2d7f243b0266e5ee8caee0ef561` | Checks `51934517120`/`51934517180`/`51934517107` success (JVM-Konkurrenz-/Exhaustion-Suite) |
| #1403 | 16F.3 Q7 Messzeit-Evidenz (P2-16E-5) | `server/wave16f3-q7-timeevidence` | `77f65b05013297b50fdfd553c1a5ed4f46f536ab` | `d2c0717b096c4750bba2fd45c2446db8fe1187f8` | Checks `51938044078`/`51938044129`/`51938044051` success (JVM-Evidenzsuite) |
| #1404 | 16F.3 Handoff (Q5–Q7) | `server/wave16f3-handoff` | `9a7fb7dd14c2e51cc85371642281da9a2e8e501c` | `a0b5ba788e71e748034b315f40cf30fca4e583b2` | Checks `51940685088`/`51940685153`/`51940685087` success; FULL `51941140283` 767/0/0/6 |
| #1406 | 16F.4 Q8.1 Doku-Bereinigung (P3-16E-10) | `server/wave16f4-q81-docs` | `ae04d2c1385a979fa08dbf33265e8443aa3c770b` | `6b02be5fdb30177e17592d3bebe8ecea4d0688dd` | Checks `51949083895`/`51949083944`/`51949083817` success; Doku-only |
| #1407 | 16F.4 Q8.2 Reader-Vertrags-/Paritätsmatrix | `server/wave16f4-q82-readers` | `51edbda3cc7721642183287dcabcf23329804064` | `7201aee946cf6db16b24938ec3efecc858413e8c` | Checks auf finalem Head `51edbda3`: Android CI `51955773796`, Dependency Review `51955773914`, Graph `51955773809` alle success; Targeted `Wave16f4ReaderContractMatrixInstrumentedTest` `51951436203` (Head `a7f72a64`, testcodeidentisch mit Merge-Stand) 5/0/0/0; finaler FULL 16F.4 bestätigt 5/0 in dieser Klasse |
| #1408 | 16F.4 Q8.3 Verbindlicher Rollback-/Epochen-Vertrag | `server/wave16f4-q83-rollback` | `09ede0ae8b430b395e888e956b9b49599445420d` | `264390a3bcae7c0c187a0fd84ed19dc3f647d442` | Checks auf finalem Head: Android CI `51955133727` success, Dependency Review `51955133668` success, Graph `51955133669` success; JVM `Wave16f4RollbackEpochModelTest` 7 Tests grün im PR-Build |
| #1409 | 16F.4 Q8.4 16G-Prüfvormerkungen | `server/wave16f4-q84-review` | `62304ea54db544c2d65e4082110ad0aec0b88dd8` | `6d64dff103f2e9ab52e893528a9b81d9939a36ed` | Checks auf finalem Head: Android CI `51956315730` success, Dependency Review `51956315667` success, Graph `51956315636` success; neue JVM-Reviewtests `Wave16f4OutcomeReviewTest` (4) und `Wave16f4EvidenceReviewTest` (3) grün im Build |
| #1411 | 16F.4 Q9.4 Gesamt-Handoff 16G | `server/wave16f4-handoff` | `4066ab5559141c409834f422a26207c5b1898de9` | `986051d253197060b7022075d71e52c245d21432` | Checks `51959066165` Build, `51959066179` Dependency Review, `51959066187` Graph success; finaler FULL `51959752876` 772/0/0/6; Main-Dependency `51959755768` success |
| Doku-Nachtrag | 16F.4 Q9.4 Handoff-Nachtrag (nur dieses Dokument) | `server/wave16f4-handoff-addendum` | exakter Head dieses PR | Merge-SHA dieses PR (im Abschlussbericht Research #31) | Pflichtchecks auf Head grün; ergänzt FULL-/Dependency-Rohdaten; keine Code-/Teständerung |
| Test-only (kein Merge) | 16E-Post-Evidence 16F.3 | `server/w16f3-post-evidence` | `153138acfe8834bed6fa651c9d778635a99ed11d` | — | `L3Wave16eAcceptanceInstrumentedTest` `51938690378` **8/0/0/0** |
| Test-only (kein Merge) | Q9.1 Originaltests 16F.4 | `server/w16f4-originals` | `9cf9b8bc02cc4ed67124ac52601f8548b5a3a67e` | — | 16C-Original `51956945147` (`tests=16 failures=4 errors=0 skipped=0`; 4 genehmigte Q2/Q4-Vertragsabweichungen, 12 unveränderte PASS); 16E-Original `51956948412` (`tests=8 failures=0 errors=0 skipped=0`), beide byteidentisch |
| Test-only (kein Merge) | Q9.2 Benchmark-Suite 16D/Final | `server/w16f4-bench-base` / `server/w16f4-bench-final` | `c47eb48be1c9035e93bd6bd8a3560e2e12f6e43f` / `a564f1c32b520027dd9ba20b3b48908e31b33ded` | — | Baseline-Run `51952814046` success (XML 6/0/0/0); Final-Run `51956896221` success (XML 6/0/0/0) |

## 3. Vollständige Matrix aller elf 16E-Befunde

| # | 16E-Befund | Schwere | Status | Nachweis |
|---|---|---|---|---|
| 1 | **P1-16E-1** Reentrantes Observer-`recorder.close()`/Session-Close verklemmt sich selbst | P1 | **BEHOBEN (16F.1 Q1)** | `Wave16f1ReentrantLifecycleInstrumentedTest` 14/0; Post-Evidence 8/0 |
| 2 | **P2-16E-2** Explizites Close/Delegate-Failure schließt caller-eigene externe Ports | P2 | **BEHOBEN (16F.1 Q2)** | `Wave16f1OwnerContractInstrumentedTest` 10/0; `Wave16f1LifecycleContractInstrumentedTest` 16/0; Post-Evidence 8/0 |
| 3 | **P2-16E-3** `closedPorts` hält alle geschlossenen Default-Ports stark (O(Sessions)) | P2 | **BEHOBEN (16F.2 Q3)** | Generationenrotation/`closedPorts` geleert; `Wave16f2GenerationRetentionInstrumentedTest` 4/0; 20/100/1000-Zyklen, Heap/WAL/FD/Reader/Mixed; Post-Evidence 8/0 |
| 4 | **P2-16E-4** `CirqaSessionSequencePrototype.issueSampleId()` nicht thread-sicher | P2 | **BEHOBEN (16F.3 Q6)** | Lock um Grenzprüfung/Ordinal/Fortschreibung, Sentinel `MAX+1=Long.MAX_VALUE`; 10×8×1250=100.000 IDs/0 Duplikate/0 Lücken/0 null; Exhaustion; Post-Evidence 8/0 |
| 5 | **P2-16E-5** `FIT_FILE_CREATION_TIME` als bestätigte Messzeit akzeptiert | P2 | **BEHOBEN (16F.3 Q7)** | Getrennte Dateierstellungs-/Record-Evidenz, interner Prototyp-Decoder, Evidenz-/Zeitstempelbindung, Legacy-Paar abgelehnt; `Wave16f3TimeEvidenceContractTest`; Post-Evidence 8/0; D1 offen |
| 6 | **P2-16E-6** `history_uncommitted_records` zählt synthetische Outcome-Einträge (4 statt 2) | P2 | **BEHOBEN (16F.3 Q5)** | Expliziter `submittedRecordCount`/partition/`uncommittedRecordCount`, typisierte technische Fehler; `Wave16f3OutcomeDiagnosticsInstrumentedTest` 8/0 (2 statt 4); Post-Evidence 8/0 |
| 7 | **P2-16E-7** Delegate-Close-Fehler bleibt nach explizitem Close nicht terminal | P2 | **BEHOBEN (16F.2 Q4)** | Sticky FAILED/Quarantäne/Cleanup nach Quieszenz; `Wave16f2TerminalQuiescenceInstrumentedTest` 14/0; Post-Evidence 8/0 |
| 8 | **P3-16E-8** Diagnose-Durabilitätsfenster / unflushed Events bei Prozess-Kill | P3 | **BEHANDELT (16F.3 Q5, Doku/Vertrag)** | Outcome-/Diagnosevertrag, KDoc, bounded Retries/Flush/Neustart-Tests; unflushed Fenster bleibt dokumentierte akzeptierte Grenze; keine neuen Durabilitätsversprechen |
| 9 | **P3-16E-9** `outcomes` nicht 1:1 zu Eingabezeilen | P3 | **BEHOBEN (16F.3 Q5)** | Explizite Record-/Technisch-Trennung, Record-Bindung, Partition, `unaccounted=0` in Vertragsproduzenten; KDoc; Konsumenten-Audit; Q8.4-Prüfpunkt A (Nichterzwingung im Konstruktor) für 16G dokumentiert |
| 10 | **P3-16E-10** Restliche Doku-Widersprüche in älteren Snapshots | P3 | **BEHOBEN (16F.4 Q8.1)** | 7 Snapshots als historisch markiert, auf Nachfolgestand/Statusgrenzen verwiesen; historische Ergebnisse unverändert; `AP_ACCEPTANCE_MATRIX.md` 16F.4-Ergänzung; A–C erreicht/D–E nicht erreicht |
| 11 | **P3-16E-12** Ausbleibender Quiescence-Callback / Liveness-Grenze | P3 | **TEILWEISE (16F.2 Q4.2, bewusst begrenzt)** | Sichtbarer `AWAITING_QUIESCENCE`/`TIMED_OUT`, bounded One-Shot-Timer, `quiescence_timeout`/late/duplicate, keine unsichere Freigabe/kein Auto-Reopen; verbleibende Liveness-/UI-Grenze und V1–V4 in `WAVE16F_16G_REVIEW_NOTES.md` für 16G |

Damit sind **alle sieben bestätigten P1/P2-16E-Fehler behoben**; alle vier P3-Befunde sind gemäß Owner-Freigabe
behandelt (P3-16E-12 bewusst als dokumentierte Liveness-Grenze, keine eigenmächtige Lifecycle-Erweiterung).

## 4. Tatsächliche Produktionsänderungen

- **16F.1 Q1/Q2 (`app/src/main/java/de/pulselibre/WearableCanonicalIntegration.kt`):**
  - Q1: Live-Persistenz/Diagnose ohne Recorder-/Session-Lock; `endOperation` im `finally` unter Lock vor jedem
    Observer/Forward; History-Exception-Forward nach `finally`; Callbacks außerhalb Lock/In-Flight; Session-Token-
    Deaktivierung vor Delegate-Close; `close()` wartet weiter auf `inFlightOperations==0`.
  - Q2: externe `CanonicalObservationLiveWritePort`/`CanonicalObservationHistoryWritePort` (inkl. `Closeable`) bleiben
    Aufrufer-Eigentum und werden **nie** geschlossen; `closeOwnedPortsLocked()` schließt nur `ownsDefaultLive`/
    `ownsDefaultHistory` (dedupliziert über `closedPorts`, einmal); `releaseSessionAfterDelegateFailure` erhält
    primäre Exception und suppressed nur eigene Default-Port-Fehler.
- **16F.2 Q3/Q4 (`WearableCanonicalIntegration.kt`, `WearableCanonicalDiagnostics.kt`):**
  - Q3: `closedPorts` generationenlokal (≤2), `rotateOwnedDefaultsLocked()` nach erfolgreichem Auto-/Explizit-Close
    (frische Default-Stores, `generationOrdinal++`), `ensureReusableLocked()` öffnet keine Stores in `CLOSED`,
    Fehlschlag rotiert nicht/FAILED; alte Generationen nicht referenziert.
  - Q4: terminales sticky `FAILED` (Delegate-/Owned-Close-Fehler), erster Fehler primär + suppressed; `close()` auf
    FAILED No-op; `openSession()` auf FAILED liefert fail-closed Quarantäne-Wrapper (inaktiver/released Token, nicht
    in `activeSessions`, keine Writes/History/Timer); Quiescence-Zustände `NONE/AWAITING_QUIESCENCE/TIMED_OUT/
    COMPLETED/FAILED`, einmaliger Timeout (kein Retry, kein Fake-Close/Reopen), late/duplicate-Callback-Zähler,
    eine geteilte Daemon-Scheduler-Instanz; keine Werte/IDs in Diagnose.
- **16F.3 Q5 (`wearable-core/.../CanonicalObservationWriteContract.kt`, `DatabaseCanonicalObservationStore.kt`,
  `WearableCanonicalDiagnostics.kt`):** expliziter `submittedRecordCount`, Record-Partition/`accountedOutcomeRecordCount`/
  `unaccountedRecordCount`, `uncommittedRecordCount`; record-gebundene `StorageFailure` + typisierte
  `CanonicalWriteFailureCategory { RECORD_OPERATION, TRANSACTION, HELPER_LIFECYCLE, OTHER_TECHNICAL }`;
  `WearableCanonicalDiagnostics.recordHistoryReport` nutzt `report.uncommittedRecordCount` (nicht `outcomes.size`);
  technische Fehler bleiben sichtbar und werden nie als Eingabedatensatz gezählt; keine Schema-/Backup-/Recorder-
  Batch-Änderung.
- **16F.3 Q6/Q7 (`wearable-cirqa/.../CirqaTimeAndSampleIdentity.kt`):** `CirqaSessionSequencePrototype` synchronisiert
  Grenzprüfung/Ordinallesen/-fortschreibung inkl. Sentinel ohne Overflow (ID-Formatierung außerhalb Lock, s. §12 C);
  `CirqaFileCreationTimeEvidence` vs. `CirqaParsedMeasurementTimeEvidence`/`CirqaParsedTimestampOrigin`/interner
  `CirqaDeviceClockTimeDecoder` (nur `FIT_DEVICE_TIME`+`FIT_RECORD_TIMESTAMP`, nicht-negativ, Zeitstempelbindung);
  Legacy-`CirqaConfirmedProtocolTimestamp` kompatibel aber nie bestätigend; `CirqaObservationTimeEvidence` trennt
  Empfangs-/Verarbeitungs-/Gerätezeit; reine Prototypen, **keine Produktivaktivierung**.
- **16F.4 Q8.1–Q8.4:** **keine produktive Semantikänderung.** Nur Dokumentationsbereinigung (7 Snapshots, AP-Matrix),
  Reader-Vertragsmatrix + isolierte Tests, Rollback-Vertrag + Modelltest, 16G-Review-Notizen + Review-JVM-Tests,
  und KDoc-Präzisierung der Sample-ID-Linearisierung in `CirqaTimeAndSampleIdentity.kt` (nur Kommentar).

## 5. Lifecycle-Invarianten und Lock-Reihenfolge

- **Lock-Ordnung (nie umgekehrt):** `WearableCanonicalRecorder.lock` (Zustand/Tokens/In-Flight/Counts/Ports) →
  `CanonicalObservationStoreLifecycle.lock` → fairer `CirqaSqliteWriteGate` → SQLite. Storage-Writes laufen ohne
  Recorder-Lock; `HistorySession.lock`/`CanonicalWearableSession.historyLock` sind Blatt-Locks und werden vor jedem
  Delegate-/Observer-/Forward-/Cancel-Aufruf freigegeben; externe Callbacks nie unter Recorder-/Session-/History-Lock;
  Quiescence-Timeout-Task nimmt nur kurz `recorder.lock` für Zustand/Ticket und ruft danach nur feste Diagnose.
- **Linearization Points:** Live-Admission = Zähler/PORT-Capture unter `recorder.lock`; Live-Abschluss =
  `endOperation`/`signalAll` unter Lock **vor** jedem externen Callback; History-Commit-Admission =
  `beginHistoryCommit` unter Lock, Abschluss = `endOperation` im `finally` vor Diagnose/Observer/Forward; Session-
  Ungültigkeit = `deactivateSession` vor Delegate-Close; Session-Release nach `awaitTokenIdleLocked`; expliziter
  Recorder-Close setzt `explicitCloseRequested` + wartet auf In-Flight, deferiert bei aktiven Sessions.
- **Ownership/Generation:** externe Ports unantastbar/niemals geschlossen; owned Default-Stores lazy pro Generation,
  höchstens 2 aktuelle geschlossene Referenzen, Rotation nur bei `activeSessions==0` und nach In-Flight; FAILED
  blockiert Reopen dauerhaft; Quarantäne-Wrapper zählt nicht als aktive Session; Callback aus alter Generation
  erhält genau einmal das tatsächliche Ergebnis, keine Writes/Close unter aktiver Session.
- **Callback-/Quiescence-Vertrag:** `AWAITING_QUIESCENCE → COMPLETED/TIMED_OUT/FAILED`, late Callback nach Timeout
  einmalige Freigabe + `quiescence_late_callback`, Duplikat ignoriert + `quiescence_duplicate_callback`, Timeout
  bestätigt keine Quiescence und schließt nichts physisch; `recorder.close()` aus altem Callback ist recorderweiter
  deferred Close (kein Self-Deadlock, Sicherheitstests `Wave16f2TerminalQuiescenceInstrumentedTest` 14/0).
- **Q5-Datenvertrag:** Record-Outcomes mit `record != null` partitionieren `submittedRecordCount`; technische
  Fehler (`record == null`, typisierte Kategorie) sind sichtbar, zählen nie als Record; `PersistenceUncertain` nie
  als Rollback/Inserted/Erfolg; `uncommittedRecordCount` = bestätigt nicht persistiert + ungewiss (ohne identische
  Duplikate). Q8.4-Prüfpunkte A/B zu Nichterzwingung/indiziertem Rollback-Fehler sind in §12 dokumentiert.

## 6. Originaltests und genehmigte Vertragskorrekturen

**Byteidentisch archivierte Originale** (`docs/architecture/evidence/16f1/SHA256SUMS`):
- `L3Wave16cLifecycleAcceptanceInstrumentedTest.kt` — SHA256 `922a7d12ee0be0d80da8d01743d1f96185f8429f7680b64e8501e96d17a7928d`
- `L3Wave16eAcceptanceInstrumentedTest.kt` — SHA256 `c2d758f291d5db203e0c9b5530c8b802bde7040b83e3e5f617b0034b090086b8`

**Unabhängige Originaltests auf finalem Funktions-Main `6d64dff1` (Test-only Branch `server/w16f4-originals` Head `9cf9b8bc`, beide Dateien byteidentisch):**
- 16E-Original: **Run `51956948412` / XML `tests=8 failures=0 errors=0 skipped=0`** — **8 Tests / 8 PASS / 0 Failures / 0 Errors / 0 Skips**; alle sieben behobenen Fehler-/Ursprungstests PASS.
- 16C-Original: **Run `51956945147` / XML `tests=16 failures=4 errors=0 skipped=0`** — **12 unveränderte PASS; 4 genehmigte Q2/Q4-Vertragsabweichungen; 0 unerwartete Fehler/Errors/Skips** (`sameExternalPortForLiveAndHistoryClosesExactlyOnce`, `recorderCloseFailureIsRetainedAndBlocksReopen`, `delegateCloseFailureIsPreservedWhenPortCloseAlsoFails`, `closeWhenQuiescentDelegateThrowMustStillReleaseSession`); genehmigte
  Ownership-Vertragskorrekturen (Q2) werden nicht als Regression gezählt, sondern als dokumentierte genehmigte
  Vertragsabweichungen geführt. Aktive Vertragsfortsetzung mit allen 16 Szenarien:
  `Wave16f1LifecycleContractInstrumentedTest` 16/0. Keine stillen Streichungen/neuen Skips/Allowlist-Entfernungen.

**Genehmigte Vertragskorrekturen (ausdrücklich dokumentiert):**
1. **16F.1 Q2 (Owner-Entscheidung):** Extern injizierte Ports gehören dem Aufrufer und werden niemals geschlossen.
   Vier 16C-Original-Erwartungen (Shared-Port einmal schließen, Close-Fehler als Fail-closed-Nachweis) sind dadurch
   fachlich überholt. Aktive Ersetzung: `Wave16f1LifecycleContractInstrumentedTest` (16 Szenarien; Shared Port
   ungeschlossen/reusable, Caller-Close-Fehler nicht invoked, Quiescence-Release über Folge-Close/Session) plus
   `Wave16f1OwnerContractInstrumentedTest` 10/0. `Wave16dLifecycleRaceInstrumentedTest` wurde auf den Owner-Vertrag
   korrigiert (external Port closeCount 0, weiter nutzbar; immer noch 15 Szenarien).
2. **16F.2 Q4 (terminale Fehler):** `Wave16f1OwnerContractInstrumentedTest.callerOwnedPortCloseFailureIsIgnored...`
   erwartet nach Delegate-Close-Fehler FAILED/keine weiteren Writes; `Wave16f1LifecycleContractInstrumentedTest.
   closeWhenQuiescentDelegateThrowMustStillReleaseSession` erwartet terminal FAILED/Quarantäne (Szenarioanzahl
   unverändert 10/16).
3. **16F.3 Q7 (Zeit-Evidenz):** `CirqaTimeAndSampleIdentityTest` erwartet für das frei konstruierte Legacy-Paar
   `CirqaConfirmedProtocolTimestamp` nicht mehr `DEVICE_CLOCK_CONFIRMED`, sondern `UNKNOWN`/null; gültige Evidenz
   wird über den kontrollierten Decoder getestet. 16E-Original bleibt unverändert und 8/0.
4. **16F.4 Q8.4 C:** KDoc/`WAVE16F3_SAMPLE_IDENTITY.md` präzisieren die tatsächliche Linearisierung (Ordinal unter
   Lock reserviert, reine ID-Formatierung danach außerhalb Lock); keine Verhaltensänderung.

**Ersetzte/neue Tests:** 16C-Original bleibt archiviert und wird als Originaltest ausgeführt; aktive Suite
`Wave16f1LifecycleContractInstrumentedTest` ersetzt die vier überholten Whitebox-Assertions. Neue Verhaltens-Tests:
`Wave16f1ReentrantLifecycleInstrumentedTest` 14, `Wave16f1OwnerContractInstrumentedTest` 10, `Wave16f2GenerationRetentionInstrumentedTest`
4, `Wave16f2TerminalQuiescenceInstrumentedTest` 14, `Wave16f3OutcomeDiagnosticsInstrumentedTest` 8,
`Wave16f4ReaderContractMatrixInstrumentedTest` 5; JVM-Tests `Wave16f3SampleIdentityConcurrencyTest`,
`Wave16f3TimeEvidenceContractTest`, `Wave16f4RollbackEpochModelTest` 7, `Wave16f4OutcomeReviewTest` 4,
`Wave16f4EvidenceReviewTest` 3, erweiterte `CanonicalObservationWriteContractTest`.

**Verbleibende Fehler:** 16E-Original 0 Fehler (8/0/0/0 bestätigt). 16C-Original nur die 4 genehmigten
Vertragsabweichungen (12 PASS + 4 genehmigte Abweichungen, 0 unerwartete); keine unerwarteten/verbleibenden fachlichen Fehler; alle aktiven
Regressionen 16F.1–16F.4 grün (finaler FULL §9).

## 7. Neue Tests und Run-IDs

| Nachweis | Klasse/Run | XML/Ergebnis |
|---|---|---|
| 16F.1 Q1 Reentrant | `Wave16f1ReentrantLifecycleInstrumentedTest` `51861494025` | 14/0/0/0 |
| 16F.1 Q2 Owner/Lifecycle/Race | `51866282519` / `51866277479` / `51866279893` | 10/0; 16/0; 15/0 |
| 16F.2 Q3 Retention | `Wave16f2GenerationRetentionInstrumentedTest` `51920827521` | 4/0/0/0 |
| 16F.2 Q4 TerminalQuiescence (+Regressionen) | `51924005664` (+`51924000517`/`51924003154`/`51924010583`/`51924008211`) | 14/0 (+14/0,16/0,10/0,15/0) |
| 16F.3 Q5 OutcomeDiagnostics | `Wave16f3OutcomeDiagnosticsInstrumentedTest` `51933097707` | 8/0/0/0 |
| 16F.3 Q5 Diagnostics-Regression | `Wave16dDiagnosticsPersistenceInstrumentedTest` `51933100151` | 5/0/0/0 |
| 16F.3 Q6 JVM | `Wave16f3SampleIdentityConcurrencyTest` (PR-Build `51934517120`; lokal `W16F3_SAMPLE_ID_SPEED` 100k/0 Duplikate) | grün |
| 16F.3 Q7 JVM | `Wave16f3TimeEvidenceContractTest` + `CirqaTimeAndSampleIdentityTest` (PR-Build `51938044078`) | grün |
| 16F.3 Post-Evidence 16E | `L3Wave16eAcceptanceInstrumentedTest` `51938690378` auf `153138ac`/`d2c0717b` | 8/0/0/0 |
| 16F.3 Pflichtregressionen 16F.1/16F.2 auf `d2c0717b` | `51938957381`/`51938961430`/`51938965839`/`51938970961`/`51938975274`/`51938979803` | 14/0, 16/0, 10/0, 15/0, 4/0, 14/0 |
| 16F.4 Q8.2 Reader-Matrix | `Wave16f4ReaderContractMatrixInstrumentedTest` `51951436203` (Head `a7f72a64`, codeidentisch mit Merge `51edbda3`); PR-Build finaler Head `51edbda3` success | 5/0/0/0 (finaler FULL bestätigt) |
| 16F.4 Q8.3 Rollback-Modell | `Wave16f4RollbackEpochModelTest` im PR-Build `09ede0ae` | 7 Tests grün |
| 16F.4 Q8.4 Review-JVM | `Wave16f4OutcomeReviewTest` (4) + `Wave16f4EvidenceReviewTest` (3) im PR-Build `62304ea5` | grün |
| 16F.4 Q9.1 Originale | 16C `51956945147`; 16E `51956948412` (beide auf `6d64dff1`, byteidentisch) | 16C 16 Tests/4 genehmigte Abweichungen/0 Errors/Skips; 16E 8/0/0/0 |
| Finaler API-35-FULL auf finalem Funktions-/Test-Main `986051d2` | Run `51959752876` | XML `tests=772 failures=0 errors=0 skipped=6`; Artefakt `pulselibre-instrumentation-coverage` ID `17916879989` |
| Main-Dependency-Submission auf `986051d2` | Run `51959755768` | success |
| Finaler FULL auf finalem Repository-Main nach Doku-Nachtrag | im Abschlussbericht Research #31 | exakt auf Merge-SHA des Doku-Nachtrags; Code-/Testtree identisch zu `986051d2` |

## 8. Benchmark-Rohdaten (16D `b7002166` vs. finales 16F `6d64dff1`)

**Methode:** Dieselbe Test-only-Suite `Wave16f4ControlledBenchmarkSuiteInstrumentedTest` (Kopf `c47eb48b` auf 16D,
Kopf `a564f1c3` auf finalem Funktions-Main; bestehende Benchmark-Klassen sind zwischen 16D und final byteidentisch)
lief auf isolierten synthetischen SQLite-/Preferences-Wurzeln im API-35-Emulator (CLOUD), jede wesentliche Szene mit
mindestens drei Wiederholungen. Keine Hardware-/Energiebehauptung. Runner sind GitHub-hosted Emulatoren; Startzeiten
und Hostlast können abweichen (Unterschiede sind mögliche Erklärungen, nicht automatisch bewiesene Ursachen).

**Rohdatenpfade/Downloads:** Baseline-Run **`51952814046`** (Head `c47eb48b`), Final-Run **`51956896221`** (Head
`a564f1c3`), Artefakte `pulselibre-instrumentation-coverage`; extrahierte Rohlogs
`/tmp/opencode/bench-base.txt` bzw. `/tmp/opencode/bench-final.txt` (lokale Arbeitskopie; Kennzahlen unten als
Median [min–max] über die Wiederholungen, sofern nicht anders angegeben).

**Live 1k / 10k / Helper / Diagnose 10k (`W16B_HELPER_BENCH`, Median aus 3 Läufen; `new_owner` = finaler/Jeweiliger Owner-Helper):**

| Szenario | totalMs | obs/s | p50/p95/p99 ms | WriteGateHold ms | CPU ms | GC count/ms | retained / peakDelta Bytes | Opens/Closes | peakWAL Bytes |
|---|---|---|---|---|---|---|---|---|---|
| History 1k chunk100 (16D→16F) | 68.24→33.63 | 14.655→29.732 | 4,70/6,32/6,32→1,93/3,08/3,08 | 67,77→33,35 | 64→31 | 0/0→0/0 | 12.288/1.069.104→8.192/1.069.104 | 1/1→1/1 | 457.352→457.352 |
| History 10k chunk100 | 514,48→205,80 | 19.437→48.592 | 4,67/6,30/7,12→1,75/2,71/5,16 | 510,26→203,79 | 512→205 | 1/11→1/10 | -24.576/4.575.280→-8.192/4.673.584 | 1/1→1/1 | 461.472→461.472 |
| History 50k chunk100 | 2.497,55→1.020,44 | 20.020→48.998 | 4,67/6,16/7,19→1,81/2,84/4,61 | 2.476,58→1.010,11 | 2.492→1.037 | 3/57→3/52 | 45.056/12.656.640→28.672/12.705.792 | 1/1→1/1 | 486.192→486.192 |
| Live 1k (new_owner) | 971,31→490,33 | 1.030→2.039 | 0,86/1,21/2,09→0,40/0,75/1,38 | 925,70→468,27 | 992→520 | 3/46→3/50 | 114.688/9.269.248→102.400/9.469.952 | 1/1→1/1 | 444.992→444.992 |
| Live 1k (old_per_call) | 7.325,00→4.163,12 | 136,5→240,2 | 7,07/8,36/11,87→3,92/5,24/8,09 | 6.301,22→3.408,07 | 6.720→3.761 | 27/377→27/350 | 16.384/7.331.840→16.384/7.544.832 | 1000/1000→1000/1000 | 0→0 |
| old_per_call 10k/50k (Vergleich) | 1.158,51/5.787,70→603,70/2.963,42 | 8.632/8.639→16.565/16.872 | — | 1.017,90/5.067,51→495,77/2.411,54 | 1.073/5.376→538/2.664 | 3/43;9/215→3/38;9/194 | 73.728/7.651.328;32.768/14.856.192→61.440/7.901.184;28.672/15.122.432 | 100/500→100/500 | 0→0 |
| Diagnose 10k Events (`single_flush`) | recordMs 5,410→5,147; recordPerEventUs 0,541→0,515; flushMs 1,028→0,898 | — | — | — | — | — | — | — | — |

**Live-10k (`L3_16C_LIVE10K`, 10k Einzel-Live-Writes, Median 3 Reps):**

| Modus | totalMs | obs/s | p50/p95/p99/max ms | gateWait total ms | gateHold total ms | CPU ms | GC count/ms | retained / peakDelta Bytes | Opens/Closes | peakWAL Bytes |
|---|---|---|---|---|---|---|---|---|---|---|
| old_per_call | 73.177,79→41.699,40 | 136,65→239,81 | 7,12/8,38/11,31/37,81→3,96/5,30/8,90/30,66 | 38,47→21,84 | 63.100,30→34.247,87 | 66.925→37.525 | 206/3.615→203/3.250 | 577.536/10.616.832→565.248/10.842.112 | 10.000/10.000→10.000/10.000 | 0→0 |
| new_owner | 9.114,09→4.523,29 | 1.097,20→2.210,78 | 0,83/1,19/2,18/18,19→0,39/0,67/1,24/12,11 | 21,11→10,33 | 8.903,85→4.416,79 | 9.275→4.748 | 19/467→18/398 | 622.592/16.965.632→876.544/17.522.688 | 1/1→1/1 | 444.992→444.992 |

**Einzelne atomare History-Importe 5k/25k/50k/100k (`W16A_HISTORY_PROFILE`, interne 3 Reps, Median):**

| Größe | completeMs | ca. obs/s (berechnet) | commitPhaseMs | gateWaitMs | gateHeldMs | retained Bytes | sampledPeakDelta Bytes | GC ms |
|---|---|---|---|---|---|---|---|---|
| 5k | 402,87→155,57 | ~12.400→~32.100 | 9,83→5,43 | 0,02→0,02 | ~402→~155 | 770.048→770.048 | 3.936.256→4.001.792 | 14→13 |
| 25k | 1.852,08→632,24 | ~13.500→~39.500 | 30,09→18,68 | 0,02→0,02 | ~1.850→~630 | 3.751.936→3.751.936 | 14.659.584→14.327.808 | 66→60 |
| 50k | 3.699,47→1.269,08 | ~13.500→~39.400 | 59,50→36,28 | 0,02→0,02 | ~3.697→~1.267 | 7.512.064→7.512.064 | 28.274.688→28.983.296 | 133→119 |
| 100k | 7.402,23→2.525,60 | ~13.500→~39.600 | 126,85→71,24 | 0,02→0,03 | ~7.400→~2.520 | 14.852.096→14.852.096 | 51.113.984→49.995.776 | 265→195 |

`W16A_LIVE_DURING_HISTORY` (50k History + 40 Live-Angebote während gehaltenem Bulk): historyElapsedMs 5.641,7→3.247,0; accepted/persisted 40/40→40/40; rejected/failed 0→0; peakQueue 40/maxQueue 64. Keine stillen Verluste/Doppelten in beiden Läufen.

**Session-Zyklen 20/100/1000 (`W16F4_SESSION_CYCLES`, 3 Reps, je Zyklus 1 Live-Write; Median):**

| Zyklen | elapsedMs | cycles/s | CPU ms | GC ms | heapDelta Bytes | helperOpens/Closes | WAL Bytes | rows/distinct/duplicates/failed |
|---|---|---|---|---|---|---|---|---|
| 20 | 169,68→102,22 | 117,87→195,65 | 144→84 | 0→0 | 12.288→12.288 | 20/20→20/20 | 0→0 | 20/20/0/0 |
| 100 | 784,04→438,27 | 127,54→228,17 | 702→390 | 31→30 | 45.056→8.192 | 100/100→100/100 | 0→0 | 100/100/0/0 |
| 1000 | 7.504,08→4.347,45 | 133,26→230,02 | 6.813→3.857 | 376→336 | 483.360→0 | 1000/1000→1000/1000 | 0→0 | 1000/1000/0/0 |

**R1/Recorder-Helper-Reuse, Mischlast, Überlast und WAL (unveränderte Produktionspfade):**
- `R1_BENCHMARK` legacy/reuse Profile (Median; 200/1000/10000): legacy wallMs 1.291,5/6.478,5/65.206→775,5/3.846/39.702; reuse wallMs 57/261/2.593→37/163/1.719; legacy SQLite-Calls 1.276/6.406,5/64.483→764/3.791/39.097; reuse SQLite-Calls 49/222,5/2.215→31,5/138,5/1.462; reuse helperOpens/Closes je 1/1, WAL 440.872/465.592/469.712→428.512/455.292/469.712; legacy WAL 0→0; PSS im Bereich ~90–100 MB (Hostvarianz, keine Energieaussage).
- `R1_MIXED`: persisted 2.000/2.000, readerErrors 0/0, helperOpens 1/1, readerReads 283→341, maxObservedWalBytes 1.058.872→1.553.272; after-close WAL 0→0, helperCloses 1→1.
- `R1_WAL` 20k: persisted 20.000/20.000, wallMs 5.292→3.480, cpuMs 4.366→2.647, helperOpens 1/1, maxWalBytes 477.952→477.952, WAL nach Close 0→0. `R1_CYCLES_AFTER_CLOSE` 20 Zyklen: dbBytes ~1.355/1.361/1.352 MB (3 Reps) → ~1.356/1.348/1.364 MB, WAL 0→0.
- `WRITEGATE_MIXED_LOAD` (Überlast 10.000 Angebote, Median 3): offers 10.000; accepted 8.776→9.294; rejected 1.224→706; persisted 8.776→9.294; failed 0/0; duplicates 0/0; historyPersisted 400/400; historyDuplicates 1/1; fitPersisted 250/250; retentionRemoved 40/40; backupEvents 283→335; backupBytes 13.543→14.074; backupMs 192,60→81,50; maxQueue/peakQueue 64/64→64/64; waitMs p50/p95/p99/max 17,23/24,15/124,60/185,08→0,29/8,36/48,85/179,39; writeMs 0,17/1,32/1,60/183,77→0,10/1,00/1,31/178,93; endToEndMs 17,54/24,53/124,92/185,44→0,54/8,61/49,29/179,66; queueWaitTotalMs 171.448→24.950; queueExecTotalMs 2.889→2.120.
- `WRITEGATE_REALISTIC_PROFILE` (40 Angebote): accepted/persisted 40/40→40/40; rejected/failed 0/0; backupEvents 5, backupCanonical 80→80; backupMs 55,00→41,00; backupBytes 7.379→7.392; peakQueue 1/maxQueue 64; waitMs p50/p95/p99/max 0,12/0,29/1,63/1,63→0,13/0,17/0,19/0,19; writeMs 0,33/1,99/15,97/15,97→0,47/1,81/3,83/3,83.

**Runner-Einordnung:** Beide Läufe nutzten dieselbe CLOUD-API-35-Workflow-Konfiguration, denselben Testcode und identische Benchmark-Klassen; der Final-Lauf war jedoch auf schnellerer/anders belasteter Host-Instanz unterwegs (auch unveränderte R1-legacy-/WAL-/History-Pfade waren dort ~1,4–2,9× schneller). Das ist eine mögliche Erklärung fürabsolute Unterschiede, keine bewiesene Ursache; die Rohwerte werden unbereinigt berichtet. Innerhalb desselben Laufs bleiben die Variantenverhältnisse konsistent (z. B. L3 old/new 8,03×→9,22×; W16B Live-1k old/new 7,5×→8,5×; History-Importe keine Regression, retained Heap-Bytes identisch; Session-Zyklen stets 1000/1000 Writes und 0 Duplikate). Es gibt keine Hinweise auf eine 16F.4-/Q8-bedingte Regression; die umfassende Benchmark-Gesamtabnahme bleibt 16G/16F.4-Dokuauftrag.

Zusätzlich Sample-ID-Parallelvergabe (lokaler JVM-Bench, synthetisch, 8 Threads × 1.250 × 10 = 100.000 IDs,
2 Warmups, gleicher Rechner): 16D-Prototypquelle ist identisch mit `5c4cab15` (Diff 16D–`5c4cab15` in
`CirqaTimeAndSampleIdentity.kt` leer); Baseline `totalMs=21,427`, `duplicates=1.970`, `missingOrdinals=1.970`,
`throughput=4.667.002 IDs/s`; finaler Q6-Code `totalMs=62,175`, `duplicates=0`, `missingOrdinals=0`, `nulls=0`,
`throughput=1.608.373 IDs/s`. Der Lock kostet Rohdurchsatz (~2,9×), behebt aber 1.970 Duplikate/Lücken; 1,6 M IDs/s
bleiben für reale Raten überdimensioniert, Prototyp nicht produktiv. Sample-ID-Korrektheit hat Vorrang.

**Bewertung:** Die Produktionspfade R1/FIT/Recorder wurden in 16F.1/16F.2 gezielt lifecycle-/retention-gehärtet
(Helper-Reuse/Drain); 16F.3 änderte nur kanonischen Outcome-Vertrag/Diagnose (keine Disk-I/O pro Event, keine
Transaktionsstruktur) und isolierte Prototypen; 16F.4 änderte keine Produktionssemantik. Keine stillen Verluste/
Teiltransaktionen/neuen Skips; keine relevanten Regressionen aus den Rohdaten ableitbar (Details oben).

## 9. Finaler FULL mit XML und Artefakt-ID

- **Finaler Funktions-/Test-Main:** `986051d253197060b7022075d71e52c245d21432` (Merge Handoff #1411 auf `6d64dff1`).
- **Finaler API-35-FULL auf exakt diesem SHA:** Run **`51959752876`**, Conclusion **success**, XML
  **`tests=772 failures=0 errors=0 skipped=6`** (0 Failures, 0 Errors, 6 bekannte Bestandsskips); Artefakt
  `pulselibre-instrumentation-coverage` ID **`17916879989`**; Build/Unit/Lint/APK/R8 im selben Run success.
  Klassenzahlen u. a.: `Wave16f1ReentrantLifecycleInstrumentedTest` 14, `Wave16f1LifecycleContractInstrumentedTest`
  16, `Wave16f1OwnerContractInstrumentedTest` 10, `Wave16dLifecycleRaceInstrumentedTest` 15,
  `Wave16f2GenerationRetentionInstrumentedTest` 4, `Wave16f2TerminalQuiescenceInstrumentedTest` 14,
  `Wave16f3OutcomeDiagnosticsInstrumentedTest` 8, `Wave16dDiagnosticsPersistenceInstrumentedTest` 5,
  `Wave16f4ReaderContractMatrixInstrumentedTest` 5.
- **Bekannte 6 Bestandsskips (unverändert):** `CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning`,
  `HistoryReadBenchmarkTest.historyReadTimings`, `Issue628S10RecoveryTest` (2), `LiveImportPipelineBenchmarkTest` (2).
- **Main-Dependency-Submission auf `986051d2`:** Run **`51959755768`**, success. Zusätzliche Push-Submissionen auf
  `6d64dff1`/`7201aee9`/`264390a3` success. **Workflow-Strukturtests:** `python3 -m unittest discover -s tools -p 'test_*.py'`
  **183 Tests OK** auf `6d64dff1`/finalem Stand; Public-Boundary-Check PASS; keine neuen Skips, keine
  Allowlist-Entfernung.
- **Doku-Nachtrag (dieser Commit):** ändert ausschließlich dieses Handoff-Dokument, um die oben genannten
  FULL-/Dependency-Rohdaten einzutragen; der exakte Merge-SHA dieses Doku-Nachtrags und der finale API-35-FULL auf
  exakt diesem SHA (identischer Code-/Testtree, nur Handoff-Doku aktualisiert) werden im Abschlussbericht Research #31
  belegt.
- **Q9.1-Regressionen im finalen FULL:** 16F.1/16F.2/16F.3/16F.4-Klassen alle grün (inkl. Reentrant 14, LifecycleContract
  16, Owner 10, Wave16dRace 15, Retention 4, TerminalQuiescence 14, OutcomeDiagnostics 8, Wave16dDiagnostics 5,
  ReaderContractMatrix 5); 16E-Original separat `51956948412` 8/0/0/0; 16C-Original `51956945147` 12 PASS + 4 genehmigte Q2/Q4-Abweichungen, 0 unerwartete Fehler; `Wave16f1LifecycleContractInstrumentedTest` 16/0 aktiv grün.

## 10. Reader-Vertragsmatrix (Q8.2)

Vollständige Entscheidungs-/Paritätsmatrix mit je 6 Pflichtfeldern in
`docs/architecture/WAVE16F_READER_CONTRACT_MATRIX.md` (14 Verträge: `calories_active_live` vs. `active_calories`,
LIVE-/FIT-Trennung, Ruhepuls als wiederholter Tageswert, Counter-Reset 8000→200, DST/Zeitzonenwechsel,
Trend-Live-Stress, moderate/vigorous Minuten, FIT-/Generic-Überlappung, Reader-Priorität, identische Same-ms-Events,
Export-Metriknamen, Export-Einheiten, Export-Sortierung, Geräteidentität/Default-Geräteauswahl). **Keine produktive
Semantikänderung**; alle Aussagen mit tatsächlichen Produktionsreadern in isolierten Testdatenbanken belegt
(`Wave16f4ReaderContractMatrixInstrumentedTest` 5/0 plus bestehende Reader-/Shadow-/Reader-Contract-Tests). Offene
D3/D4-Entscheidungen und Zielverträge sind dort pro Vertrag mit aktuellem Verhalten, Abweichung, Zielvertrag,
Testnachweis, Konsumenten und Owner-Entscheidung dokumentiert. Keine neue Quellenpriorität/Dedupe/Exportprojektion
in 16F.4.

## 11. Verbindlicher Rollback-Vertrag (Q8.3, Owner-Entscheidung D6-Sichtbarkeit)

Verbindlich in `docs/architecture/WAVE16F_ROLLBACK_EPOCH_CONTRACT.md`: Kanonische Daten müssen nach einem späteren
Rollback für den Nutzer **sichtbar und verständlich auffindbar** bleiben; eine **`CanonicalEpochReadView`** oder
funktional gleichwertige read-only Sicht ist **verpflichtender Bestandteil des späteren Cutover-Abnahmevertrags**.
Die physische Existenz von SQLite-Zeilen allein genügt nicht. Geregelt sind Geräte-/Quellen-/Epochenkennzeichnung
(R1), keine stille Unsichtbarkeit (R2), keine Löschung kanonischer/alter Daten (R3), keine unkontrollierte
Zusammenführung/Doppelzählung (R4), atomarer Quieszenz-/Read-back-Moduswechsel mit Fail-closed (R5), wiederholter
Cutover mit neuen Epochen (R6), Crash-Zustände (R7), Downgrade-Grenzen (R8), Backup-v22-Grenzen (R9: v22 enthält
kanonische Zeilen/Provenienz, aber keinen Writer-Modus/Epochen-Datensatz; Restore fail-closed + explizite
Restore-/Epochenkennzeichnung, keine automatische Zuordnung/Löschung) und verständliche Auffindbarkeit (R10).
Isolierter Modelltest `Wave16f4RollbackEpochModelTest` (7 Tests) belegt die Vertragslogik; **keine
Produktivimplementierung, keine Schema-/Backup-Änderung, keine Cutover-Aktivierung**. Verbleibende D1–D8/D7-Gates
bleiben offen.

## 12. Sämtliche Prüfvormerkungen für die unabhängige 16G-Nachprüfung

Vollständig in `docs/architecture/WAVE16F_16G_REVIEW_NOTES.md`; **keine bestätigten neuen sicherheitskritischen
Fehler, keine eigenmächtige Lifecycle-/Architekturänderung in 16F.4**. Acht Punkte:

1. **V1 – FAILED-Close als No-op:** Fehlersichtbarkeit für spätere Aufrufer (`terminalFailureOrNull`/erster Werfer vs.
   No-op-Closer/Quarantäne) prüfen.
2. **V2 – Quarantäne-Session:** Codeanalyse zeigt `openSession()` öffnet `adapter.openSession()` vor
   `acquireSession()`; Quarantäne-Wrapper reicht `startCollection`/`syncHistory`/`refreshMetadata`/`close` an
   Delegate weiter (Token blockiert Writes, aber nicht zwingend Delegate-Ressourcen). 16G muss mit zählendem
   Fake-Adapter `openSessionCount`/`startCollectionCount`/`syncHistoryCount` reproduzieren und entscheiden.
3. **V3 – Delegate-Callback dann Exception:** Nach `callbackEntered=true` wird eine nachfolgende
   Delegate-Exception im äußeren Catch ohne `releaseSessionAfterDelegateFailure`/FAILED-Übergang weitergereicht;
   Test „Callback erfolgreich, danach Exception“ für 16G fehlt; Terminalitätsregel mit Owner klären.
4. **V4 – Timeout/Late-Callback/Quiescence-State-Race:** Alle Interleavings zwischen Timeout-Task, verspätetem/
   doppeltem Callback und sichtbarem Zustand/Zählern auf atomare Widerspruchsfreiheit prüfen; bestehende Tests decken
   Basisfälle, deterministische Race-/Barrier-Tests ergänzen.
5. **A – Outcome-Partition:** `unaccountedRecordCount` wird berechnet, aber im Konstruktor/`copy()` nicht erzwungen
   (nur `submittedRecordCount >= 0`); alle aktuellen Vertragsproduzenten liefern 0, alle Produktionskonsumenten
   auditiert. 16G entscheidet, ob Invariante erzwungen oder rein diagnostisch bleiben soll; Test
   `Wave16f4OutcomeReviewTest` pinnt aktuelles Verhalten.
6. **B – `PersistenceUncertain` mit indiziertem `StorageFailure` und ungewissem Rollback:** `uncertainReport`
   klassifiziert die indizierte Zeile als `StorageFailure(RECORD_OPERATION)`/`confirmedNotPersisted`, übrige als
   `PersistenceUncertain`; Test `Wave16f4OutcomeReviewTest` belegt dies. 16G/Owner entscheidet, ob auch die
   indizierte Zeile bei ungewissem Rollback `PersistenceUncertain` sein muss.
7. **C – Sample-ID-Linearisierung:** Lock deckt Grenzprüfung+Ordinalreservierung+Fortschreibung; reine ID-Formatierung
   erfolgt außerhalb des Locks aus dem reservierten lokalen Ordinal; Linearisierungspunkt ist die Reservierung unter
   Lock, Rückgabe-Reihenfolge zwischen Threads ungarantiert, Eindeutigkeit/Einmalvergabe garantiert. KDoc/
   `WAVE16F3_SAMPLE_IDENTITY.md` präzisiert (keine Verhaltensänderung).
8. **D – Zeit-Evidenz-Prototyp:** `CirqaDeviceClockTimeDecoder` ist kein FIT-Parser; akzeptiert jeden
   nicht-negativen Zeitstempel; `CirqaParsedTimestampOrigin`/`CirqaParsedMeasurementTimeEvidence` sind innerhalb des
   Moduls frei konstruierbar (Test `Wave16f4EvidenceReviewTest`); Bindung beweist nur interne Konsistenz, keine
   reale Gerätezeit-Herkunft. 16G darf kontrollierte Konstruktion nicht als Gerätezeit-Nachweis werten; keine
   Produktivaktivierung.

## 13. Offene Risiken und akzeptierte Grenzen

- **Reale CIRQA-konische Persistenz (Stufe D/E):** D reale CIRQA-Messwerte kanonisch erzeugt = **nein**, E reale
  kanonische Persistenz = **nein/0 Zeilen**; der produktive CIRQA-Adapter liefert `cirqa.service.*`-Marker/Pair, die
  übersprungen werden. Kanonische Zeilen nur mit virtuellen/Testadaptern; R1-`events`/FIT bleiben produktive
  Persistenz. Echte Herstelleradapter/CIRQA-Migration/Cutover sind nicht freigegeben.
- **Option A/D1:** Für CIRQA-Realtime existiert kein dekodierter Gerätezeitstempel; Empfangs-/Verarbeitungszeit
  werden nie als Gerätezeit ausgegeben; Q7-Evidenz ist Prototyp. D2: Ohne Geräte-Event-ID kein Retransmission-
  Dedupe über Reconnect/Prozessneustart; Session-Nonce+Ordinal nur Same-Session-Eindeutigkeit. D3: Reader-/Export-
  Priorität/Keys/Reset-/Same-ms-Regeln offen. D4: stabile Geräte-ID/Default/Mehrgeräte offen. D5: persistenter
  Writer-Modus/Epoche/Recovery nicht implementiert. D6: Rollback-Sichtbarkeit als Anforderung entschieden,
  `CanonicalEpochReadView` nicht implementiert. D7: Schema/Backup bleibt v22 (kein Writer-Modus/Epoche; v23 nicht
  freigegeben). D8: Hardware/Energie/Lease/Release #1341/#1204/AP06.07/S8 gesperrt.
- **Akzeptierte/grenzbedingte Punkte:** P3-16E-8 unflushed Diagnose-Fenster (dokumentiert, keine neuen
  Durabilitätsversprechen); P3-16E-12 Liveness-/Timeout-Grenze (Timeout nur Fehlernachweis, kein Auto-Close/Reopen);
  S3 `FINAL_UNPINNED`/`snapshotVersion=null` bewusst; keine Hardware-/Energieaussage aus Emulator/JVM; Benchmark-
  Hostvarianz; 16C-Original nur mit genehmigten Q2-Abweichungen; Q8.4-Befunde B/A als Prüfentscheidungen.
- **Tickets/Release:** #496/#1199/#1200 bleiben **offen**; #1341 fachlicher Release-Blocker; #1204/AP06.07/S8
  gesperrt; kein Release, keine Welle 17, keine produktive CIRQA-Umschaltung.

## 14. DECISION_REQUEST

- **Keine neue Owner-Entscheidung für Q8/Q9 erforderlich**; der Auftrag war ausdrücklich auf Dokumentation,
  Spezifikation und Tests begrenzt. Die D6-Rollback-Sichtbarkeitsanforderung ist durch den Owner entschieden und
  in `WAVE16F_ROLLBACK_EPOCH_CONTRACT.md` verbindlich festgehalten; die spätere Implementierung von
  `CanonicalEpochReadView`/Modus/Epoche bleibt ein eigener freizugebender Cutover-Bestandteil.
- **Offen an Owner (unverändert):** D1 Zeitbasis/Option A, D2 Sample-/Event-ID/Retransmission, D3 Mapping-/Reader-/
  Export-/Reset-/Same-ms-Verträge, D4 Geräteidentität/Default/Mehrgeräte, D5 persistenter Writer-Modus/Epoche/
  Recovery, D6 operative Rollback-Umsetzung/Retention-Sicht, D7 Schema/Backup (v22 bleibt), D8 Hardware/Energie/
  Lease/Release (#1341, #1204, AP06.07/S8).
- **16G-Prüfauftrag:** die acht Vormerkungen V1–V4 und A–D mit reproduzierbaren Tests prüfen und bei tatsächlich
  reproduziertem sicherheitskritischem Fehler Befund/Test/DECISION_REQUEST dokumentieren; keine Produktivänderung
  ohne Owner-Gate. Keine eigenmächtige Erweiterung der Architektur.

## 15. SAFE_NEXT

16G führt die unabhängige Abnahme der acht Prüfpunkte und der 16F-Gesamtintegration auf exakt dem finalen Repository-Main (Merge-SHA des Doku-Nachtrags, im Abschlussbericht Research #31; Code-/Testtree identisch zu `986051d2`) durch;
danach entscheidet der Owner über D1–D8 und etwaige spätere Cutover-/Produktivierungsarbeiten. **Keine Welle 17,
keine produktive CIRQA-Umschaltung, kein R1-/FIT-/Schema-/Backup-v22-/Hardware-/Lease-/Recovery-/Release-Eingriff**
ohne ausdrückliche Owner-Freigabe und eigenen abgenommenen Cutover-Vertrag. Nach 16G/weiterer Freigabe: erneuter
unabhängiger 16E-Originaltest (Soll 8/8) und finaler FULL auf exakt integriertem Main.
