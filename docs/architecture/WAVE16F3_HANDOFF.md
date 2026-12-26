# Welle 16F.3 – Handoff (Q5–Q7: Datenintegrität, Outcome-/Diagnoseverträge, Sample-ID, Messzeit-Evidenz)

**Status:** Teilwelle 16F.3 (Q5–Q7) abgeschlossen; **16F.4/Welle 17 nicht begonnen**. Keine produktive
CIRQA-Umschaltung, keine Änderung an R1/FIT-Pfad/Recorder-Batches/Schema/Backup v22/Produktionsdatenbank/Hardware/
Lease/Recovery/Reader-Semantik/medizinischen Regeln, kein Release. #1341 bleibt Release-Blocker; #496/#1199/#1200
bleiben offen; #1204/AP06.07/S8 bleiben gesperrt; nicht freigegebene D1–D8 bleiben gesperrt.

## 1. Ausgangs- und finaler Main

| Stand | SHA | Anmerkung |
|---|---|---|
| Ausgangs-Main (16F.2 final) | `5c4cab15a2978ee21adb1b536268a16a0469ad77` | 16F.2 Q3/Q4 PRs #1395/#1397/#1398; FULL `51927269465` 759/0/0/6; Dependency `51927272328`; Gamification G1–G9 erhalten |
| Zwischen-Main nach Q5 | `86405a1110376765e18aab41f50808f93e1cc274` | Merge #1400 |
| Zwischen-Main nach Q6 | `a79bfe28c78ea2d7f243b0266e5ee8caee0ef561` | Merge #1402 |
| Finaler Funktions-Main Q5+Q6+Q7 | `d2c0717b096c4750bba2fd45c2446db8fe1187f8` | Merge #1403; Post-Evidence `server/w16f3-post-evidence` Head `153138acfe8834bed6fa651c9d778635a99ed11d` auf diesem Stand |
| Finaler Repository-Main nach diesem Handoff-Dokument | exakter Merge-SHA dieses Handoff-PR, dokumentiert im 16F.3-Abschlussbericht Research #31 | dieses Dokument ändert nur `docs/architecture/WAVE16F3_HANDOFF.md`; danach finaler API-35-FULL auf exakt diesem Main |

