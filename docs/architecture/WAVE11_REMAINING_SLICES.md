# Endliche Liste verbleibender Implementierungsslices nach Welle 11 (historische Planungsliste, 23.12.2026)

> **Historisch: Status in der Tabelle = Stand nach Welle 11.** Die dort genannten offenen Freigaben/Entscheidungen
> sind überholt. Aktueller Stand (Welle 15B.1/16A): **S1** (Option C+B, getrennte Verträge/Commit-Härtung, produktiv
> erreichbar über Welle 15B; reale CIRQA-Persistenz weiter 0), **S2** (Provenienz/Backup v22/A2-Migration),
> **S4** (Produktiv-UI/Geräteauswahl/Schlaf-Herkunft), **S5** (TrendCache Option B), **S6** (FitHistory-Typisierung)
> und **S7** (Close-/Recovery-Gate) sind umgesetzt; **S3** ist bewusst als `FINAL_UNPINNED` entschieden; **S8/AP06.07**
> bleibt Hardware-/Lease-blockiert. Maßgeblich: `AP_ACCEPTANCE_MATRIX.md`; fünf getrennte Stufen in
> `DATA_FLOW_COMPARISON.md` (Q6-Audit). **Welle 16D (25.12.2026):** S1/S2 bleiben gemäß Owner-Freigaben umgesetzt;
> Session-/Recorder-Lifecycle, Diagnose, Tagesgrenzen und Verträge wurden nach der unabhängigen 16C-Prüfung gehärtet;
> reale CIRQA-konische Persistenz bleibt **0 Zeilen**; S8/AP06.07 Hardware und #1204 bleiben gesperrt.

Jeder Slice ist abschließend; es werden keine neuen Architekturwünsche angehängt.

