# Welle 16I – Unabhängige technische Endabnahme Welle 16 (16H.1 + 16H.2)

Stand: 2026-12-27. Prüfinstanz: unabhängige Review-/Abnahmearbeit auf separatem Review-Branch, keine
Produktionsänderung. Geprüfter Produktionsstand: Live-Main `0a50a492368c000d977065384f72f480fb693842`
(16H.2-Doku-Nachtrag, Code-/Testtree identisch zu Funktionsstand `a83ffd94d71647b806d1847cb2c17a2c01e330a0`).
Review-Branch: `server/wave16i-l3-final-acceptance` (Worktree `worktrees/wave16i-l3-acceptance`), nicht für Merge
bestimmt. Genehmigungen I1–I8 lagen vor; keine Produktionsfixes, keine Schema-/Backup-v22-Änderung, keine
R1-/FIT-/Recorder-Batch-/Lease-/Recovery-/Reader-Signifikatsänderung, keine Welle-17-Implementierung, keine
Produktivdaten, keine Hardware, keine Lease, kein Release.

## 0. Ergebnis

**Verdict: Welle 16 (16H.1 + 16H.2) ist auf Basis der unabhängigen Reproduktion, der zusätzlichen Review-Sonden,
des vollständigen API-35-FULL und der identischen Benchmark-Harnesses technisch abnahmefähig / ACCEPTED – innerhalb
von Option A (R1/FIT produktiv, CIRQA-kanonischer Pfad 0 reale Zeilen).**

- 16H.1 behebt P1-16G-1 (ungewisse Rollback-Klassifikation) und P3-16G-6 (Outcome-Partition/Konsumentenverträge)
  nachweislich und ohne Datenverlust; 16H.2 behebt P2-16G-2, P2-16G-3, P2-16G-4 und P3-16G-5 nachweislich.
- Die byteidentischen Originale 16G/16E/16C reproduzieren exakt die dokumentierten Ist-Ergebnisse (16G 12/1,
  16E 7/1, 16C 12/4). Die beiden 16G/16E-Fehler sind strukturelle Fixture-Konflikte mit dem bindenden
  H2/I2-Vertrag (terminales FAILED darf keine Adapter-/Delegate-Ressourcen öffnen), keine Produktionsfehler. Die
  vier 16C-Fehler sind die bereits akzeptierten historischen Owner-Contract-Abweichungen (caller-owned Ports).
- Unter I1 Option B wurden auf dem Review-Branch kontrollierte Successor-Tests der zwei Fixture-Konflikte
  angelegt; Originale, Assertions und Intention blieben unverändert, Produktionscode wurde nicht geändert. Beide
  Successor-Klassen sind grün (13/13 und 8/8).
- Eigener unabhängiger FULL auf dem Review-Branch (Produktionsbaum byteidentisch zu `0a50a492`):
  **833 Tests / 0 Failures / 0 Errors / 6 bekannte Bestandsskips** – inklusive aller 21 Successor-Tests und 9
  Review-Sonden.
- Q5-Benchmarks mit identischer Harness über 16F/16H.1/16H.2 (3 Wiederholungen je Szenario): keine neuen stillen
  Verluste, Duplikate, unbegrenzten Wartezeiten oder Ressourcen-Retention; der ~6 %-Lifecycle-Overhead ist gemäß I6
  vorläufig akzeptiert.
- W1/W2/W3 sind bestätigte, gegenwärtig aber nicht blockierende Rest-Watchpoints unter I5 (Details §4); W4–W8 sind
  in Repo/Doku nicht definiert und werden transparent auf Q4/Q2/Q3-Watchpoints abgebildet (§5.2).
- **Kein Cutover/Release:** Architektur A–C erreicht, D–E für reale CIRQA-Messwerte nicht erreicht (0 kanonische
  Zeilen). D1–D8 bleiben offen, D6 (`CanonicalEpochReadView` oder funktional gleichwertige Sichtbarkeit) ist
  bindend; #1341 bleibt Feld-Release-Blocker, #1204/AP06.07/S8 bleiben gesperrt; keine Welle 17.

## 1. Q0 – Live-Stand, PRs, CI und Evidenz

### 1.1 Live-Referenzen und Trees

| Referenz | SHA | Tree | Einordnung |
|---|---|---|---|
| 16F-Referenz | `59ab32b1703377c5c488f4c90962aefe63eb313d` | `7397b896…` | Basis 16G-Review/Q0, 16F-Benchmarkvergleich |
| 16H.1 finaler Main | `600178c450794f9fbe881049ae0687ab76a3505f` | `f3fbbc99…` | Merge PR #1422; Basis 16H.1-Benchmark |
| 16H.2 Funktionsstand | `a83ffd94d71647b806d1847cb2c17a2c01e330a0` | `62096583…` | Merge PR #1424; Code-/Testtree final |
| 16H.2 Handoff C | `c3e1833c288c47b7607fc4c1cd29875e23276ab9` | `f0cfe1ae…` | Merge PR #1425; +nur Handoff-Doku |
| Live-Main / 16H.2 final | `0a50a492368c000d977065384f72f480fb693842` | `2b460543…` | Merge PR #1426; +nur Doku-Nachtrag |
| 16G-Reviewstand | `23fccd3471b2d99967a1fc9acdcf4b086a06ea2c` | `76dc20bc…` | historischer 16G-Reviewhead |

