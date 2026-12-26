# Welle-13B-Abschlussstatus (23.12.2026)

> **Dokumenttyp: Historischer Abnahme-Snapshot (Welle 13B, 23.12.2026); keine aktuelle Abnahme.** Die damaligen
> Ergebnisse/Testzahlen unten bleiben unverändert erhalten und werden nicht nachträglich verfälscht. Spätere Wellen
> (insbesondere 13C, 15A/15B/15B.1, 16A–16F.4) haben Status, Produktivverdrahtung und Testumfang fortgeschrieben;
> maßgeblich sind `WAVE16F_HANDOFF_16G.md` und `AP_ACCEPTANCE_MATRIX.md`. **Architekturstufen A–C erreicht**; **D–E für
> reale CIRQA-Messwerte weiterhin nicht erreicht** (keine reale kanonische CIRQA-Erzeugung/Persistenz, 0 Zeilen; nur
> Test-/Virtuelladapter). Statusbegriffe dieser Welle: implementiert, produktiv verwendet, isoliert getestet, nur
> spezifiziert, nicht freigegeben; historische „erfüllt“-Aussagen gelten nur für den damaligen Prüfumfang. S3 bleibt
> bewusste Architekturgrenze, S8/AP06.07 Hardware/Lease und #1204/Release bleiben gesperrt; #496/#1199/#1200 bleiben
> offen; #1341 bleibt fachlicher Release-Blocker.

Basis: Live-Main `f1c9aa519e28579bf1ca9f44d7615b5b000d1d95` (Welle 12, FULL `51406070434`, 540/0/0/6).
**Hinweis Welle 13A:** In Git, GitHub und Research #31 lagen keine Welle-13A-Commits oder kein Abschlussbericht vor. Die
Arbeit wurde daher auf dem verifizierten Live-Main der Welle 12 begonnen; Welle 13A wird nicht als vorhanden beansprucht.
Keine Hardware-, Produktionsdatenbank-, Schema-, Migrations-, Batch-Transaktions- oder Release-Aktion.

