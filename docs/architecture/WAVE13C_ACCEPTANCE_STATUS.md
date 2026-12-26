# Welle-13C-Abschlussstatus (24.12.2026, korrigiert nach L3-Gesamtabnahme/Welle 15A)

> **Dokumenttyp: Historischer Abnahme-Snapshot (Welle 13C, mit späteren Korrektur-/Nachtragshinweisen bis Welle 15B.1);
> keine aktuelle Abnahme.** Historische Befunde/Nachweise unten bleiben erhalten; spätere Wellen 16A–16F.4 ergänzen den
> Stand in `WAVE16F_HANDOFF_16G.md`/`AP_ACCEPTANCE_MATRIX.md`. **Architekturstufen A–C erreicht** (A Verträge, B
> produktiver Einstieg, C virtuelle Adapter als Test-Fixtures); **D–E für reale CIRQA-Messwerte nicht erreicht**
> (keine reale kanonische CIRQA-Erzeugung/Persistenz, 0 Zeilen). Statusbegriffe: implementiert, produktiv verwendet,
> isoliert getestet, nur spezifiziert, nicht freigegeben; „erfüllt“ in diesem Dokument meint den damaligen Prüfumfang.
> Offene Ticket-/Release-Gates unverändert: #496/#1199/#1200 offen, #1341 fachlicher Release-Blocker,
> #1204/AP06.07/S8 gesperrt; keine Produktiv-/Hardware-/Release-Freigabe.

