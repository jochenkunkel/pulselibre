# Welle 16F.4 Q8.4 – Prüfvormerkungen für die unabhängige Welle 16G

**Status:** Prüfauftrag/Notiz für 16G; **keine bestätigten neuen sicherheitskritischen Fehler**, **keine
eigenmächtige Lifecycle-/Architekturänderung** und **keine Produktivaktivierung**. Die acht Punkte sind für die
unabhängige 16G-Nachprüfung zu testen/entscheiden. Wo Codeanalyse einen konkreten Pfad zeigt, ist das als
Prüfbefund mit Datei/Zeile und Testlücke dokumentiert – nicht als bereits abgenommene Änderung. Unveränderte Grenzen:
keine produktive CIRQA-Umschaltung, keine R1-/FIT-/Recorder-Batch-/Schema-/Backup-v22-/Hardware-/Lease-/Recovery-/
Release-Änderung; #496/#1199/#1200 offen; #1341 Release-Blocker; #1204/AP06.07/S8 gesperrt; D1–D8 (außer der
D6-Sichtbarkeitsanforderung) offen. Architekturstufen A–C erreicht, D–E für reale CIRQA-Messwerte nicht erreicht.

Die vier Punkte V1–V4 stammen aus dem 16F.3-Handoff (`WAVE16F3_HANDOFF.md` §14), die vier Punkte A–D aus der
übergeordneten Patch-Prüfung zu #1400/#1402/#1403. Keine dieser Änderungen wurde in 16F.4 eigenmächtig umgesetzt.

## V1 – FAILED-Close als No-op: Fehlersichtbarkeit für spätere Aufrufer

- **Code:** `WearableCanonicalRecorder.close()` behandelt `RecorderState.FAILED` als idempotenten No-op
  (`return`), ebenso ein zweiter Close nach `CLOSED`; `releaseSessionAfterDelegateFailure` hält den primären Fehler
  und `technicalDiagnostics()`/`terminalFailureOrNull()` machen Zustand/Typ sichtbar.
- **Prüffrage 16G:** Erhalten **alle** Aufrufer, die nach dem ersten Fehler schließen/öffnen, den ursprünglichen
  Fehler ausreichend sichtbar (erster Werfer vs. spätere No-op-Closer vs. `openSession`-Quarantäne)? Reicht die
  interne Diagnose oder braucht ein späterer API-Aufrufer eine typisierte Fehlerantwort? Keine Änderung in 16G ohne
  reproduzierbaren Test und Owner-Gate.
- **Vorhandene Tests:** `Wave16f2TerminalQuiescenceInstrumentedTest` (terminaler Zustand/No-op/Exception-Erhalt).

## V2 – Quarantäne-Session: können inaktive Tokens reale Adapter-/Transport-/Session-Ressourcen öffnen?

- **Code:** Im Zustand `FAILED` liefert `acquireSession()` einen inaktiven/released `CanonicalSessionToken`, der
  nicht in `activeSessions` zählt und keine Writes/History-Admission/Quiescence-Timer annimmt. **`openSession()` ruft
  jedoch vor `acquireSession()` `registry.adapterFor`/`adapter.openSession(identity)` auf**; der zurückgegebene
  `CanonicalWearableSession`-Wrapper reicht `bindTransportReservation`, `startCollection`, `syncHistory`,
  `refreshMetadata`, `requestEndActivity` und `close` an den Delegate weiter. Der Live-/History-Listener blockiert
  zwar Daten über Token/Recorder-Port (`liveListener`/`beginHistoryCommit`), aber ein Delegate-Aufruf kann beim
  Adapter dennoch eine Session/Transport-/Collection-Ressource öffnen, bevor der Wrapper sie schließt.
- **Prüffrage 16G:** Ist das Öffnen/Starten von Delegate-/Adapter-Ressourcen auf einem inaktiven Quarantäne-Token
  zulässig oder ein Fehler? Ein reproduzierbarer Test mit zählendem Fake-Adapter (`openSessionCount`,
  `startCollectionCount`, `syncHistoryCount`) ist zu ergänzen; die vorhandene Suite prüft nur `activeSessions`/
  Write-Ablehnung, nicht die Ressourcenöffnung. Keine eigenmächtige Änderung in 16F.4.
- **Vorhandene Tests:** `Wave16f2TerminalQuiescenceInstrumentedTest` (Quarantäne zählt nicht als aktive Session,
  keine Writes; Ressourcenzählung fehlt).

## V3 – Delegate führt Quiescence-Callback aus und wirft anschließend eine Exception

