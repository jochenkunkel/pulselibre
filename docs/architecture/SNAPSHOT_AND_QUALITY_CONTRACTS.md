# Snapshot-, Qualitäts- und Projektionsverträge (AP07.02, Welle 10)

Stand: `cf1ff2cf` + Welle-10-Slices. Keine Schema-, Transaktions- oder Query-Änderung; keine erfundenen Versionen.

## Explizite Snapshot-Zustände

`HistoricalObservationPage.snapshotState` und `HistoricalObservationReadResult.snapshotState` unterscheiden jetzt:
- `TRUNCATED`: `next != null`; weitere Seiten existieren, der Cursor ist der stabile lexikografische Keyset-Cursor.
- `FINAL_UNPINNED`: letzte Seite ohne gepinnte `snapshotVersion` – **keine** Zusage eines zeitlich konsistenten Snapshots.
- `FINAL_PINNED`: letzte Seite mit storage-gepinntem `snapshotVersion` (nur wenn ein Adapter dies tatsächlich liefert).

`HistoricalObservationRepository` liefert weiterhin `snapshotVersion=null`; `isTruncated`/`hasPinnedSnapshot` und der State machen
das unmissverständlich. Paging über mehrere Seiten ist best-effort über gleichzeitige Imports/Löschungen; es gibt keine
neue Transaktion, keinen Isolation-Level und keine zusätzliche Query.

## Zeitliche Konsistenz und Quellen

- `HistoricalObservationQuery` ist ein halb-offenes Zeitfenster (`startInclusive <= t < endExclusive`) mit lokalem Tagesfenster
  inkl. DST-23/25-h-Tagen. `HistoricalObservation` enthält gemessene Zeit, optionale Empfangszeit, Gerät/Metrik/Einheit/Sample-ID,
  optionale FIT-Provenienz (`sourceFileSha256`, Ordinal, Nachricht/Feld, Qualität, Decoder, Timestamp-Origin) und abgeleitete
  Metadaten-Verfügbarkeit (`PROVEN`/`UNKNOWN`/`UNAVAILABLE`).
- `source` unterscheidet nur `FIT` und `UNATTRIBUTED`; ein generischer virtueller Tracker wird korrekt als `UNATTRIBUTED`
  gespeichert (keine erfundene FIT-/Qualitätsprovenienz). Generische Vendor-Protokoll-/Decoder-Attribute sind im bestehenden
  Schema nicht speicherbar und werden weder in `HistoricalObservation` noch in Backup-Felder erfunden (dokumentierte Lücke).
- Roh vs. verdichtet: `observations`/`fit_generation_observations` sind kanonische Rohbeobachtungen; `unified_measurements`
  ist eine rebuildbare Projektion (`origin` `live`/`band`/`import`). Generische Beobachtungen werden nach `refreshForRead`
  als `import` projiziert (nicht als `band`/`live`), weil der bestehende Projektionspfad FIT-/LIVE-spezifisch ist.
- `ProjectionPoint` ist absichtlich ein schlanker Anzeigepunkt ohne Provenienz/Qualität/Sample-ID; Konsumenten, die diese
  Felder brauchen, müssen `HistoricalObservationQueryPort` statt `UnifiedMeasurements.points` nutzen. `FitHistoryReadPort`
  liefert Zeit/Wert plus Snapshot-Metadaten, aber keine Zeilenprovenienz; diese Verluste sind dokumentiert und werden nicht
  durch geratene Werte kaschiert.

## Tests

- `HistoricalObservationContractTest.snapshotStateNeverTreatsUnpinnedFinalPageAsConsistentSnapshot` prüft alle drei Zustände,
  `HistoricalObservationReadResult` und gepinnte/ungespinnte Semantik.
- `HistoricalObservationPagingTest`/`HistoricalObservationRepositoryTest` prüfen stabile Cursor, gleiche Zeitstempel,
  Multi-Device/-Metrik, Limit-1/Truncation, Qualität/Einheit/Zeitbasis und `snapshotVersion=null`.
- `VirtualTrackerEndToEndInstrumentedTest` prüft generische Vendor-Beobachtungen über den produktiven ReadPort und
  dokumentiert die verbleibende BAND/LIVE-Projektionslücke.

## Welle 11: Paging-/Cursor-/Ressourcensicherheit (Ergänzung)
- `HistoricalObservationSportSignalsReadPort` verlangt eine explizite Geräteauswahl (siehe
  `MULTIDEVICE_UNIT_PAGING_CONTRACTS.md`) und liest weiterhin alle Seiten einer Messgröße, bricht aber bei
  nicht fortschreitendem/rückwärts laufendem Cursor, Seite > `pageLimit`, > `maxPagesPerMetric` (default 10.000) oder
  > `maxRowsPerMetric` (default 1.000.000) laut ab statt Endlosschleife/unbegrenzten Speicher zu riskieren.
- Ein leeres Zwischenergebnis beendet die Schleife; ein Cursor wird erst nach vollständiger Seite gesetzt und muss
  lexikografisch streng größer als der vorherige sein. Tests:
  `HistoricalObservationSportSignalsReadPortSafetyTest` (zwei Geräte/gleiche Zeitstempel, unabhängige Zähler,
  wiederholter/fallender Cursor, Seiten-/Zeilenbudget, übergroße Seite, fremde Gerätezeile).
- Unverändert: kein künstlicher Snapshot, keine zusätzliche SQLite-Transaktion, `snapshotVersion=null` bleibt
  `FINAL_UNPINNED`; gleichzeitige Importe/Retention/Löschungen sind keine isolierte Point-in-Time-Garantie.
