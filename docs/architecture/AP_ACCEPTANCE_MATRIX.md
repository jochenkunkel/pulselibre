# AP-Abnahmematrix (fortgeschrieben bis Welle 16F.4, 26.12.2026; Basis Welle 13C)

> **Dokumenttyp: Aktuelle fortgeschriebene AP-Abnahmematrix (Software-/Emulator-Nachweise) mit historischen
> Abschnitten.** Die Abschnitte zu Welle 12/13B/13C/15A/15B/15B.1/16A/16B/16D bleiben historische Zwischenstände und
> werden nicht umgeschrieben; der aktuelle Stand steht in der Welle-16F.4-Ergänzung unten und im
> `WAVE16F_HANDOFF_16G.md`.
>
> **Statusbegriffe:** *Implementiert* = Code/Vertrag vorhanden; *produktiv verwendet* = von einem produktiven
> Einstiegspfad tatsächlich erreicht (inkl. dokumentierter Einschränkungen); *isoliert getestet* = nur
> synthetische/Test-/Virtuelladapter oder Emulator, keine Produktionsdaten/Hardware; *nur spezifiziert* =
> Plan/Vertrag/Modelltest ohne Implementierung; *nicht freigegeben* = Owner-/Hardware-/Release-Gate sperrt Aktivierung.
>
> **Architekturstufen (Stand 16F.4):** **A–C erreicht** (A herstellerneutrale Verträge, B produktive Einstiegspunkte,
> C virtuelle Adapter ausschließlich als Test-Fixtures). **D–E für reale CIRQA-Messwerte nicht erreicht**: D reale
> CIRQA-Messwerte kanonisch erzeugt = nein; E reale kanonische Persistenz realer CIRQA-Messwerte = nein/0 Zeilen.
> Produktive Persistenz bleibt unverändert R1-`events`/FIT; #496/#1199/#1200 bleiben offen, #1204/AP06.07/S8 und
> Release bleiben gesperrt, #1341 bleibt fachlicher Release-Blocker.

## Welle-16F.4-Ergänzung (Q8–Q9, 26.12.2026)

**Integrationsstand:** 16F.3-Main `a0b5ba788e71e748034b315f40cf30fca4e583b2`; 16F.4 ergänzt ausschließlich
Dokumentations-, Spezifikations- und Testarbeiten (Doku-Bereinigung P3-16E-10, Reader-Vertragsmatrix, Rollback-Vertrag,
16G-Prüfvormerkungen, Regressionen/Benchmarks/Handoff) – **keine produktive Semantikänderung**. Der finale Main-SHA,
FULL-Lauf, Dependency-Submission und XML-Rohdaten stehen im Abschlussbericht Research #31 und im Handoff.

| Bereich | Status (16F.4) | Nachweis / Grenze |
|---|---|---|
| R1-`events`-/FIT-/Recorder-/Recovery-Pfad | **produktiv verwendet (unverändert)** | keine Produktivänderung in 16F.3/16F.4; #1341 bleibt fachlicher Release-Blocker |
| Kanonischer Store/Pfad (`DatabaseCanonicalObservationStore`, `WearableCanonicalSession`) | **implementiert + produktiv erreichbar**, aber für reale CIRQA-Messwerte **nicht wirksam** (0 kanonische Zeilen) | Welle 15B-Verdrahtung; Q5-Outcome-/Diagnosevertrag (16F.3) implementiert/isoliert+produktiv im Pfad getestet; **D/E nein**; kanonische Zeilen nur mit virtuellen/Testadaptern |
| Q5 Outcome-/Diagnosevertrag (P2-16E-6, P3-16E-8/9) | **implementiert, lokal/produktiv im Pfad verwendet, isoliert API-35 getestet** | Explizite Record-Partition/`uncommittedRecordCount`, typisierte technische Fehler, Diagnosezählung; 16F.3 Post-Evidence 8/8; Durabilitätsfenster bleibt dokumentierte Grenze |
| Q6 Sample-ID-Prototyp (`CirqaSessionSequencePrototype`) | **implementiert, nur spezifiziert/isoliert getestet; nicht freigegeben** | Keine produktive Aktivierung; D2/D4 offen; 100k-Parallel-/Exhaustion-Test |
| Q7 Messzeit-Evidenz-Prototyp (`CirqaDeviceClockTimeDecoder`) | **implementiert als isolierter Prototyp, nur spezifiziert/isoliert getestet; nicht freigegeben** | Kein FIT-Parser, keine reale Gerätezeit-Herkunft; D1 offen |
| Generische Geräteauswahl-/IMPORT-UI | **implementiert + produktiv verwendet (Software/Emulator)** | S4/S5/S6/S7 laut Historie; reale CIRQA-konische Zeilen 0 (Q6-Audit) |
| P3-16E-10 Doku-Bereinigung (Q8.1) | **implementiert/spezifiziert** | historische Snapshots markiert und auf Nachfolgestand verwiesen; historische Ergebnisse unverändert; keine Produktivänderung |
| Q8.2 Reader-Vertrags-/Parititätsmatrix | **spezifiziert + isoliert getestet, keine Semantikänderung; offene D1–D8** | `WAVE16F_READER_CONTRACT_MATRIX.md` + isolierte Produktionsreader-Tests |
| Q8.3 Rollback-Vertrag (D6-Sichtbarkeit) | **nur spezifiziert + Modelltest; nicht implementiert/nicht freigegeben** | `WAVE16F_ROLLBACK_EPOCH_CONTRACT.md`; `CanonicalEpochReadView` verpflichtender Bestandteil des späteren Cutover-Abnahmevertrags; keine Produktivimplementierung |
| Q8.4/16G-Prüfvormerkungen | **nur Prüfauftrag/Vormerkung** | acht Punkte (4 aus 16F.3 + 4 aus 16F.4) im `WAVE16F_HANDOFF_16G.md`/`WAVE16F_16G_REVIEW_NOTES.md`; keine eigenmächtige Lifecycle-/Architekturänderung |

**Unveränderte Sicherheitsgrenzen:** keine produktive CIRQA-Umschaltung, keine R1-/FIT-/Recorder-Batch-/Teiltrans-
aktions-Änderung, keine Schema-/Backup-v22-Änderung, keine Produktionsdatenbank, keine Hardware, keine Lease-/Recovery-
Änderung, keine produktive Reader-Semantikänderung, kein Release, keine Welle 17; #496/#1199/#1200 offen,
#1341 Release-Blocker, #1204/AP06.07/S8 gesperrt.

Keine geschätzten Prozentsätze. Jedes Unterkriterium hat **genau einen** Abschlussstatus:
`erfüllt` · `noch konkret zu implementieren` · `Owner-Entscheidung erforderlich` · `Hardwarevalidierung erforderlich` ·
`bewusst nicht Bestandteil der ursprünglichen Anforderung`.
Quellen: Welle-12-Main `f1c9aa519e28579bf1ca9f44d7615b5b000d1d95` (FULL 540/0/0/6), Welle-15B.1 auf `5e986cb3` (Q1–Q7; Altbuild-Fixtures `79045c88`/`2d197cd1`), Welle-13B-PRs #1330
(S5 TrendCache Option B), #1331 (Q1 Messwertqualität + S4 produktive UI-Integration), #1332 (S6 FitHistory-Paging),
Welle-13C-PRs #1335 (Statuskorrektur), #1336 (S1 C+B), #1337 (S7 B), #1338 (Review-Verhärtung), #1339 (S2 B),
Abschluss-PR (AP-Matrix/Welle-13C-Status), integrierte Tests und Research #31. Aktueller Stand:
`WAVE13C_ACCEPTANCE_STATUS.md`. Hinweis: Für Welle 13A lagen in Git/GitHub/Research #31 keine Commits oder
Abschlussberichte vor; Basis war Live-Main `f1c9aa51` (Welle 12). **Owner-Freigaben für S1 (C+B), S2 (B) und S7 (B)
wurden am 23.12.2026 ausdrücklich erteilt und in Welle 13C umgesetzt; der frühere „Owner-Entscheidung erforderlich“-Status
war fehlerhaft und ist korrigiert.**
Offene Tickets bleiben offen, solange ein Unterkriterium nicht `erfüllt` ist.

