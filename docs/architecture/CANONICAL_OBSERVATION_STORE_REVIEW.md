# Kanonischer Observations-Store: Identitätskonflikte und Transaktionsgrenze (Welle 11, 23.12.2026)

**Korrekturhinweis (Welle 15A): Historischer Welle-11-Befund, inzwischen durch Welle 13C/15A überholt.** Die
Abschnitte unten beschreiben den damaligen Teststand (`INSERT OR IGNORE`, stille Konflikte) und den damaligen
DECISION_REQUEST. Umgesetzt sind heute getrennte Live-/History-Verträge mit typisierten Outcomes, atomarem
History-Rollback und ehrlicher COMMIT-Fehlerklassifikation (`S1_CANONICAL_STORE_WRITE_CONTRACT.md`; Welle 15A #1343).
**Weiterhin gültig:** Der Store wird nur von Tests genutzt und ist nicht produktiv verdrahtet (L3 P1-2; Welle 15B/
Owner-DECISION_REQUEST); die bestehende Identitäts-PK wurde nicht verändert.

## Tatsächliche SQLite-Identität
`CirqaDatabase` definiert `observations` mit
`PRIMARY KEY(device_id, metric, measured_at_ms, sample_id)` und `sample_id TEXT NOT NULL DEFAULT ''`.
Die Identität umfasst **nicht** `value`, `unit` oder `received_at_ms`. `DatabaseCanonicalObservationStore` führt ein
`INSERT OR IGNORE` je Record innerhalb einer expliziten Batch-Transaktion aus. Der integrierte SQLite-Test
`CanonicalObservationStoreInstrumentedTest` prüft die tatsächliche PK-Reihenfolge und den Defaultwert.

## Nachweis-Matrix (aktuelles Verhalten, nicht Zielvertrag)
| Fall | SQLite-/Store-Verhalten heute | Einordnung | Test |
|---|---|---|---|
| Exakter Wiederholungsimport | 0 neue Zeilen, Original bleibt | identisches Duplikat | `actualPrimaryKeyAndIdenticalConflictMatrix...` |
| Gleiche Identität, anderer Messwert | still ignoriert (0 Zeilen), erster Wert bleibt | **fachlicher Konflikt**, nicht sichtbar | derselbe |
| Gleiche Identität, andere Einheit | still ignoriert, erste Einheit bleibt | **fachlicher Konflikt** | derselbe |
| Gleiche Identität, andere Empfangszeit | still ignoriert, erste Zeit bleibt | Konflikt oder Metadaten-Duplikat – Entscheidung nötig | derselbe |
| Fehlende Sample-ID (`""`) | kollidiert mit gleicher `device_id/metric/ measured_at_ms`; andere Werte werden ignoriert; nicht-leere Sample-IDs sind getrennt | Identitätskollisionsrisiko | `missingSampleIdUsesBlankPrimaryKey...` |
| Gleicher Zeitstempel, verschiedene Geräte/Metriken | getrennte Zeilen | kein Konflikt | `simultaneousDevicesTimestampsAndMetrics...` |
| Widersprüchliche Records in einem Import | erster Record gewinnt, spätere gleiche Identität ignoriert | **fachlicher Konflikt innerhalb eines Imports** | `contradictoryRecordsWithinOneImport...` |
| Widersprüchlicher späterer Re-Import | Original bleibt, Konflikt ignoriert | **fachlicher Konflikt über Zeit** | derselbe |
| Ungültige Records (leeres Gerät/Metrik/Einheit, negative Zeit, NaN/Inf) | `IllegalArgumentException` vor Helper/Transaktion, keine Zeile | ungültig | `invalidRecordsAreRejected...` |
| SQLite-Fehler mitten im Batch (Test-Trigger) | gesamte Batch rollback, keine Teilzeilen; Store danach nutzbar | Transaktionsgrenze wirksam | `sqliteFailureRollsBackWholeBatch...` |

Vergleich zur bestehenden autorisierten historischen Kopie in `CirqaDatabase.ensureHistoricalStoreCopied`: Sie nutzt ein
`INSERT OR IGNORE`, prüft aber danach per SELECT, ob `value` (Bit-Vergleich), `unit` und `received_at_ms` der Quelle
entsprechen, und bricht bei Abweichung mit `"Historical reading key conflicts with a canonical row"` ab.
Der neue Store hat diese Konfliktprüfung **nicht**; identische Schlüssel mit abweichenden Werten sind dort still.
Das ist ein offener Semantikunterschied, keine bewusste neue Regel.

## Statement-Lebensdauer (behoben)
Der bisher kompilierte `SQLiteStatement` wurde weder auf Erfolgs- noch auf Fehlerpfaden geschlossen. Fix in
`DatabaseCanonicalObservationStore`: `insert.close()` in einem äußeren `try/finally` um Transaktion und Schleife;
bei Fehler in `beginTransaction()` wird das Statement ebenfalls finalisiert. Das ändert weder Conflict- noch
Transaktions- noch Werteverhalten. Der SQLite-Regressionstest prüft Rollback und Weiterbenutzung nach Fehler.

## Batch-Transaktion — Bewertung
`append` klammert alle Records einer Liste in `beginTransaction()`/`setTransactionSuccessful()`/`endTransaction()`.
- Gegenüber einzelnen Autocommit-Inserts ist das eine **neue Batch-Transaktionsgrenze** (atomare gesamte Liste).
- Die bestehende historische Migration kopiert ebenfalls in einer Transaktion; R1 autorisierte Helper-Reuse und
  **keine Batch-Transaktionen**; eine Übertragung dieser Freigabe auf den neuen Store ist nicht belegt.
- Bei Konflikt-/SQLite-Fehler ist das Rollback fail-closed (gut); bei stillen `INSERT OR IGNORE`-Konflikten
  committet der Batch dagegen erfolgreich, ohne den Konflikt zu melden.
- Solange die Semantik nicht entschieden ist, bleibt der Store auf Tests beschränkt; keine Ausweitung auf produktive
  Import-/Recorder-/Backup-Pfade.

## DECISION_REQUEST
Bitte Option wählen:
- **A) Status quo für Test-Store:** `INSERT OR IGNORE`, stille Konflikte, Batch-Transaktion bleibt ausschließlich
  Testinfrastruktur; keine produktive Nutzung.