- **Code:** In `CanonicalWearableSession.closeWhenQuiescent()` setzt der Callback `callbackEntered=true`, schließt
  Quiescence ab und ruft `recorder.releaseSession(token)`/`onQuiescent()` auf. Wirft der Delegate **danach** noch
  eine Exception, fängt der äußere `catch` sie ab und wirft sie weiter, ohne
  `releaseSessionAfterDelegateFailure`/FAILED-Übergang (nur der `!callbackEntered`-Pfad setzt FAILED). Der Recorder
  kann dadurch nach einem Close-Fehler nicht terminal FAILED sein, obwohl die Exception den Aufrufer erreicht.
- **Prüffrage 16G:** Ist der Fehlerzustand nach „Callback erfolgreich + nachfolgende Delegate-Exception“ terminal
  FAILED, oder darf der Recorder wiederbenutzbar bleiben? Reproduzierbarer Test mit Delegate, das im
  `closeWhenQuiescent` erst den Callback ausführt und dann wirft, fehlt bisher; 16G muss ihn schreiben und die
  gewünschte Terminalität/Owner-Regel festlegen. Keine Änderung in 16F.4.
- **Vorhandene Tests:** `Wave16f2TerminalQuiescenceInstrumentedTest` (synchroner Delegate-Fehler vor Callback,
  Callback-Fenster, Timeouts); der kombinierte „Callback dann Exception“-Fall ist offen.

## V4 – Race zwischen Timeout, verspätetem Callback und sichtbarem Quiescence-Zustand

- **Code:** Timeout-Task, Callback, `completeQuiescenceWait`/`failQuiescenceWait` und
  `quiescenceState` (`NONE`, `AWAITING_QUIESCENCE`, `TIMED_OUT`, `COMPLETED`, `FAILED`) sind teils unter
  `Recorder.lock`, teils über das Session-Ticket/äußere `quiescenceState`-Feld koordiniert. Callback nach Timeout
  setzt `COMPLETED` + late-Callback; doppelter Callback wird ignoriert; synchroner Delegate-Fehler setzt FAILED.
- **Prüffrage 16G:** Sind alle Interleavings zwischen Timeout-Task, verspätetem/doppeltem Callback und dem
  sichtbaren `quiescenceState`/Zählern (`quiescence_timeout`, `quiescence_late_callback`,
  `quiescence_duplicate_callback`) atomar und widerspruchsfrei (kein `COMPLETED` vor echter Freigabe, kein
  `TIMED_OUT` nach bestätigtem Callback, keine doppelte Freigabe/Notify)? Deterministische Race-/Barrier-Tests unter
  kontrolliertem Scheduler sind zu ergänzen; 16F.4 ändert keine Lifecycle-/Quieszenzlogik.
- **Vorhandene Tests:** `Wave16f2TerminalQuiescenceInstrumentedTest` (Timeout/late/duplicate/synchroner Fehler);
  vollständige Interleaving-Abdeckung bleibt 16G-Prüfauftrag.

## A – Outcome-Partition: `unaccountedRecordCount` berechnet, nicht als Invariante erzwungen

- **Codeanalyse 16F.4:** `CanonicalObservationWriteReport` (wearable-core) berechnet
  `accountedOutcomeRecordCount = inserted + identicalDuplicate + conflict + invalid + rolledBack +
  recordStorageFailure + persistenceUncertain` und `unaccountedRecordCount = submittedRecordCount -
  accountedOutcomeRecordCount`. Der `init`-Block erzwingt nur `submittedRecordCount >= 0`; weder
  `unaccounted == 0` noch eine Konsistenz von `submittedRecordCount` zu den Outcomes wird im Konstruktor/`copy()`
  geprüft. `unaccounted` kann daher durch direkte Konstruktion/`copy()` oder künftige Produzenten negativ/positiv
  werden; interne Vertragsproduzenten (`classify`, `rolledBackReport`, `uncertainReport`, `withHelperFailure`,
  `rejectFitProvenanceOverlap`) erhalten die Partition derzeit vollständig (0) ein.
- **Produktionskonsumenten-Audit:** nur `DatabaseCanonicalObservationStore` erzeugt Reports im Produktivpfad
  (`classify`/`rolledBackReport`/`uncertainReport`, `withHelperFailure`-Ergänzung technischer Fehler,
  `rejectFitProvenanceOverlap`-`copy`); `WearableCanonicalDiagnostics.recordHistoryReport` nutzt
  `report.uncommittedRecordCount`/`persistenceUncertainCount`/`conflictCount`/`invalidCount`/`storageFailureCount`/
  `rolledBackCount`/`persistedCount`/`identicalDuplicateCount`; `WearableCanonicalIntegration` prüft Report-Flags
  und Counts für Forward/Diagnose (`committed`, `persistenceUncertainCount`, `storageFailureCount`, `conflictCount`,
  `invalidCount`, `cancelled`, `persistedCount`). Kein Produktionskonsument nutzt derzeit `unaccountedRecordCount`
  als Gate.