**Abgrenzung AP07.01/AP11.5 (Welle 16D):** Die beiden AP07.01-Zeilen „Produktiver Komponentenpfad/Verträge" und
„Tatsächliche kanonische Persistenz realer CIRQA-Ereignisse" sind getrennte Unterkriterien. „Pfad/Verträge erfüllt"
behauptet ausdrücklich **keine** reale CIRQA-konische Persistenz (Stufe D/E: nein/0 Zeilen).

## Welle-15A-Korrektur (L3-Gesamtabnahme `8027819033`; historischer Zwischenstand)
Die Matrix wurde nach der unabhängigen L3-Abnahme korrigiert: **#1200 (AP07) und #496 (AP11) sind nicht bestanden**
(offen: P1-2 fehlender produktiver kanonischer Store-Aufrufpfad, P1-3 fehlende produktive Geräteauswahl-UI, P2-2
Schlaf-UI-Herkunftsetikett). Welle 15A behebt P1-1/P1-4/P2-1/P2-3/P3-5/P3-11/P2-4 (PRs #1343–#1346) und korrigiert
die Doku; **nicht** in 15A umgesetzt sind Produktivverdrahtung, Geräteauswahl-UI und Schlaf-UI (Welle 15B bzw.
Owner-DECISION_REQUEST). #1199 (AP06) bleibt eine Abnahme mit dokumentierter Einschränkung (AP06.07 Hardware offen).
Keine Produktiv-/Hardware-/Release-Behauptung; offene Tickets bleiben offen.

## Welle-15B-Ergänzung (Produktivverdrahtung, Geräteauswahl, Schlaf-Herkunft, Kompatibilitätsgrenze; historischer Zwischenstand vor 15B.1)
Umgesetzt/belegt in Welle 15B (PRs #1349 Q0, #1350 Q3/Q4, #1348 Q2, #1351 Q6, #1352 Q5-E2E, Q7-Doku-PR; finaler
Main-SHA und Testlauf-IDs im Abschlussbericht):
- **AP07.01/AP11.5 produktiver kanonischer Schreibpfad:** `WearableAdapters.openCanonicalSession` ist der produktive
  Einstieg für `CirqaContinuousRecordingService` (Live-Einzel-`appendOne`) und `MainActivity` (History-Sync,
  atomarer `appendAtomic` nur bei Adapter-Completion); `CanonicalWearableSession` prüft Capabilities, verwirft
  Pending-Batches bei Cancel/Fehler/SessionEnde, reicht typisierte Outcomes inkl. `PersistenceUncertain` durch und
  überspringt CIRQA-`cirqa.service.*`-Marker explizit. R1-Event-/FIT-/Golden-Pfad bleiben unverändert.
  Tests: `WearableCanonicalIntegrationInstrumentedTest` (Targeted API35 `51649372091`: 4/0), Q5-E2E
  (`WearableProductiveEndToEndInstrumentedTest` Targeted `51655277887`: 2/0).
- **AP07.06/AP11.7/S4 produktive Geräteauswahl-UI:** `PersonalSettings` bindet `MeasurementDeviceDirectory`/
  `MeasurementDeviceSelectionStore.select/clear` produktiv an (CIRQA-Standard, gespeicherte/discovered Geräte,
  Capabilities/Verfügbarkeit, Persistenz, gezielte Cache-Invalidierung, sofortiger Refresh). Echte UI-Interaktion:
  `PersonalSettingsDialogTest` (`51646088979`), `DashboardOverviewViewTest` (`51647375509`).
- **Schlaf-Herkunft/Qualität (P2-2):** `ProjectionPoint`/`SleepStages.Event` tragen optionale Herkunft/Qualität;
  `DatabaseSleepStageReadPort` erhält FIT-/Generic-/unattributierte Herkunft und gespeicherte Qualität;
  `DashboardOverviewView` nutzt Band-Titel/Scores nur für FIT-Daten, zeigt Herkunft/Qualität/Unbekannt sowie
  fehlende Schlafdaten transparent; 4 Sprachressourcen; CIRQA-Golden unverändert. Tests
  `DatabaseSleepStageReadPortTest` (`51647817275`), `DashboardOverviewViewTest` (`51647375509`).
- **Q0-Kompatibilitätsgrenze:** Welle-13C-Tabellen (`protocol NOT NULL`, alte CHECKs) werden weiter fail-closed
  abgelehnt; Regressionstests nutzen die aus dem echten Welle-13C-APK extrahierte DDL (leer/befüllt,
  Recorder-/Dashboard-/Repository-/Backup-/Restore-Pfade, paralleles Helper-Open unter WriteGate,
  v21-`protocol=null`-Literal-`"null"`-Koerzion des alten Parsers). **Historischer Welle-15B-Zwischenstand:**
  damals Entwurf in `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md`; Migration/v22 in Welle 15B.1 umgesetzt (siehe oben),
  Targeted `51647355950`.
- **Q5/Q6:** Alpha/Beta laufen über dieselbe produktive Kompositionsschicht (Live/History/Duplikate/Konflikt/
  `PersistenceUncertain`/UI-Auswahl/Read-Pfade/Backup-Restore/Parität); WriteGate- und Recovery-Gate-
  Wechselwirkungen produktiver Writes sind getestet; realistische Lastprofilkennzahlen werden berichtet
  (`WriteGateMixedLoadInstrumentedTest` Targeted `51652802171`: 4/0; 10k-Überlast unverändert 9107 accepted/persisted,
  893 explizit abgewiesen; neues realistisches Profil 40/40 accepted/persisted, 0 rejected/failed).
  Keine Hardware-/Produktiv-DB-/Release-Behauptung; #1199/#1200/#496 bleiben offen; #1341 formal CLOSED bleibt
  fachlicher Release-Blocker; AP06.07/S8 Hardware/Lease bleibt gesperrt.

## Welle-15B.1-Ergänzung (Q1–Q7 auf Basis `5e986cb3`; Owner-Freigaben A2, Backup v22, Diagnose)
Die Welle-15B-Owner-Freigaben (A2-Normalisierung leerer/Whitespace-only-Provenienztexte, Backup-Format v22,
Diagnose ohne Altprovenienz-Export) sind umgesetzt und mit isolierten API-35-Läufen belegt:
- **Q1/A2-Migration:** Nur der exakte Welle-13C-Fingerprint aus dem echten Build `79045c88` (Tabellen-DDL + Index)
  wird akzeptiert; jede andere DDL bleibt fail-closed. Migration läuft unter fairem `CirqaSqliteWriteGate` mit
  Read-only-Recheck in einer SQLite-Transaktion: neue DDL/Index, zeilenweise Übernahme aller Werte mit
  Unicode-`isBlank`-Normalisierung nur für `vendor`/`protocol`/`decoder_version`/`quality_code`/`time_basis`,
  vollständige Wert-/Zeilenparität, `PRAGMA foreign_key_check`, Schema-Recheck, Drop der alten Tabelle, Commit.
  Jeder Fehler rollt zurück und erhält Originaltabelle/-zeilen; Diagnose speichert nur Status, Zeilenzahl,
  Feldzähler und Fehlerstufe/-typ (Store `generic_provenance_migration_diagnostics`, non-portable). Wiederholtes
  Öffnen führt keine DDL aus; Recorder/Dashboard/History/Retention/Backup/Restore nach Migration sind getestet.
  Debug-only SIGKILL-Test bricht nach Copy vor Commit ab und belegt Originalerhalt plus erfolgreiche Wiederholung.
- **Q2/Backup v22:** Manifestversion 22 (gleiche Einträge wie v21); v20→UNATTRIBUTED, v21 und v22 werden gelesen,
  validiert und in frische Instanzen restauriert. JSON-`null` vs Literalstring `"null"` bleiben unterscheidbar und
  werden nicht umgeschrieben. Echte Altarchive aus den alten Builds `79045c88` (v21, inkl. portablem Profil und
  gelerntem Modell) und `2d197cd1` (v20) sind als Testassets eingebunden; der alte Build lehnt ein v22-Archiv vor
  jeder Datenmutation mit „Backup-Version wird nicht unterstützt“ ab. Die Geräteauswahl bleibt non-portable.
- **Q3/Q4:** Live-Outcomes/Exceptions werden ohne optionalen Observer über den counters-only Diagnosepfad
  (`wearable_canonical_diagnostics`, im bestehenden `DiagnosticsCollector`/`DiagnosticsFormat` sichtbar) erfasst;
  `StorageFailure`/`PersistenceUncertain`/`IdentityConflict`/`Invalid` bleiben typisiert, keine Auto-Retries, keine
  falschen Bestätigungen, `cirqa.service.*` bleibt erwarteter Skip. Der History-Puffer ist auf 100.000 Datensätze
  begrenzt (orientiert an `CanonicalDeviceObservationReader.maxRows`, unterhalb `FitHistoryTypedPager` 150k),
  liefert bei Überschreitung einen typisierten Fehler, leert Pending und bestätigt nichts teilweise. Zustände
  `COLLECTING`/`COMMITTING`/`TERMINATED`; Cancel vor Commit bricht über die Store-Cancel-Prüfung atomar ab, ein
  bereits gestarteter Commit liefert sein echtes Ergebnis; Observer-/Listener-Callbacks laufen außerhalb der Locks
  und Observer-Exceptions ändern den Speicherzustand nicht.
- **Q5:** `MeasurementDeviceDirectory` liefert einen Snapshot mit Quellzuständen (`LOADED`/`PARTIAL`/`FAILED`),
  getrenntem gespeichert/registriert/gefunden, Verbindung `AVAILABLE`/`UNAVAILABLE`/`UNKNOWN`, Capabilities
  `KNOWN`/`NONE_REPORTED`/`UNKNOWN` und stale-Auswahl nur bei vollständig geladenen Quellen. Adapterregistrierung
  begründet keine Verfügbarkeit; Discovery-/DB-Fehler werden nicht als bestätigte Abwesenheit dargestellt.
  `WearableAdapterRegistry.discoverAllWithResult` macht Adapterfehler explizit. `PersonalSettings` lädt das
  Verzeichnis asynchron außerhalb des UI-Threads und zeigt Lade-/Fehler-/Stale-/Capability-Texte in DE/EN/ES/FR;
  CIRQA-Default, Auswahlpersistenz und gezielte Cache-Invalidierung bleiben erhalten.
- **Q6/Q7 ehrliche Produktivgrenze:** Die kanonische Kompositionsschicht ist produktiv erreichbar
  (`CirqaContinuousRecordingService`, `MainActivity`), aber der einzige produktive Adapter (`CirqaWearableAdapter`/
  `CirqaWearableSession`) liefert Live-`cirqa.service.*`-Marker mit `Pair`-Werten und im History-Sync nur
  Progress/Status/SessionEnded ohne `Measurement`-Events; die kanonische Schicht überspringt alle diese Marker als
  `UNKNOWN_METRIC`/`unsupported_value`. **Damit werden im produktiven CIRQA-Pfad derzeit keine generischen
  kanonischen Zeilen persistiert**; tatsächliche kanonische Row-Persistenz ist nur über virtuelle/Testadapter belegt.
  Bestehende CIRQA-R1-Event- und FIT-Pfade bleiben die produktive Persistenz; keine erfundenen Herstelleradapter,
  keine CIRQA-Migration. WriteGate-/Queue-/Retry-/Timeout-/Recorder-TX-/Recovery-Sicherheitsverträge sind unverändert
  und werden mit realistischer Last und 10.000-Angeboten erneut gemessen (keine Verhaltensänderung).

## Welle-16B-Ergänzung (Lifecycle-Helper, reine Mapping-/Zeitkonzepte, Shadow-Parität, Welle-17-Vorbereitung)
- **Q1/P1-15C-1-Folge – Helper-Lifecycle:** `DatabaseCanonicalObservationStore` besitzt je Store-Instanz einen
  lazy, lifecycle-eigenen `CirqaDatabase`-Helper (kein Singleton, getrennte Live-/History-Owner):
  `OPEN/CLOSING/CLOSED/FAILED`, physischer Close genau einmal, Close wartet auf laufende Writes, keine Writes nach
  Close/FAILED, Commit-/Rollback-Fehler retiret den Helper und der nächste Write öffnet lazy einen frischen Helper;
  Live-Autocommit/atomare History/typisierte Outcomes/`PersistenceUncertain`/WriteGate-Lockordnung unverändert;
  `WearableCanonicalRecorder`/`CanonicalWearableSession` schließen die Store-Owner. Tests
  `Wave16bCanonicalStoreLifecycleInstrumentedTest` (Lifecycle/Races/Deferred-FK-Commit/Retention-Backup-Restore-Reset)
  und Benchmark `Wave16bCanonicalStoreBenchmarkInstrumentedTest` (1k/10k/50k atomarer Chunk-Vergleich alt/neu,
  1k Live-Einzelwrites, Helper-Opens/-Closes, Durchsatz, P50/P95/P99/max, Heap/GC/CPU/PSS/AvailMem, DB/WAL,
  10k-Diagnosekosten). Keine CIRQA-R1-/Lease-/Recovery-/Schema-/Backup-Änderung.
- **Q2/Q3 – reines Mapping/Zeitbasis/Sample-ID:** Android-freie Prototypen `CirqaCanonicalMapping` und
  `CirqaObservationTimeEvidence`/`CirqaSampleIdentityPrototypes` in `wearable-cirqa` decken alle neun
  GarminRealtime-Reading-Typen mit `MetricCatalog`-Metriken/-Einheiten ab; fehlende optionale Werte werden weggelassen
  (nie 0), Pair-Werte nur nach belegter Feldsemantik getrennt, Empfangs-/Verarbeitungszeit nie als Geräte-
  messzeit ausgegeben, unbekannte Zeitbasis/Sample-ID/Produktivaktivierung ausdrücklich offen. Matrix/Entscheidungen:
  `WAVE16B_CIRQA_MAPPING_TIME_IDENTITY.md`; **nicht** an den produktiven CIRQA-Schreibpfad angeschlossen.
- **Q4 – schreibfreie Shadow-Parität:** Synthetische getrennte A/B-Fixtures und Test
  `Wave16bShadowParityInstrumentedTest` vergleichen R1-Event-Projektion (A) vs. reine Mapping-Projektion (B, testweise
  empfangszeit-/sample-ID-alligned, keine Doppelschreibung) für Dashboard, History, Trend, Sport, Tageswerte, Export-
  Feldprojektion und Sleep (keine erfundenen Schlafstufen). Belegte Differenzen: Legacy-Dashboard verliert `resting_bpm`
  im neuesten Service-6-Event; `calories_active_live` vs. bestehender `active_calories`-Lookup; Trend-Live-Stress/
  Intensitätsminuten nur kanonisch; Export-Metriknamen und SpO₂-Unit-Alias (`%` vs. `percent`) unterscheiden sich;
  konkrete Berichte in `WAVE16B_SHADOW_PARITY.md`.
- **Q5 – Welle 17 nur vorbereitet:** `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` inventarisiert alle R1-Event-Reader/
  Konsumenten, Exklusiv-Writer/Epoche (Feature-Flag allein unzureichend), Cutover-/Rollback-Konzept, Alt-Event- und
  Backup-/Restore-/Retention-/Export-/Performance-Gates, Ack/Queue/WriteGate/Recovery/Lease-Erhalt und
  Owner-Entscheidungen. **Keine Welle-17-Implementierung, keine Produktivumschaltung.**
- **Fünf Stufen unverändert:** Architektur ja; produktiver Einstieg ja; virtuelle Adapter ja (nur Test-Fixtures);
  reale Geräte erzeugen kanonische Beobachtungen nein (CIRQA); reale kanonische Persistenz nein/0 Zeilen (CIRQA).
  #1199/#1200/#496 bleiben offen; #1341 fachlicher Release-Blocker; AP06.07/S8 Hardware+Lease und #1204 gesperrt.

## Welle-16D-Ergänzung (Nachprüfung 16C; Session-Lifecycle, Diagnose, Tagesgrenzen, Verträge, Planung)
- **Q1 Session-/Helper-Lifecycle (P1-16C-1/2, P2-16C-3/4/5):** `WearableCanonicalRecorder` besitzt einen expliziten
  Session-/Port-Ownership-Zustandsautomaten: explizites Recorder-Close schließt keine Stores unter aktiven Sessions,
  neue Sessions werden während eines Close-Vorgangs abgelehnt, Session-Tokens sperren späte Callbacks atomar gegen
  neue Stores, In-Flight-Live-/History-Writes werden vor Port-Close abgewartet, externe Closeable-Ports bleiben bei
  normalem Session-Ende unangetastet, Session-Referenzen werden exakt einmal freigegeben; Delegate-Close-Fehler
  bleiben primär, Port-Close-Fehler suppressed; physische Close-Fehler bleiben fail-closed; sauberer Default-Close
  erlaubt frische Stores, fehlgeschlagener Close blockiert Reopen. Tests: unveränderte
  `L3Wave16cLifecycleAcceptanceInstrumentedTest` + `Wave16dLifecycleRaceInstrumentedTest`.
- **Q2 Diagnose/Persistenz (P2-16C-6, P3-16C-8/9):** exakte, überlappungsfreie Reason-Code-Klassifikation
  (`UNKNOWN_METRIC` ≠ `INVALID_METRIC`), `appendAtomic` meldet Helper-Retire-Fehler zusätzlich transparent
  (`helper_close_failure`) ohne bewiesenen Rollback fälschlich als ungewiss zu deklarieren, begrenzte automatische
  Diagnose-Retries (`MAX_AUTO_RETRIES`) + expliziter Worker-Flush-Punkt `DiagnosticsCollector.collect` inkl.
  `GenericProvenanceMigrationDiagnostics.retryPendingPersistence`; keine synchrone Disk-I/O pro Messung.
  Tests: `Wave16dDiagnosticsPersistenceInstrumentedTest` + bestehende Diagnose-/Store-Tests.
- **Q3 Tagesgrenzen (P2-16C-7):** kanonisches Dashboard liest `step_goal` wie `steps` ausschließlich im lokalen
  Kalendertag `[dayStart, cutoff)`; DST-23/25h, exakte Grenzen, verspätete Vortagsbeobachtungen, mehrere Geräte und
  Out-of-order-Fälle getestet (`L3Wave16cExtendedShadowParityInstrumentedTest`,
  `Wave16dDashboardDayBoundaryInstrumentedTest`).
- **Q4 Mapping/Reader-Verträge (P3-16C-11 u. Shadow):** Mapping nutzt explizit `RAW_VALIDATION`, Ruhepuls ist
  `REPEATED_DAILY_VALUE`, `ActiveCaloriesSourceContract` trennt `calories_active_live`/`active_calories` (kein Alias/
  keine Summe), Counter-Reset-Szenarien nur dokumentiert/getestet (keine Aggregationsänderung), Export-Parität über
  tatsächlichen `DatabaseUnifiedExportReadPort`; Doku `WAVE16D_MAPPING_READER_CONTRACTS.md`.
- **Q5 Zeitbasis/Sample-ID (P3-16C-10):** freier Zeitbasis-String durch typisierte
  `CirqaDeviceClockEvidence`/Enum-Protokoll ersetzt; Empfangs-/Verarbeitungs-/Gerätezeit getrennt;
  `CirqaSessionSequencePrototype` mit Nonce/Ordinal/Overflow-Grenzen; keine Produktivaktivierung; Doku
  `WAVE16D_TIME_AND_SAMPLE_IDENTITY.md`.
- **Q6/Q7 Writer-Vertrag und Reader-Inventar (P3-16C-12/13):** `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md` enthält
  implementierbare Writer-Zustandsmaschine/Crash-Matrix/Read-back/Downgrade-Grenze, vollständige Consumer-Matrix
  inkl. `TileWeekTimeReadPort`, `TileActiveCaloriesReadPort`, `TileInsights` und klare historische Kennzeichnung in
  `DATA_FLOW_COMPARISON.md`, `S1_CANONICAL_STORE_WRITE_CONTRACT.md`, `WAVE11_REMAINING_SLICES.md`,
  `STORAGE_RESPONSIBILITIES.md`; Modelltests `Wave17WriterStateMachineModelTest`.
- **Fünf Stufen A–E unverändert:** A Verträge ja; B produktive Einstiegspunkte ja; C virtuelle Adapter ja (nur
  Test-Fixtures); D reale CIRQA-Messwerte kanonisch erzeugt nein; E reale kanonische Persistenz nein/0 Zeilen
  (CIRQA). **Keine Produktivumschaltung, keine R1-/Hardware-/Release-Aktion; #496/#1199/#1200/#1341-Grenzen bleiben.**

## Welle-16A-Ergänzung (technische Stabilisierung, 25.12.2026)
- **Q1/P1-15C-1:** Vor jeder migrationsbedingten DDL prüft `CirqaDatabase` alle unbekannten abhängigen
  Schemaobjekte (Extra-Indizes, Trigger, Views, eingehende FKs) unter fairer `CirqaSqliteWriteGate` und erneut in
  der Transaktion; unbekannte Objekte/Schemata → fail-closed ohne Mutation; exakter Welle-13C-Fingerprint migriert
  weiter. Tests: `GenericObservationProvenanceInstrumentedTest` (Dependency-Varianten, Deferred-FK-COMMIT-Fehler).
- **Q2/P2-15C-2/3/4/6:** Atomare saturating Diagnosezähler, koaleszierte asynchrone Full-Snapshot-Persistenz mit
  explizitem Flush, getrennte letzte Fehler/Erfolge, Skip-/Reject-Klassifikation ohne Observer, History-Discards und
  ehrliche Persistenzunsicherheit; Diagnosefehler verändern Store/Ack/Recovery/Lease nie. Tests:
  `Wave16aDiagnosticsInstrumentedTest`, `WearableCanonicalIntegrationInstrumentedTest`.
- **Q3/P2-15C-5:** History-Buffer-Swap statt Kopie, vermeidbare String-Keys/Kopien/Doppelklassifikation reduziert;
  5k/25k/50k/100k-Messung mit 3 Wiederholungen und realistische R1-Live-Last während 50k-Import belegt; Atomarität,
  100k-Limit/typisierte Outcomes/`PersistenceUncertain` unverändert. Tests: `Wave16aHistoryPerformanceInstrumentedTest`.
- **Q4/P3-15C-7/8:** Ehrliche Migrationsdiagnose bei `commit()==false`/Exception (erfolgreiche Migration nie als
  fehlgeschlagen), Unicode-Whitespace-Tests an Write-/Restore-/Migrationsgrenzen, SQLite-ASCII-CHECK-Grenze ohne DDL
  contained; Geräteauswahl-Commit off-main mit Token/Latest-Wins, ehrlichem Fehler, Reopen/Persistenz und gezielter
  Cache-Invalidierung. Tests: `GenericObservationProvenanceInstrumentedTest`, `PersonalSettingsDialogTest`,
  `BackupCoreJsonLinesCodecTest`, `GenericObservationProvenanceWhitespaceTest`.
- **Q5/#1341:** Deterministische Lock-/Aufrufmatrix `SQLiteOpenHelper.onOpen` vs. `CirqaSqliteWriteGate` (Read-only-
  Check, gated DDL, Reentrancy, R1-Autocommit/Ack nach Persistenz/0 Busy-Retries); keine Queue-/Retry-/Timeout-/
  Lease-/Recovery-/Close-Semantikänderung; #1341 bleibt fachlicher Release-Blocker. Tests:
  `Wave16aLockMatrixInstrumentedTest` + bestehende R1/Recovery/WriteGate-Suiten.