## Slices — eindeutiger Status
| Slice | Status | Umsetzung / Nachweis | Restarbeit / Gate |
|---|---|---|---|
| **Q1** Messwertqualität | **erfüllt (freigegeben 23.12.2026)** | `MeasurementAnalysisContract.INVALID_TIME` + `assessObservation` prüft fehlende/negative Messzeit unabhängig von Einheit/Wert/Qualität; unbekannte Qualität wird weder pauschal verworfen noch als `PROFILE_VALID` ausgegeben. `MeasurementRejectionDiagnostic(metric, rejection, count)` als sichere Aggregatdiagnose (keine Rohwerte/Zeiten) über optionalen Observer in `HistoricalObservationSportSignalsReadPort` und `CanonicalDeviceObservationReader`; Golden `MeasurementAnalysisContractTest`, `HistoricalObservationSportSignalsReadPortSafetyTest`, `SportSpeedUnitNormalizationTest`. `MEASUREMENT_QUALITY_MATRIX.md`. | — |
| **S4** Herstellerneutrale produktive UI-Integration | **nicht erfüllt (Korrektur Welle 15A; L3 P1-3/P2-2)** | `CanonicalDeviceSelection`/`MeasurementDeviceSelectionStore` und `CanonicalDeviceObservationReader` existieren als Code-/Testbausteine; **es gibt keinen produktiven UI-Aufrufer für `select/clear`** (nur `androidTest`), und `DatabaseCanonicalObservationStore` ist nicht produktiv verdrahtet. `GenericDeviceUiIntegrationInstrumentedTest` belegt isolierte View-/Adapterpfade mit Testdaten, keine produktive Erreichbarkeit; `DatabaseSleepStageReadPort` liest weiterhin nur `BAND` und `DashboardOverviewView` zeigt `sleep_band_title` „Schlafstufen vom Band (FIT)“, verliert also Herkunft/Qualität für generische Daten. Die frühere „erfüllt/produktive Pfade“-Behauptung war falsch. CIRQA-Golden bleibt unverändert. | Welle 15B/DECISION_REQUEST: Produktivverdrahtung, Geräteauswahl-UI, Schlaf-Herkunfts-/Qualitätsanzeige; #1200/#496 nicht bestanden |
| **S5** TrendCache Option B | **erfüllt (freigegeben 23.12.2026)** | `TrendCache` mit `generation` + monotoner Refresh-`sequence`, `beginRefresh`, `acceptIfCurrent`, `storeIfCurrent`, `fresh`; `TrendCardView.load` prüft lokale Generation **und** Cache-Token/Sequenz, sodass verspätete/veraltete Ergebnisse weder Cache noch UI erreichen. Cache-Key umfasst die explizite Geräteauswahl (`device:<id>`, Default `""`), kein Alpha/Beta-Leak. Gezielte `invalidateAfterSuccessfulCommit()` **nur nach erfolgreichen Commits** außerhalb offener Transaktionen in `FineObservationRollups.recompute/pruneExpired`, `ObservationRollups.update/pruneExpired`, `LiveRollups.update/thinWithReport`, `AggregationMaintenance.backfillOneDay/applySelectiveRetentionWithReport`, `FitObservationCommitter`; keine globale Invalidierung, keine Änderung an Aggregations-/Retention-Regeln. Tests: `TrendCacheProductionGenerationTest` (parallele Refreshes, späte Ergebnisse, Generation/Sequenz, Rollback-/Reset-/Key-Isolation), `CacheInvalidationExpansionTest`, `TrendCardRetentionMeasurementInstrumentedTest`. | — |
| **S6** FitHistory `/ readTyped` Paging-Nacharbeiten | **erfüllt** | `FitHistoryTypedPager` (Android-frei, `wearable-cirqa`) validiert Seitenverträge streng vor Übernahme: strikt aufsteigende eindeutige Keyset-Zeilen, kein Überlapp/Duplikat/Unsortiert, Cursor exakt auf letzter gelieferter Zeile und fortschreitend, leere Seite mit Cursor abgelehnt, Zeitgrenzen `[start,end)`/Metrikzugehörigkeit je Zeile, stabiler Snapshot (`null` erlaubt, kein Wechsel), Seitengröße ≤ angefragtes Limit, `MAX_PAGES`-Guard. **Kein abschließendes `distinctBy`** als Fehlerverdeckung; > `maxPoints` setzt explizit `truncated=true` (150001 → 150000 Zeilen), exakte Grenze bleibt `truncated=false`. `DatabaseFitHistoryReadPort.readTyped` nutzt den Pager über bestehende Repository-Seiten; reduzierte `read()`/`ProjectionPoint`/UI unverändert. JVM `FitHistoryTypedPagerTest`; bestehende SQLite-/Backup-Parität; Messungen `FitHistoryTypedPagerMeasurementInstrumentedTest`. `S6_FITHISTORY_PAGING_REVIEW.md`. | — |
| **S3** Storage-gepinnter Snapshot/`snapshotVersion` | **bewusst als Architekturgrenze entschieden** | `FINAL_UNPINNED`/`snapshotVersion=null` beibehalten; keine künstliche Version, kein Transaktions-/Snapshot-/Schema-Umbau. Explizite Zustände und stabile Seitenverträge bleiben getestet. | Kein Umbau ohne neue Transaktions-/Snapshot-Freigabe |
| **S1** Kanonischer Store Konflikt/Batch-Tx | **Owner-Freigabe C+B am 23.12.2026 erteilt; Umsetzung Welle 13C** | Getrennte Live-/History-Schreibverträge, typisierte SQLite-Ergebnisse, Identische Duplikate vs. Identitätskonflikte, atomarer History-Rollback; Live-Recorder bleibt R1-Einzel-Autocommit. Der frühere Status „Owner-Entscheidung erforderlich“ war fehlerhaft. | Umsetzung/Nachweise Welle 13C |
| **S2** Vendor-Provenienz/Metadaten-Schema | **Owner-Freigabe B am 23.12.2026 erteilt; Umsetzung Welle 13C** | Additive generische Provenienztabelle inkl. Schema-, Migrations- und Backup-Erweiterung; Integrität/Migration/Restore/Kompatibilität/Performance-Nachweise vor Merge. Der frühere Status „Owner-Entscheidung erforderlich“ war fehlerhaft. | Umsetzung/Nachweise Welle 13C |
| **S7** Close-Fehler-Recovery | **Owner-Freigabe B am 23.12.2026 erteilt; Umsetzung Welle 13C** | Persistentes Recovery-Gate, stabiler Diagnosecode, vorhandener UI-Recovery-Hinweis; FAILED bleibt fail-closed, keine Auto-Lease-Freigabe/kein Auto-Neustart. Der frühere Status „Owner-Entscheidung erforderlich“ war fehlerhaft. | Umsetzung/Nachweise Welle 13C |
| **S8** Hardwareabnahme AP06.07 | **Hardwarevalidierung erforderlich/blockiert** | Keine Geräteverbindung/Lease/Energiebehauptung; Plan `R1_HARDWARE_ACCEPTANCE_PLAN.md`. | Owner-Freigabe + exklusive Geräte-Lease S8 |

