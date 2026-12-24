# S6 FitHistory `readTyped()` — Paging-/Ressourcen-Review (Welle 13B)

Status: Härtung umgesetzt; keine Schema-/SQL-Änderung, keine neue Abfrage im reduzierten UI-Pfad.
`FitHistoryTypedPager` (Android-frei in `wearable-cirqa`) validiert jede Seite streng, **bevor** Daten übernommen werden:
- Zeilen strikt aufsteigend nach Keyset `(measuredAt, deviceId, metric, sampleId)`; Duplikate, Überlappungen und
  unsortierte Seiten werfen `IllegalStateException`; **kein abschließendes `distinctBy`** mehr, das Vertragsfehler
  verdecken könnte.
- Leere Seite mit weiterführendem Cursor abgelehnt; Cursor muss exakt auf die letzte gelieferte Zeile zeigen und
  streng fortlaufen; Cursor-Wiederholung/Rücklauf abgelehnt.
- Zeitgrenzen `[start,end)` und Metrikzugehörigkeit je Zeile geprüft; `snapshotVersion` muss über alle Seiten gleich
  sein (inkl. `null` = ungepinnt; kein Wechsel, keine künstliche Version).
- Seitengröße darf das angeforderte Limit (≤5000 Query-Guard) nicht überschreiten; `MAX_PAGES` verhindert Endlosigkeit.
- `maxPoints=150000`: mehr Zeilen setzen explizit `truncated=true` und liefern exakt die ersten 150.000 Zeilen;
  exakt 150.000 ohne weiteren Cursor bleiben `truncated=false` (keine stille Kürzung).
- `DatabaseFitHistoryReadPort.readTyped` nutzt den Pager mit der bestehenden Repository-Page-Abfrage; reduzierte
  `read()`-SQL/`ProjectionPoint`/UI bleiben unverändert.

## Nachweise
- JVM `FitHistoryTypedPagerTest`: sequentielle Seiten, leere Seite+Cursor, falscher/wiederholter Cursor,
  unsortiert/doppelt/überlappend, außerhalb Zeitgrenzen, fremde Metrik, übergroße Seite, Snapshot-Wechsel,
  Truncation bei `maxPoints` vs. exakter Grenze, leeres Fenster ohne Port-Aufruf.
- SQLite/API-35 `DatabaseFitHistoryReadPortTest`/`BackupRestoreParityInstrumentedTest`: bestehende Parität
  (Felder, Werte, Backup/Restore) nach Pager-Umstellung.
- Synthetic-ART-Messung `FitHistoryTypedPagerMeasurementInstrumentedTest` (API35-Lauf `51438380027`, XML 2/0) bei
  5.000/25.000/100.000/150.000 `HistoricalObservation`-Objekten: Median 6,24 / 42,69 / 134,58 / 196,16 ms, Max 7,36 /
  43,84 / 144,79 / 201,42 ms, ca. retained-heap-Delta 1.875.968 / 6.881.280 / 23.580.672 / 30.167.040 B (keine SQLite-/
  Hardware-/Energiebehauptung); 150.001 Zeilen → 150.000 + `truncated=true`.

## Welle 13C — Review-Nacharbeit Truncation-Cursor
- `FitHistoryTypedPager` validiert den `page.next`-Cursor jetzt auch dann, wenn die Seite wegen `maxPoints`
  abgeschnitten wird (Truncation innerhalb der Seite): `next` muss weiterhin exakt auf die letzte Zeile der Seite
  zeigen und gegenüber dem vorherigen Cursor fortschreiten; `null` bleibt gültig. Der Fehler wird nicht mehr durch
  den Truncation-Fast-Path übersprungen.
- Test `FitHistoryTypedPagerTest.truncatedPageStillValidatesFinalCursorContract` deckt falschen, nicht
  fortschreitenden und gültigen/null Cursor bei Truncation ab; bestehende Truncation-/Exact-Count-Fälle unverändert.