**Korrekturhinweis:** Die ursprüngliche Fassung dieses Dokuments behauptete eine vollständige Produktiv-
verdrahtung des kanonischen Stores und der generischen Geräteauswahl-UI sowie falsche Testzahlen/Messwerte. Die
unabhängige L3-Gesamtabnahme (Research #31 `8027819033`) hat die Produktivlücke reproduziert; die Matrix und dieses
Dokument sind nun auf den tatsächlichen Code-/Teststand korrigiert. Welle 15A behebt die L3-Befunde P1-1/P1-4/P2-1/
P2-3/P3-5/P3-11/P2-4; **Welle 15A implementiert ausdrücklich nicht** den produktiven Store-Aufrufpfad, die produktive
Geräteauswahl-UI oder die Schlaf-UI-Herkunftskorrektur (Welle 15B bzw. Owner-DECISION_REQUEST).

## Abnahmeurteil der übergeordneten Tickets (unverändert offen)
- **#1199 (AP06): Abnahme mit dokumentierter Einschränkung.** AP06.01–AP06.06 und AP06.03 R1/S7 sind software-/
  emulatorisch belegt; AP06.07 (S8 Hardware/Energie) bleibt offen/gesperrt. Welle 15A härtet S7 (Gate erst nach
  verifizierter Lease-/Store-Initialisierung, vorab persistierter Session-Sicherheitsmarker, physischer Close-Fehler
  fail-closed); weitere Crash-Recovery-Semantik bleibt DECISION_REQUEST.
- **#1200 (AP07): Abnahme nicht bestanden.** Offene L3-Befunde: P1-2 fehlender produktiver kanonischer Schreibpfad
  (`DatabaseCanonicalObservationStore` nur `androidTest`), P1-3 fehlende produktive Geräteauswahl-UI
  (`MeasurementDeviceSelectionStore` nur `androidTest`), P2-2 Schlaf-UI etikettiert generische Daten weiter als
  „Schlafstufen vom Band (FIT)“ und verliert Herkunft/Qualität. P1-1/P1-4/P2-1/P2-3/P3-5/P3-11 wurden in Welle 15A
  behoben; der CIRQA-Default-Pfad, Q1, S5 und S6 sind software-seitig belegt.
- **#496 (AP11): Abnahme nicht bestanden.** AP11.5/AP11.7 Produktivverdrahtung/Produktivfreigabe fehlt weiterhin
  (Testadapter ist kein produktiver Aufrufer); AP11.6/AP11.8-Softwaremodulgrenzen sind belegt; AP11.8-Release #1204
  bleibt offen/gesperrt. Keines dieser Tickets wird durch Welle 15A geschlossen.

## Slice-Status (korrigiert)
| Slice | Status | Umsetzung / Nachweis | Restarbeit / Gate |
|---|---|---|---|
| **S1** Kanonischer Store/Transaktionsvertrag | **Test-/Auditadapter implementiert; produktiv nicht verdrahtet** | `CanonicalObservationLiveWritePort.appendOne()` (Einzel-Autocommit) und `CanonicalObservationHistoryWritePort.appendAtomic()` (eine SQLite-Transaktion, Abbruch-Callback, typisierte Reports); normale `INSERT`s nach PK-Klassifikation, typisierte Outcomes `Inserted`/`IdenticalDuplicate`/`IdentityConflict`/`Invalid`/`StorageFailure`/`RolledBack` + `PersistenceUncertain`; echte `endTransaction()`-COMMIT-Fehler werden als `StorageFailure(index=null, operation="commit")` und nie als `insert`/Duplikat/`open_or_migrate` klassifiziert (Welle 15A #1343); History-Rollback bei Konflikt/Invalid/Cancel/SQLite-/COMMIT-Fehler; geplante Inserts nie als persistiert gemeldet; `PersistenceUncertain` statt erfundener Rollback-Bestätigung bei unklarem Zustand; bestehende Identitäts-PK unverändert; R1-Live-Einzelautocommit unverändert. Tests: `CanonicalObservationStoreInstrumentedTest` (FULL `51498517516`: 13 Tests = 10 Basis + 3 S2-Provenienz; L3-Reviewbranch 19 Tests mit 3 beabsichtigten Soll-Verletzungen in `51551654293`, u. a. echter Deferred-FK-COMMIT-Fehler, Alt-Neu-Alt-Neu-Roundtrip, 10k-Backup/Restore/Retention), `CanonicalObservationWriteContractTest`, `BackupRestoreParityInstrumentedTest`, `VirtualTrackerEndToEnd/UiPath`. | **Kein produktiver Aufrufer in `app/src/main`/debug** (nur `androidTest`) → P1-2; Welle 15B/DECISION_REQUEST; AP07.01/AP11.5 bleiben offen |
| **S2** Vendor-Provenienz/Metadaten-Schema | **Schema/Reader/Backup/Validierung implementiert; produktiver Schreibpfad/UI offen** | Additive Tabelle `generic_observation_provenance` (PK + FK `ON DELETE CASCADE` auf `observations`, additive Migration ohne Backfill, `user_version` bleibt 12), Backup v21; `GenericObservationSourceKind`; Observation+Provenienz atomar, `IdentityConflict(PROVENANCE)`; FK-Cascade bei Löschung/Retention/Rollup/Reset; Welle 15A (#1344): unbekanntes/fehlendes/leeres/Whitespace-Protokoll ehrlich als `NULL` modelliert (keine erfundene Metadaten, keine Konvertierungs-Exception, bekannte Herkunft bleibt), Store/Repository/Backup normalisieren konsistent, FIT-/Generic-Sample-ID-Überlappung wird im Store typisiert abgewiesen, vollständige Schema-Prüfung (Spalten/Typen/PK/FK-CASCADE/CHECKs/Index) über read-only `sqlite_master`-Query, DDL nur bei fehlender Tabelle unter fairem Gate, inkompatible Tabellen fail-closed ohne destruktive Auto-Reparatur. Tests `GenericObservationProvenanceInstrumentedTest`, `GenericObservationProvenanceMeasurementInstrumentedTest`, `CanonicalObservationStoreInstrumentedTest` (Alt-/Konflikt-/Backup-Roundtrips), `BackupRestoreParityInstrumentedTest`; 10k-Messung `backupMs=1460,3 validateMs=1749,3 restoreMs=1146,5 retentionMs=70,7 archiveBytes=154182 removed=10000` (L3-Review `51551654293`, erster Lauf `752,8/948,0/609,7/45,1` je nach Fixture; synthetisch/ohne Hardware). | Produktiver Store-/Schreibpfad fehlt (P1-2); generische UI nicht produktiv erreichbar (P1-3), Schlaf-UI-Herkunftsetikett offen (P2-2) → Welle 15B/DECISION_REQUEST |
| **S7** Close-Fehler-Recovery-Gate | **Software/Emulator gehärtet; Hardware/weitere Crash-Semantik offen** | `CirqaDatabaseEventLineStore` bleibt bei physischem Close-Fehler `FAILED` fail-closed (keine Appends/Reopen/falscher Close-Erfolg); `CirqaContinuousRecordingService` hält `writerLease` absichtlich, persistiert Gate/Diagnostik und startet nicht automatisch neu; Welle 15A (#1345): expliziter Start löscht Gate+Diagnose erst nach erfolgreicher Writer-Lease-/Store-Initialisierung, fehlgeschlagene Lease-Übernahme/Store-Initialisierung erhält Gate+Diagnose; vorab persistierter Session-Sicherheitsmarker (Session-ID/Prozess-Token) blockiert automatische Starts nach Prozessneustart auch bei gleichzeitigem SharedPreferences-Commit-Fehler; Totalausfall bleibt in-process fail-closed ohne erfundene Persistenzgarantie. Tests `RecorderStorageRecoveryGateTest`, `CirqaRecorderControlsViewTest`, `CirqaRecorderQueueIntegrationTest` (gehaltene Lease/Store-Fehler/explizite Recovery), `RecorderProcessCrashInstrumentedTest` (echte SIGKILL-Prozessneustarts inkl. Close+Prefs-Fehler), Lifecycle-/Queue-Tests. | Weitere Crash-Recovery-Semantik (z. B. wiederholte Persistenzfehler/Recovery-Konflikte) = DECISION_REQUEST; AP06.07 Hardware/Energie gesperrt (S8); keine Lease-Freigabe/Auto-Neustart |
| **S3** Storage-gepinnter Snapshot/`snapshotVersion` | **bewusst als Architekturgrenze (`FINAL_UNPINNED`)** | `snapshotVersion=null`, keine künstliche Version, kein Transaktions-/Snapshot-/Schema-Umbau. | Kein Umbau ohne neue Owner-Freigabe |
| **S4** Generische IMPORT-UI/Produktivpfad | **nicht erfüllt (produktive Geräteauswahl-UI und Schlaf-Herkunft offen)** | Isolierte UI-/Adaptertests (`GenericDeviceUiIntegrationInstrumentedTest`, `VirtualTrackerUiPathInstrumentedTest`) belegen Render-/Projektionspfade mit Testdaten; `MeasurementDeviceSelectionStore.select/clear` hat keinen produktiven UI-Aufrufer; `DatabaseSleepStageReadPort` verwirft Herkunft/Qualität, `DashboardOverviewView` zeigt weiter `sleep_band_title` „Schlafstufen vom Band (FIT)“. | P1-3/P2-2: Welle 15B/DECISION_REQUEST; Matrix nicht länger als „erfüllt“ führen |
| **S5** TrendCache Option B | **erfüllt (Welle 13B, Owner-Freigabe 23.12.2026)** | Generation/Refresh-Sequenz, `storeIfCurrent`/`acceptIfCurrent`, Invalidierung nur nach erfolgreichen Commits, keine globale Invalidierung; `TrendCacheProductionGenerationTest`, `CacheInvalidationExpansionTest`, `TrendCardRetentionMeasurementInstrumentedTest`. | Keine Änderung in 15A |
| **S6** FitHistory-Typisierung/Paging | **erfüllt (Welle 12/13C; Welle 15A P1-1 behoben)** | Typisierte Contracts/Pager; `DatabaseFitHistoryReadPort.readTyped` filtert in Welle 15A ausschließlich `source=FIT` (FIT/GENERIC/UNATTRIBUTED im selben Fenster gemischt reproduziert in `51551654293`, Regression übernommen), Paging/Cursor/Truncation/Metadaten und reduzierter CIRQA-Read unverändert. | Keine neue Schema-/Transaktionsänderung |
| **Q1** Messqualitätsvertrag | **erfüllt (Welle 13C)** | `MeasurementAnalysisContract`, `INVALID_TIME`/`UNATTESTED`-Regeln, Golden-Tests; keine erfundenen Qualitäten. | — |
| **S8/AP06.07** Hardware/Energie | **Hardwarevalidierung erforderlich/gesperrt** | Nur Plan `R1_HARDWARE_ACCEPTANCE_PLAN.md`; keine Geräte-/Lease-/Energiebehauptung in Welle 15A. | Owner-Freigabe + exklusive Geräte-Lease; Release #1204 gesperrt |

- **Schema-Kompatibilitätsgrenze:** Vor Welle 15A erzeugte `generic_observation_provenance`-Tabellen (Protokoll
  `NOT NULL`, alter CHECK ohne Trim/Nullable-Optionalfelder) lehnt die strikte Validierung **fail-closed** ab; keine
  destruktive Auto-Reparatur, keine weitere Migration ohne DECISION_REQUEST/Owner-Freigabe. Alt-Schema-12-Datenbanken
  ohne Tabelle werden additiv mit dem neuen Schema ergänzt. Backup v21 mit nonblank Protokoll bleibt kompatibel; ein
  Backup mit unbekanntem Protokoll (`null`) setzt die neue Parser-/Schema-Fassung voraus.

## Korrigierte Mess-/Evidenzangaben
- **Testzahlen:** `CanonicalObservationStoreInstrumentedTest` hatte im FULL `51498517516` tatsächlich **13** Tests
  (10 Basis + 3 S2-Provenienz), nicht 10; der unabhängige L3-Reviewbranch `9889bb38` hatte 19 Tests mit 3 absichtlichen
  Soll-Verletzungen (`51551654293`: P1-1 FIT-Mix, P2-1 Schema-FK, P1-4 COMMIT-Klassifikation; positive Alt-/Neu-/
  10k-Backup-Roundtrips). `GenericObservationProvenanceInstrumentedTest` 4/0 im FULL `51498517516`; `BackupRestoreParity` 5/0.
- **Abweichende Laufwerte:** Die älteren FULL-/Review-Werte (`51491796974`, 10k/100k-S2) bleiben als historische Evidenz
  stehen; der finale Welle-14-L3-FULL `51498517516` nennt u. a. `baselineInsertMs=171,0/1590,0`,
  `provenanceInsertMs=196,7/1994,8`, `latestQueryMs=18,46/114,08`, `backupMs=930,3/9684,1`,
  `TrendCache coldMedianMs=74,663/P95=136,439`, `TREND_CACHE_SQLITE_READ_COST medianMs=13,265/p95=19,906`.
  Keine Widerspruchsbehauptung: unterschiedliche Läufe/Softwarestände, hier nur Zuordnung korrigiert.
- **Welle-15A-Evidenz (Feature-Main `a28438a4df51ed72ff09d445c20f578ce51361ef`):**
  - **#1343 Q1/Q2** (`server/wave15a-q12-fit-commit`, alter Head `dac713d3cd10517f0f010dcfcda026e4c99a9307`, finaler
    Head `9bd22b41e6331af26e40c605b803fc1c3c3c8a6d`, Merge `0d14cf1aa96d3490c9fc631d052c7fc51a2829c1`):
    CLOUD-Targeted `51599043217` (CanonicalObservationStore) success; gezielter ProcessCrash-Nachweis `51604720987`
    success (erster FULL `51600615396` scheiterte nur an einem bestehenden Child-Start-Timeout
    `Crash-test child did not publish atomic PID marker within 30s`); FULL auf exakt finalem Head `51612357983`
    **XML 574/0/0/6**, `CanonicalObservationStoreInstrumentedTest` 17/0. PR-Pflichtchecks success.
  - **#1344 Q3/Q4** (`server/wave15a-q34-provenance-schema`, alter Head `3ada54e4c82becd5771d17cfda907d7bbb534951`,
    finaler Head `ca5dd7b700f47bc2a013409d3a76abe6e098a2a8`, Merge `a28438a4df51ed72ff09d445c20f578ce51361ef`):
    Targeted `51602033516` (CanonicalObservationStore) und `51602107544` (GenericObservationProvenance) success;
    FULL auf altem Head `51606969463` **XML 577/0/0/6**; kombinierter Q12+Q34-Targeted `51613206831` success; finaler
    Head nach Q5-Integration Targeted `51617604962` success; PR-Pflichtchecks success. Enthält Alt-Schema→Neu→Alt→Neu-
    Roundtrip ohne Waisen, 10k-Backup/Restore/Retention, inkompatible Schema-Varianten fail-closed ohne Auto-Reparatur,
    paralleles Helper-Open, Unknown-Protocol/Whitespace-Normalisierung, FIT-Sample-ID-Überlappungsschutz im Store.
  - **#1345 Q5** (`server/wave15a-q5-recovery-gate`, Head `17385b3a111b40742324ae02a97a6381211e7e9a` +
    finaler Merge-Head `049b18fa76563b43cb24c5f421ca8b79e276cd07`, Merge
    `1e879998060086dc9a3cdebb7cd347d504cee21e`): Targeted `51607220133` (CirqaRecorderQueueIntegrationTest XML
    14/0/0/0) und `51608947768` (RecorderProcessCrashInstrumentedTest XML 5/0/0, inkl. kombiniertem
    Close-/Prefs-Fehler-/SIGKILL-/Prozessneustart-Fall) success; FULL auf `17385b3a` **XML 571/0/0/6**; finaler
    Head Targeted `51615707864` success (Queue-Klasse); PR-Pflichtchecks success.
  - **#1346 Q6** (`server/wave15a-q6-writegate`, Head `8a55ee35549d6b6b46046d68c1e98d9552d9823a`, Merge
    `e3c1ebd6ad9d1369bc71911af622e4fe1498692c`): Targeted `51608943532` XML 2/0/0/0; Mixed-Load 10.000 Angebote:
    accepted 9107, rejected 893, persisted 9107, failed 0, duplicates 0, maxQueue/peak 64, wait P50/P95/P99/max
    0,33/10,94/93,49/195,44 ms, write P50/P95/P99/max 0,12/1,06/1,31/189,66 ms, History 400 inserted/1 duplicate,
    FIT 250, Retention 40, Backup 300 Events/13.759 B/183,23 ms (`scope=synthetic_sqlite_no_hardware_no_energy`);
    PR-Pflichtchecks success.
  - **Doku-PR:** dieser Abschluss-PR korrigiert die verbliebenen Architektur-/Abnahmedokumente auf den finalen
    Feature-Main `a28438a4`; der finale Main-FULL nach diesem Merge wird im Research-#31-Abschlussbericht und in
    `MEMORY.md`/`TASKS.md`/`KNOWLEDGE.md`/Session-Doku mit Run-ID/XML geführt. **#1341 ist extern auf CLOSED gesetzt**,
    bleibt fachlich bis Release-Abnahme Blocker; neue WriteGate-Risiken wurden dort dokumentiert. Kein
    Release/Hardware/Produktiv-DB-Eingriff.

