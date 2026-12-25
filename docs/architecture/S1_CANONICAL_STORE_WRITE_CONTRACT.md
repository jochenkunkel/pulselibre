# S1: Typisierte Schreibergebnisse und Transaktionsoptionen (Welle 12, 23.12.2026; Umsetzung bis Welle 16D)

Status: **Owner-Entscheidung 23.12.2026: Option C+B freigegeben und in Welle 13C umgesetzt; Welle 15B hat den Store
über `WearableAdapters.openCanonicalSession` produktiv erreichbar gemacht (Live/History), Welle 16A hat Diagnose/
History-Pfad stabilisiert; Welle 16D (nach 16C-Review) härtet Recorder-/Session-Lifecycle, Diagnose-Klassifikation,
begrenzte Retries und `appendAtomic`-Helper-Retire-Sichtbarkeit.** `DatabaseCanonicalObservationStore` implementiert getrennte
`CanonicalObservationLiveWritePort`- und `CanonicalObservationHistoryWritePort`-Verträge mit echten
SQLite-Ergebnissen, atomarem History-Rollback und unverändertem R1-Live-Recorder. Der frühere test-only-Zustand
(`INSERT OR IGNORE` + Batch-Tx; siehe `CANONICAL_OBSERVATION_STORE_REVIEW.md`) ist überholt; die Store-Implementierung
klassifiziert vor normalem `INSERT` und rollt History-Importe bei Konflikt/Invalid/Cancel/SQLite-/Commitfehler
vollständig zurück. **Ehrliche Grenze (Q6):** Der produktive CIRQA-Adapter erzeugt derzeit keine akzeptierten
kanonischen Beobachtungen; reale CIRQA-konische Persistenz ist **0 Zeilen** (nur virtuelle/Testadapter belegen
kanonische Zeilen; R1-Event-/FIT-Pfad bleibt produktiv).

## Vertrag (Welle-12-Entwurf; in Welle 13C/15B umgesetzt, historische Optionsdiskussion unten)
`CanonicalObservationWriteContract` (in `wearable-core`, Android-/SQLite-frei) und
`DatabaseCanonicalObservationStore` (App-Adapter, seit Welle 15B über `WearableAdapters.openCanonicalSession` in
Live/History erreichbar; ohne realen CIRQA-konischen Datenpfad):
- Ergebnis **je Beobachtung**: `Inserted`, `IdenticalDuplicate`, `IdentityConflict(record, existing, differingFields)`,
  `Invalid(index, record, reason)`, `StorageFailure(index, operation)`;
- `CanonicalObservationWriteReport` gruppiert die Liste und liefert Zähler + `wouldRequireRollback` (für Option B).
- Identität bleibt `(deviceId, metric, measuredAtEpochMillis, sampleId)`; identische Wiederholung vergleicht
  Wert-Bits, Einheit und Empfangszeit; jede Abweichung ist ein Konflikt, kein stilles Duplikat; der erste Record
  bleibt als `existing` Referenz erhalten und wird nie überschrieben.
- Fehlende Sample-ID: Standard `requireSampleId=false` bildet das bestehende Blank-Key-Verhalten ab; mit
  `requireSampleId=true` wird sie explizit `Invalid("missing sample ID")`. Welche Regel produktiv gilt, ist Owner-Sache.
- Fehlende Zeit/NaN/Inf/leere Einheit/negative Zeit sind `Invalid`; technische DB-Fehler sind separat `StorageFailure`.
- Tests: `CanonicalObservationWriteContractTest` (JVM, bestehende/neue Konflikte, Intra-Import-Widersprüche,
  leere Sample-ID, StorageFailure); Welle 16A ergänzt History-/Diagnose-/WriteGate-Regressionen (siehe
  `DATA_FLOW_COMPARISON.md`/Abschlussbericht).

## Geprüfte Optionen am tatsächlichen Code (historische Entscheidungsgrundlage Welle 12)
### A) Einzel-Autocommit mit typisiertem Ergebnis je Beobachtung
- Vorteil: größtmögliche Nähe zu bestehenden Einzel-Inserts; Teilfortschritt ist sichtbar; kein Batch-Rollback nötig;
  einfach mit `INSERT OR IGNORE` + anschließendem SELECT/Ergebnis pro Record kombinierbar.
- Nachteil: bei einem Import sind nur Teilmengen persistiert; Wiederaufnahme braucht Idempotenz (die exakte
  Wiederholung ist `IdenticalDuplicate`, Konflikt bleibt Blockade). Konflikt innerhalb eines Imports würde je nach
  Reihenfolge Teilfortschritt hinterlassen; bestehende Batch-Transaktion müsste entfallen (nicht R1-autorisiert).

