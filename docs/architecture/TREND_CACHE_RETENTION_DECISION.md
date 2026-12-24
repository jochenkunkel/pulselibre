# Entscheidung: TrendCache-Invalidierung nach Retention/Rollup/Aggregation (AP07.04, Welle 10–13B)

Status: **Option B umgesetzt (Welle 13B, Owner-Freigabe 23.12.2026)**. Die nachfolgenden Abschnitte aus Welle 10–12
sind die historische Entscheidungs-/Messhistorie (damals „Vorlage / nicht umgesetzt“); die Umsetzung und ihre
Nachweise stehen im Abschnitt „Welle 13B“ sowie in `AP_ACCEPTANCE_MATRIX.md`. Keine neue Semantikänderung in Welle 15A;
keine zweite Persistenz und keine pauschale Cache-Invalidierung.

## Ausgangslage (belegt)
- `TrendCache` hält einen Slot für 10 Minuten/Tagesgrenze und invalidierte bislang nicht bei erfolgreichem
  Retention-/Rollup-/Aggregationscommit (`CacheInvalidationExpansionTest`/`InvalidationMatrixTest`,
  `docs/architecture/INVALIDATION_MATRIX.md`).
- Dadurch kann ein Trend-Card-Read nach einem erfolgreichen Retention-/Rollup-Lauf bis zur nächsten 10-Minuten-/Tagesgrenze
  noch den vorherigen gecachten Stand zeigen. Das ist ein dokumentierter Befund, keine Datenkorruptionsbehauptung; die
  zugrunde liegenden Datenbankzugriffe bleiben korrekt.
- `TrendCardDataLoader` liest über einen einmaligen gebatchten `TrendCardReadPort` und projiziert rein in JVM-Code.

## Messung der reinen Zusatzkosten (JVM, nicht Hardware/Energie)
`TrendCardRetentionCostTest` (JVM, synthetische Serien, 180 Tage je Serie/200 Läufe, nur reine Aggregation nach
bereits geliefertem Port-Read, keine SQLite-I/O, kein UI-Rendering):

- Median: **16,65 ms** pro zusätzlichem Refresh
- p95: **29,74 ms**, Maximum: **152,15 ms** (JVM-/CI-Streuung)
- Scope: `pure_analysis_after_batched_read`; kein PSS-/CPU-/Akku-/Energie-Nachweis und keine Hardwarevalidierung.

Ein gezielter zusätzlicher Refresh nach erfolgreichem Retention-/Rollup-Commit wäre damit rechnerisch klein, aber
SQLite-Lese-/Render-Kosten und die Häufigkeit sind nicht Teil dieser Messung und müssten vor einer Umsetzung auf
Gerät gemessen werden (nur mit separater Freigabe/Lease).

## Historische Optionen (Welle 10–12; Option B inzwischen umgesetzt)

### A — Unverändert lassen (Status quo, keine Semantikänderung)
- Retention-/Rollup-/Aggregationscommits invalidieren `TrendCache` weiterhin nicht direkt.
- Ein 10-Minuten-/Tagesgrenzen-Fenster mit potenziell veraltetem Trend-Cache bleibt als dokumentierter Befund offen.
- Vorteil: null Änderungsrisiko, keine Transaktions-/Recovery-/Backup-Berührung.
- Nachteil: AP07.04 bleibt bei diesem Punkt teilweise/offen.

### B — Gezielte Invalidierung nur nach erfolgreichem Retention-/Rollup-Commit (empfohlen, falls Owner Priorität setzt)
- Nur der erfolgreiche Commit-Punkt (nach `setTransactionSuccessful`/erfolgreichem Abschluss, nicht bei Rollback/Abbruch)
  signalt `TrendCache` gezielt, den einen Slot zu verwerfen; bei Fehler/Rollback keine Invalidierung.
- Keine Änderung an Transaktionen, Schema, Backup/Restore-Reihenfolge oder pauschaler Invalidierung aller Caches.
- Aufwand: kleiner gezielter Signalpfad + Tests „Erfolg invalidiert / Rollback nicht / paralleler Read konsistent“;
  zusätzlich Gerätemessung der realen Refresh-Kosten vor Rollout.
