# Invalidierungs- und Cache-Matrix (AP07.04, Welle 8)

Stand: `f9636c42` + Welle-8-Slices. Die Matrix beschreibt das tatsächlich implementierte Verhalten; sie führt
keine ungeprüfte globale Cache-Invalidierung ein. Abgeleitete Tabellen (`unified_measurements`,
Rollup-Tabellen) werden bei Bedarf über Signaturen/Cursor neu aufgebaut.

| Ereignis | Betroffene Projektionen / ReadPorts | Analyseergebnisse / UI-Caches | Tatsächliche Invalidierung / Befund |
|---|---|---|---|
| Live-Datenimport (`CirqaDatabase.insertLine`, `UnifiedMeasurements.refreshLive`) | `unified_measurements` LIVE (`bpm`, `resting_bpm`, `steps`, `stress`, `spo2_percent`, `body_battery`, `total/active/moderate/vigorous`, `goal`) ; Live-ReadPorts | DashboardLive-Anzeigen, `TrendCardReadPort` (Live-Zähler), Sport-Steps | Keine `TrendCache`/`SleepCardCache`-Invalidierung im Live-Insert; TrendCache hat 10-min-/Tagesgrenze (`TrendCacheTest`), SleepCardCache ist von FIT-Schlaf-/HRV-/Temperaturmetriken getrieben. Kein neuer globaler Invalidierungspfad eingeführt; Live-UI aktualisiert über Polling/Reader. |
| FIT-Import (`FitObservationCommitter.commit`, `CirqaDatabase.commitFitFile`) | `unified_measurements` BAND + `fit_generation_*`; `FitHistoryReadPort`, `DatabaseSleepStageReadPort`, `DatabaseSportRecognitionSignalsReadPort`, `HistoricalObservationRepository` (jeweils ohne persistente Query-Caches) | `TrendCache` (immer), `SleepCardCache` nur bei geänderten Schlaf-/Kartenmetriken oder Nachrichten | `TrendCache.invalidate()`; `SleepStageInvalidation.invalidateIfChanged(changedMetrics, retainedFields.globalMessageNumber)`; Fokus-Tests `SleepStagesTest`, `TrendCacheTest`, `InvalidationMatrixTest`. |
| Backup-Restore (`DatabaseBackup.restoreWithRecovery` inkl. Rollback; `recoverPendingRestore`) | Beide SQLite-Stores werden transaktional ersetzt; abgeleitete Projektionen/Rollups/Positionen werden aus den wiederhergestellten Rohdaten neu aufgebaut; `HistoricalObservationRepository`/ReadPorts lesen danach frisch | `TrendCache`, `SleepCardCache`, Sportmodell (`SportModelBackup.restore`), Settings/Avatar | `finally { TrendCache.invalidate(); SleepStageInvalidation.invalidate() }`; zusätzlich Restore-Rollback-/Recovery-Pfade mit gleicher Invalidierung; `SportModelBackup.restore` ersetzt den gecachten Learner bei enthaltenen Settings. Vor-/Nachher-Parität: `BackupRestoreParityInstrumentedTest` (isoliert). |
| Datenbank-Reset (`DatabaseBackup.reset`) | Beide Stores geleert, GPS-Tracks geleert, Originaldateien gelöscht | `TrendCache`, `SleepCardCache`; Sportmodell nur soweit nicht Teil des Daten-Resets | `finally { TrendCache.invalidate(); SleepStageInvalidation.invalidate() }` auch bei partiellem Fehler; kein pauschaler Neuaufbau fremder Caches. |
| Retention / Rollup / Aggregation (`AggregationMaintenance`, `FitSelectiveRetention`, `RollupBackup`, `UnifiedMeasurements.invalidateHistorical`) | Historische Projektionssignatur wird invalidiert; Rollup-/Retention-Tabellen werden aus Rohdaten abgeleitet; `SleepCardCache` nur wenn Schlafzeilen betroffen | `TrendCache` besitzt keine direkte Invalidierung in `AggregationMaintenance`/Retention | `SleepStageInvalidation.invalidate()` bei entfernten Schlafzeilen (`AggregationMaintenance`, `MainActivity`); `UnifiedMeasurements.invalidateHistorical(db)` entfernt Historical-Signaturen. **Dokumentierter Befund:** Retention/Rollup-Läufe invalidieren `TrendCache` nicht direkt; dessen 10-min-/Tagesgrenze begrenzt höchstens die Stale-Dauer. Keine Änderung ohne Messung/Freigabe der Cache-Semantik. |
| Persönliche Einstellungen (`PersonalSettings`/SharedPreferences) | Keine Datenbankprojektion; UI/Reader lesen Einstellungen neu | Einstellungsabhängige UI, `SportRecognizer.isEnabled` | Keine globale DB-Cache-Invalidierung; Einstellungsänderungen werden über Preference-Listener/Neuzeichnen wirksam; `AppSettingsBackupTest`/`AppSettingsBackup` sichern Backup-Grenzen. |
| Gelernte Sportreferenzen (`SportRecognizer.confirm/forget/reset`, `SportModelBackup.restore`) | Keine DB-Projektion; `SportRecognition.Learner` cacht intern `prepared` und invalidiert bei `confirm/remove/clear/restore`; Feature-Extraktion bleibt unverändert | Klassifikationsergebnisse, `SportRecognizer.learner` | Learner-interne Cache-Invalidierung bereits im puren Java-Kern; keine Trend-/Sleep-Cache-Invalidierung nötig; deterministische Modell-/Roundtrip-Tests `SportModelContractTest` und `SportRecognitionSelfTest`. |