## Messwerte Welle 13B (exakt, ohne Hardware-/Energiebehauptung)
- **S6 synthetischer Pager** (`FitHistoryTypedPagerMeasurementInstrumentedTest`, API35-Lauf `51438380027`, XML 2/0; je 3
  Läufe nach Erwärmung, `HistoricalObservation`-Objekte ohne SQLite): 5.000 → Median 6,24 ms / Max 7,36 ms / ca.
  1.875.968 B retained; 25.000 → 42,69 ms / 43,84 ms / 6.881.280 B; 100.000 → 134,58 ms / 144,79 ms / 23.580.672 B;
  150.000 → 196,16 ms / 201,42 ms / 30.167.040 B. 150.001 Zeilen → exakt 150.000 + `truncated=true`. Speicher ist ein
  angenähertes retained-heap-Delta nach GC; keine SQLite-/Hardware-/Energieaussage.
- **S5 vollständiger Refresh-/Cache-Pfad** (`TrendCardRetentionMeasurementInstrumentedTest`, API35-Lauf `51443793607`
  auf finalem S5-Head `e1786849`, XML 3/0; 180 Tage, SQLite + Aggregation + Cache, ohne UI/Energie): 10 Kalt-Refreshes →
  `reads=10` (ein gebatchter SQLite-Port-Read je Refresh), Median 57,024 ms / P95 168,404 ms; 500 Cache-Hits →
  `reads=10` (keine SQLite-Reads), Hit-Rate 1,00, Median 1,2 µs. Rollup-Erfolgscommit erhöht Generation;
  No-Change-/Rollback-Pfad lässt Generation unverändert. `TREND_CACHE_RETENTION_DECISION.md` aktualisiert.
- **S4/Q1 UI-/Backup-Nachweis** (`GenericDeviceUiIntegrationInstrumentedTest`, API35-Lauf `51441569543`, XML 2/0):
  Alpha/Beta-Dashboard in `DashboardOverviewView` (inkl. Canvas-Gauge-ContentDescription), Gerätewechsel ohne
  Alpha-Leck, Einheiten, fehlende Beta-Capabilities (`Keine Messdaten`, `active_energy_missing`), History/Schlaf/Trend,
  Rückkehr zu CIRQA-Default sowie Backup/Restore in frische Instanz mit expliziter Neuwahl und identischen Werten.

## Verbleibende Gates (Stand nach Owner-Freigaben 23.12.2026)
1. **S1/S2/S7:** Owner-Freigaben **C+B / B / B am 23.12.2026 ausdrücklich erteilt**; Umsetzung in Welle 13C (der frühere Owner-offen-Status war fehlerhaft).
2. **S8/AP06.07:** Hardware-/Energieabnahme nur mit Owner-Freigabe und exklusiver Geräte-Lease; weiterhin gesperrt.
3. **S3:** bewusst als Architekturgrenze beibehalten, kein Transaktions-/Snapshot-Umbau.
4. Kein Release autorisiert.

## AP-Abnahme und finale CI-Nachweise
Aktualisierte Matrix: `AP_ACCEPTANCE_MATRIX.md` (Q1/AP07.05, S5/AP07.04, S6/AP07.02–03 erfüllt; **S4 produktiv nicht
erfüllt** – Korrektur Welle 15A; S1/S2/S7 nur Test-/Softwareebene bzw. produktiv offen; S8 offen).
- **#1332 S6 Paging:** Head `73dbcf3445579107b1a4628d5a35f8d562018f84`, Merge `ba4a35a0d223d887ad05574ec7b0aa28765c08e6`;
  PR-QUICK `51438383401` PASS; targeted API-35 `51438380027` XML 2/0/0/0.
- **#1331 Q1/S4 UI-Integration:** Head `e84366e918839011456679f62d6cb35f1a3f1c39`, Merge
  `e09fe477b539407424970e2bdfb7c1497c2c1d09`; PR-QUICK `51441185129` PASS; targeted API-35 `51441569543` XML 2/0/0/0.
- **#1330 S5 TrendCache:** Head `e178684971be881112d9dc59e122d1c20fc7c400`, Merge
  `c9667954aec078a14a4ea5f34ab4bf3bb7f345c8`; PR-QUICK `51443803088` PASS; targeted API-35 `51443793607` XML 3/0/0/0.
- **#1333 S25-Lease-Test-Flake:** Head `fe4900fce67f58759343a35c7fe0b9994a624774`, Merge
  `8faad024f5a24f5f4acf732b8b552c7c1dc8e03a`; PR-QUICK `51444152547` PASS; lokale S25-Lease-Tests 6/6, Python-Suite 175/0.
- **Abschluss-PR:** Dieser PR aktualisiert `AP_ACCEPTANCE_MATRIX.md`, `WAVE13B_ACCEPTANCE_STATUS.md` und
  Doku-Messwerte. Sein Merge-Commit ist der finale Main-Stand; der finale Main-FULL wird auf genau diesem unveränderten
  Stand gefahren und mit Run-ID/XML im Research-#31-Abschlussbericht und Session-Protokoll belegt.
