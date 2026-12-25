# Welle 16D Quest 4: Mapping-, Quellen- und Reader-Verträge (Vorbereitung, kein Produktiv-Cutover)

**Status:** reine Vertrags-/Dokumentations-/Testvorbereitung; keine produktive CIRQA-Umschaltung, keine neue
medizinische Bewertung, keine Änderung bestehender Energie-/Kalorienberechnungen, keine Schema-/Backup-Version.
Endgültige Entscheidungen D1–D7 bleiben beim Owner.

## 1. Mapping-Vertrag (9 Reading-Typen, 13 Zielmetriken)

`CirqaCanonicalMapping` ist weiterhin nicht an den R1-/Produktiv-Schreibpfad angeschlossen. Verbindlich präzisiert:

- **Technische Speicherzulassung = `MetricCatalog.Use.RAW_VALIDATION`**, explizit im Mapping verwendet; kein
  impliziter Fallback auf `SCIENCE_ANALYSIS`/`RAW_VALIDATION` mehr. Wissenschaftliche Qualitäts-/Anwendungsregeln
  bleiben getrennt und werden nicht neu erfunden.
- **Ruhepuls ist ein wiederholt übermittelter Tageswert** (`CirqaValueSemantics.REPEATED_DAILY_VALUE`), kein
  Momentan-Gauge und keine neue Messgröße. `resting_bpm == null` → Proposal weggelassen (nie 0 bpm). Legacy-Dashboard
  nutzt nur das neueste Service-6-Event (`CirqaDashboardReader`), kanonischer Pfad speichert `resting_heart_rate`
  getrennt und liest den letzten Tageswert; `RestingPulseDaily` bildet daraus einen Tageswert (Median/Tagesauswahl).
  Beide Verhalten sind bewusst getrennt dokumentiert; die endgültige Dashboard-Latest-/Tageswert-Regel ist D3.
- **Tageszähler und Ziele:** `steps`, `calories_total`, `calories_active_live`,
  `moderate_activity_minutes`, `vigorous_activity_minutes` = `CUMULATIVE_DAY_COUNTER`; `step_goal` =
  `DAILY_TARGET` (0 = ungesetzt → weggelassen); alle übrigen = `REALTIME_GAUGE` (ausgenommen
  `resting_heart_rate` = `REPEATED_DAILY_VALUE`).
- **Keine erfundenen Werte:** fehlende optionale Felder werden weggelassen; unbekannte Services/Reading-Paare
  abgelehnt; negative Empfangszeit abgelehnt; Einheiten kommen aus `MetricCatalog`.

## 2. Expliziter Active-Calories-Quellenvertrag (Owner-Freigabe: getrennt bleiben)

`ActiveCaloriesSourceContract` (in `wearable-core`) hält die Trennung formal fest:

| Quelle | Metrik-Key | Einheit | Bedeutung | Darf nicht |
|---|---|---|---|---|
| LIVE-Gerät | `calories_active_live` | kcal | CIRQA/Garmin Realtime Service 8 `active` Tageszähler | nicht als `active_calories` gelesen/umbenannt/addiert |
| FIT-Historie | `active_calories` | kcal | FIT Monitoring 55/19, Tageszähler je Aktivitätstyp | nicht mit Live-Werten addiert/vermischt |

Inventar der betroffenen Reader/Consumer (Stand 16B):
- `CirqaDashboardReader`/`DashboardSummaryReadPort`: Dashboard `CALORIES_ACTIVE` und Energie-Forecast lesen
  `active_calories` (FIT-Key); Legacy-R1-JSON `active` bleibt separat; `calories_active_live` wird derzeit **nicht**
  im Dashboard angezeigt.
- `DatabaseDashboardSummaryReadPort.readCanonical`: `metrics`/Energie-Query nutzen `active_calories`.
- `TrendCardReadPort`: `activeCalories` liest `active_calories`.
- `MonitoringDailyTotals`/`EnergyLevelForecast`: nur FIT-`active_calories`-Samples.
- `FitSelectiveRetention`: `active_calories` FIT.
- `DatabaseUnifiedExportReadPort`/`RawDataExport`: exportiert gespeicherte Metrik-Keys getrennt; keine stille
  Addition/Umbenennung. Test mit tatsächlichem Export-Reader belegt beide Zeilen separat.