- **Prüfbefund/Test:** neuer `Wave16f4OutcomeReviewTest.unaccountedRecordCountIsComputedButNotEnforcedByReportConstructor`
  belegt, dass eine direkt konstruierte Report mit fehlendem Record-Outcome `unaccounted=1` bzw. bei Überzählung
  `-1` zulässt; `contractProducersKeepPartitionCompleteForClassifyRolledBackAndUncertain` belegt 0 für die
  Vertragsproduzenten. **Keine Produktivänderung**; 16G muss entscheiden, ob die Invariante im Konstruktor
  erzwungen/`require`-fähig werden soll (und wie Fehlerreports/`helper_close_failure` dann konstruiert werden) oder
  ob `unaccounted` ein rein diagnostisches Feld bleibt.
- **Status:** Prüfpunkt/Codebefund, keine bestätigte Sicherheits-/Datenverlustlücke (alle aktuellen Produktions-
  produzenten halten die Partition). Keine Änderung in 16F.4.

## B – `PersistenceUncertain` bei gleichzeitigem indiziertem `StorageFailure` und ungewissem Rollback

- **Codeanalyse 16F.4:** `CanonicalObservationWriteContract.uncertainReport(plan, reason, failedIndex, failedOperation)`
  wandelt ein `Inserted` genau dann in `StorageFailure(index, operation, record, category=RECORD_OPERATION)`, wenn
  `failedIndex == index && failedOperation != null`; alle anderen geplanten Inserts werden
  `PersistenceUncertain`. Der Store ruft bei `rollbackFailure` genau diesen Pfad mit dem `failedIndex` der
  laufenden Body-Operation auf. Damit wird der indizierte Datensatz als **`recordStorageFailureCount`/
  `confirmedNotPersistedCount`** (bestätigt nicht persistiert) klassifiziert, obwohl der Rollback selbst
  fehlgeschlagen und der Transaktionszustand ungewiss ist; nur die übrigen Zeilen sind `PersistenceUncertain`.
  `uncommittedRecordCount` zählt beide (2), aber `confirmedNotPersistedCount`/`recordStorageFailureCount` behaupten
  für die indizierte Zeile eine bestätigte Nicht-Persistenz, die bei ungewissem Rollback nicht belegt ist.
- **Prüfbefund/Test:** neuer
  `Wave16f4OutcomeReviewTest.uncertainRollbackWithIndexedFailureClassifiesOnlyThatRowAsConfirmedNotPersistedStorageFailure`
  pinnt das aktuelle Verhalten (Index 1 -> `StorageFailure(RECORD_OPERATION)`, Index 0 -> `PersistenceUncertain`,
  `recordStorageFailureCount=1`, `confirmedNotPersistedCount=1`, `persistenceUncertainCount=1`,
  `uncommittedRecordCount=2`, `unaccounted=0`). Bei `failedIndex=null` (z. B. COMMIT-Fehler) werden alle Inserts
  `PersistenceUncertain`. **Keine Produktivänderung**; 16G/Owner muss entscheiden, ob bei ungewissem Rollback der
  indizierte Datensatz ebenfalls `PersistenceUncertain` sein muss (und welche Diagnose-/Outcome-Zählung dann gilt).
- **Einordnung:** Konkreter Vertragsklassifikations-Befund, keine behauptete Datenlöschung/Persistenzbehauptung;
  `history_uncommitted_records` bleibt für beide Zeilen gleich (2), aber die Trennung „bestätigt verloren“ vs.
  „ungewiss“ ist für die indizierte Zeile zu prüfen. Kein Merge-Stopp für Q8/Q9; DECISION_REQUEST/Owner-Entscheid
  für eine spätere Änderung bleibt 16G.

## C – Sample-ID-Kommentar und tatsächliche Linearization-Semantik