- Risiko: mittel-niedrig, benötigt Owner-Freigabe für die Semantikänderung.

### C — Datenversionsbasierte Invalidierung aller Trend-/abgeleiteten Caches
- Globaler Datenversionszähler, der jede abgeleitete Cache-Schicht bei relevanten Schreibvorgängen prüft.
- Vorteil: einheitlich, schwer zu vergessen.
- Nachteil: größerer Eingriff in Schreibpfade/Transaktionssemantik und potenziell häufige Refreshs; **nicht empfohlen** ohne
  gesonderte Architektur-/Performance-Freigabe.

## Historisch benötigte Owner-Entscheidung (durch Welle-13B-Freigabe Option B erledigt)
1. Option A, B oder C (Empfehlung: A beibehalten oder B nach Gerätemessung; C nur mit gesonderter Freigabe).
2. Falls B: Freigabe der Semantikänderung „Invalidierung nur nach erfolgreichem Commit“ sowie eines späteren
   Mess-/Abnahmeplans; keine Umsetzung im Rahmen dieser Vorlage.


## Welle 11: Ergänzte Mess-/Risikobetrachtung (noch keine Semantikänderung)
- **SQLite-/Voll-Refresh-Kosten:** `TrendCardRetentionMeasurementInstrumentedTest` misst isoliert den vollständigen
  `DatabaseTrendCardReadPort`-Read (180 synthetische Tage, Events + Refresh + Query) auf API 35 im Targeted-Lauf
  `51365163526`: 25 Läufe, Median **11,784 ms**, p95 **13,334 ms**, Max **16,091 ms** (Scope
  `isolated_sqlite_full_port_read_no_ui_no_energy`; synthetische Events, keine UI-/Rendering-/Energie-/Hardwareaussage).
  Zusammen mit der reinen JVM-Aggregation (Median 16,65 ms) ist ein zusätzlicher vollständiger Trend-Refresh grob im
  Bereich ~28 ms reine Laufzeit ohne Rendering; das ist keine Geräte-/Akku-Messung.
- **Häufigkeit/Mehrfachinvalidierungen:** Jeder erfolgreiche FIT-Commit/Backup-Restore/Reset invalidiert zentral; eine
  Invalidierung pro Datei/Transaktion kann in einer Sitzung mehrfach auftreten. `TrendCardRetentionCostTest` zeigt:
  5 gezielte Invalidierungen benötigen 5 getrennte Refreshes (keine Bündelung im aktuellen Loader).
- **Laufender Refresh / erneute Speicherung:** Ein vor der Invalidierung gestarteter Refresh kann sein altes Ergebnis
  nach der Invalidierung über `TrendCache.store` wieder einfügen; der deterministische Test
  `multipleInvalidationsEachRequireOneRefreshAndInFlightRefreshCanRepopulateStaleCache` belegt dieses Race-Fenster.
  Eine gezielte B-Invalidierung muss daher zusätzlich eine Generation/Token-Prüfung nutzen (`storeIfCurrent`-Semantik),
  sonst ist die unmittelbare Verbesserung durch das Race wieder aufhebbar. Das ist eine Semantik-/Implementierungsänderung
  und bleibt ohne Owner-Freigabe aus.
- **Entscheidung B (aktualisiert):** Nur nach erfolgreichem Retention-/Rollup-Commit gezielt invalidieren + Generation
  Token für laufende Refreshes; keine Invalidierung bei Rollback/Fehler; Frequenzmessung/De-Bounce später auf Gerät.
  A bleibt Status quo (10-Minuten-/Tagesgrenze), C bleibt größerer Eingriff. Die Empfehlung bleibt **A beibehalten oder B
  erst nach Gerätemessung/Generation-Design freigeben**; keine produktive Änderung in Welle 11.