- `UnifiedMeasurements`/`LiveReadingFields`: Legacy-LIVE-Key heißt `active`; FIT-Key `active_calories`; kanonisch
  `calories_active_live`.
- `HistoryOverviewView`/`DashboardMeasurement`: Labels bleiben quellenspezifisch.

Expliziter Quellenvertrag: keine gemeinsame Summe, kein Alias, keine Priorität ohne Owner-Entscheidung D3.

## 3. Tageszähler-/Reset-Szenarien (nur Dokumentation/Tests, keine Regeländerung)

Bestehende Aggregationsregel (`DailyAggregation.group`): Steps = Maximum der Tageswerte; Resting Pulse = Median der
Tageswerte (exakte Wiederholungen dedupliziert). `DailyCounterResetContractTest` modelliert:
Reset 8000→200 am selben Tag (ergibt weiterhin 8000 = dokumentierte Legacy-Konvention), verspätete Vortagslesung
(bleibt Vortag), Tageswechsel mit fallendem Zähler (getrennte Tage), Out-of-order-Einlieferung (max unabhängig von
Reihenfolge), wiederholter Ruhepuls. **Keine produktive Änderung** der Aggregations-/Reset-Regel; Epoch-/Reset-Semantik
ist offene Owner-Entscheidung.

## 4. Export-Parität mit tatsächlichem Produktions-Reader

`Wave16dMappingReaderContractInstrumentedTest` nutzt ausschließlich `DatabaseUnifiedExportReadPort.write` mit
tatsächlichen `events`/`observations`/`unified_measurements` (keine manuell nachgebildeten `RawExportRecord`-Listen):
- Header und CSV-Feldvertrag bleiben gleich (`device_id,metric,measured_at_utc,measured_at_epoch_ms,value,unit,sample_id,received_at_utc`).
- Kanonische Mapping-Werte/Zeiten stimmen nach der dokumentierten Metriknamen-Projektion mit dem Legacy-Export
  überein; Geräte-ID bleibt `CIRQA` vs. kanonische Geräte-ID.
- Belegte inkompatible Unterschiede: Metriknamen (`bpm`→`heart_rate`, `resting_bpm`→`resting_heart_rate`,
  `goal`→`step_goal`, `total`→`calories_total`, `active`→`calories_active_live`, `spo2_percent`→`spo2`) und
  SpO₂-Einheit `%` vs. `percent`; Sortierung erfolgt deterministisch nach Zeit/Gerät/Metrik/Sample.
- `calories_active_live` und `active_calories` erscheinen als zwei getrennte Zeilen; keine Summe.

## 5. Reader-Prioritäten und offene Entscheidungen

- Legacy-Default (`CirqaDefault`) liest weiterhin CIRQA-JSON/FIT/BAND; kanonische Geräteauswahl liest nur die
  gewählten Geräte-Metriken. Keine automatische Vermischung.
- Bei explizit gewähltem Gerät mit FIT- und Generic-Zeilen derselben Metrik entscheidet `HistoricalObservationRepository`
  nach Zeitstempel (Tie-Breaker Device/Metric/Sample); es gibt keine neue FIT/Generic-Priorität. Das ist offen für D3.
- Kategorisierung: **echte Parität** (HR, Steps, SpO₂, Stress, Respiration, RR, BodyBattery, übrige Tageswerte);
  **beabsichtigte Verbesserung/Transparenz** (Ruhepuls-Tageswert, Tagesziel-Tagesgrenze, Schlaf-Herkunft);
  **inkompatibel** (`calories_active_live` ≠ `active_calories`, Export-Namen/SpO₂-Unit, same-ms-Dedupe);
  **offen** (Ruhepuls-Latest-Regel, aktive Kalorien im Dashboard, Export-Projektionsvertrag, Reader-Prioritäten,
  Counter-Reset/Epoch).