### B) Atomarer History-Import mit vollständigem Konflikt-Rollback
- Vorteil: ein Import ist ganz oder gar nicht sichtbar; Widersprüche rollen alle Zeilen zurück; passt zur bestehenden
  Transaktionsklammer des Stores und zur Fit-Committer-Importarchitektur (ein Commit pro Datei/Import).
- Nachteil: große Batches halten eine Schreibtransaktion; bei Konflikt muss der komplette Import wiederholt/bereinigt
  werden; bleibt eine **neue Batch-Transaktionsgrenze**, die ausdrücklich freigegeben werden muss. Teilfortschritt ist
  bewusst `0`, StorageFailure rollt ebenfalls alles zurück.
### C) Fachlich getrennte Live- und History-Schreibverträge
- Vorteil: Live-Pfad (R1, bestehende Queue, Einzelereignisse, Bestätigung) und History-/Batch-Import (FIT/Generika)
  bekommen getrennte, explizit definierte Semantik; verhindert Vermischung von R1-Freigabe und History-Batch-Tx;
  passt zu getrennten Fehler-/Retry-Anforderungen.
- Nachteil: zwei Verträge/Adapter und klare Zuordnung je Quelle nötig; gemeinsame `observations`-Tabelle bleibt, aber
  Konflikt-/Durability-Regeln müssen pro Pfad dokumentiert und getestet werden.

## Empfehlung zur Owner-Entscheidung (historisch; Option C+B wurde am 23.12.2026 freigegeben)
Option **C** als Zielarchitektur (getrennte Live-/History-Semantik) mit typisierten Ergebnissen nach Vertrag; für
History-Import Option B (atomarer Rollback bei Konflikt) und für Live weiterhin R1-Einzelbestätigung. Keine
Store-/Transaktionsänderung vor ausdrücklicher Freigabe; der reine Vertrag kann danach ohne API-Bruch verdrahtet werden.

## Umsetzung Welle 13C
- **Getrennte Verträge:** `CanonicalObservationLiveWritePort.appendOne()` (eine Beobachtung, Autocommit; bei
  optionaler generischer Provenienz gemeinsamer Observation+Provenance-Commit) und
  `CanonicalObservationHistoryWritePort.appendAtomic()` (eine SQLite-Transaktion, Abbruch-Callback, typisierter Report).
- **SQLite-Ergebnisse:** bestehende PK `(device_id, metric, measured_at_ms, sample_id)` bleibt unverändert; bestehende
  Zeilen werden per gebatchter PK-Abfrage klassifiziert. Exakte Duplikate (`IdenticalDuplicate`) sind idempotent;
  abweichender Wert/Einheit/Empfangszeit/Provenienz ist `IdentityConflict`; ungültige Zeilen sind `Invalid` vor
  Helper-Öffnung; SQLite-/Commitfehler sind `StorageFailure`; abgebrochene Importe sind `cancelled`.
- **Kein stilles Ignorieren:** `INSERT OR IGNORE` wurde im kanonischen Store durch normales `INSERT` nach
  Konfliktprüfung ersetzt. Jeder Fehler/ Konflikt/Cancel rollt die gesamte History-Transaktion zurück; geplante
  Inserts werden als `RolledBack`/`StorageFailure` gemeldet, `committed=false`, `persistedCount=0`, niemals `Inserted`.
- **R1 unverändert:** `CirqaContinuousRecordingService`/`CirqaDatabaseEventLineStore`/`BoundedLiveWriteQueue`
  behalten Einzel-Autocommit und bestehende Recovery-Semantik; keine Batch-Transaktion im Recorder.
- **Tests:** `CanonicalObservationStoreInstrumentedTest` (Duplikate/Konflikte/Reimport/ungültige Zeilen/mehrere Geräte/
  SQLite-Trigger-Rollback/Commitfehler/Cancel/paralleler Leser/Live-Vertrag), `CanonicalObservationWriteContractTest`,
  Backup-Parität/Conflicting-Reimport in `BackupRestoreParityInstrumentedTest`.

## Produktivstand & fünf Stufen (Welle 15B/15B.1/16A)
- **A Architektur:** vorhanden (getrennte Ports/Store/Contract, Android-freier Contract).
- **B Produktiver Einstieg:** vorhanden (`WearableAdapters.openCanonicalSession` in Recorder/MainActivity).
- **C Virtuelle Adapter:** nutzen produktive Komponenten/Store, ausschließlich Test-Fixtures.
- **D Reale Geräte erzeugen kanonische Beobachtungen:** **nein (CIRQA)**; `cirqa.service.*`-Marker/Pair/fehlende
  Messzeit werden übersprungen.
- **E Reale kanonische Persistenz:** **nein/0 Zeilen (CIRQA)**; R1-Events und FIT bleiben die produktiven Speicher.
  Details/Belege in `DATA_FLOW_COMPARISON.md` (Q6-Audit) und `AP_ACCEPTANCE_MATRIX.md`.
