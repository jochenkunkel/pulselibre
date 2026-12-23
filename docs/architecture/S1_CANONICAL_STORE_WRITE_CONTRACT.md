# S1: Typisierte Schreibergebnisse und Transaktionsoptionen (Welle 12, 23.12.2026)

Status: **Owner-Entscheidung 23.12.2026: Option C+B freigegeben.** Vertrag vorbereitet; Umsetzung der getrennten
Live-/History-Verträge mit typisierten SQLite-Ergebnissen und atomarem History-Rollback in Welle 13C. Der frühere
Status „Owner-Entscheidung erforderlich“ ist überholt. Die bestehende
`DatabaseCanonicalObservationStore` bleibt test-only und unverändert (`INSERT OR IGNORE` + Batch-Tx; siehe
`CANONICAL_OBSERVATION_STORE_REVIEW.md`). Die übergeordnete Architektursteuerung empfiehlt Option C (typisierte
Ergebnisse); die Umsetzung braucht eine Owner-Entscheidung über Konflikt- und Transaktionsregeln.

## Vorbereiteter reiner Vertrag
`CanonicalObservationWriteContract` (in `wearable-core`, Android-/SQLite-frei, nicht verdrahtet):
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
  leere Sample-ID, StorageFailure).

## Geprüfte Optionen am tatsächlichen Code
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

## Empfehlung zur Owner-Entscheidung
Option **C** als Zielarchitektur (getrennte Live-/History-Semantik) mit typisierten Ergebnissen nach Vertrag; für
History-Import Option B (atomarer Rollback bei Konflikt) und für Live weiterhin R1-Einzelbestätigung. Keine
Store-/Transaktionsänderung vor ausdrücklicher Freigabe; der reine Vertrag kann danach ohne API-Bruch verdrahtet werden.