## Welle-15B-Nachtrag (Statuskorrektur)
- **S1/S2 produktiv:** `DatabaseCanonicalObservationStore` ist über `WearableCanonicalSession` in Live-/History-Pfaden
  produktiv erreichbar (PR #1348; Tests `WearableCanonicalIntegrationInstrumentedTest` Targeted `51649372091`, Q5-E2E).
  R1-Event-/FIT-Pfade und S3-`FINAL_UNPINNED` bleiben unverändert.
- **S4 produktiv:** Geräteauswahl-UI in `PersonalSettings` (PR #1350; `PersonalSettingsDialogTest` `51646088979`),
  Schlaf-Herkunft/-Qualität in Read-Port/UI (`DatabaseSleepStageReadPortTest` `51647817275`,
  `DashboardOverviewViewTest` `51647375509`); Q5-E2E belegt Alpha/Beta über Produktivschicht/UI/Backup-Restore.
- **Q0-Kompatibilität:** Welle-13C-Provenienztabellen bleiben fail-closed; Regressionstests (PR #1349, Targeted
  `51647355950`) mit DDL aus echtem alten APK und Parser-Literal-`null`-Befund; sicherer Migrations-/Backup-v22-Entwurf
  in `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md` — **Owner-Entscheidung erforderlich**, keine Migration umgesetzt.
- **Q6:** Realistisches WriteGate-Lastprofil und Interaktionstest produktiver kanonischer Writes mit WriteGate/
  Recovery-Gate (PR #1351) ohne Queue-/Retry-/Timeout-Erhöhung.
- **Offen:** #1199/#1200/#496 bleiben OPEN; #1341 formal CLOSED, fachlich weiter Release-Blocker; S8/AP06.07 Hardware/
  Lease gesperrt; #1204 kein Release. Keine Hardware-/Produktions-DB-Aktion.

## Welle-15B.1-Nachtrag (A2-Migration, Backup v22, Q3–Q7 auf Basis `5e986cb3`)
- **Q1/A2-Migration:** Owner-Freigabe umgesetzt; nur exakter Welle-13C-Fingerprint (`79045c88`) wird unter fairem
  WriteGate/Recheck in einer Transaktion migriert (Zeilen-/Wertparität, `foreign_key_check`, Schema-Recheck,
  Originalerhalt bei Fehlern; Whitespace-only in 5 Feldern via `isBlank`→NULL; führende/nachfolgende Leerzeichen
  verbatim; Diagnosezähler ohne personenbezogene Daten). Unbekannte Schemata bleiben fail-closed; Wiederöffnen ohne DDL;
  realer alter DB-Fixture aus `79045c88` (im alten Build erzeugt) migriert erfolgreich; SIGKILL nach Copy vor Commit
  rollt zurück und Wiederholung migriert. Kein Altprovenienz-Export, keine unkontrollierte Downgrade-Reparatur.
  Targeted API-35 `51687051254` (Head `0c45f78b`) und `51688502464` (finaler Head `72c7936e`): jeweils 18/0/0/0;
  PR-Checks `51687058145`/`51687058130`/`51687058133` grün; Merge `8d9cc20c7acdd993c67a602f949ffdf12d101803`.
- **Q2/Backup v22:** Manifest 22 (gleiche Einträge wie v21); v20→UNATTRIBUTED, v21/v22 lesbar/restaurierbar; JSON-null
  vs Literal `"null"` erhalten; echte v20- und v21-Altarchive aus alten Builds (`2d197cd1`, `79045c88`) als Assets;
  alter Build lehnt v22 vor Parser/Datenmutation ab (API-35-Nachweis).
- **Q3/Q4:** Live-Outcomes/Exceptions observer-unabhängig counters-only diagnostiziert (keine Werte/IDs/Texte),
  `cirqa.service.*` nicht als Speicherfehler; History-Puffer 100.000, typisierter Overflow, Pending-Clear, Cancel vor
  Commit atomar, laufender Commit echtes Ergebnis, Observer/Listener außerhalb Locks, Großmengen-/Race-Tests.
  Targeted API-35 `51683367827` (Head `77e8625c`): 11/0/0/0; `CANONICAL_HISTORY_LOAD records=5000 elapsedMs=934
  heapDeltaBytes=14196768 maxLimit=100000`; PR-Checks `51683373829`/`51683373770`/`51683373842` grün; Merge
  `dc0585d36e0a4097587a5d9c52ee7521cce2a8ea`.
- **Q5:** Gerätedirectory trennt gespeichert/registriert/gefunden, Verbindung/Capabilities/Quellzustände/stale;
  Discovery-/DB-Fehler nicht als Abwesenheit; UI asynchron, 4 Sprachen; CIRQA-Default/Cache/Persistenz erhalten.
  Targeted API-35 `51684781783` (Head `e9f63f1a`): 10/0/0/0; PR-Checks `51684787339`/`51684787381`/`51684791818`
  grün; Merge `9d2a8bc44ccd699a2fe183d1b4727c9ee0732d9c`.
- **Q6/Q7:** Ehrlicher Produktiv-Audit: kanonische Schicht erreichbar, aber reale CIRQA-Events (`cirqa.service.*`,
  Pair, History ohne Measurement) werden übersprungen → produktiv derzeit 0 kanonische Generic-Zeilen; nur Test-/
  Virtuelladapter persistieren. R1/FIT/Recovery/WriteGate/Queue/Retry/Timeout unverändert; Last-/Regressionstests und
  finale Run-IDs im Abschlussbericht. #1199/#1200/#496 bleiben OPEN; #1341 formal CLOSED/fachlich Release-Blocker;
  S8/AP06.07 und Release #1204 bleiben gesperrt.
