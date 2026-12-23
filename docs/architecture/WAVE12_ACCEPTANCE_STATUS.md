# Welle-12-Abschlussstatus (23.12.2026)

Basis `623462b4df05322513f398d0e2f4801b748bd99f` (Welle 11, FULL `51374037424`, 540/0/0/6).
Welle-12-PRs: #1327 (globale Analysevertrags-Integration + Paging), #1328 (FitHistory-Typisierung), #1329
(Entscheidungsvorlagen/Test-Spezifikationen/AP-Update). Keine Schema-/Migrations-/Hardware-/Produktions-DB-/Release-
Aktion; keine Batch-Transaktionen im Recorder.

## S1–S8 — eindeutiger Status
| Slice | Status | Konkreter Nachweis / Restarbeit | Freigabe |
|---|---|---|---|
| S1 Kanonischer Store (Konflikt/Tx) | **Vertrag vorbereitet; Owner-Entscheidung erforderlich** | `CanonicalObservationWriteContract` + JVM-Tests + `S1_CANONICAL_STORE_WRITE_CONTRACT.md` (Option C empfohlen, B für History, A Einzel-Autocommit; keine Store-Umstellung) | Owner S1 |
| S2 Vendor-Provenienz/Metadaten | **Entscheidungsvorlage erstellt; Owner-Entscheidung erforderlich** | `S2_VENDOR_PROVENANCE_DECISION.md` (additive nullable Tabelle/Migration/Backup/DB-Kosten, Status quo A) | Owner/Schema/Migration |
| S3 Konsistente Snapshots | **Entscheidungsvorlage erstellt; Owner-Entscheidung erforderlich** | `S3_SNAPSHOT_CONSISTENCY_DECISION.md` (A FINAL_UNPINNED beibehalten; B Read-Handle; C Manifest) | Owner/Transaktion |
| S4 Generische Reader im Dashboard/Schlaf/Trend | **Integrationsmatrix + isolierte Tests; Owner-Entscheidung erforderlich** | `S4_GENERIC_READER_INTEGRATION_MATRIX.md`; `VirtualTrackerUiPathInstrumentedTest` belegt History/Sleep-Domain/Trend-Loader/Sport/Dashboard-Modell; Default-Reader unverändert; keine Sonder-UI | Owner S4 |
| S5 TrendCache-Invalidierung | **Test-Spezifikation Option B vorbereitet; Owner-Entscheidung erforderlich** | `TrendCacheGenerationSpecTest` (Cache + UI-Delivery-Generation), `TREND_CACHE_RETENTION_DECISION.md`; SQLite-Messung 11,784 ms/JVM 16,65 ms; keine Produktionsänderung | Owner S5 |
| S6 FitHistory-Typisierung | **erfüllt** | `FitHistoryTypedWindowSnapshot`/`readTyped`/`FitHistoryReader.readTyped`; `FIT_HISTORY_TYPING.md`; JVM-/SQLite-/Backup-Parität; reduzierte `ProjectionPoint`/`read()` unverändert | freigegeben #1328 |
| S7 R1 Close-Fehler-Recovery | **Entscheidungsvorlage erstellt; keine neue Recovery-Semantik; Owner-Entscheidung erforderlich** | `S7_R1_CLOSE_RECOVERY_DECISION.md`; fail-closed/Lease-Hold/Interrupt-Waiter-Tests unverändert; Option B/C nur nach Freigabe | Owner S7 |
| S8 Hardwareabnahme AP06.07 | **Hardwarevalidierung erforderlich; blockiert** | `R1_HARDWARE_ACCEPTANCE_PLAN.md` um Welle-12-Stand ergänzt; keine Geräteverbindung/Produktions-DB/Release | Owner + exklusive Lease |

## Abgeschlossene AP-Unterkriterien (unverändert erfüllt, nicht wieder geöffnet)
- AP07.01 Read-Ports/DTOs (Produktiv-Write-Entscheidung S1 offen).
- AP07.02 typisierte Query-Verträge + explizite Snapshot-Zustände **+ FitHistory-Typisierung S6 jetzt erfüllt**
  (gepinnter Snapshot S3, Vendor-Schema S2 offen).
- AP07.03 reine Domain/Adapter/Paging-Guards; AP07.04 FIT/Backup/Reset-Invalidierung + Ports (Retention S5 offen);
  AP07.05 zentrale MetricCatalog + in den generischen Sportpfad integrierter Einheiten-/Qualitätsvertrag (Q1 offen);
  AP07.06 A-Consumer/Delegation; AP07.07 Fake/SQLite/Backup-Parität (S2/Hardware offen).
- AP11.5 Storage-/R1-Kapselung (S1-Produktivfreigabe offen); **AP11.6 reine Analysekerne erfüllt**;
  AP11.7 Tracker/UI-Pfade/Backup (S4/S2 offen); AP11.8 Modulgrenzen/Architekturtests erfüllt (Hardware/#1204 offen).
- AP06.03 R1 software-/emulatorisch erfüllt; AP06.07 Hardware offen.

## Verbleibende konkrete Abschlussarbeiten
1. Owner-Entscheidungen S1/S2/S3/S4/S5/S7 einholen; S8 nur mit Lease.
2. Danach je nach Beschluss: S1 Vertrag verdrahten (Konfliktfail+Rollback/Quelle getrennt), S5 Generation in Cache+UI,
   S4 Reader-Policy + Golden-Parität, S2/S3 nur mit Schema-/Transaktionsfreigabe, S7 Diagnose/Recovery minimal.
3. Keine weiteren übergeordneten Arbeitspakete; Abschluss der bestehenden Liste S1–S8.

## Testnachweise Welle 12 (exakte Head-/API-35-/FULL-Angaben werden im Research-/Session-Abschluss ergänzt)
- #1327 lokal `:wearable-core:test :sportanalysis:test :app:compileDebugAndroidTestKotlin` PASS (inkl. 121 Core-Tests,
  11 Sportanalysis-Tests mit `SportSpeedUnitNormalizationTest`); Paging-/Qualitätstests; targeted API-35 ausstehend.
- #1328 lokal `FitHistoryTypedContractTest` + AndroidTest-Compile PASS; targeted `DatabaseFitHistoryReadPortTest` und
  `BackupRestoreParityInstrumentedTest` ausstehend.
- #1329 JVM `CanonicalObservationWriteContractTest`, `TrendCacheGenerationSpecTest`; targeted/finaler FULL ausstehend.