- **Q6/Fünf Stufen:** Architektur **ja**; produktiver Einstieg **ja**; virtuelle Adapter nutzen produktive
  Komponenten **ja (nur Test-Fixtures)**; reale Geräte erzeugen kanonische Beobachtungen **nein (CIRQA)**; reale
  kanonische Persistenz **nein/0 Zeilen (CIRQA)**. Keine Produktiv-/Hardware-/Release-Behauptung; #1199/#1200/#496
  bleiben offen, AP06.07/S8 und #1204 gesperrt. Details in `DATA_FLOW_COMPARISON.md` und `STORAGE_RESPONSIBILITIES.md`.

## AP07 (#1200) – Gemeinsame Datenzugriffs-/Query-Schicht

| Kriterium | Unterkriterium (Originalanforderung) | Code-/Testbeleg | Abschlussstatus | Restarbeit / Owner |
|---|---|---|---|---|
| AP07.01 | Repository-/Read-Port-/DTO-Pfade für Latest/Range/Count/Aggregate/Sleep/Activity/Export; keine konkurrierende Abstraktion | `HistoricalObservationRepository`, `HistoricalObservationQueryPort`, `SleepStageReadPort`, `DashboardSummaryReadPort`, `HistoryReadPort`, `ActivitiesReadPort`, Export-Ports; Contract-/SQLite-Tests | **erfüllt** | — |
| AP07.01 | Produktiver kanonischer Komponentenpfad/Verträge `DatabaseCanonicalObservationStore` (nur Pfad/Verträge, **nicht** reale CIRQA-Datenpersistenz) | `WearableAdapters.openCanonicalSession` → `WearableCanonicalSession`/`WearableCanonicalRecorder` ist in `CirqaContinuousRecordingService` (Live) und `MainActivity` (History) verdrahtet und in `DatabaseCanonicalObservationStore` erreichbar; getrennte Live-/History-Verträge, typisierte Outcomes inkl. `PersistenceUncertain`, echte COMMIT-Fehlerklassifikation, atomarer History-Rollback, Capability-Prüfung, ehrliche Provenienz, CIRQA-Marker explizit übersprungen, Observer-unabhängige Diagnose und begrenzter History-Puffer (Welle 15B.1); R1-Event-Pfad unverändert; Tests `WearableCanonicalIntegrationInstrumentedTest` (`51649372091`, 15B.1 gefüllt), Q5-E2E, `CanonicalObservationStoreInstrumentedTest`, JVM `CanonicalObservationWriteContractTest` | **erfüllt** (Pfad/Verdrahtung; Software/Emulator) | Verdrahtung ist nicht gleich tatsächliche produktive Persistenz: siehe nächste Zeile. Keine Hardware-/Energie-/CIRQA-Produktivmigration behauptet; S3 bleibt `FINAL_UNPINNED`; Identitäts-PK unverändert |
| AP07.01 | Tatsächliche kanonische Persistenz realer CIRQA-Ereignisse (Stufe D/E; Q6-Audit Welle 15B.1) | Produktiver CIRQA-Adapter erzeugt Live-`cirqa.service.*`-Marker (Pair- oder Integer-Werte) und History-Progress/Status/SessionEnded, aber keine `Measurement`-Events; `WearableCanonicalRecorder.canonicalDecision` überspringt `cirqa.service.*` als `UNKNOWN_METRIC` bzw. Pair/unvollständige Werte als `unsupported_value`. Damit entstehen produktiv keine `observations`+`generic_observation_provenance`-Zeilen; tatsächliche kanonische Zeilen sind nur mit virtuellen/Testadaptern belegt (`WearableCanonicalIntegrationInstrumentedTest`, Q5-E2E). Bestehende CIRQA-R1-Event-/FIT-Pfade persistieren weiter unverändert | **noch konkret zu implementieren** (nur mit realem Adapter/Owner-Freigabe; keine erfundenen Herstelleradapter) | Ehrliche Grenze: produktiv erreichbare Schicht ≠ produktiv persistierte Ereignisse; keine CIRQA-Migration ohne Freigabe; Testadapter bleiben Testfixtures |
| AP07.01 | Recorder-/Admin-Schreibadapter (R1-`CirqaDatabaseEventLineStore`, `AggregationMaintenance`, Restore) | `RECORDER_HELPER_REUSE.md`, `DATABASE_LIFECYCLE.md`, Lifecycle-/Restore-Tests | **bewusst nicht Bestandteil der ursprünglichen Anforderung** | eigene Storage-Kriterien AP11.5/AP06 |
| AP07.02 | Typisierte Query-Verträge: Herkunft, Qualität, Einheit, Zeitstempeltyp, IDs, Counter/Gauge, lokale Tage, Availability | `HistoricalObservation*`, `HistoricalObservationPagingTest`, `HistoricalObservationRepositoryTest`, `SNAPSHOT_AND_QUALITY_CONTRACTS.md` | **erfüllt** | — |
| AP07.02 | Explizite Snapshot-Zustände (`TRUNCATED`/`FINAL_UNPINNED`/`FINAL_PINNED`) und nie `null` als konsistent | `HistoricalObservationContractTest.snapshotStateNeverTreatsUnpinnedFinalPage...`, `SNAPSHOT_AND_QUALITY_CONTRACTS.md` | **erfüllt** | — |
| AP07.02 | Storage-gepinnter konsistenter `snapshotVersion` über Seiten | S3 bewusst als Architekturgrenze entschieden: `snapshotVersion=null`/`FINAL_UNPINNED`, keine künstliche Version, keine Transaktions-/Snapshot-/Schemaänderung; explizite Zustände getestet | **bewusst nicht Bestandteil der ursprünglichen Anforderung** | S3-Entscheidung 23.12.2026; kein Transaktionsumbau ohne neue Freigabe |
| AP07.02 | FitHistory-Zeilen vollständig qualitäts-/provenienztypisiert | `FitHistoryTypedWindowSnapshot`/`FitHistoryReadPort.readTyped`/`FitHistoryReader.readTyped` + bestehendes `HistoricalObservation` (Device/Sample/Received/Qualität/Provenienz/Zeitbasis/Completeness); `FitHistoryTypedPager` validiert Seitenverträge strikt (kein finales `distinctBy`, Cursor/Sortierung/Überlappung/Zeitgrenzen/Snapshot-Wechsel/Seitengröße, explizite Truncation); `read()`/`ProjectionPoint` bleiben bewusst reduziert; `FIT_HISTORY_TYPING.md`, `S6_FITHISTORY_PAGING_REVIEW.md` | **erfüllt** | S6 + 13B-Paging umgesetzt; keine neue SQL im reduzierten Pfad, keine Schemaänderung |
| AP07.02 | Vendor-Protokoll-/Metadatenprovenienz im Schema | Additive Tabelle `generic_observation_provenance` (PK/FK `ON DELETE CASCADE`; nullable, getrimmtes Protokoll = unbekannt; Schema-Version bleibt 12; Backup v22 mit v20→UNATTRIBUTED/v21/v22-Kompatibilität); Welle 15A #1344: konsistente Unknown-Protocol-/Optional-Normalisierung in Store/Repository/Backup, FIT-Sample-ID-Überlappung typisiert abgewiesen, vollständige read-only Schema-Prüfung (Spalten/Typen/PK/FK-CASCADE/CHECKs/Index), inkompatible Tabellen fail-closed ohne Auto-Reparatur; Welle 15B.1: genehmigte A2-Migration nur des exakten Welle-13C-Fingerprints (atomare Transaktion, Paritäts-/FK-Prüfung, Diagnosezähler, Originalerhalt), Backup v22 mit erhaltenem JSON-null vs Literal `"null"`, echte v20/v21-Altarchive; Tests `GenericObservationProvenanceInstrumentedTest`, `CanonicalObservationStoreInstrumentedTest`, `BackupRestoreParityInstrumentedTest`, `DatabaseBackupTest` u. a. | **erfüllt** (Schema-/Daten-/Backup-/Migrations-Ebene) | Keine erfundenen Metadaten; unbekannte/inkompatible Schemata bleiben fail-closed; tatsächliche produktive CIRQA-Persistenz siehe AP07.01-Q6-Zeile |
| AP07.02 | Kompatibilität Welle-13C-Provenienztabelle und Backup v21/v22/null-Protokoll | Regressionstests mit DDL aus echtem Welle-13C-APK sowie echten Artefakten des alten Builds `79045c88` (reale alte DB + v21-Archiv, v22-Ablehnung vor Mutation, alte `getString`-Literal-`null`-Koerzion) und `2d197cd1` (reales v20-Archiv). A2-Migration: leere/befüllte Alt-Tabelle, Whitespace-only in allen 5 Feldern (inkl. Nicht-ASCII-`isBlank`), führende/nachfolgende Leerzeichen bleiben verbatim, Kopier-/Commit-Fehler + Originalerhalt, SIGKILL nach Copy vor Commit + Wiederholung, paralleles Helper-Open unter fairem WriteGate, unbekannte Schemata fail-closed, Wiederöffnen ohne DDL, Recorder/Dashboard/History/Retention/Backup/Restore danach; exakte Parität + `foreign_key_check`; Diagnosezähler ohne personenbezogene Daten. Backup v20→UNATTRIBUTED, v21/v22-Roundtrips mit Profil/Modell, Prüfsummen-/Manifest-/Entry-/FK-Tamper abgelehnt, alte Builds lehnen v22 an der Version vor dem Parser ab. Entscheidung und Umsetzungsnachweis in `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md` | **erfüllt** (Software/Emulator; echte Altbuild-Artefakte auf isolierten API-35-Emulatoren) | Downgrade-Grenze dokumentiert: neuer Code repariert nicht zurück; alte Builds können v22 nicht lesen und auf nullable Protokollzeilen besteht kein unterstützter Downgrade-Pfad; Wiederherstellung nur über aktuellen Build/Backup. Keine Produktionsdatenbank-/Hardware-Aktion |
| AP07.03 | Reine Domain ohne Android/SQLite; typisierte Storage-Adapter; Latest/Range-HR-Golden | `wearable-core`/`sportanalysis`/`datenaggregation`; `HistoricalObservation*`, `SportSignalAnalyzer`, `MeasurementAnalysisContract`, `EnergyLevelForecast`, `EnergyBalanceTrend`, `NightStatsCore`; Adapter app-seitig | **erfüllt** | — |
| AP07.03 | Paging-/Cursor-Ressourcengrenzen im generischen Port | `HistoricalObservationSportSignalsReadPortSafetyTest`, `FitHistoryTypedPagerTest`, `FitHistoryTypedPagerMeasurementInstrumentedTest` (5k/25k/100k/150k synthetisch, 150001 explizit truncated), `CanonicalDeviceObservationReader`, `MULTIDEVICE_UNIT_PAGING_CONTRACTS.md`, `S6_FITHISTORY_PAGING_REVIEW.md` | **erfüllt** | — |
| AP07.04 | FIT-/Backup-/Reset-Invalidierung + typisierte GUI-Ports | `CacheInvalidationExpansionTest`, `InvalidationMatrixTest`, `InvalidationMatrixTest`, `BackupRestoreParityInstrumentedTest` | **erfüllt** | — |
| AP07.04 | Retention-/Rollup-/Aggregation-`TrendCache`-Invalidierung | S5 Option B produktiv: `TrendCache` Generation+Sequenz, `beginRefresh`/`acceptIfCurrent`/`storeIfCurrent`, gezielte `invalidateAfterSuccessfulCommit` nur nach erfolgreichen Commits (Rollup/Retention/Aggregation/FIT), keine globale Invalidierung/Regeländerung; `TrendCacheProductionGenerationTest`, `CacheInvalidationExpansionTest`, `TrendCardRetentionMeasurementInstrumentedTest` (voller Loader-Pfad: 180 Tage, 10 SQLite-Reads, Cache-Hit-Rate 1,00); `TREND_CACHE_RETENTION_DECISION.md` | **erfüllt** | S5 umgesetzt (Owner-Freigabe 23.12.2026) |
| AP07.05 | Zentrale Messgrößendefinition, Use-/Source-Kontexte, Golden-Migration | `MetricCatalog`, `AggregationMetricPolicy`, `HistoryMetricCatalog`, `METRIC_CATALOG.md`; `MetricCatalogTest`, Golden-Tests | **erfüllt** | — |
| AP07.05 | Explizite Einheiten-/Qualitätsregeln für Analyseübergabe (keine stillschweigende Interpretation/Qualitätserfindung) | `MeasurementAnalysisContract` im Sport-ReadPort + kanonischen UI-Gateway; Q1: `INVALID_TIME` für fehlende/negative Messzeit, unbekannte Qualität weder pauschal verworfen noch als `PROFILE_VALID`, sichere Aggregatdiagnose `MeasurementRejectionDiagnostic` (Metrik/Grund/Anzahl, keine Rohwerte/Zeiten); Golden `MeasurementAnalysisContractTest`, `HistoricalObservationSportSignalsReadPortSafetyTest`, `SportSpeedUnitNormalizationTest`; `MEASUREMENT_QUALITY_MATRIX.md`, `MULTIDEVICE_UNIT_PAGING_CONTRACTS.md` | **erfüllt** | Q1 umgesetzt (Owner-Freigabe 23.12.2026), keine erfundene Regel |
| AP07.05 | Quellspezifische SQL-/Monitoring-/Fit-Profil-Sonderregeln bleiben in Adaptern | dokumentiert in `METRIC_CATALOG.md`/`AP_INVENTORY.md`; keine erfundene Vereinheitlichung | **bewusst nicht Bestandteil der ursprünglichen Anforderung** | Gerätespezifische Semantik bleibt Adapter |
| AP07.06 | A-Consumer auf Read-Ports umgestellt; `SportRecognizer`/Repository delegieren | Architektur-/Contracttests, `Database*ReadPortTest`, `CirqaDashboardReaderTest` | **erfüllt** | — |
| AP07.06 | Generische IMPORT-Zeilen in produktiven Dashboard-/Sleep-/Trend-Anzeigepfaden | Produktive Auswahl im `PersonalSettings`-Dialog über `MeasurementDeviceDirectory`/`MeasurementDeviceSelectionStore.select/clear` (CIRQA-Default, gespeicherte + discovered Geräte, Capabilities/Verfügbarkeit, Persistenz, Cache-Invalidierung); `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort`, `CirqaHistoryReader`/`DatabaseHistoryReadPort`, `DatabaseTrendCardReadPort`/`TrendCardDataLoader` und `DatabaseSleepStageReadPort`/`DashboardOverviewView` lesen kanonische Gerätedaten mit Herkunft/Qualität; Band-Titel/Scores nur für FIT, unbekannte Herkunft/fehlende Sleep-Capability transparent, 4 Sprachen; echte UI-/E2E-Tests `PersonalSettingsDialogTest` (`51646088979`), `DashboardOverviewViewTest` (`51647375509`), `DatabaseSleepStageReadPortTest` (`51647817275`), Q5-E2E; Default-CIRQA-Golden unverändert | **erfüllt** (Software/Emulator) | Keine Geräte-/Quellenvermischung; S4-Auswahl ist lokale non-portable Präferenz; Hardware-/Release nicht behauptet |
| AP07.07 | Fake/in-memory + reale isolierte SQLite-Contracts: Dedupe/Konflikt/Restore/herstellerneutraler E2E | `VirtualWearableAdapter/Session`, `HistoricalObservationRepositoryTest`, `VirtualTrackerEndToEndInstrumentedTest`, `BackupRestoreParityInstrumentedTest` (Alpha/Beta, Config, frische Instanzen) | **erfüllt** | Keine Hardwarebehauptung |
| AP07.07 | Echte S25/S10-Hardware-/Energievalidierung | nur Plan `R1_HARDWARE_ACCEPTANCE_PLAN.md` | **Hardwarevalidierung erforderlich** | S8, Owner-Freigabe + Lease |
| AP07.07 | Konfliktfreie Vendor-Metadatenpersistenz | S2 B umgesetzt: typisierte/validierte generische Provenienz (keine erfundenen/gebackfillten Metadaten), Observation+Provenienz konsistent in einer Transaktion, Identitäts-/Provenienzkonflikte blockieren ohne Überschreiben, Foreign-Key-Cascade auf Löschung/Retention/Reset, Backup/Restore inkl. Altbackup-Kompatibilität; Tests `GenericObservationProvenanceInstrumentedTest`, `CanonicalObservationStoreInstrumentedTest` | **erfüllt** | S2 umgesetzt (Owner-Freigabe B 23.12.2026) |