## Welle 12: Option-B-Test-Spezifikation (weiterhin keine Produktivänderung)
`TrendCacheGenerationSpecTest` (JVM, test-only Referenzmodell, nicht verdrahtet) fixiert deterministisch die
Akzeptanz von Option B:
- Refresh vor Invalidierung: gültig bis Commit-Invalidierung, danach weder Cache noch UI-Lieferung;
- Invalidierung während laufendem Refresh: `storeIfCurrent` lehnt ab und UI darf das Ergebnis nicht übernehmen;
- Refresh nach Invalidierung: neue Generation wird akzeptiert;
- mehrere gleichzeitige Refreshes: nur aktuelle Generation wird gespeichert/geliefert;
- mehrere erfolgreiche Commits invalidieren jeweils; Rollback/fehlgeschlagene Aggregation lösen keine
  Invalidierung aus; Restore/Reset invalidieren wie erfolgreiche Datenwechsel;
- Kalendertag-/Cache-Key-Isolation bleibt erhalten.
Die tatsächliche Implementierung (Generation in `TrendCache`, UI-Prüfung in `TrendCardView.load`) bleibt bis zur
Owner-Freigabe S5 aus; eine Token-Prüfung nur im Cache ohne UI-Prüfung wäre unvollständig.

## Welle 13B — Option B produktiv umgesetzt (Owner-Freigabe 23.12.2026)
- `TrendCache` führt `generation` + monotone Refresh-`sequence` ein: `beginRefresh()` liefert Token,
  `acceptIfCurrent()`/`storeIfCurrent()` akzeptieren nur aktuelle Generation/Sequenz; `invalidateAfterSuccessfulCommit()`
  erhöht die Generation und leert nur den einen Trend-Slot (keine globale Cache-Invalidierung). `fresh`/Store sind an
  einen Device-Key gebunden (Alpha/Beta mischen sich nicht).
- `TrendCardView.load` prüft sowohl lokale View-Generation als auch Cache-Token+Sequenz auf dem Main-Thread; ein
  verspätetes/veraltetes Ergebnis wird weder gespeichert noch gerendert. Device-/Selection-Wechsel invalidiert über
  den bestehenden Store (keine pauschale Invalidierung).
- Gezielte Invalidierung nach **erfolgreichen** Commits: `FineObservationRollups.recompute/pruneExpired`,
  `ObservationRollups.update/pruneExpired`, `LiveRollups.update/thinWithReport`, `AggregationMaintenance.backfillOneDay`/
  `applySelectiveRetentionWithReport`, `FitObservationCommitter` (jeweils nur nach `setTransactionSuccessful`/
  `endTransaction` und außerhalb offener Transaktionen; Rollback/Exception löst keine Invalidierung aus).
  FIT-/Backup-/Reset-Pfade behalten ihre bisherigen Sicherheits-Invalidierungen.
- Tests: `TrendCacheProductionGenerationTest` (parallele Refreshes, späte Ergebnisse, Generation/Sequenz, Key-Isolation),
  `CacheInvalidationExpansionTest` (Call-Sites ohne globale Invalidierung), Instrumentierung
  `TrendCardRetentionMeasurementInstrumentedTest` (erfolgreicher Rollup-Commit invalidiert, no-change/Rollback nicht).
  API35-Lauf `51443793607` (XML 3/0; 180 Tage, SQLite + Aggregation + Cache, ohne UI/Energie): 10 Kalt-Refreshes →
  `reads=10`, Median 57,024 ms / P95 168,404 ms; 500 Cache-Hits → keine zusätzlichen Reads, Hit-Rate 1,00, Median
  1,2 µs; Cache-Key `device:<id>` (Default `""`). Keine Änderung an Aggregations-/Retention-Regeln.

## Evidenzabgleich Welle 14/15A (gleiche Software, spätere FULL-Läufe)
- Der finale Welle-14-L3-FULL-Lauf `51498517516` (XML 562/0/0/6) nennt für den vollständigen TrendCache-/SQLite-Pfad
  abweichende Messwerte gegenüber älteren Läufen (`51491796974`): u. a. `TrendCache coldMedianMs=74,663` /
  `P95=136,439 ms` und `TREND_CACHE_SQLITE_READ_COST medianMs=13,265` / `p95=19,906 ms` (synthetisch/Emulator).
  Die älteren Werte oben bleiben als historische Lauf-Evidenz stehen; keine Hardware-/Energiebehauptung.