## Geprüfte Lücken / Doppelungen / unnötige Invalidierungen

- **Nicht doppelt:** FIT-Import ruft `TrendCache.invalidate()` einmal zentral im `FitObservationCommitter` (nicht zusätzlich in jedem Reader); Backup/Restore/Reset invalidieren beide UI-Caches einmal im `finally`.
- **Bewusst selektiv:** `SleepStageInvalidation.invalidateIfChanged` invalidiert nur bei Schlaf-/Kartenmetriken und Schlaf-Assessment-Nachrichten; andere FIT-Metriken lösen keine Schlaf-Cache-Invalidierung aus (Tests `InvalidationMatrixTest`).
- **Offener Befund:** Retention/Rollup/Aggregation hat keine direkte `TrendCache`-Invalidierung; keine stille Änderung in dieser Welle, da die Cache-Lebensdauer bereits durch Alter/Tageswechsel begrenzt ist und eine Änderung der Invalidierungssemantik gemessen/freigegeben werden müsste.
- **Keine neue globale Invalidierung** eingeführt.

## Welle-9-Nachweise und offener Retention-Befund

- **Automatisierte Matrix (`CacheInvalidationExpansionTest`, `InvalidationMatrixTest`, `TrendCacheTest`, `SleepStagesTest`):**
  FIT-Commit (`CirqaDatabase.commitFitFile`/`FitObservationCommitter`) invalidiert `TrendCache` und selektiv `SleepCardCache`;
  Restore/Rollback/Recovery/Reset (`DatabaseBackup` finally-Pfade) invalidieren beide UI-Caches; `AggregationMaintenance`
  invalidiert `SleepCardCache` nur bei entfernten Schlafzeilen. `CirqaLocalLog`/Live-Import enthält keine globale
  Cache-Invalidierung. `AppSettingsBackupInventoryTest` klassifiziert alle SharedPreferences-Stores; Konfigurations-
  und Modellparität (inkl. realer diskbasierter SharedPreferences, älterer/beschädigter/fehlender Modelle) prüft
  `BackupRestoreParityInstrumentedTest`.
- **TrendCache-Schlüssel:** genau ein Slot (`TrendCardView.Data` = Fitness-Overview, Ruhepuls-/Schritt-Trends,
  PairedCorrelation, Tageskennzahlen, `today`), keine per-Metrik-Schlüssel. `store` ersetzt den Slot vollständig,
  `invalidate` leert ihn; `fresh` prüft `now-storedAt < 600000 ms` und `data.today == today`.
- **Kann Retention/Rollup/Aggregation veraltete/gelöschte Werte zeigen?** Ja, bis zur 10-Minuten-/Tagesgrenze:
  `CacheInvalidationExpansionTest.retentionStyleDeletionWithoutInvalidationCanShowStaleValuesOnlyUntilBoundedExpiry`
  reproduziert einen weiterhin `fresh` gelieferten Slot nach einer angenommenen Datenlöschung ohne Invalidierung;
  danach liefert `fresh` `null`, `invalidate()` entfernt ihn sofort. Keine Datenbank wird dadurch verlängert oder
  verändert; der Slot enthält nur die bereits berechneten Anzeigewerte.
- **Ist die Grenze beabsichtigt?** Ja: `TrendCache.MAX_AGE_MS = 10 min` plus Kalendertag ist die dokumentierte
  Begrenzung gegen unbegrenzt veraltete Anzeigen, ohne bei jedem Maintenance-Lauf alle Trends neu zu rechnen
  (`TrendCacheTest` prüft Grenze/Tageswechsel/Invalidate). Sie ist keine Persistenz-/Datenkorrektheitsgrenze.
- **Auswirkung einer gezielten Invalidierung:** Ein einzelner `TrendCache.invalidate()`-Aufruf leert nur einen
  In-Memory-Slot; der nächste Trendkarten-Refresh liest/filtert neu. Keine pauschale globale Cache-Invalidierung,
  keine neue Hintergrundberechnung, keine Schema-/Retention-Änderung. Eine Einführung in Retention/Rollup wäre eine
  Semantik-/Performance-Änderung und nur mit Messung/Owner-Freigabe zulässig; in Welle 9 nicht umgesetzt.
- **Bewusst nicht invalidiert:** persönliche Einstellungen (UI liest Preferences/Listener), Live-Import (`TrendCache`
  bleibt bis Ablauf/neuem FIT-Commit), Sport-Learner bleibt lokal (`prepared`-Cache im puren Kern).
