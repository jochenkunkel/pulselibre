# Welle 16B Quest 4: Schreibfreie Shadow-Parität (synthetische Fixtures, nicht produktiv)

**Status:** reine synthetische Vergleichsbasis in `Wave16bShadowParityInstrumentedTest` (isolierte getrennte A/B-DBs);
keine Doppelschreibung, keine produktive CIRQA-Umschaltung, keine Produktionsdaten/Hardware/Energiebehauptung.
B nutzt ausschließlich testweise `measuredAtEpochMillis = receivedAtEpochMillis` und synthetische Sample-IDs zur
Projektionsabbildung; das ist **nicht** die produktive Zeitbasis-/Identitätsentscheidung (siehe
`WAVE16B_CIRQA_MAPPING_TIME_IDENTITY.md`).

## Reproduzierbares Fixture

- Fixer lokaler Referenztag `2026-12-25 12:00` in `ZoneId.systemDefault()`; aktuelle Tagesereignisse (innerhalb des
  Tages) + zwei Vortage für Tages-Zähler/Ruhepuls. Alle Zeiten relativ zum lokalen Mittag, deterministisch sortiert.
- 27 kanonische Vorschläge aus 13 GarminRealtime-Realtime-Events: HeartRate (bpm + resting, mit fehlendem
  `restingBpm` in zwei Events), Steps (count + goal) mehrfach, Calories (total + active), Intensity
  (moderate + vigorous), Hrv (`rr_ms`), Stress, SpO2, BodyBattery, Respiration; Vortage mit HeartRate+Resting und
  Steps; plus zwei HR-Events ohne resting und ein weiteres Steps-Event. Keine Schlaf-/FIT-Events.
- A: bestehender R1-Event-Pfad (`CirqaDatabase.insertLine` mit `schema/type=reading/received_at_utc/service` und
  JSON-Feldern wie `CirqaLocalLog.reading`); die abgeleitete LIVE-Projektion wird wie im Produktivpfad vor dem
  Sport-Reader mit `UnifiedMeasurements.refreshForRead()` aktualisiert; alle Reader laufen unverändert über
  `events`/`UnifiedMeasurements`.
- B: `CirqaCanonicalMapping.map` → `CanonicalObservationRecord` → `DatabaseCanonicalObservationStore.appendAtomic`
  in getrennter isolierter DB; danach explizite Geräteauswahl über `MeasurementDeviceSelectionStore.select` und
  kanonische Reader (`CirqaDashboardReader`, `CirqaHistoryReader`, `DatabaseTrendCardReadPort`,
  `HistoricalObservationSportSignalsReadPort`, `CanonicalDeviceObservationReader`).
- Export: Legacy-Projektion aus `LiveReadingFields.rows`/`RawExportRecord`, kanonische Projektion aus den Proposal-
  Feldern; Vergleich über `RawDataExport.exportRawCsv`/`exportRows` (Header identisch, 27 Zeilen).

## Ergebnis / konkrete Differenzen (Stand Testcode)