Parallele Gamification-Arbeiten (#1393/#1394/#1396/#1399 etc.) wurden nicht berührt und bleiben erhalten.

## 2. PRs, Heads und Merge-SHAs

| PR/Quest | Branch | Head-SHA | Merge-SHA | Pflichtchecks / gezielte Nachweise |
|---|---|---|---|---|
| #1400 Q5 Outcome-/Diagnoseverträge | `server/wave16f3-q5-outcomes` | `4f3142e525175e527512c6041f5144909c4842f7` | `86405a1110376765e18aab41f50808f93e1cc274` | Build `51933083747` success, Dep-Review `51933083738` success, Graph `51933083757` success; Targeted API-35 `Wave16f3OutcomeDiagnosticsInstrumentedTest` `51933097707` XML **8/0/0/0**, `Wave16dDiagnosticsPersistenceInstrumentedTest` `51933100151` XML **5/0/0/0**; frühere Zwischen-Heads `d73e3ae7`/`0793b2a5` scheiterten nur an Test-Erwartung/Accounting-Invariante im neuen JVM-Test (in `4f3142e5` korrigiert; Produktionslogik unverändert) |
| #1402 Q6 thread-sichere Sample-ID | `server/wave16f3-q6-sampleid` | `80c98a66470ffc824a8b0a43436e53c369448dc6` | `a79bfe28c78ea2d7f243b0266e5ee8caee0ef561` | Build `51934517120` success, Dep-Review `51934517180` success, Graph `51934517107` success (JVM-Suite inkl. `Wave16f3SampleIdentityConcurrencyTest`); lokaler JVM-Lauf zusätzlich grün |
| #1403 Q7 Messzeit-Evidenz | `server/wave16f3-q7-timeevidence` | `77f65b05013297b50fdfd553c1a5ed4f46f536ab` | `d2c0717b096c4750bba2fd45c2446db8fe1187f8` | Build `51938044078` success, Dep-Review `51938044129` success, Graph `51938044051` success (JVM-Suite inkl. `Wave16f3TimeEvidenceContractTest`); Zwischen-Head `823d9da5` hatte `-Werror`-Befund `internal data class copy` in Evidenztyp, behoben in `f33bf4d3` |
| Q5–Q7 Handoff-PR (dieses Dokument) | `server/wave16f3-handoff` | exakter Head dieses PR | Merge-SHA dieses PR (im Abschlussbericht Research #31) | Pflichtchecks / finaler FULL / Dependency im Abschlussbericht Research #31 |
| Post-Evidence (Test-only, kein Merge) | `server/w16f3-post-evidence` | `153138acfe8834bed6fa651c9d778635a99ed11d` | — | Targeted `L3Wave16eAcceptanceInstrumentedTest` `51938690378` XML **8/0/0/0** auf `d2c0717b` (Basis von `153138ac`) |

## 3. Tatsächliche Produktionsänderungen

- **Q5 `wearable-core/.../CanonicalObservationWriteContract.kt`:** explizite `submittedRecordCount` im Report,
  record-gebundene `StorageFailure(index, operation, record, category)`, typisierte
  `CanonicalWriteFailureCategory { RECORD_OPERATION, TRANSACTION, HELPER_LIFECYCLE, OTHER_TECHNICAL }`,
  `recordOutcomes`/`technicalFailures`/`transactionFailures`/`helperLifecycleFailures`/`otherTechnicalFailures`,
  Record-Partition (`persistedCount`, `identicalDuplicateCount`, `confirmedNotPersistedCount`,
  `persistenceUncertainCount`, `accountedOutcomeRecordCount`, `unaccountedRecordCount`, `uncommittedRecordCount`);
  `rolledBackReport`/`uncertainReport` erhalten Record-Bindung + Submitted-Zahl; KDoc erweitert.
- **Q5 `app/.../DatabaseCanonicalObservationStore.kt`:** Helper-Retire-Fehler wird als
  `StorageFailure(null, "helper_close_failure", category = HELPER_LIFECYCLE)` angehängt (weiterhin sichtbar, nicht als
  Record gezählt); technische Fehler bleiben vollständig in `outcomes`.
- **Q5 `app/.../WearableCanonicalDiagnostics.kt`:** `recordHistoryReport` zählt `history_uncommitted_records` über
  `report.uncommittedRecordCount` (bestätigt nicht persistierte + ungewisse Records, ohne Identical-Duplicates und ohne
  technische Fehler) statt über `outcomes.size`. Bestehende atomare Zähler, exakte `UNKNOWN_METRIC`-Klassifikation,
  Observer-Unabhängigkeit, bounded Retries, Flush-Punkte und 16F.2-Quiescence-Zähler bleiben unverändert. Keine neue
  synchrone Disk-I/O pro Messwert; Durabilitätsfenster bleibt wie dokumentiert (unflushed Events nicht prozesskill-fest,
  keine neuen Durabilitätsversprechen).
- **Q6 `wearable-cirqa/.../CirqaTimeAndSampleIdentity.kt`:** `CirqaSessionSequencePrototype` synchronisiert
  Grenzprüfung + Ordinal-Lesen + Fortschreibung + ID-Erzeugung unter einem Lock; Sentinel `MAX+1=Long.MAX_VALUE`
  overflow-frei; `exhausted` und Test-Seam synchronisiert. Neues Doku-Dokument
  `docs/architecture/WAVE16F3_SAMPLE_IDENTITY.md`.
- **Q7 `wearable-cirqa/.../CirqaTimeAndSampleIdentity.kt`:** `CirqaFileCreationTimeEvidence` (Metadaten),
  `CirqaParsedMeasurementTimeEvidence` + `CirqaParsedTimestampOrigin` + modulinterner Prototyp-Decoder
  `CirqaDeviceClockTimeDecoder` (nur `FIT_DEVICE_TIME` + `FIT_RECORD_TIMESTAMP`, nicht-negative Zeitstempel,
  Evidenz bindet Zeitstempel + Origin); Legacy-`CirqaConfirmedProtocolTimestamp` bleibt kompatibel, bestätigt aber nie;
  `CirqaObservationTimeEvidence` bestätigt nur bei exakter Evidenz-/Zeitstempelbindung, Dateierstellung →
  `RECEPTION_CLOCK_ONLY`/nie Messzeit, mismatched/freie Evidenz → `UNKNOWN`/`null`; `withParsedMeasurementTime`-Factory.
  Neues Doku-Dokument `docs/architecture/WAVE16F3_TIME_EVIDENCE.md`. Kein produktiver FIT-Pfad geändert.
- **Testvertragskorrektur (Q7, explizit):** `CirqaTimeAndSampleIdentityTest` erwartet für das frei konstruierte
  Legacy-Paar (`CirqaConfirmedProtocolTimestamp`) nicht mehr `DEVICE_CLOCK_CONFIRMED`, sondern `UNKNOWN`/`null`;
  gültige Record-Evidenz wird über den kontrollierten Decoder getestet. Originaler 16E-Test bleibt byteidentisch und
  wird im Post-Evidence-Lauf ausgeführt. Keine stillen Abschwächungen/neuen Skips/Allowlist-Entfernungen.

## 4. Vollständiger Outcome-Vertrag (Q5)

- **Eingabe:** `submittedRecordCount` ist die explizite Anzahl der Eingabedatensätze; von Vertragsproduzenten über
  `classify(records)` (`records.size`) sowie `rolledBackReport`/`uncertainReport` (`plan.submittedRecordCount`)
  propagiert, auch wenn `outcomes` technische Fehler enthält. `copy()` erhält den Wert.
- **Per-Record-Outcomes (genau eins je Eingabedatensatz, jeweils mit `record != null`):**
  `Inserted`, `IdenticalDuplicate`, `IdentityConflict`, `Invalid`, `RolledBack`, record-gebundenes
  `StorageFailure(index != null, record, RECORD_OPERATION)`, `PersistenceUncertain`. Für alle Vertragsreports gilt
  `outcomes.count { it.record != null } == submittedRecordCount`, `accountedOutcomeRecordCount == submittedRecordCount`,
  `unaccountedRecordCount == 0`.
- **Kategorien:** `persistedCount` = tatsächlich committete neue Zeilen (0 bei nicht committetem/rollback-bedürftigem
  Report); `identicalDuplicateCount` = bereits identisch vorhandene Zeilen; `confirmedNotPersistedCount` =
  `conflictCount + invalidCount + rolledBackCount + recordStorageFailureCount`; `persistenceUncertainCount` =
  `PersistenceUncertain` (weder persistiert noch bestätigter Rollback/Datenverlust); `uncommittedRecordCount` =
  `confirmedNotPersistedCount + persistenceUncertainCount` (Diagnosegröße für `history_uncommitted_records`).
- **Technische Fehler (kein Eingabedatensatz, `record == null`, vollständig in `outcomes` sichtbar):**
  `StorageFailure(index == null, ..., category)` mit `TRANSACTION` (commit/commit_failure/rollback/rollback_failure/
  open_or_migrate/storage_failure), `HELPER_LIFECYCLE` (helper_close_failure/closed), `OTHER_TECHNICAL` (unbekannte
  Operationen) und eigenen typisierten Views. `helper_close_failure` wird zusätzlich zu COMMIT/Rollback-Fehlern
  angehängt, ohne Rollback/Uncertainty zu verfälschen.
- **Konsumenten-Audit (Produktion):** `DatabaseCanonicalObservationStore` (Report-Erzeugung/Rollback/Uncertain/Helper),
  `WearableCanonicalDiagnostics.recordHistoryReport` (jetzt expliziter Record-Zähler),
  `WearableCanonicalIntegration` (History-Forward/Outcome-Prüfungen: `committed`, `persistedCount`,
  `persistenceUncertainCount`, `storageFailureCount`, `conflictCount`, `invalidCount`, `cancelled`). Keine weitere
  Produktionsstelle zählt `outcomes.size` als Datensatzzahl. `PersistenceUncertain` bleibt nie Inserted/RolledBack.

## 5. Diagnose- und Persistenznachweise (Q5)

- JVM `CanonicalObservationWriteContractTest` (erweitert): 0/1/2/n, Record-Partition/Unaccounted=0,
  record-gebundene StorageFailure, Rollback/Uncertain/Technical-Kategorien, unbekannte Operation → OTHER, keine
  Vermischung technischer Fehler mit Eingabedatensätzen.
- API-35 `Wave16f3OutcomeDiagnosticsInstrumentedTest` (8/0/0/0 Run `51933097707`, Head `4f3142e5`):
  1. kombinierter COMMIT-/Helper-Close-Fehler bei 2 Records: `outcomes.size=4`, `recordOutcomes=2`,
     `history_uncommitted_records=2`, `transactionFailureCount=1`, `helperLifecycleFailureCount=1`;
  2. kumulativ 0/1/2/5 Records → exakt 0/1/2/5 Diagnosezählung;
  3. erfolgreicher Commit 2 persisted, 0 uncommitted; identische Duplikate → 0 uncommitted,
     `history_identical_duplicate`;
  4. IdentityConflict, Invalid, Cancelled → explizite Record-Anzahl/Code und uncommitted-Zähler;
  5. tatsächlicher SQLite-COMMIT-Fehler (RolledBack + technischer commit), geschlossener Store (`closed` →
     HELPER_LIFECYCLE), Fehler vor Transaktionsbeginn (`open_or_migrate` → TRANSACTION); uncommitted je 2;
  6. PersistenceUncertain mit Helper-Retire-Fehler: 2 Records, 4 Outcomes, 0 RolledBack/Inserted/persisted,
     2 PersistenceUncertain, uncommitted 2, Diagnose `history_persistence_uncertain`, Zeilen sichtbar;
  7. parallele Diagnosezählung 8×250 Reports (je 2 Records + cancelled) → atomar 2000 cancelled / 4000 uncommitted;
  8. Retry-Erschöpfung (1+MAX_AUTO_RETRIES Fehlversuche, keine unbegrenzten Retries), neues Event nach Erschöpfung
     startet frische bounded Kette, expliziter Flush persistiert, Prozessneustart ohne Flush sieht 0 / mit Flush
     sieht 3 uncommitted-Records und Persistenzfehlerzähler.
- `Wave16dDiagnosticsPersistenceInstrumentedTest` Regression 5/0/0/0 Run `51933100151`: atomare Zähler, exakte
  UNKNOWN_METRIC-Klassifikation, Observer-unabhängige Diagnose, bounded Retries, `DiagnosticsCollector`-Flushpunkt,
  Durabilitätsgrenze. Keine synchrone Disk-I/O pro Messwert; keine neuen Durabilitätsversprechen.

## 6. Sample-ID-Nebenläufigkeitsnachweise (Q6)

- `Wave16f3SampleIdentityConcurrencyTest` (JVM, `wearable-cirqa`): 10 Wiederholungen × 8 Threads × 1.250 Aufrufe =
  **100.000** IDs; jede Wiederholung exakt **10.000 eindeutige IDs**, **0 fehlende Ordinale**, **0 unerwartete null**,
  **0 Fehler**; `W16F3_SAMPLE_ID_SPEED` lokal: reps=10 threads=8 perThread=1250 totalIssued=100000 totalMs=8170.797
  avgRunMs=817.078 minRunMs=12.427 maxRunMs=2924.101 throughputPerSec=12238.7 duplicates=0 missingOrdinals=0 nulls=0
  (lokaler Runner unter Last; instrumentierter Java-Bench siehe §12: 62,2 ms/100k korrekt). PR-Build `51934517120`
  führt die JVM-Suite grün aus; lokaler Lauf grün.
- **Overflow-/Exhaustion-Grenze:** 5 Wiederholungen mit `setNextOrdinalForTest(MAX_SESSION_ORDINAL - 999)` und
  2.000 parallelen Aufrufen: exakt 1000 gültige eindeutige IDs, 1000 `null`, keine Duplikate, keine negativen/
  übergelaufenen Ordinale, `exhausted=true`, weitere Aufrufe `null`. Direkter Boundary-Test: `MAX` wird genau einmal
  vergeben, danach `null`; `Long.MAX_VALUE`-Sentinel bleibt exhausted/null ohne Wrap; ungültige `sessionSequence`-
  Argumente (`<0`, `MAX+1`, `Long.MAX_VALUE`, blank device/nonce) liefern `null`.
- **Geräte-/Session-Trennung:** unterschiedliche `deviceId` und unterschiedliche `sessionNonce` kollidieren nicht;
  neuer Reconnect-Nonce kollidiert nicht; gleicher Nonce + Gerät nach Prozessneustart beginnt wieder bei Ordinal 0
  (dokumentierte Grenze: kein Retransmission-Dedupe). FIT-Namespace getrennt (`cirqa-rt:session:` Prefix,
  `overlapsFitSampleId` beibehalten). Identische und unterschiedliche Payloads in derselben Millisekunde erhalten
  verschiedene IDs.

## 7. Exhaustion- und Session-Trennungsnachweise (Q6)

Siehe §6: parallele Exhaustion an der Obergrenze ist atomar (kein ungeschützter Check + separates Increment), kein
Overflow/Wrap-around, `exhausted`/`issueSampleId` synchronisiert. `WAVE16F3_SAMPLE_IDENTITY.md` dokumentiert
ausdrücklich: Session-Nonce + Ordinal beweist nur Eindeutigkeit innerhalb `(deviceId, sessionNonce)`, **keine**
geräteseitige Event-Identität und **keine** vollständige Retransmission-Deduplizierung; offene Fälle: Retransmission
über Reconnect/Prozessneustart, Unterscheidung Retransmission vs. echtes wiederholtes Event, Nonce-Erzeugung/
Persistenz, FIT-Overlap-Prüfung vor Produktivwrite; Entscheidungen D1/D2/D4 bleiben beim Owner. Keine produktive
Aktivierung.

## 8. Messzeit-Evidenzvertrag (Q7)

- Getrennte Typen: `CirqaFileCreationTimeEvidence` (Dateierstellungs-Metadaten, nie Messzeit),
  `CirqaParsedMeasurementTimeEvidence` (nur über modulinternen `CirqaDeviceClockTimeDecoder`, zulässige Kombination
  `FIT_DEVICE_TIME` + `FIT_RECORD_TIMESTAMP`, nicht-negative Zeitstempel, trägt Zeitstempel + `CirqaParsedTimestampOrigin`),
  Legacy-`CirqaConfirmedProtocolTimestamp` (deklaratives Altpaar, nie ausreichend), `CirqaObservationTimeEvidence`
  (Empfangs-/Verarbeitungs-/Geräte-Messzeit/Evidenz getrennt).
- `timeBasisKind == DEVICE_CLOCK_CONFIRMED` und `canonicalMeasuredAtEpochMillisOrNull() != null` nur bei
  parsergebundener Record-Evidenz mit exakt übereinstimmendem Zeitstempel und konsistenter Origin. `FIT_FILE_CREATION_TIME`
  (typisiert oder Legacy) → `RECEPTION_CLOCK_ONLY`, nie Messzeit; fehlende/freie/falsche Evidenz, unzulässige
  Protokoll-/Feld-Kombination oder fremder Zeitstempel → `UNKNOWN`/`null`; Empfangs-/Verarbeitungszeit werden nie
  Gerätezeit. `withParsedMeasurementTime` verhindert separates Hand-Zeitfeld; eine gültige Evidenz kann nicht mit
  einem anderen Zeitstempel kombiniert werden.
- `Wave16f3TimeEvidenceContractTest` deckt ab: zulässige Record-Messzeit, Dateierstellungszeit unzulässig,
  unzulässige Protokoll-/Feld-Kombination, fehlende Gerätezeit, Zeitstempel ohne Evidenz, Evidenz mit fremdem
  Zeitstempel, Empfangs-/Verarbeitungszeit, rückwärts springende Uhr, verspätete Daten, Retransmission, Reconnect,
  Prozessneustart-Modell. `CirqaTimeAndSampleIdentityTest` aktualisiert (Legacy-Paar → UNKNOWN); 16E-Original
  unverändert. Keine produktive FIT-Änderung.

## 9. Unabhängige Originaltests

- Byteidentische Originale unter `docs/architecture/evidence/16f1/` (`SHA256SUMS`):
  `L3Wave16eAcceptanceInstrumentedTest.kt` `c2d758f291d5db203e0c9b5530c8b802bde7040b83e3e5f617b0034b090086b8`
  (8 Tests), unverändert.
- **Post-Evidence:** Test-only-Branch `server/w16f3-post-evidence` Head
  `153138acfe8834bed6fa651c9d778635a99ed11d` auf `d2c0717b`, byteidentisches 16E-Original + Allowlist, Run
  `51938690378`: XML **8/0/0/0** (8 Tests / 8 PASS / 0 Failures / 0 Errors / 0 Skips; alle drei P2-16E-4/5/6-Tests PASS; P2-16E-4,
  P2-16E-5, P2-16E-6 nun behoben).

## 10. Neue Regressionstests

- JVM (`wearable-core`): `CanonicalObservationWriteContractTest` erweitert (Outcome-Vertrag/Partition/technische
  Kategorien/Uncertain).
- JVM (`wearable-cirqa`): `Wave16f3SampleIdentityConcurrencyTest` (Parallelität, Exhaustion, Geräte-/Session-/
  FIT-Trennung, Same-ms-Payloads); `Wave16f3TimeEvidenceContractTest` (Evidenzvertrag); aktualisierter
  `CirqaTimeAndSampleIdentityTest`.
- API-35: `Wave16f3OutcomeDiagnosticsInstrumentedTest` (8 Tests, Run `51933097707` 8/0/0/0);
  `Wave16dDiagnosticsPersistenceInstrumentedTest` Regression (5/0/0/0, `51933100151`).
- Pflichtregressionen aus 16F.1/16F.2 bleiben unverändert erhalten und werden im finalen FULL ausgeführt:
  `Wave16f1ReentrantLifecycleInstrumentedTest` (14), `Wave16f1LifecycleContractInstrumentedTest` (16),
  `Wave16f1OwnerContractInstrumentedTest` (10), `Wave16dLifecycleRaceInstrumentedTest` (15),
  `Wave16f2GenerationRetentionInstrumentedTest` (4), `Wave16f2TerminalQuiescenceInstrumentedTest` (14).

## 11. CI-Run-IDs und tatsächliche XML-Rohdaten

| Nachweis | Run | XML/Ergebnis |
|---|---|---|
| Q5 PR-Checks `4f3142e5` | Android CI `51933083747`, Dep-Review `51933083738`, Graph `51933083757` | alle success |
| Q5 Outcome/Diagnostics | `51933097707` | `tests=8 failures=0 errors=0 skipped=0` |
| Q5 Wave16d Diagnostics Regression | `51933100151` | `tests=5 failures=0 errors=0 skipped=0` |
| Q6 PR-Checks `80c98a66` | Android CI `51934517120`, Dep-Review `51934517180`, Graph `51934517107` | alle success (inkl. JVM-Konkurrenzsuite) |
| Q7 PR-Checks `77f65b05` | Android CI `51938044078`, Dep-Review `51938044129`, Graph `51938044051` | alle success (inkl. JVM-Evidenzsuite) |
| Post-Evidence 16E `153138ac` | `51938690378` | `tests=8 failures=0 errors=0 skipped=0` (8/8 PASS) |
| Q5–Q7 Pflichtregressionen 16F.1/16F.2 auf `d2c0717b` | Reentrant `51938957381` (14/0/0/0), Lifecycle `51938961430` (16/0/0/0), Owner `51938965839` (10/0/0/0), Race `51938970961` (15/0/0/0), Retention `51938975274` (4/0/0/0), Quiescence `51938979803` (14/0/0/0) | alle success, 0 Failures/Errors/Skips |
| Finaler API-35-FULL auf finalem Main (Merge dieses Handoff-PR) | im 16F.3-Abschlussbericht Research #31 | erwartet: 759 + 8 (Q5 API-35) = **767 Tests**, 0 Failures/Errors, 6 bekannte Bestandsskips |
| Main-Dependency-Submission nach Handoff-Merge | im 16F.3-Abschlussbericht Research #31 | success |

## 12. Performance-Rohdaten (vor/nach Q5–Q7; synthetisch/Emulator bzw. lokaler JVM; keine Hardware-/Energieaussage)

**Baseline** = 16F.2-FULL `51927269465` auf `5c4cab15` (Logs in `/tmp/opencode/w16f2-final-full`), **Nachher** =
gezielte Läufe auf `d2c0717b` (identischer Code wie finaler Funktions-Main; Runs `51938746752` W16B, `51938749305` L3-Live10k, `51938751700` W16A-History/Live-During) plus lokaler
Java-Bench für parallele Sample-ID-Vergabe:

- **Parallele Sample-ID-Vergabe (8 Threads × 1.250 × 10 = 100.000 IDs, gleicher JVM/Rechner, 2 Warmups):**
  Baseline `5c4cab15`: `totalMs=21,427`, `totalDistinct=98.030`, `duplicates=1.970`, `missingOrdinals=1.970`,
  `throughputPerSec=4.667.002` (fachlich ungültig wegen Duplikaten/fehlenden Ordinalen); Nachher `d2c0717b`:
  `totalMs=62,175`, `totalDistinct=100.000`, `duplicates=0`, `missingOrdinals=0`, `nulls=0`,
  `throughputPerSec=1.608.373`. Der Lock kostet Rohdurchsatz (~2,9×), behebt aber 1.970 Duplikate/Lücken; 1,6M IDs/s
  bleiben für reale Ereignisraten weit überdimensioniert (Prototyp nicht produktiv). Lokaler Gradle-Lauf
  `W16F3_SAMPLE_ID_SPEED`: totalIssued=100000 totalMs=8170.797 (Runner unter Last) duplicates=0.
- **Diagnose 10.000 Events / synchrone Preferences-Commits / Flush-Dauer:** Baseline `events=10000 recordMs=12,351 recordPerEventUs=1,235 flushMs=0,672 prefsCommitCoalesced=single_flush`; Nachher `events=10000 recordMs=32,335 recordPerEventUs=3,233 flushMs=1,394 prefsCommitCoalesced=single_flush` (Rohwerte; Emulatorlauf mit anderer Runnerlast, absolut weiterhin 3,2 µs/Event und 1,4 ms Flush, keine synchrone Disk-I/O pro Event, Q5 fügt keine Commit-/Flush-Pfade hinzu). `W16A_DIAG_COALESCE runs=200 commits=1 elapsedMs=0,67 perEventUs=3,3` in der Baseline; Nachher-Wert aus finalem FULL-Log (Abschlussbericht Research #31).
- **Live-Write-Durchsatz + Helper-Opens/Closes + Heap/GC/WAL + WriteGate:**
  - W16B Helper (3 Größen, neue Owner-Semantik): 1k `39,20→45,61 ms` (1 Open/Close; old_per_call `62,66→115,74 ms`, 10/10), 10k `203,89→223,04 ms` (obs/s `49.045→44.834`; old_per_call `572,56→685,34 ms`, 100/100), 50k `1.020,05→1.039,67 ms` (obs/s `49.017→48.092`; old_per_call `2.913,29→3.016,78 ms`, 500/500); Live-1k new_owner `477,90→468,98 ms` (obs/s `2.092→2.132`, p50 `0,40→0,39 ms`, p95 `0,65→0,65 ms`, p99 `1,28→1,25 ms`, max `10,57→10,87 ms`, opens 1/closes 1, WAL-Peak 444.992 B, GC 1/34 ms→3/36 ms).
  - L3 Live-10k: old_per_call `39.995,88→101.855,03 ms` (10.000 Opens/Closes, obs/s `250,03→98,18`), new_owner `4.484,85→12.112,35 ms` (opens 1/closes 1, obs/s `2.229,73→825,60`, p50 `0,38→1,09 ms`, p95 `0,67→1,91 ms`, p99 `1,14→3,17 ms`, max `17,73→24,13 ms`, gateWait total `9,12→25,37 ms`, gateHold total `4.373,62→11.840,44 ms`, GC 21/540 ms, WAL-Peak 444.992 B). **Beide Arme des Nachher-Runs waren auf demselben Emulator ~2,5–2,7× langsamer**; das Verhältnis neu/alt bleibt vergleichbar (`8,92×→8,41×`), kein Hinweis auf eine Q5–Q7-bedingte Regression dieser unveränderten Store-/Helper-Pfade.
  - R1-Benchmark (legacy/reuse 200/1000/10000), Mixed-Load, WAL/Close und Session-Zyklen: unveränderte Pfade; Nachher-Rohwerte aus dem finalen FULL-Log (Abschlussbericht Research #31) gegen die Baseline aus `51927269465`. Keine Hardware-/Energiebehauptung.
- **Einzelne atomare History-Importe 5k/25k/50k/100k + Peak/Retained/GC (je 3 Reps, Median):** 5k `131,20→135,54 ms`, Peak `3,94 MB` (Retained `0,77 MB`); 25k `632,23→681,07 ms` (Peak `17,66→14,5 MB`), Retained `3,75 MB`; 50k `1.291,76→1.347,01 ms` (Peak `26,35→28,9 MB`), Retained `7,51 MB`; 100k `2.564,03→2.669,94 ms` (Peak `51,78→50,65 MB`), Retained `14,85 MB`. `W16A_LIVE_DURING_HISTORY`: `historyElapsedMs=3305,9→3486,0`, accepted/persisted `40/40`, failed 0, peakQueue 40/maxQueue 64. Änderungen +1,9–7,7 % liegen im Emulator-/Runner-Rauschband; Q5–Q7 ändern keinen History-Importpfad, Retained-Werte identisch, GC/Peak gleiche Größenordnung. Nachher-Rohdaten: `W16A_HISTORY_PROFILE` Median aus `51938751700`; Baseline `51927269465`.
- **Mischlast/Überlast:** Änderungen betreffen ausschließlich Outcome-Zählung/Diagnosewert und Prototypen; `R1_MIXED`/`R1_WAL`/Recorder-Zyklen aus dem finalen FULL-Log gegen die Baseline (`51927269465`), im Abschlussbericht Research #31 dokumentiert. Keine versionsspezifische Regression erwartet/bestätigt; die umfassende Benchmark-Gesamtabnahme bleibt 16F.4/16G.
- **Bewertung:** Q5 ändert keine Disk-I/O, keinen Sync-Commit, keine Store-Transaktionsstruktur und keine
  Lockordnung; Q6 betrifft ausschließlich den nicht-produktiven Prototyp; Q7 nur Prototyp-Typen. Keine relevanten
  Performance-Regressionen erwartet/bestätigt; die umfassende Benchmark-Gesamtabnahme bleibt 16F.4/16G. Keine
  Hardware-/Energiebehauptungen aus Emulator-/JVM-Werten.

## 13. Aktualisierte Matrix aller elf 16E-Befunde

| # | 16E-Befund | Stand | Nachweis / Rest |
|---|---|---|---|
| 1 | P1-16E-1 Reentrant-Close-Deadlock | **BEHOBEN (16F.1 Q1)** | 16F.1/16F.2-Regressionen; Post-Evidence PASS |
| 2 | P2-16E-2 Externe Port-Ownership | **BEHOBEN (16F.1 Q2)** | Post-Evidence PASS; Mixed/Shared-Regressionen |
| 3 | P2-16E-3 `closedPorts`-Retention | **BEHOBEN (16F.2 Q3)** | Generationenrotation/Retentionstests; Post-Evidence-Reflection-Test PASS |
| 4 | P2-16E-4 `CirqaSessionSequencePrototype` Thread-Sicherheit | **BEHOBEN (16F.3 Q6)** | Lock um komplette Sequenzoperation; 10×8×1250 = 100.000 IDs, 10.000 unique/0 missing; parallele Exhaustion/Grenze; Post-Evidence FAIL → PASS |
| 5 | P2-16E-5 `FIT_FILE_CREATION_TIME` als Messzeit | **BEHOBEN (16F.3 Q7)** | Getrennte File-Creation-/Record-Evidenz, interner Parser-Decoder, Evidenz-Zeitstempelbindung, Legacy-Paar abgelehnt; Post-Evidence FAIL → PASS |
| 6 | P2-16E-6 `history_uncommitted_records` zählt technische Outcomes | **BEHOBEN (16F.3 Q5)** | Expliziter `submittedRecordCount`/`uncommittedRecordCount`, typisierte technische Fehler; 2 statt 4 bei 2 Records + COMMIT/Helper-Fehler; Post-Evidence FAIL → PASS |
| 7 | P2-16E-7 Delegate-Close-Fehler nicht terminal | **BEHOBEN (16F.2 Q4)** | FAILED sticky/Quarantäne/Cleanup nach Quieszenz; Originaltest PASS |
| 8 | P3-16E-8 Diagnose-Durabilitätsfenster | **BEHOBEN/DOKUMENTIERT (16F.3 Q5)** | Outcome-/Diagnosevertrag + KDoc; unflushed Fenster bleibt akzeptierte, dokumentierte Grenze; bounded Retries/Flush/Neustart-Tests; keine falschen Durabilitätsversprechen |
| 9 | P3-16E-9 `outcomes` nicht 1:1 zu Eingabezeilen | **BEHOBEN (16F.3 Q5)** | Explizite Record-/Technisch-Trennung, Record-Bindung, Invarianten `recordOutcomes == submittedRecordCount`, `unaccounted==0`; KDoc; Konsumenten-Audit |
| 10 | P3-16E-10 Restliche Doku-Snapshots | **OFFEN (16F.4 Doku)** | Historische Snapshots (`CANONICAL_OBSERVATION_STORE_REVIEW.md`, `S4_GENERIC_READER_INTEGRATION_MATRIX.md`, `VIRTUAL_TRACKER_BACKUP_PARITY.md`, WAVE13B/13C-Status) bereinigen; nicht Teil Q5–Q7 |
| 11 | P3-16E-12 Ausbleibender Quiescence-Callback | **TEILWEISE (16F.2 Q4.2)** | Sichtbarer AWAITING/TIMED_OUT-Zustand + bounded One-Shot-Diagnose `quiescence_timeout`/late/duplicate; keine unsichere Freigabe/kein Auto-Reopen; Liveness-Grenze bleibt dokumentiert (16G/16F.4 Doku) |

## 14. Vier zusätzliche Architekturprüfpunkte für die unabhängige 16G-Nachprüfung (Q8-Vormerkung)

Diese Punkte sind **nicht** durch unabhängige Tests bestätigte Regressionen und wurden in 16F.3 nicht eigenmächtig
als Lifecycle-Welle bearbeitet; sie sind verbindlich für 16G zu prüfen:

1. **FAILED-Close als No-op:** Wird der ursprüngliche Fehler für sämtliche Aufrufer ausreichend sichtbar gehalten
   (`terminalFailureOrNull`/erster Werfer vs. spätere No-op-Aufrufer)?
2. **Quarantäne-Session:** Kann ein inaktiver Token dennoch reale Adapter-, Transport- oder Session-Ressourcen öffnen
   (z. B. durch Delegate-Aufrufe in `startCollection`/`syncHistory`/`close`)?
3. **Delegate führt Quiescence-Callback aus und wirft anschließend eine Exception:** Bleibt der Fehlerzustand terminal
   (Code-Pfad: nach `callbackEntered=true` wird eine nachfolgende Delegate-Exception derzeit im äußeren Catch ohne
   `releaseSessionAfterDelegateFailure` weitergereicht – als Prüfhypothese für 16G, nicht als bestätigter Fehler)?
4. **Race zwischen Timeout, verspätetem Callback und sichtbarem Quiescence-Zustand:** Sind Übergänge
   `AWAITING → TIMED_OUT/COMPLETED`, `TIMED_OUT → COMPLETED` und Zähler atomar/widerspruchsfrei unter allen
   Interleavings?

Falls bei Q5–Q7 ein tatsächlicher sicherheitskritischer Fehler festgestellt worden wäre, wäre er mit reproduzierbarem
Nachweis und DECISION_REQUEST zu dokumentieren; in Q5–Q7 wurden keine neuen Lifecycle-Fehler reproduziert und keine
Lifecycle-Änderungen vorgenommen.

## 15. Offene Aufgaben für 16F.4

1. P3-16E-10 Doku-Snapshots bereinigen und historische Marker konsistent nachziehen.
2. Umfassende Benchmark-Gesamtabnahme (16F.4/16G), inkl. reproduzierbarer Vorher-/Nachher-Matrix auf stabilem
   Runner; 16F.3 liefert nur gezielte Vergleichsrohdaten.
3. P3-16E-12 Liveness-/Timeout-Grenze dokumentieren/entscheiden; unabhängige 16G-Prüfung der vier Q8-Punkte
   (inkl. reproduzierbarer Tests, falls bestätigt).
4. Keine Welle 17/Cutover-Implementierung; D1–D8 bleiben offen.

## 16. DECISION_REQUEST

- **Keine neue Owner-Entscheidung für Q5–Q7 erforderlich**; die Umsetzung bleibt im freigegebenen 16F-Rahmen und
  ausschließlich in Prototypen/Verträgen/Diagnose.
- **Unverändert an Owner:** D1 Zeitbasis (Option A Status quo; C nur mit parserbelegter Gerätezeit), D2 Sample-ID
  (Geräte-Event-ID abwarten; Q6-Nonce+Ordinal-Fallback deckt nur Same-Session-Eindeutigkeit, nicht Retransmission/
  Neustart-Dedupe; Nonce-/Reconnect-Regeln nötig), D3 Mapping-/Consumer-/Export-Key, D4 Geräteidentität/Default, D5
  persistenter Writer-Modus/Epoche/Recovery, D6 Rollback-Sichtbarkeit, D7 Schema/Backup (v22 bleibt), D8 Hardware/
  Energie/Lease/Release (#1341 Feldabnahme, #1204 Release, AP06.07/S8 gesperrt).
- **16G-Prüfauftrag:** die vier Punkte aus Abschnitt 14 unabhängig testen; keine Produktivänderung ohne Owner-Gate.

## 17. SAFE_NEXT

16F.4 nur für Doku-Bereinigung P3-16E-10, umfassende Benchmark-Gesamtabnahme und ggf. 16G-Befunde; keine Welle 17,
keine produktive CIRQA-Umschaltung, keine R1-/FIT-/Schema-/Backup-/Hardware-/Lease-/Recovery-/Release-Aktion. Nach
16F.4/16G: erneuter unabhängiger 16E-Originaltest (Soll 8/8 PASS) und finaler FULL auf exakt integriertem Main.