- **B) Konfliktfail explizit (empfohlen für spätere Produktivnutzung):** exakte Duplikate idempotent akzeptieren;
  gleiche Identität mit abweichendem Wert/Einheit/Empfangszeit (innerhalb Batch oder gegen bestehende Zeile) vor
  Commit als Konflikt ablehnen (Rollback, typisierter Fehler); fehlende Sample-ID entweder als eigene Identität
  behandeln oder ablehnen; Beispielregel an bestehende Migrationsprüfung angleichen.
- **C) Eigenes Write-Ergebnis:** API liefert pro Record `inserted/duplicate/conflict` und/oder nutzt eine künftige
  Schema-/Migrationsentscheidung (Schemaänderung nur mit gesonderter Freigabe).

Bis zur Entscheidung sind keine Konflikt-/Transaktions-/Persistenzänderungen autorisiert. Die Regressionstests fixieren
den aktuellen Stand als Evidenz und können nach Entscheidung gezielt umgestellt werden.

## Welle 13C — Umsetzung der Owner-Freigabe C+B
Der Store nutzt die getrennten Live-/History-Verträge und echte typisierte SQLite-Ergebnisse (siehe
`S1_CANONICAL_STORE_WRITE_CONTRACT.md`). `INSERT OR IGNORE` und stille Konflikte sind im produktiven Store ersetzt;
History-Importe sind atomar mit vollständigem Rollback, Live bleibt Einzel-Autocommit/R1 unverändert. Die bestehende
PK-Regel `(device_id, metric, measured_at_ms, sample_id)` wurde nicht verändert; fehlende Sample-ID behält die
bestehende Blank-Key-Semantik.