- **Codeanalyse 16F.4:** `CirqaSessionSequencePrototype.issueSampleId()` hält den Lock über
  Grenzprüfung + `current = nextOrdinal` + Fortschreibung inkl. Sentinel (`Long.MAX_VALUE`, kein Overflow); der
  **Linearisierungspunkt ist die Ordinalreservierung/Fortschreibung unter dem Lock**. Die reine
  String-Erzeugung `sessionSequence(deviceId, sessionNonce, current)` läuft **außerhalb** des Locks mit dem lokal
  reservierten, unveränderlichen Ordinal; sie greift auf keinen gemeinsamen Sequenzzustand zu. Die Reihenfolge der
  zurückgegebenen Strings zwischen Threads ist nicht garantiert, Eindeutigkeit/Einmalvergabe jedes Ordinals innerhalb
  `(deviceId, sessionNonce)` schon. Der frühere KDoc-/Doku-Satz „vollständige Sequenzoperation inklusive
  ID-Erzeugung unter einem Lock“ war ungenau.
- **Korrektur (nur Dokumentation/Kommentar, keine Semantikänderung):** KDoc in
  `CirqaTimeAndSampleIdentity.kt` und `WAVE16F3_SAMPLE_IDENTITY.md` wurden in 16F.4 auf diese tatsächliche
  Linearisierung präzisiert; Verhalten/Tests unverändert.
- **Prüffrage 16G:** Bestätigen, dass die außerhalb des Locks erzeugte ID aus dem reservierten Ordinal keine
  Race-/Eindeutigkeitslücke erzeugen kann und dass die Doku/der Test (100.000 parallele IDs, Exhaustion,
  Sample-ID-Namen) die Linearisierung korrekt beschreibt. Keine Produktivaktivierung.

## D – Zeit-Evidenz: Prototyp-Decoder, keine reale FIT-Parser-Herkunft, interne Konstruierbarkeit

- **Codeanalyse 16F.4:** `CirqaDeviceClockTimeDecoder` ist ein isolierter Prototyp (`internal`, Android-frei),
  **kein tatsächlicher FIT-Parser**. `parseMeasurementTimestamp(FIT_DEVICE_TIME, FIT_RECORD_TIMESTAMP, timestamp)`
  akzeptiert jeden nicht-negativen `timestampEpochMillis` und erzeugt daraus Evidenz; es gibt keine Datei-/
  Protokoll-/Feld-/Parser-Validierung außer Enum-Kombination und Nicht-Negativität. Innerhalb des Moduls (und in
  `wearable-cirqa`-Tests) sind `CirqaParsedTimestampOrigin`/`CirqaParsedMeasurementTimeEvidence` (interne
  Konstruktoren/`data class`) direkt konstruierbar, ohne den Decoder zu verwenden; die Bindung prüft nur interne
  Konsistenz (Protocol/Field/Zeitstempel-Gleichheit mit `deviceMeasuredEpochMillis`), nicht Herkunft von einem
  realen Gerät/Parser. Dateierstellungszeit bleibt korrekt getrennt und bestätigt nie Messzeit.
- **Prüfbefund/Test:** neuer `Wave16f4EvidenceReviewTest` belegt (a) beliebiger nicht-negativer Zeitstempel wird
  bestätigt, (b) modulinterne freie Konstruktion von Origin/Evidenz wird als `DEVICE_CLOCK_CONFIRMED` akzeptiert
  (Mismatch-Zeitstempel bleibt abgelehnt), (c) frei konstruierte Dateierstellungs-Evidenz bleibt
  `RECEPTION_CLOCK_ONLY`/nie Messzeit. **Keine Produktivaktivierung**; 16G darf kontrollierte Konstruktion nicht als
  Nachweis realer Gerätezeit-Herkunft werten; D1/D2/D4 bleiben offen. Keine Änderung am FIT-Pfad.

## Abgrenzung / Empfehlung für 16G

- Alle acht Punkte sind **Prüfauftrag**, keine eigenmächtige 16F.4-Änderung; die einzigen 16F.4-Anpassungen sind
  Dokumentationspräzisierung (C) und isolierte Review-Tests (`Wave16f4OutcomeReviewTest`,
  `Wave16f4EvidenceReviewTest`), keine Produktionssemantik.
- 16G sollte für V1–V4 reproduzierbare Tests mit zählenden Fakes/Barrieren bzw. Fehlerinjektion schreiben und die
  gewünschte Terminal-/Ressourcen-/Race-Semantik mit dem Owner entscheiden; für A/B die Invarianten-/Klassifikations-
  entscheidung treffen; für C/D die Doku-/Testgrenzen bestätigen.
- Ein tatsächlich reproduzierter sicherheitskritischer Fehler wäre mit Test, betroffenem Merge und DECISION_REQUEST
  zu dokumentieren; bis dahin keine Produktiv-/Lifecycle-/Architekturänderung, keine Welle 17.