## AP11 (#496) – Modulgrenzen

| Kriterium | Unterkriterium | Code-/Testbeleg | Abschlussstatus | Restarbeit / Owner |
|---|---|---|---|---|
| AP11.5 | Storage-/Datei-/Diagnose-/R1-Lifecycle-Kapselung | `DatabaseFiles`, `DatabaseDiagnosticsReadPort`, `CirqaDatabaseEventLineStore`, `R1_CLOSE_FAILURE_REVIEW.md`, Lifecycle-/Diagnose-/Restore-Tests | **erfüllt** | — |
| AP11.5 | `CirqaDatabase`/`UnifiedMeasurements`/`DatabaseBackup` vollständig in kleine Einheiten zerlegen | bewusst nicht Selbstzweck; große Adapter dokumentiert in `DATABASE_LIFECYCLE.md` | **bewusst nicht Bestandteil der ursprünglichen Anforderung** | keine kosmetische Zerlegung |
| AP11.5 | Kanonischen Komponentenpfad freigeben (nur Pfad/Verträge; reale CIRQA-Persistenz bleibt offen) | `WearableAdapters.openCanonicalSession`/`WearableCanonicalSession` produktiv in `CirqaContinuousRecordingService` (Live) und `MainActivity` (History) auf `DatabaseCanonicalObservationStore`; typisierte Verträge/COMMIT-/Rollback-Härtung, Capability-/Provenienz-/Cancel-Handling, Observer-unabhängige Live-Diagnose, begrenzter History-Puffer; R1-Event-Pfad/WriteGate/Recovery/Lease unverändert; S3 bewusst FINAL_UNPINNED; Tests `WearableCanonicalIntegrationInstrumentedTest` (15B.1 gefüllt), Q5-E2E, `WriteGateMixedLoadInstrumentedTest` | **erfüllt** (Pfad/Software/Emulator) | Tatsächliche kanonische Persistenz produktiver CIRQA-Ereignisse derzeit 0 (Q6: nur Test-/Virtuelladapter); Hardware-/Energieabnahme AP06.07 offen; Release #1204 nicht autorisiert |
| AP11.6 | Reine Analyse-/Aggregationskerne ohne Android/SQLite/UI-Imports; numerische Golden-Tests; ungeklärte Semantik nicht erfunden | `TrendAnalysis`/`PairedCorrelation`/`FitnessOverview`/`RelationshipHypotheses`/`SleepStages`/`RestingPulseDaily`/`NightStatsCore`/`EnergyLevelForecast`/`EnergyBalanceTrend`/`SportSignalAnalyzer` in `wearable-core`/`sportanalysis`; Architekturtests; Core-JVM-Golden | **erfüllt** | Android-`NightStats.read`/UI sind explizit Kompositionsadapter, keine fehlende reine Berechnung; #1185-RR/IBI bleibt außerhalb dieses Kriteriums |
| AP11.6 | Analyseübergabe mit Einheiten-/Qualitätsverträgen | `MeasurementAnalysisContract` + Golden-Tests | **erfüllt** | — |
| AP11.7 | Herstellerneutraler Fake-Tracker bis Storage/Query/Analyse inkl. Capability-Matrix, Fehler/Reconnect/Cancel/Quieszenz | `VirtualWearableAdapter/Session`, `VirtualTrackerEndToEndInstrumentedTest` (API35), `VirtualWearableTrackerTest` | **erfüllt** | — |
| AP11.7 | Backup-/Restore-Parität mehrerer virtueller Geräte/Config/frische Instanzen | `BackupRestoreParityInstrumentedTest.virtualDevicesBackupRestore...FreshInstances`, `VIRTUAL_TRACKER_BACKUP_PARITY.md` | **erfüllt** | ausdrücklich kein echter Prozessneustart behauptet |
| AP11.7 | Virtueller Tracker bis zu produktiven UI-Pfaden (History/Sport/Sleep/Trend/Dashboard-Modell) | Alpha/Beta laufen in Q5-E2E über dieselbe produktive Schicht (`WearableAdapters.openCanonicalSession` → Store → Reader/UI); `VirtualTrackerUiPathInstrumentedTest`/`GenericDeviceUiIntegrationInstrumentedTest` bleiben zusätzliche Belege; produktive UI-Auswahl, Dashboard/History/Sleep/Trend/Analyse, Backup/Restore/Parität, Capability-Lücken und Session-Ende getestet; CIRQA-Default unverändert | **erfüllt** (Software/Emulator) | Testfixtures bleiben `wearable-core/src/testFixtures`, kein Fixture im Produktionsartefakt; keine Hardwarebehauptung |
| AP11.7 | Sichtbarkeit unprovenanzierter IMPORT-Daten in produktivem Dashboard/Sleep/Trend | Produktive Geräteauswahl-UI + Herkunft/Qualität in Dashboard/History/Sleep/Trend/Analyse; generische Schlafdaten nie als Band/FIT, unbekannte Herkunft/Qualität „nicht gespeichert“ transparent, fehlende Capability leer; Tests `PersonalSettingsDialogTest`, `DashboardOverviewViewTest`, `DatabaseSleepStageReadPortTest`, Q5-E2E | **erfüllt** (Software/Emulator) | CIRQA-Golden unverändert; keine neue Quellenpriorität/Vermischung; Q0/A2-Migration umgesetzt (Owner-Freigabe), unbekannte Schemata/abhängige Objekte fail-closed; produktive CIRQA-Persistenz 0 (AP07.01/Q6) |
| AP11.7 | Vendor-Metadaten/Provenienz persistent | Additive Provenienztabelle, Backup v22 (v20/v21/v22 lesbar), A2-Migration des bekannten Welle-13C-Fingerprints, FK-Cascade, Unknown-Protocol-NULL/Validierung (Welle 15A #1344), echte v20/v21-Altarchive; `GenericObservationProvenanceInstrumentedTest`, `BackupRestoreParityInstrumentedTest`, `DatabaseBackupTest` | **erfüllt** (Daten-/Schema-/Backup-/Migrations-Ebene) | Produktiv erreichbarer Pfad vorhanden, aber produktive CIRQA-Events erzeugen derzeit keine kanonischen Zeilen (Q6, siehe AP07.01); keine Produktivbehauptung |
| AP11.8 | Modulgrenzen, keine Zyklen, Android-freie Core-Module, Architektur-/Workflow-Tests, Doku | `test_wearable_module_boundaries.py`, `test_workflow_structure.py`, Gradle-Module, `AP_INVENTORY.md`, `STORAGE_RESPONSIBILITIES.md`, `DATABASE_LIFECYCLE.md` | **erfüllt** | — |
| AP11.8 | Gesamtabnahme/Release #1204 | Hardware- und Owner-Gates offen; kein Release autorisiert | **Hardwarevalidierung erforderlich** | S8 + Owner-Release-Freigabe |

## AP06 (#1199)

| Kriterium | Unterkriterium | Nachweis | Abschlussstatus | Restarbeit / Owner |
|---|---|---|---|---|
| AP06.03 | R1 Helper-Reuse/Close/Ownership software- und emulatorisch umgesetzt + Close-Härtung | #1313/#1319, `CirqaDatabaseEventLineStore`, Lifecycle-/Queue-/Crash-/FULL-Tests | **erfüllt** | keine weitere Recorder-Optimierung |
| AP06.03 | Dauerhafter Close-Fehler: Diagnose/Recovery-Gate-Erweiterung | S7 Option B + Welle 15A #1345: `RecorderStorageRecoveryGate` persistiert required/stabilen Code `R1_EVENT_STORE_CLOSE_FAILED`; expliziter Start löscht Gate+Diagnose erst nach erfolgreicher Lease-/Store-Initialisierung; fehlgeschlagene Übernahme/Store-Init erhält Gate+Diagnose; vorab persistierter Session-Sicherheitsmarker blockiert Prozessneustart-Autostarts auch bei Prefs-Commit-Fehler; physischer Close-Fehler bleibt fail-closed ohne Lease-Freigabe/Auto-Neustart; Tests `RecorderStorageRecoveryGateTest`, `CirqaRecorderQueueIntegrationTest`, `RecorderProcessCrashInstrumentedTest` (echte Prozessneustarts), `CirqaRecorderControlsViewTest`, Lifecycle-/Store-Tests | **erfüllt** (Software/Emulator) | Weitere Crash-Recovery-Semantik = DECISION_REQUEST; AP06.07 Hardware/Energie bleibt gesperrt |
| AP06.07 | Reale Hardware-/Energieeffizienzabnahme R1 (CPU/PSS/WAL/Akku/Reconnect/Restore) | nur `R1_HARDWARE_ACCEPTANCE_PLAN.md` | **Hardwarevalidierung erforderlich** | S8; gesperrt bis Owner-Freigabe + exklusive Geräte-Lease |

## Owner-Entscheidungen / beschlossene Grenzen (Stand Welle 13C)
1. **S1:** Konflikt-/Batch-Tx-Option A/B/C für `DatabaseCanonicalObservationStore` (`CANONICAL_OBSERVATION_STORE_REVIEW.md`) — **Owner-Freigabe C+B am 23.12.2026; Software-Verträge/Commit-Härtung umgesetzt (Welle 15A #1343); Welle 15B #1348 verdrahtet den Store produktiv über `WearableCanonicalSession` (Live/History), R1-Event-Pfad unverändert.**
2. **S2:** Vendor-Provenienz/Metadaten-Schema (`PROVENANCE_LOSS_AND_BACKUP_DECISION.md`) — **Owner-Freigabe B am 23.12.2026; Schema/Reader/Backup/Validierung umgesetzt (Welle 15A #1344: Unknown-Protocol-NULL, strikte Schema-Prüfung, FIT-Überlappungsschutz); Welle 15B/15B.1/16A: Produktivpfad/UI, A2-Migration, Backup v22, Dependency-Guard und Unicode-Grenzen umgesetzt; tatsächliche CIRQA-konische Persistenz bleibt AP07.01/Q6 (0 Zeilen)**.
3. **S3:** Storage-gepinnter Snapshot/`snapshotVersion` — **bewusst als Architekturgrenze entschieden**: `FINAL_UNPINNED`/`snapshotVersion=null` beibehalten, keine künstliche Version, kein Transaktions-/Snapshot-/Schema-Umbau.
4. **S4:** Generische IMPORT-Zeilen in Dashboard/History/Schlaf/Trend — **Welle 15B umgesetzt** (Owner-Freigabe vorhanden): produktive Geräteauswahl-UI (#1350), Herkunft/Qualität und ehrliches Schlaf-Label (#1350), Q5-E2E; CIRQA-Default/Golden unverändert, keine Gerätevermischung.
5. **S5:** TrendCache — **umgesetzt als Option B** (Owner-Freigabe 23.12.2026): Generation+Refresh-Sequenz für Cache **und** UI, gezielte Invalidierung nur nach erfolgreichen Commits, keine globale Invalidierung, keine Änderung der Aggregations-/Retention-Regeln.
6. **S7:** Close-Fehler-Diagnose/Recovery-Gate (`R1_CLOSE_FAILURE_REVIEW.md`) — **Owner-Freigabe B am 23.12.2026; Welle 15A #1345 gehärtet**: persistentes Gate + Session-Sicherheitsmarker vor Sitzungsbeginn, Clear erst nach verifizierter Lease-/Store-Initialisierung, physischer Close-Fehler fail-closed ohne Auto-Neustart/Auto-Lease-Release; weitere Crash-Recovery-Semantik = DECISION_REQUEST.
7. **S8:** Hardware-Lease/Freigabe für AP06.07 (`R1_HARDWARE_ACCEPTANCE_PLAN.md`) — **offen/blockiert** (Hardwarevalidierung).
8. **Q1/S6:** Q1-Messzeitprüfung/Ablehnungsdiagnostik und S6-`readTyped`-Paginghärtung — **umgesetzt** (Owner-Freigabe 23.12.2026; FitHistory-Typisierung bereits Welle 12).

9. **Q0-Kompatibilität (Welle 15B → 15B.1 umgesetzt):** Owner-Freigaben A2, Backup-Format v22 und Diagnose (ohne Altprovenienz-Export) liegen vor; umgesetzt in Welle 15B.1. Nur der exakte Welle-13C-Fingerprint wird atomar migriert (Originalerhalt bei Fehlern), unbekannte Schemata bleiben fail-closed; v22 wird von alten Builds vor Parser/Datenmutation abgelehnt; v20/v21/v22 werden gelesen/restauriert; JSON-`null` und Literal `"null"` bleiben getrennt; Details/Altbuild-Evidenz in `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md`.
10. **D6-Rollback-Sichtbarkeit (Welle 16F.4 Q8.3 entschieden; Umsetzung nicht freigegeben):** Der Owner hat entschieden, dass kanonische Daten nach einem späteren Rollback für den Nutzer sichtbar und verständlich auffindbar bleiben müssen; eine `CanonicalEpochReadView` oder funktional gleichwertige Lösung ist verpflichtender Bestandteil des späteren Cutover-Abnahmevertrags (Geräte-/Quellen-/Epochenkennzeichnung, keine stille Unsichtbarkeit, keine Löschung kanonischer/alter Events, keine unkontrollierte Zusammenführung/Doppelzählung, wiederholter Cutover, Crash-/Downgrade-/Backup-v22-Grenzen). **Nur Spezifikation und isolierte Modelltests** (`WAVE16F_ROLLBACK_EPOCH_CONTRACT.md`); keine Produktivimplementierung, keine Schema-/Backup-Änderung, keine Welle-17-Aktivierung.

Endliche Umsetzungsliste: `WAVE11_REMAINING_SLICES.md` (S1–S8; **historische Planungsliste**, Status dort nur damaliger
Stand). **Korrigierter Stand Welle 15B.1/16A:** A2-Migration mit Dependency-Guard (Q1), Backup v22, atomare/
koaleszierte Diagnose (Q2), optimierte History-/WriteGate-Messung und realistische R1-Live-Last (Q3),
ehrliche Migrationsdiagnose/Unicode-Grenzen/off-main Geräteauswahl (Q4), deterministische onOpen/WriteGate-
Lockmatrix (Q5) und bereinigte Dokumentation (Q6) sind umgesetzt; S1/S2-Pfad verdrahtet, S4/S5/S6/S7 belegt.
**Tatsächliche kanonische Persistenz produktiver CIRQA-Ereignisse bleibt offen/0** (nur Test-/Virtuelladapter; fünf
getrennte Stufen in `DATA_FLOW_COMPARISON.md`), S3 (`FINAL_UNPINNED`), S8/AP06.07 Hardware und #1341-Releaseblocker
bleiben offen. Der frühere Stand Welle 15A (S1/S2 damals nicht verdrahtet, S4/S6-UI nicht erreichbar) ist historisch
und durch Welle 15B/15B.1 abgelöst; #1200/#496 bleiben nicht bestanden, #1199 mit dokumentierter Einschränkung;
kein Release/Hardware/Produktiv-DB-Eingriff.