| ID | Ziel | Betroffene Dateien | Akzeptanzkriterien | Testnachweise | Abhängigkeiten / Freigabe |
|---|---|---|---|---|---|
| S1 | Kanonischer Write-Vertrag nach Owner-Entscheidung | `DatabaseCanonicalObservationStore.kt`, `CanonicalObservation.kt`, `*Canonical*Test.kt` | Exakte Duplikate idempotent; abweichender Wert/Einheit/Empfangszeit innerhalb/gegen bestehende Zeile wird vor Commit als typisierter Konflikt abgelehnt (Rollback); fehlende Sample-ID-Regel entschieden; Batch-Transaktionsgrenze bestätigt oder entfernt; kein Statement-Leak | SQLite-Instrumentierungstests Konflikt Rollback + JVM-Klassifikation + gezielter API-35 | DECISION_REQUEST `CANONICAL_OBSERVATION_STORE_REVIEW.md` Option B/C + R1/Transaktions-Owner-Freigabe |
| S2 | Vendor-Provenienz-/Metadaten-Schema (nur falls B gewählt) | `CirqaDatabase.kt`, `CanonicalObservation.kt`, `DatabaseBackup.kt`, Codecs/Validator, neue Tests | Additive nullable generische Provenienz (vendor/protocol/decoder/sourceKind/quality/timeBasis) + Metadaten; FIT-Pfad unverändert; Backup/Restore/Migration exakt; keine erfundene FIT-Qualität | JVM-/SQLite-/Backup-Paritätstests + FULL | DECISION_REQUEST `PROVENANCE_LOSS_AND_BACKUP_DECISION.md` + Schema-/Migrations-Owner-Freigabe |
| S3 | `snapshotVersion` / konsistenter Mehrseiten-Stand | `HistoricalObservationQueryPort.kt`, `HistoricalObservationRepository.kt`, `UnifiedMeasurements.kt` | Entscheidung, ob ein storage-gepinnter Snapshot nötig ist; falls ja transaktionale/versionierte Query ohne künstliche Version; falls nein `FINAL_UNPINNED`-Dokumentation als endgültiger Vertrag | Paging-/Snapshot-Vertragstests + SQLite-Parität | Owner-Entscheidung Transaktions-/Snapshot-Semantik; keine Änderung ohne Freigabe |
| S4 | Generische Dashboard-/Sleep-/Trend-Origin-Politik | `CirqaDashboardReader.kt`, `DatabaseDashboardSummaryReadPort.kt`, `DatabaseSleepStageReadPort.kt`, `DatabaseTrendCardReadPort.kt`, `UNIVERSAL_UI_PATH_REVIEW.md` | Entscheidung, ob unprovenanzierte `IMPORT`-Zeilen im Dashboard/Schlaf/Trend sichtbar werden; bei Ja Port-Erweiterung mit Golden-Parität aller bestehenden CIRQA-Anzeigen; keine virtuelle Sonder-UI | Bestehende Golden-/View-Tests + neue API-35-UI-Tests Alpha/Beta | DECISION_REQUEST D2 (fachliche Anzeige-/Origin-Priorität) |
| S5 | TrendCache-Retention-Invalidierung nach Commit | `TrendCardView.kt` (`TrendCache`, `TrendCardView.load`), `AggregationMaintenance.kt`, `TrendCardDataLoader.kt`, Tests | Generation/Token gegen Stale-Re-Store; nur erfolgreicher Retention-/Rollup-Commit invalidiert gezielt; Rollback/Fehler nicht; ein Refresh pro Invalidierung; Messung auf Gerät vor Rollout | JVM Race-/Call-Count-Tests + API-35 SQLite-Messung + FULL | Owner-Freigabe Semantik B + Geräte-/Energie-Messung |
| S6 | FitHistory-Qualitäts-/Provenienztypisierung (Vertragsergänzung) | `wearable-cirqa/.../FitHistoryReadPort.kt`, `DatabaseFitHistoryReadPort.kt`, Tests | Jede FitHistory-Zeile trägt explizit verfügbare Qualität/Provenienz/Zeitbasis-Metadaten (Availability statt Erfindung); bestehende Anzeige golden-parität | Vertrags-/SQLite-Paritätstests | Keine Schemaänderung; auf S2/S3 abgestimmt |
| S7 | R1 Close-Fehler Diagnose/Recovery-Gate (optional) | `CirqaContinuousRecordingService.kt`, `CirqaDatabaseEventLineStore.kt`, Tests | Entscheidung zu sichtbarer Close-Fehlerdiagnose und `RecorderStorageRecoveryGate.require()` bei dauerhaftem Close-Fehler; Lease bleibt fail-closed; klare Nutzer-/Logmeldung | JVM-Lifecycle-/Fehler-/Restore-Tests + gezielter API-35 | DECISION_REQUEST `R1_CLOSE_FAILURE_REVIEW.md`; keine Persistenz-/Batch-Änderung |
| S8 | AP06.07 Hardware-/Energieabnahme R1 | kein Code; `R1_HARDWARE_ACCEPTANCE_PLAN.md` | ABBA-Dauer-/Mischlast, Reconnect, Restore/Reset, CPU/PSS/WAL/Akku; reale Gerätebeobachtungen und Störfaktoren | Geräteprotokoll + Messreihen | Owner-Freigabe + exklusive Geräte-Lease; bis dahin **blockiert** |

Nicht in der Liste: weitere kosmetische Zerlegung von `CirqaDatabase`, zweite DB, neue UI-Ideen, pauschale globale
Cache-Invalidierung, Schemaänderung ohne Owner-Freigabe, Batch-Transaktionen im Recorder.

## Aktueller Status der historischen Slices (Welle 15B.1/16A)
- **S1:** umgesetzt (getrennte Live-/History-Verträge, atomarer Rollback, ehrliche COMMIT-Fehler, produktiv erreichbar;
  tatsächliche CIRQA-konische Persistenz **0**, Q6).
- **S2:** umgesetzt (additive generische Provenienz, Backup v22, genehmigte A2-Migration nur des exakten
  Welle-13C-Fingerprints, P1-15C-1-Dependency-Guard, Unicode-/Restore-Grenzen, ehrliche Migrationsdiagnose).
- **S3:** entschieden `FINAL_UNPINNED`/`snapshotVersion=null`; keine Transaktions-/Snapshot-/Schemaänderung.
- **S4:** umgesetzt (produktive Geräteauswahl-UI/Read-Pfade, Herkunft/Qualität; Auswahl-Commit asynchron/offscreen).
- **S5:** umgesetzt (TrendCache-Generation/Sequenz, gezielte Invalidierung nach erfolgreichen Commits).
- **S6:** umgesetzt (FitHistory-Typisierung/Paging-Grenzen).
- **S7:** umgesetzt (Recovery-Gate/Session-Marker/Close fail-closed; AP06.07 Hardware bleibt gesperrt).
- **S8:** blockiert (Hardware-/Energieabnahme, Owner-Freigabe + exklusive Lease).