`git diff 59ab32b1 600178c4` und `git diff 600178c4 0a50a492` wurden vollständig geprüft: keine Änderung an
`CirqaDatabase`-Schema, Backup v22, FIT-Pfad/Gamification, Reader-/Export-Semantik oder R1-Recorder-Sicherheit.
16H.2-Produktionsänderung ist ausschließlich `WearableCanonicalIntegration.kt`; 16F→16H.1 enthält die bereits
abgenommenen 16H.1-Dateien (Queue/Fault/Controls-Baseline #1414 sowie Write-Contract/Store/Diagnostics/Integration).

### 1.2 Geprüfte PRs (Head → Merge)

| PR | Inhalt | Head | Merge |
|---|---|---|---|
| #1415 | 16H.1 A: Rollback-/Persistenzklassifikation (P1-16G-1) | `171d64ab` | `917b1e2c3824ff3c4cb9b9b6e12db128d69db042` |
| #1416 | 16H.1 B: Partitionsvalidierung/Konsumenten (P3-16G-6) | `250c54bb` | `10e5f1e42537e75f22a3dc1a822b2c0ea226a40f` |
| #1420 | 16H.1 C: Handoff/Evidenz | `73b6297f` | `f6b84223a56ccad85769a599726bcc0911778a06` |
| #1422 | 16H.1 D: Evidenz-Nachtrag + Fixture-Reihenfolge | `53c367bc` | `600178c450794f9fbe881049ae0687ab76a3505f` |
| #1423 | 16H.2 A: Terminal Admission/Quarantäne/P3-16G-5 | `2c29b1c9` | `979297aa5248e8d62901bcd939805e3b73350f2d` |
| #1424 | 16H.2 B: Quiescence/Delegate-Exception/COMPLETED | `edb9fbc4` | `a83ffd94d71647b806d1847cb2c17a2c01e330a0` |
| #1425 | 16H.2 C: Handoff 16I | `1b01a5ce` | `c3e1833c288c47b7607fc4c1cd29875e23276ab9` |
| #1426 | 16H.2 D: Doku-Nachtrag (Merge/CI/Dependency) | `c1a3aa1d` | `0a50a492368c000d977065384f72f480fb693842` |

Diffs, Produktionsaufrufer, Assertions und Allowlisten wurden geprüft; Aufnahme in Allowlisten war nur additiv
(`Wave16h2TerminalAdmission`, `Wave16h2QuiescenceLifecycle` bzw. Review-Klassen), keine Entfernung/Abschwächung.
PR #1423 passte die aktiven Lifecycle-Testverträge (16f1 LifecycleContract/OwnerContract, 16f2 TerminalQuiescence)
mit gleichen Testzahlen an die neue H2-Quarantäne-Semantik an; die historischen Originale 16G/16E/16C blieben
unverändert und wurden separat byteidentisch reproduziert.

### 1.3 Gemeldete Final-CI unabhängig verifiziert

- `Android CI · main · CLOUD · FULL` Run **`52037057745`** auf `0a50a492368c000d977065384f72f480fb693842`:
  completed/success; XML **803 Tests / 0 Failures / 0 Errors / 6 bekannte Bestandsskips**; Artefakt
  `pulselibre-instrumentation-coverage` **`17948170593`** (weitere Artefakte u. a. combined JaCoCo `17947588363`,
  Signed-Update-APK `17947006350`, JVM-JaCoCo `17946579307`).
- `Gradle Dependency Submission` Run **`52037060253`** auf `0a50a492…`: success.
- Lokal auf dem geprüften Stand/Review-Branch: `python3 -m unittest discover -s tools -p 'test_*.py'` **183 OK**;
  Workflow-Struktur **14/14 OK**; `python3 tools/public_boundary_check.py` **PASS**.

### 1.4 Review-Branch und Evidenzsicherung

- Branch `server/wave16i-l3-final-acceptance`, geprüfter Code-/Testhead
  `f05abff857f2b6d29fdd77ecc6d014cffaf9a282` (erster Review-Codehead `052c424b`; `f05abff8` korrigiert nur eine
  Zählassertion in der Review-Sonde nach dem Zwischenlauf, siehe §7). Review-Only; nicht gemergt. Diff gegen
  `0a50a492` enthält ausschließlich additive Review-Dateien/Allowlisten:
  `Wave16iFinalAcceptanceInstrumentedTest.kt` (9 Proben), `L3Wave16gReviewSuccessorInstrumentedTest.kt` (13
  Successor-Tests), `L3Wave16eAcceptanceSuccessorInstrumentedTest.kt` (8 Successor-Tests) sowie additive Einträge
  in `.github/scripts/run-android-instrumentation.sh`, `.github/workflows/android.yml`,
  `tools/test_workflow_structure.py`. **0 geänderte Produktionsdateien**.
- Historische Originale byteidentisch in `docs/architecture/evidence/` verifiziert (SHA-256):
  - 16G `81b0f1c5ef21a1ca4b0edee4d96e2b9dc6685fe17e5139a6e668702a1c23f0cb`
  - 16E `c2d758f291d5db203e0c9b5530c8b802bde7040b83e3e5f617b0034b090086b8`
  - 16C `922a7d12ee0be0d80da8d01743d1f96185f8429f7680b64e8501e96d17a7928d`
- Früherer Review-Run `52081533482` wurde durch einen reinen Test-Kompilierfehler
  (`WearableValue.Integer(value.toLong())` in der Sonde) abgebrochen; mit Commit `052c424b` behoben. Der erste
  FULL-Lauf `52082208274` auf `052c424b` endete mit 833 Tests / 2 Failures / 0 Errors / 6 Skips (Details und
  Behebung in §7); Historie wurde nie umgeschrieben/force-gepusht.

## 2. Q1 – Originale, Fixture-Konflikte und kontrollierte Successors

### 2.1 Unabhängige Reproduktion der Originale auf exakt `0a50a492` (Test-only-Branch `1a7e1584`)

| Original | Run | Ergebnis XML | PASS/FAIL | Fehlerbild |
|---|---|---|---|---|
| 16G `L3Wave16gReviewInstrumentedTest` | `52080222512` | 13/1/0/0 | 12/1 | `v3DelegateExceptionAfterQuiescenceCallbackMustBeTerminal`: `NullPointerException` in `FakeSession.emitLive:130` (Listener null) |
| 16E `L3Wave16eAcceptanceInstrumentedTest` | `52080225061` | 8/1/0/0 | 7/1 | `delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose`: `NullPointerException` in `FakeSession.emit:113` (Listener null) |
| 16C `L3Wave16cLifecycleAcceptanceInstrumentedTest` | `52080227553` | 16/4/0/0 | 12/4 | exakt die 4 genehmigten Owner-Contract-Abweichungen (unten) |

### 2.2 Analyse der zwei Fixture-Konflikte (kein Produktionsfehler)

Beide historischen Originale rufen nach einem terminalen FAILED `startCollection(...)` auf dem Quarantäne-Wrapper
und danach **direkt** `FakeSession.emitLive(...)`/`emit(...)` auf einer nie geöffneten Delegate-Session. Das setzt
voraus, dass der Quarantäne-Wrapper noch Adapter-/Delegate-Ressourcen öffnet. Genau das verbietet der bindende
H2/I2-Vertrag: ein terminaler Recorder darf keine Adapter-/Session-/Transport-/Collection-/History-/Metadaten-/
Activity-Ressourcen öffnen. H2/V2 (`v2QuarantineSessionMustNotOpenAdapterOrDelegateResources`) verlangt
Delegate-Zähler == 0. Beide Originale sind daher strukturell inkompatibel mit dem neuen Vertrag; die NPE entsteht im
Fixture, bevor die dahinterliegenden Contract-Assertions erreicht werden. Die Eigenschaften selbst (FAILED bleibt
terminal, Primärfehler erhalten, kein Reopen, kein neuer Write) sind durch aktive H2-Suiten und die
Review-Successors belegt.

Die vier 16C-Fehler entsprechen exakt dem historischen Owner-Contract: vom Aufrufer injizierte Closeable-Ports sind
caller-owned und dürfen vom Recorder nie geschlossen werden (`sameExternalPortForLiveAndHistoryClosesExactlyOnce`,
`recorderCloseFailureIsRetainedAndBlocksReopen`, `delegateCloseFailureIsPreservedWhenPortCloseAlsoFails`,
`closeWhenQuiescentDelegateThrowMustStillReleaseSession`). Sie sind akzeptierte historische
Vertragsabweichungen, keine offenen Defekte; der 16C-Originaltest bleibt unverändert.

### 2.3 Kontrollierte Successor-Tests (I1 Option B, nur Review-Branch)

- Die archivierten Originale blieben byteidentisch; die Successors sind separate Klassen auf dem Review-Branch.
  Diff = Klassenname + minimal angepasste Fixture-Nutzung (kein Delegate-Zugriff nach FAILED; rejected Wrapper und
  typisierte Fehlerevents werden wie im H2-Vertrag geprüft). Alle Assertions/Intentionen der Originale sind
  erhalten (FAILED/Primärfehler/delivered=1/pending=0/kein neuer Write).
- `L3Wave16gReviewSuccessorInstrumentedTest` (13 Tests) und `L3Wave16eAcceptanceSuccessorInstrumentedTest` (8 Tests)
  sind im eigenen FULL grün (siehe §8).

## 3. Q2 – Rollback-/Persistenzklassifikation, Outcome-Partition, W1–W3

### 3.1 P1-16G-1 – Rollback-Ungewissheit (bestätigt behoben)

Quellcode-/Aufruferprüfung `DatabaseCanonicalObservationStore.appendAtomic` + `CanonicalObservationWriteContract`:
bei fehlgeschlagenem Rollback werden alle **versuchten** Inserts `PersistenceUncertain` (nie `RolledBack` oder
record-gebundener `StorageFailure`); nicht begonnene Indizes bleiben `RolledBack`; bestätigte
`IdenticalDuplicate`/Konflikt/Invalid bleiben unverändert; technischer `rollback_failure` steht separat in
`transactionFailures`. Unabhängige Review-Sonde `p1RollbackFailureAfterActualRollbackRemainsPersistenceUncertain`
(echter SQLite-Store, echte Transaktion, nachträglicher Rollback-Fehler) bestätigt: `committed=false`,
3 submitted/recordOutcomes, 2 `PersistenceUncertain` (Index 0 mit `causeOperation=null`, Index 1 mit
`causeOperation=insert_provenance`), 1 `RolledBack`, 3 uncommitted, 1 technischer `StorageFailure(null,
rollback_failure, TRANSACTION)`, Helper genau einmal geschlossen, 0 DB-Zeilen. Keine falsche Verlust-/Bestätigt-
Behauptung.

### 3.2 P3-16G-6 – Outcome-Partition/Konsumenten (bestätigt behoben)

`hasCompleteRecordPartition`/`hasConsistentResultPartition` sind reine Prüfungen ohne Clamping/Exception;
`WearableCanonicalDiagnostics.recordHistoryReport` und `WearableCanonicalIntegration.completeHistory` lehnen
inkonsistente Ergebnisreports fail-closed ab (`history_invalid_report`, kein Observer-/Completed-Forward, typisiertes
`Failed(HISTORICAL_SYNC, STORAGE, "canonical_history_result_invalid")`). Unabhängige Sonde
`p3TechnicalFailuresStayVisibleAndOutOfRecordCounts` bestätigt: technische Fehler (`helper_close_failure`,
`rollback_failure`) sind typisiert sichtbar, zählen aber nicht als Records; `uncommitted=3` nur aus
RolledBack/Uncertain; ungültiger Report erhöht ausschließlich `history_invalid_report`, nicht
`history_uncommitted_records` oder `history_committed`.

### 3.3 W1 – Datensatzidentität innerhalb der Partition (bestätigt; nicht blockierend unter I5)

`hasCompleteRecordPartition` prüft Anzahl/Kategorien/Record-vs-Technik-Bindung, aber **nicht** die
1:1-Identitätskorrespondenz zwischen Outcome-Records und der ursprünglichen Eingabeliste. Sonde
`w1PartitionGuardDoesNotDetectDuplicateRecordIdentityWithMissingPeer` zeigt: ein Report mit zwei `Inserted`-
Outcomes für denselben Record (`w1-a`) bei fehlendem Peer (`w1-b`) hat `accounted=2`, `unaccounted=0`, beide
Partitionsprüfungen true. Der reine Produzent (`classify`) bewahrt 1:1; der produktive SQLite-Port erzeugt pro
geplantem Record genau ein Outcome. **Bewertung:** Consumer-seitige Validierungslücke ohne nachgewiesenen
Produktionspfad zu einem solchen Report; keine Änderung unter I5 erforderlich, als Watchpoint für eine spätere
gezielte Validierung (z. B. input-recordMultiset an den Guard binden oder Report-Erzeugung von
Fremdkonsumtion trennen) dokumentiert.

### 3.4 W2 – Planungsreport vs. Ergebnisreport (bestätigt; nicht blockierend unter I5)

`classify()` liefert denselben Typ `CanonicalObservationWriteReport` mit `committed=true` (hypothetischer Commit);
`recordHistoryReport` akzeptiert diesen Planungsreport (Sonde: `history_committed=1`). Ein realer Port-Fehler
(SQLite `insert_provenance`) liefert dagegen `committed=false`, `rolledBackCount=0`,
`recordStorageFailureCount=1`, konsistente Partition. **Bewertung:** Typ-/API-Trennung ist dokumentiert/getestet,
aber nicht typseitig erzwungen; der produktive Ergebnisreport kommt ausschließlich vom Port und setzt nie
`committed=true` bei Fehler. Kein nachgewiesener Produktionsfehler; als Watchpoint (z. B. eigener Plantyp oder
explizite Provenienz-/Plan-Markierung) dokumentiert.

### 3.5 W3 – Generische Live-Fehlerklassifikation (bestätigt; Code-Watchpoint unter I5)

Sonde `w3GenericLiveFailuresKeepOperationCategoryRecordAndDiagnostics` (echter SQLite-Store + Recorder) bestätigt
die zwei produktiven Live-Fehlerpfade: Provenienz-Insert-Fehler → `StorageFailure(index=0, operation="insert_provenance",
category=RECORD_OPERATION)` mit Record `w3-prov`, 0 Zeilen; Commit-Fehler → `StorageFailure(index=null,
record=null, operation="commit", category=TRANSACTION)`, `live_storage_failure=2`, `live_inserted=0`,
Eingaberekord bleibt am Live-Event erhalten, 0 Zeilen.

Code-Inspektion `DatabaseCanonicalObservationStore.appendOne` (Zeilen 218/231/260): `operation` wird für den
Provenienz-/Record-Pfad bereits **vor** `db.beginTransaction()` auf `"insert"` gesetzt. Würde
`beginTransaction()` selbst eine `SQLiteException` werfen, würde der Catch-Zweig dies als record-gebundenen
`StorageFailure(0, "insert")` statt als technischen Transaktionsfehler klassifizieren. Dies ist ein hypothetischer,
im Test nicht reproduzierter Code-Watchpoint (kein Nachweis eines realen Auftretens/Relevanz im aktuellen
Produktionspfad, keine Produktionsänderung unter I5); er sollte in einer späteren Härtungswelle durch explizite
Transaktionsbeginn-Kategorie/Operation abgesichert werden.

## 4. Q3 – Lifecycle-Fixes und Fehlersichtbarkeit

| Befund | Unabhängige Prüfung | Ergebnis |
|---|---|---|
| P2-16G-2 Terminal Admission | Sonde `p2TerminalFailedRecorderRejectsOpenWithVisibleErrorsAndNoResourceReopen` mit echtem Recorder/Store: terminaler Close-Fehler → FAILED; zweiter/dritter Open liefert explizit non-null rejected Wrapper (`isRejected`, `TERMINAL_FAILURE`, Primärfehler identisch); Adapter-/Delegate-Zähler 0; alle Methoden liefern typisierte `Failed`-Events mit `canonical_recorder_terminal_failure*`, keine Secrets; `closeWhenQuiescent` auf rejected Wrapper setzt FAILED ohne User-Callback; `recorder.close()` idempotent; Owned-Store live 1 open/1 close, history 0 open/1 closeRequested; keine neuen Zeilen. | **BEHOBEN** (Quellcode + API-35-Sonde) |
| P2-16G-3 Delegate-Exception nach Callback | Sonde `p2CallbackThenDelegateExceptionIsTerminalAndExternalPortStaysOwned`: Callback genau einmal geliefert, Delegate-Exception primär propagiert, `quiescenceState=FAILED`, Recorder FAILED, Primärfehler erhalten, `pendingQuiescenceCloses=0`; externer caller-owned Port nie geschlossen und weiter nutzbar; weiterer Open rejected; kein Reopen. | **BEHOBEN** |
| P2-16G-4 COMPLETED vor Release | Sonde `p2QuiescenceTimeoutIsDiagnosticOnlyAndLateCallbackCompletesOnce` mit manuellem Scheduler/Uhr: `AWAITING` solange Callback aussteht; nach Timeout `TIMED_OUT`, Diagnose `quiescence_timeout=1`, `pending=1`, kein COMPLETED; später Callback genau einmal → `COMPLETED`, `pending=0`, `timedOut` zurückgesetzt, `quiescence_late_callback=1`; Duplikat-Callback nur `quiescence_duplicate_callback=1`, keine zweite Lieferung; externer Port nie geschlossen. | **BEHOBEN** |
| P3-16G-5 Fehlersichtbarkeit | Siehe P2-16G-2: terminaler Zustand über `technicalDiagnostics().state=="FAILED"`, `terminalFailureOrNull()`, `isRejected`/`rejection`/`terminalFailureOrNull()` am Wrapper und typisierte `Failed`-Events sichtbar; `close()` wird nicht CLOSED/wiederverwendbar; feste Codes + SimpleName, keine personenbezogenen Daten. | **BEHOBEN** |

### 4.1 W4–W8 – Transparente Abbildung (keine Definition in Repo/Doku)

Eine Suche in Repo-Doku/Handoffs/AP-Matrix ergab keine Definitionen für W4–W8 (auch in den 16H.1/16H.2-Handoffs
nur W1–W3 benannt). Sie werden daher **nicht** als vorgegebene Owner-Verträge ausgegeben, sondern transparent als
Q4/Q2/Q3-Watchpoints der unabhängigen Prüfung geführt:

| Review-Watchpoint | Abgebildeter Prüfbereich | Nachweis |
|---|---|---|
| W4 | Caller-owned vs. recorder-owned Ports/Helper: externe Ports nie schließen, Owned-Ports genau einmal schließen | 16E-Successors (`explicitRecorderCloseKeepsCallerOwnedExternalPortsOpen`, `closedPortsRegistryRetainsEveryClosedDefaultPortAcrossCycles`), 16C-Original, P2/P3-Sonden, FULL |
| W5 | Keine Retention/Leaks/Self-Deadlocks/neue Writes nach FAILED; Generationenrotation bounded | 16E-Successor `reentrantRecorderCloseFromLiveObserverDoesNotSelfDeadlock`, H2-Suiten `Wave16f1ReentrantLifecycle`/`Wave16f2GenerationRetention`, P2-Sonden, Benchmark-Zyklen/Session-Cycles, FULL |
| W6 | Thread-safe eindeutige Sample-IDs bei parallelen Writern | 16E-Successor `sessionSequencePrototypeIssuesUniqueIdsForParallelProducers` (Prototyp), Q4-Sonde `q4ConcurrentLiveWritesKeepUniqueSampleIdsAndClosedStoreNeverReopens` (100 parallele Writes/100 distinct), FULL |
| W7 | FIT-Dateierstellungszeit nie als Messzeit; Zeit-Evidenz nie Legacy/FIT-Erstellung | 16E-Successor `fitFileCreationTimeIsNotAcceptedAsMeasurementTime`, 16G-Original/Successor `dPublicTimeEvidenceNeverAcceptsLegacyPairsOrFileCreationAsMeasurementTime` (PASS) |
| W8 | `UNKNOWN_METRIC` exakt; technische Fehler außerhalb der Record-Zähler | 16E-Successor `unknownMetricIsClassifiedExactly`, 16E-Successor `helperCloseFailureDoesNotInflateUncommittedRecordCount`, P3-Sonde, FULL |

### 4.2 Sonden-Rohausgaben (System.out, gekürzt)

```
W16I_W1 malformedDuplicateIdentityAccepted=true submitted=2 distinctSamples=1
W16I_W2 planReport committed=true consistent=true diagnosticsHistoryCommitted=1
W16I_W3 recordFailure=0/insert_provenance/RECORD_OPERATION technical=null/commit/TRANSACTION inputRecordRetained=w3-commit liveStorageFailure=2 observations=0
W16I_P1 committed=false uncertain=2 rolledBack=1 transaction=1 recordCount=3 uncommitted=3 helperCloses=1 dbRows=0
W16I_P3 recordOutcomes=3 technical=2 uncommittedCount=3 invalidReport=1 invalidDidNotIncreaseUncommitted=true
W16I_P2_ADMISSION state=FAILED rejectedOpens=2 delegateCalls=0 liveCloses=1 visibleErrors=3
W16I_P2_CALLBACK_THROW delivered=1 state=FAILED externalCloseCount=0 externalStillUsable=true
W16I_P2_QUIESCE timeoutDiagnostic=1 lateCallback=1 duplicateCallback=1 state=COMPLETED delivered=1 externalCloses=0
W16I_Q4_CONCURRENT rows=100 distinct=100 helperOpens=1 helperCloses=1 closedOutcome=closed/HELPER_LIFECYCLE dbRowsAfter=100
```

## 5. Q4 – Lifecycle, Ressourcen, Datenintegrität

- Historische/aktive Suiten werden im eigenen FULL auf dem Review-Branch vollständig ausgeführt und bestanden
  (u. a. `Wave16f1LifecycleContractInstrumentedTest` 16, `Wave16f1OwnerContractInstrumentedTest` 10,
  `Wave16f2TerminalQuiescenceInstrumentedTest` 14, `Wave16f2GenerationRetentionInstrumentedTest` 4,
  `Wave16f1ReentrantLifecycleInstrumentedTest` 14, `Wave16dLifecycleRaceInstrumentedTest` 15,
  `Wave16h2TerminalAdmissionInstrumentedTest` 5, `Wave16h2QuiescenceLifecycleInstrumentedTest` 11,
  `Wave16h1OutcomeIntegrityInstrumentedTest` 13, `CanonicalObservationStoreInstrumentedTest` 23,
  `WriteGateMixedLoadInstrumentedTest` 4; exakte XML-Zahlen in §8).
- Caller-owned Ports werden in P2/P3-16C-Sonden/Originalen/Successors nie geschlossen; Owned-Default-Ports werden
  genau einmal geschlossen; keine Retention offener Helper (Q4-Sonde: helperOpen=1, closeRequested/close=1,
  Post-Close-Append → `StorageFailure(null, "closed", HELPER_LIFECYCLE)`, kein Reopen, 100 Zeilen unverändert).
- Keine neuen Writes nach FAILED: P2-Admission-Sonde (Delegate-Zähler 0, 0 neue Zeilen), P2-Callback-Throw-Sonde
  (rejected Open, nur direkter externer Port weiter nutzbar), aktive H2-Suiten.
- Keine Self-Deadlocks: Reentrant-Close-Suiten und 16E-Successor grün; Callbacks laufen außerhalb der Recorder-Locks.
- Thread-safe Sample-IDs: Q4-Sonde 4 Threads × 25 Writes = 100/100 distinct; Prototyp-Suiten grün.
- FIT-Erstellungszeit nie Messzeit und `UNKNOWN_METRIC` exakt klassifiziert: Successor/Original-Suiten grün
  (`dPublicTimeEvidenceNeverAcceptsLegacyPairsOrFileCreationAsMeasurementTime`,
  `fitFileCreationTimeIsNotAcceptedAsMeasurementTime`, `unknownMetricIsClassifiedExactly`).
- Technische Fehler nicht in Record-Zählern: P3-Sonde und aktive H1/H2-Suiten grün.

## 6. Q5 – Benchmarks (16F vs. 16H.1 vs. 16H.2, identische Harness, ≥3 Wiederholungen)

Test-only-Branches mit identischer Benchmark-Hülle und additiver Allowlist:
16F `server/w16i-bench-16f` @ `a028bc04` (Basis `59ab32b1`, Run `52081645615`, success, XML 6/0/0/0),
16H.1 `server/w16i-bench-16h1` @ `76f1d723` (Basis `600178c4`, Run `52081648054`, success, XML 6/0/0/0),
16H.2 `server/w16i-bench-16h2` @ `c5772d0f` (Basis `0a50a492`, Run `52081650267`, success, XML 6/0/0/0).
Synthetische isolierte SQLite-/Preferences-Wurzeln auf API-35-Emulator; keine Hardware-/Energiebehauptung. Alle
Szenarien 3/3 Wiederholungen ohne Fehler/Leck; Zahlen hostabhängig. Mediane [min–max]:

| Szenario (3 Reps) | 16F | 16H.1 | 16H.2 |
|---|---|---|---|
| History 5k `completeMs` | 445.58 [426.27–497.11] | 305.91 [263.75–406.79] | 442.34 [425.88–505.97] |
| History 25k `completeMs` | 2034.18 [1884.32–2065.49] | 1249.82 [1241.12–1267.72] | 2037.30 [2016.59–2048.04] |
| History 50k `completeMs` | 4014.86 [3875.39–4086.55] | 2508.07 [2463.04–2516.32] | 4059.03 [4023.00–4128.84] |
| History 100k `completeMs` | 8148.66 [7885.99–8163.34] | 5048.73 [4883.15–5247.37] | 8156.59 [8064.28–8264.29] |
| History 100k `commitPhaseMs` / `gcCountDelta` | 128.77 / 10 | 96.57 / 10 | 140.68 / 9 |
| History 100k `retainedBufferBytes` / residual | 14,852,096 / ~188 KB | 14,852,096 / ~188 KB | 14,852,096 / ~188 KB |
| Live-during-history accepted/persisted/rejected/failed | 40/40/0/0 | 40/40/0/0 | 40/40/0/0 |
| Live10k `new_owner` totalMs / p99Ms | 10,170.65 / 2.50 | 10,001.05 / 2.31 | 10,525.34 / 2.78 |
| Atomic 50k `new_owner` obsPerSec (opens/closes) | 17,982.89 (1/1) | 25,633.50 (1/1) | 18,226.23 (1/1) |
| Atomic 50k `old_per_call` obsPerSec (opens/closes) | 8,014.69 (500/500) | 8,864.42 (500/500) | 7,716.52 (500/500) |
| Session cycles 1000: rows/distinct/dups/helperOpens/Closes/openFds/wal | 1000/1000/0/1000/1000/0/0 | 1000/1000/0/1000/1000/0/0 | 1000/1000/0/1000/1000/0/0 |
| Session cycles 1000 `elapsedMs` | 8378.13 | 8424.70 | 8586.56 |
| Mixed writeGate: accepted/persisted/failed/dups/history/fit/retention/queue | 7459/7459/0/0/400/250/40/64 | 6222/6222/0/0/400/250/40/64 | 7391/7391/0/0/400/250/40/64 |
| Realistic writeGate: offers/accepted/failed/backupEvents | 40/40/0/5 | 40/40/0/5 | 40/40/0/5 |
| **Lifecycle-Quiescence** 120 Sessions/4 Threads `elapsedMs` | 180.16 [177.78–182.50] | 173.88 [170.93–186.12] | 192.08 [185.97–194.30] |
| Lifecycle delivered/writes/rows/distinct/failed/gc/wal | 120/120/120/120/0/0/0 | 120/120/120/120/0/0/0 | 120/120/120/120/0/0/0 |

Bewertung: `DatabaseCanonicalObservationStore`/`WriteContract` sind zwischen 16H.1 und 16H.2 identisch (einzige
Produktionsänderung 16H.2 ist `WearableCanonicalIntegration.kt`); die sichtbaren Laufunterschiede zwischen 16H.1
und den anderen Läufen sind Host-/Emulatorvarianz. Zwischen 16F und 16H.2 sind die normalen History-/Value-/
Store-Pfade innerhalb der Hostvarianz unverändert (History 5k–100k ±~1 %, Atomic-Modi ±~3–4 %, keine
Verschlechterung der Datenintegrität). Der parallele Lifecycle-Pfad zeigt Median 180.16→192.08 ms (**+6,6 %**),
provisorisch akzeptiert unter I6; 3/3 Wiederholungen ohne Verlust/Duplikat (`delivered=writes=rows=distinct=120`),
gc=0, wal=0, Heap-Delta bounded (~217–246 KB), keine Retention, kein unbounded Wait, keine neuen Locks im normalen
Messwertpfad. Die Handoff-Erwartung ~6 % ist damit unabhängig bestätigt.

## 7. Q6 – Eigener API-35-FULL auf dem Review-Branch

- Run **`52086810429`** (`Android CI · server/wave16i-l3-final-acceptance · CLOUD · FULL`, `workflow_dispatch`,
  `ALL`) auf Head `f05abff857f2b6d29fdd77ecc6d014cffaf9a282` (Produktionsbaum identisch zu `0a50a492`; Diff gegen
  `052c424b` ist ausschließlich eine Review-Sonden-Testkorrektur): Status **completed/success**; Job
  „Build, Unit-Tests, Lint, APK“ und Job „Emulator-Instrumentationstests (API 35)“ beide success.
- XML: **833 Tests / 0 Failures / 0 Errors / 6 bekannter Bestandsskips** (`TEST-test(AVD) - 15.xml`, timestamp
  `2026-12-27T09:44:01`); Artefakt `pulselibre-instrumentation-coverage` **`17968715334`** (weitere Artefakte:
  combined JaCoCo `17967909164`, Signed-Update-APK `17966912085`, JVM-JaCoCo `17966857195`).

### 7.1 Zwischenläufe auf dem Review-Branch (transparent)

- `52081533482` (Head `052c424b`): reiner Test-Kompilierfehler in der Review-Sonde, kein Test wurde ausgeführt;
  mit `052c424b` behoben.
- `52082208274` (erster FULL auf Head `052c424b`): XML **833 / 2 Failures / 0 Errors / 6 Skips**. Beide Fehler
  waren Test-/Fixture-seitig, keine Produktionsänderung:
  1. `Wave16iFinalAcceptanceInstrumentedTest.p2QuiescenceTimeoutIsDiagnosticOnlyAndLateCallbackCompletesOnce`:
     die Sonde erwartete nach dem Late-Callback zwei `external.liveRecords` statt einem (der externe Port wird
     vom Recorder nie beschrieben; nur der direkte Port-Aufruf am Ende erhöht auf zwei). Korrigiert in
     `f05abff8` (Assertion auf 1 vor dem direkten Append, danach 2); gezielter Lauf `52085251913` auf `f05abff8`:
     `Wave16iFinalAcceptanceInstrumentedTest` **9/9 PASS**.
  2. `WriteGateMixedLoadInstrumentedTest.realisticLightProfileWithBackgroundMaintenanceHasNoRejectionsOrPersistenceFailures`
     (Assertion Zeile 589 „concurrent backup must capture persisted live events or canonical history“): bestehender
     timing-sensitiver Test der Hintergrund-Backup-Snapshot-Konkurrenz, im ersten FULL einmalig rot. Gezielter Lauf
     `52086008493`: `WriteGateMixedLoadInstrumentedTest` **4/4 PASS**; im finalen FULL `52086810429` erneut grün.
     Keine Änderung an diesem Test, keine Produktionsänderung; als Test-Stabilitätsbeobachtung dokumentiert.

- Erwartung: 803 Bestand + 13 16G-Successor + 8 16E-Successor + 9 Review-Sonden = **833 Tests**, 0 Failures,
  0 Errors, exakt dieselben 6 bekannten Bestandsskips:
  1. `CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning` (Assumption: Bluetooth-
     Bedingung im Emulator nicht erfüllt)
  2. `HistoryReadBenchmarkTest.historyReadTimings` (Assumption: Benchmark-Timing nicht aktiviert)
  3. `Issue628S10RecoveryTest.restoredS10SnapshotAcceptsV3ReimportWithoutChangingExistingRows` (private
     S10-Fixture/Backup-Argumente nicht übergeben)
  4. `Issue628S10RecoveryTest.recoveredS10FilesPersistAndReimportIdempotently` (private S10-Fixture nicht
     übergeben)
  5. `LiveImportPipelineBenchmarkTest.smallFitQueueBatchThroughput` (Assumption: Benchmark-Flag)
  6. `LiveImportPipelineBenchmarkTest.liveEventPersistenceDuringPausedFitQueueImport` (Assumption: Benchmark-Flag)
- Keine Tests entfernt/abgeschwächt, keine Skips entfernt; Allowlist-Änderungen additiv nur für die drei
  Review-Klassen. Die 21 Successor-Tests und 9 Review-Sonden laufen und bestehen im FULL:
  `L3Wave16gReviewSuccessorInstrumentedTest` **13/13**, `L3Wave16eAcceptanceSuccessorInstrumentedTest` **8/8**,
  `Wave16iFinalAcceptanceInstrumentedTest` **9/9** (jeweils 0 Failures/Errors/Skips). Alle aktiven
  Lifecycle-/Ressourcen-Suiten sind im selben XML grün, u. a. `Wave16f1LifecycleContract` 16/16,
  `Wave16f1OwnerContract` 10/10, `Wave16f2TerminalQuiescence` 14/14, `Wave16f2GenerationRetention` 4/4,
  `Wave16f1ReentrantLifecycle` 14/14, `Wave16dLifecycleRace` 15/15, `Wave16h2TerminalAdmission` 5/5,
  `Wave16h2QuiescenceLifecycle` 11/11, `Wave16h1OutcomeIntegrity` 13/13,
  `CanonicalObservationStoreInstrumentedTest` 23/23, `WriteGateMixedLoadInstrumentedTest` 4/4,
  `Wave16f4ReaderContractMatrixInstrumentedTest` 5/5.

## 8. Q7 – Architektur A–E, 14 Reader-Verträge, D1–D8

### 8.1 Architekturstufen (Quelle: `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` §15)

| Stufe | Bewertung | Begründung |
|---|---|---|
| A Herstellerneutrale Verträge | **JA** | `WearableAdapter/Session/Event`, `MeasurementAnalysisContract`, `MetricCatalog`, reine Module, `ActiveCaloriesSourceContract`/Zeit-/Sample-ID-Prototypen |
| B Produktive Einstiegspunkte | **JA** | `WearableAdapters.openCanonicalSession` in Service/MainActivity, Store erreichbar; R1/FIT bleiben Default/produktiv |
| C Virtuelle Adapter | **JA** | nur Test-Fixtures über produktive Ports/Store; keine Produktionsdaten |
| D Reale CIRQA-Messwerte kanonisch erzeugt | **NEIN** | `cirqa.service.*`/Pair/fehlende Messzeit werden übersprungen; Mapping/Zeit/ID sind Prototypen |
| E Reale CIRQA-Messwerte kanonisch persistiert | **NEIN / 0 Zeilen** | R1-`events`/FIT bleiben produktiv; keine Migration/Cutover-Implementierung |

### 8.2 14 Reader-Verträge (Quelle `WAVE16F_READER_CONTRACT_MATRIX.md`; unverändert gültig)

| # | Vertrag | Status/Abweichung | Owner-Entscheidung |
|---|---|---|---|
| 1 | `calories_active_live` vs. `active_calories` | getrennte Keys/Zeilen, keine Addition/Alias; Consumer-Lücke dokumentiert | D3 |
| 2 | LIVE-/FIT-Trennung | typisiert FIT/GENERIC/UNATTRIBUTED; FIT-Reader FIT-only; Priorität offen | D3/D4 |
| 3 | Ruhepuls wiederholter Tageswert | wiederholt, fehlend nie 0; Latest vs. Tagesmedian getrennt | D3 |
| 4 | Counter-Reset 8000→200 | Tagesmaximum dokumentiert, keine Reset-Epoche | D3 |
| 5 | DST/Zeitzonenwechsel | 23/25-h lokal korrekt, absolute ms erhalten; kein Zone-Snapshot | D3/D6 |
| 6 | Trend-Live-Stress | Legacy-Trend leer, kanonische Gerätesicht LIVE-Stress; Quellenwahl offen | D3 |
| 7 | Moderate/vigorous Minuten | kanonisch sichtbar, Legacy-Trend leer; produktiv keine kanonischen Zeilen | D3/D5/D7 |
| 8 | FIT-/Generic-Überlappung | FIT-only-Reader, Probe-Ablehnung `fit_sample_id_overlap`, Quelle getrennt | D3/D4 |
| 9 | Reader-Priorität | Default Legacy/CirqaDefault; explizite Geräte-ID nur kanonisch; deterministischer Tie-Break | D3/D4 |
| 10 | Identische Same-ms-Events | zwei Zeilen/Sample-ID, Export zwei Zeilen; Tagesaggregation dedupliziert exakt | D2/D3 |
| 11 | Export-Metriknamen | Legacy-Roh vs. kanonische Keys, keine stille Umbenennung | D3 (D7 bei Format) |
| 12 | Export-Einheiten | Rohwerte (`%` vs. `percent`); keine stille Konvertierung | D3 (D7) |
| 13 | Export-Sortierung | Header fest, `[start,end)`, Zeit/Device/Metric/Sample-ID | D3 (D7) |
| 14 | Geräteidentität/Default-Auswahl | Default CirqaDefault, explizite Auswahl nur dieses Gerät, non-portable | D4 (D3/D7) |

Die 14 Verträge sind im isolierten Produktionsreader-Test
(`Wave16f4ReaderContractMatrixInstrumentedTest` u. a.) belegt und im eigenen FULL grün; keine Semantikänderung
durch 16H.1/16H.2.

### 8.3 D1–D8 Entscheidungsmatrix

| ID | Entscheidung | Status / Empfehlung | Blockiert |
|---|---|---|---|
| D1 | Zeitbasis (Empfangszeit `RECEPTION_CLOCK` vs. Gerätezeit-Nachweis vs. Option A) | **OFFEN**; Option A bis Nachweis, Empfangszeit nie als Gerätezeit | W17-Q2/Q4, jeder reale kanonische Write |
| D2 | Sample-ID-Regel (same-ms, Retransmission, Neustart, FIT-Schutz) | **OFFEN**; keine ID ohne Geräte-Event-ID/explizite Owner-Regel, FIT-Namespace getrennt | W17-Q2/Q4 |
| D3 | Mapping-/Consumer-/Export-Vertrag | **OFFEN**; Q2/Q3-Matrix + Q4-Differenzen explizit entscheiden | W17-Q2/Q4/Q5 |
| D4 | Geräteidentität/Default (Reconnect, Mehrgeräte, Portabilität) | **OFFEN**; `cirqa-primary` nur provisorisch, Default unverändert | W17-Q3/Q4 |
| D5 | Persistenter Modus/Epoche/Recovery ohne neue Schema-/Backup-Version | **OFFEN**; bestehende Ablage + fail-closed, keine neue Version | W17-Q1 |
| D6 | R1-Historie/Retention und **Rollback-Sichtbarkeit** kanonischer Daten | **TEILWEISE ENTSCHIEDEN:** bindende Sichtbarkeitsanforderung (`CanonicalEpochReadView` oder nachweislich gleichwertig); Implementierung nicht freigegeben | W17-Q4/Q5/Q6; **Cutover-Abnahmebedingung** |
| D7 | Schema-/Backup-Version/Export-/Verdichtungsänderung | **OFFEN**; keine neue Version ohne zwingenden Nachweis | W17-Q5 |
| D8 | Hardware-/Energieabnahme S8/AP06.07 + Lease; Release #1204; #1341-Feldblocker | **GESPERRT/OFFEN**; keine Emulator-Energiebehauptung | W17-Q7/Q8 und jeder Produktiv-Cutover |

D6 ist bindend und nicht abschwächbar: nach Rollback müssen kanonische Daten über eine gekennzeichnete read-only
Sicht (Geräte-/Quellen-/Epochenkennzeichnung, keine stille Unsichtbarkeit, keine Löschung, keine unkontrollierte
Zusammenführung/Doppelzählung, wiederholter Cutover, Crash-/Downgrade-/Backup-v22-Grenzen) sichtbar und
verständlich auffindbar sein; physische Zeilenzahl allein genügt nicht (`WAVE16F_ROLLBACK_EPOCH_CONTRACT.md` R1–R10).
#1341 bleibt trotz Ticketstatus CLOSED ein Feld-Release-Blocker gemäß Matrix; #1204/AP06.07/S8 bleiben gesperrt.

## 9. Q8 – Vollständige Abnahmematrix

| Bereich | Gegenstand | Ergebnis | Nachweis |
|---|---|---|---|
| 16C | Lifecycle-Acceptance-Original (16 Tests) | **12 PASS + 4 dokumentierte Owner-Contract-Abweichungen** | Run `52080227553`, byteidentisches Original `922a7d12…` |
| 16E | Acceptance-Original (8 Tests) | **7 PASS + 1 struktureller Fixture-Konflikt (H2/V2)** | Run `52080225061`; Eigenschaften durch aktive H2-Suiten/Successor belegt |
| 16G | Review-Original (13 Tests) | **12 PASS + 1 struktureller Fixture-Konflikt (H2/V2)** | Run `52080222512`; Eigenschaften durch aktive H2-Suiten/Successor belegt |
| Successor 16G | `L3Wave16gReviewSuccessorInstrumentedTest` (13) | **13/13 PASS** | eigener FULL `52086810429` (I1 Option B, nur Review-Branch) |
| Successor 16E | `L3Wave16eAcceptanceSuccessorInstrumentedTest` (8) | **8/8 PASS** | eigener FULL `52086810429` (I1 Option B, nur Review-Branch) |
| Review-Sonden | `Wave16iFinalAcceptanceInstrumentedTest` (9: W1, W2, W3, P1, P3, P2×3, Q4) | **9/9 PASS** | eigener FULL `52086810429` (gezielt `52085251913`) |
| P1-16G-1 | Ungewisse Rollback-Klassifikation | **BEHOBEN** | Code-Review + Sonde P1 + H1/H2-Suiten |
| P3-16G-6 | Outcome-Partition/Konsumenten fail-closed | **BEHOBEN** | Code-Review + Sonde P3 + `Wave16h1OutcomeIntegrity` 13/13 |
| P2-16G-2 | Terminal Admission/Quarantäne ohne Ressourcen | **BEHOBEN** | Sonde P2-Admission + `Wave16h2TerminalAdmission` 5/5 |
| P2-16G-3 | Delegate-Exception nach Callback terminal | **BEHOBEN** | Sonde P2-Callback-Throw + `Wave16h2QuiescenceLifecycle` 11/11 |
| P2-16G-4 | COMPLETED erst nach Release/Quieszenz | **BEHOBEN** | Sonde P2-Quieszenz + Lifecycle-Suiten |
| P3-16G-5 | Produktions-Fehlersichtbarkeit nach FAILED | **BEHOBEN** | Sonden + Code-Review + FULL |
| W1 | Record-Identität im Partitionsguard | **Watchpoint bestätigt, nicht blockierend (I5)** | Sonde W1; reiner Produzent 1:1, kein Fehlerpfad im Port |
| W2 | Planungsreport vs. Ergebnisreport typseitig | **Watchpoint bestätigt, nicht blockierend (I5)** | Sonde W2; Port liefert nie `committed=true` bei Fehler |
| W3 | Generische Live-Fehlerklassifikation | **Watchpoint bestätigt, nicht blockierend (I5)** | Sonde W3 + Code-Inspektion `appendOne` (`beginTransaction`-Kante) |
| W4 | Port-Ownership (extern nie, owned genau einmal) | **BESTANDEN** | 16E-Successors, 16C-Original, P2/P3-Sonden, FULL |
| W5 | Retention/Leaks/Self-Deadlocks/Writes nach FAILED | **BESTANDEN** | Reentrant/Generation/Quiescence-Suiten, Benchmarks, FULL |
| W6 | Thread-safe eindeutige Sample-IDs | **BESTANDEN** | Q4-Sonde 100/100 distinct, Prototyp-Suiten |
| W7 | FIT-Erstellungszeit nicht Messzeit | **BESTANDEN** | 16E/16G-Suiten (Original/Successor) |
| W8 | UNKNOWN_METRIC exakt; technische Fehler außerhalb Record-Zähler | **BESTANDEN** | 16E-Successor, P3-Sonde, FULL |
| Q5 | Leistung/Integrität 16F/16H.1/16H.2 | **BESTANDEN, ~6 % Lifecycle-Overhead akzeptiert (I6)** | 3×3 Benchmark-Läufe, 3 Reps/Scenario |
| Q6 | Eigener API-35-FULL | **BESTANDEN: 833/0/0/6** | Run `52086810429` auf `f05abff8`, XML 833/0/0/6 |
| Q7 | Architektur A–C ja, D–E nein; 14 Reader-Verträge; D1–D8 | **BESTANDEN (Dokumentation offen)** | Quellen + FULL |

## 10. Rest-Risiken, akzeptierte Grenzen, DECISION_REQUEST und SAFE_NEXT

- **Akzeptiert/abnahmefähig:** 16H.1/16H.2 innerhalb Option A; 16G/16E-Original-Harness-Konflikte (H2/I2 bleibt
  unangetastet; I1-Successors belegen die Eigenschaften); 16C-Owner-Contract-Abweichungen; ~6 % Lifecycle-Overhead
  (I6, 3/3 ohne Verlust/Duplikat); Hostvarianz der Emulator-Benchmarks; keine Hardware-/Energiebehauptung.
- **Nicht blockierend, aber zu beobachten (I5):** W1 (Identitätskorrespondenz im Partitionsguard), W2
  (Planungs-/Ergebnisreport-Typgrenze), W3 (`appendOne`-`beginTransaction`-Klassifikationskante) – keine
  Produktionsänderung in 16I, Vorschlag für spätere Härtungswelle.
- **DECISION_REQUEST an Owner:** (1) Bestätigung der 16I-Abnahme und damit Freigabe zum Abschluss von Welle 16
  innerhalb Option A; (2) Freigabe/Bearbeitung von D1–D8, insbesondere D6-Implementierung (`CanonicalEpochReadView`
  oder gleichwertige Sichtbarkeit) vor jedem Cutover; (3) Auflösung der Release-Gates #1204/AP06.07/S8 und des
  #1341-Feldblockers vor Release; (4) Entscheidung, ob W1–W3 in einer separaten Härtungswelle vor Welle 17
  adressiert werden.
- **SAFE_NEXT:** Keine Welle-17-Implementierung, kein Cutover, keine produktive CIRQA-Migration, keine Schema-/
  Backup-v22-Änderung, keine Hardware-/Lease-/Recovery-Änderung, kein Release. Zuerst Owner-Entscheidungen D1–D8
  und Release-Gates; danach ggf. separater Umsetzungsauftrag mit isolierten Mutationstests und erneutem FULL.
  Tickets #496/#1199/#1200 bleiben offen; der vollständige private Bericht wird in Research #31 veröffentlicht,
  nichtvertrauliche verifizierte Kurztexte nur als Kommentare an #496/#1199/#1200 (optional #1341), ohne Ticket-
  Schließung.
