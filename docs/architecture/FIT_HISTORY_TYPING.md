# FitHistory-Typisierung (S6, Welle 12, 23.12.2026)

## Befund
`FitHistoryWindowSnapshot.rows: List<ProjectionPoint>` (Zeit/Wert/Einheit) ist die bewusst reduzierte
Diagramm-Darstellung. `FitHistoryReader.Window` und UI/Histogramme nutzen diese weiter. Beim Weg
`HistoricalObservation`/`fit_generation_observations` → `ProjectionPoint` gehen verloren:
- Geräteidentität (`deviceId`),
- `sampleId`,
- `receivedAt` (Empfangszeit),
- Qualität (`PROFILE_VALID` etc.),
- FIT-Provenienz (`sourceFileSha256`, Record-Ordinal, globale Message-/Feldnummer, Decoder-Version,
  Timestamp-Origin/Zeitbasis),
- explizite Verfügbarkeit/Snapshot-Vollständigkeit (im reduzierten Snapshot nur `available`/`truncated`).

`BandSeries` ist FIT-spezifisch (Metrik/Unit/Range aus `MetricCatalog.FIT_HISTORY_DISPLAY`); `ProjectionPoint` bleibt
bewusst ohne Metadaten. Keine Schemaänderung, keine erfundenen Felder.

## Implementierter risikoarmer Vertrag
- Neues `FitHistoryTypedWindowSnapshot` in `wearable-cirqa` trägt `observations: List<HistoricalObservation>`
  (bestehender kanonischer Vertrag mit allen gespeicherten Identitäts-/Provenienzfeldern, Availability-Properties),
  `available`, `truncated`, `newest`, `kinds`, `duplicates` und `snapshotVersion: Long? = null`.
  `rows` wird daraus für Kompatibilität abgeleitet; `completeness` ist explizit
  `UNAVAILABLE`/`COMPLETE_UNPINNED`/`TRUNCATED` (nie künstlich `FINAL_PINNED`/Version).
- `FitHistoryReadPort.readTyped(request)` ist eine additive Default-Methode; bestehende Fake-/Sekundäradapter bleiben
  quellkompatibel, ein nicht implementierter Adapter wirft `UnsupportedOperationException` statt Typdaten zu erfinden.
- `DatabaseFitHistoryReadPort.readTyped` nutzt auf demselben Helper nach `ensureHistoricalStoreCopied()` und
  `refreshForRead()` die bestehende `HistoricalObservationRepository.readHistoricalObservationPage`-Abfrage mit
  `source = HistoricalObservationSource.FIT`, `metric = series.metric`, Zeitfenster und **gebundenen Keyset-Seiten
  à max. 5.000 Zeilen** (bestehendes Query-Limit; bis `MAX_POINTS=150.000` höchstens 31 Seiten, typische Fenster eine
  Seite), statt das Limit zu umgehen oder still bei 5.000 zu kürzen. Keine neue SQL-Form; die reduzierte
  `read()`-SQL bleibt unverändert und erhält keinen zusätzlichen Query. `snapshotVersion` wird unverändert (`null`)
  übernommen; Überschreitung von `MAX_POINTS` setzt `truncated=true` (nie stille Kürzung).
- `FitHistoryReader.readTyped(start,end)` delegiert an den neuen Port; `read()`/`Window` bleiben unverändert.

## Tests / Parität
- JVM `FitHistoryTypedContractTest`: Metadaten bleiben erhalten, `rows` korrekt abgeleitet, `completeness`-Matrix,
  Default-Port wirft explizit, Reader-Delegation.
- SQLite `DatabaseFitHistoryReadPortTest`: `readTyped` liefert `deviceId`, `sampleId`, `receivedAt=null` (nicht
  erfunden), `quality PROFILE_VALID`, Decoder-Version, Timestamp-Origin `DIRECT`, Quell-SHA; exakt gleiche Werte/Zeiten
  wie `read().rows`; ein Helper-Aufruf pro Read; unprovenanzierte spätere `observations`-Zeile bleibt ausgeschlossen.
- Backup-Parität `BackupRestoreParityInstrumentedTest`: `fitHistoryTyped` wird vor/nach Backup+Restore verglichen
  (inkl. Provenienz/Identität); Golden-Vergleich mit reduzierten `fitHistory.rows` für eindeutige FIT-Quelle.

## Grenzen
- Bei FIT-Duplikaten über mehrere aktive Quellen bleibt `UnifiedMeasurements.display_duplicate` die reduzierte
  UI-Sicht; `readTyped` liefert kanonische aktive FIT-Quellenzeilen über die bestehende Repository-Page (Abfrage
  nicht neu geschrieben). Keine neue Snapshot-/Transaktionsgarantie; `snapshotVersion=null` bleibt `FINAL_UNPINNED`.