| Bereich | Parität | Belegte Differenz / Risiko |
|---|---|---|
| Dashboard (`CirqaDashboardReader`) | Herzfrequenz 72 bpm, Schritte 1234, Schrittziel, SpO₂ 97 %, RR 850 ms, Stress 24 / 100, Body Battery 65 / 100, Atmung 16 / min, Kalorien gesamt 900, Moderate/Vigorous stimmen überein | **Ruhepuls:** Legacy-Dashboard nimmt nur das neueste Service-6-Event; dessen `resting_bpm` fehlt (fehlender optionaler Wert) → „Keine Messdaten“; kanonische Projektion speichert `resting_heart_rate` getrennt und zeigt **56 bpm**. **Kalorien aktiv:** Legacy-R1 zeigt 100 (JSON `active`); kanonisch `calories_active_live`, bestehender Dashboard-/Energie-Lookup sucht aber `active_calories` → „Keine Messdaten“. Keine stillen 0-Ersatzwerte; Entscheidung über Reader-Key nötig. |
| Tageswerte (`DatabaseDailyValueReadPort` vs. CanonicalDeviceObservationReader) | Alle 12 kompatiblen `DashboardMeasurement`-Metriken (Pulse, Resting, Steps, Goal, SpO2, RR, Stress, BodyBattery, Respiration, Calories total, Moderate, Vigorous) haben gleiche Zeit-/Wertelisten | `CALORIES_ACTIVE` weicht wegen `active_calories`-Key ab (Legacy vorhanden, kanonisch leer unter diesem Lookup). |
| History (`CirqaHistoryReader`, DAY) | `heart_rate`, `spo2`, `stress`, `respiration`, `resting_heart_rate`, `body_battery` haben gleiche Zählung/Buckets (Start/Ende/Min/Median/Max/Count/Mean) | Kein Sleep aus Realtime: `DatabaseSleepStageReadPort` ist in A und B leer; es werden keine Schlafstufen erfunden. FIT-Sleep bleibt unverändert im FIT-Pfad. |
| Trend (`DatabaseTrendCardReadPort`) | Resting-Pulse- und Steps-Reihen (inkl. `stepsWithToday`) stimmen für Vortage/Heute wert-/zeitgleich überein (Legacy-Rohreihenfolge neueste-zuerst, kanonisch älteste-zuerst; Vergleich deterministisch sortiert); beide `activeCalories` leer (FIT-Tabelle leer; kanonisch `active_calories` fehlt) | **Stress:** Legacy-Trend liest `UnifiedMeasurements.points(BAND,"stress")` (keine BAND-Daten → leer), kanonisch sieht Live-Stress; **Moderate/Vigorous:** Legacy liest direkte `observations`-Tabelle (in A leer), kanonisch vorhanden; **aktive Kalorien:** Key-Lücke `calories_active_live` vs. `active_calories`. |
| Sport (`DatabaseSportRecognitionSignalsReadPort` vs. `HistoricalObservationSportSignalsReadPort`) | Herzfrequenz- und Steps-Punkte (Zeit/Wert) stimmen; Speed bleibt leer; keine erfundenen Signale | Keine in diesem Fixture; Legacy-LIVE-Fallback und kanonischer Single-Device-Pfad liefern gleiche HR/Steps. |
| Export (`RawDataExport`) | 27/27 Datensätze gleiche Werte/Zeiten/Metrik-Semantik; gleicher CSV-Header | CSV-Metriknamen unterscheiden sich durch Legacy-Rohfelder vs. kanonische Keys (`bpm`→`heart_rate`, `goal`→`step_goal`, `total`→`calories_total`, `active`→`calories_active_live`, `moderate`/`vigorous`→`*_activity_minutes`, `spo2_percent`→`spo2`, `breaths_per_min`→`respiration`); SpO₂-Einheit `%` vs. `percent`-Alias; Legacy-Device `CIRQA`/Event-Sample-ID vs. synthetische kanonische Device-/Sample-ID. Vor Produktivcutover ist eine eindeutige Export-Projektion zu entscheiden/getestet zu werden. |
| Sleep | Real-R1-Realtime enthält keine Sleep-Stages; A/B leer; keine erfundenen Daten | FIT-Sleep bleibt bestehen; kein Fit-Event in diesem Realtime-Fixture. |

**Konsequenz:** Die synthetische Shadow-Parität bestätigt die kompatible Projektion für Herzfrequenz/Schritte/SpO₂/
Stress/Atmung/RR/Tageswerte/History/Sport, liefert aber konkrete, nicht still wegzudefinierende Differenzen für
Ruhepuls-Latest-Schatten, aktive Kalorien, Trend-Live-Stress/Intensität und Export-Namen/Einheiten. Diese sind
Bestandteil des Welle-17-Migrationsplans (`WAVE17_R1_CANONICAL_MIGRATION_PLAN.md`) und benötigen Owner-Entscheidung;
der Test verändert keine produktiven Schreiber/Reader und führt keine reale Doppelspeicherung aus.
