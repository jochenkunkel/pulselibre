# Kanonischer Messgrößen-Katalog (AP07.05, Welle 6)

Stand: `d7d7f30f` + Welle-6-Slices. Quelle der zentralen Android-freien Semantik ist
`datenaggregation/src/main/kotlin/de/pulselibre/datenaggregation/MetricCatalog.kt`;
`AggregationMetricPolicy.fit/live` werden daraus abgeleitet. Die Tabelle beschreibt das
tatsächliche Verhalten von Speicherung, Anzeige und Aggregation. Es werden keine medizinischen
Grenzwerte oder Qualitätsbewertungen erfunden; wo Quellcode keine Qualitätsaussage hat, steht „keine
explizite Qualitätsbewertung“ oder die bestehende `UNVERIFIED`-Kennzeichnung.

## Kanonische Messgrößen

| Kanonischer Schlüssel | Einheit (gespeichert / Anzeige) | Rohdaten-Semantik | Darstellungs-Semantik | Aggregation | Herkunft / Quellschlüssel | Qualität | Fehlende Werte | Gerätespezifische Besonderheiten |
|---|---|---|---|---|---|---|---|---|
| `heart_rate` | `bpm` / `bpm` | FIT Herzfrequenz (Messzeit) oder Live-Service-6 `bpm` (Empfangszeit) | Ein Herzfrequenz-Chart; Herkünfte bleiben getrennt | `MEAN_MIN_MAX` (Gauge) | FIT `heart_rate`; LIVE `bpm` | `PROFILE_VALID` | Keine Zeile oder Wert ≤ 0 ist keine Messung | Live nutzt Empfangszeit, FIT Messzeit; nie über Herkünfte interpoliert |
| `spo2` | `percent` / `%` | FIT 269 SpO₂ in Prozent; Live-Service 19 `spo2_percent` in `%` | Sauerstoffsättigung; ausdrücklich `UNVERIFIED`/experimentell | `MEAN_MIN_MAX` (Gauge), Bereich 1–100 | FIT `spo2`; LIVE `spo2_percent` | `UNVERIFIED` | Lücken bleiben Lücken | Einheiten-String abweichend (`percent` vs. `%`), Schlüssel abweichend |
| `respiration` | `breaths/min` / `/min` (History), `Atemzüge/min` (Dashboard) | FIT 297 Atemfrequenz; Live-Service 21 `breaths_per_min` | Atemfrequenz-Chart/Dashboard | `MEAN_MIN_MAX` (Gauge), > 0 bis 100 | FIT `respiration`; LIVE `breaths_per_min` | `PROFILE_VALID` | Live-Statuscodes -100/-200/-300 und ≤ 0 sind keine Messwerte | History-Anzeigegrenze 1–60 weicht von Science-Projektion (0 exklusiv–100) ab |
| `stress` | `device_scale` / `Geräteskala 0–100` bzw. leer | Proprietärer FIT-227-Stresslevel oder Live-Service-13-Stress | Geräteskala, kein klinischer Schwellenwert | `MEAN_MIN_MAX` (Gauge), 0–100 | FIT `stress`; LIVE `stress` | `PROFILE_VALID` | Negative Werte werden ausgeschlossen; Lücken bleiben | FIT-Science nutzt 1–100, Live 0–100; gleicher Schlüssel in beiden Herkünften |
| `hrv` | `ms` / `ms` | FIT 371 `hrv_value` (5-Minuten-Fenster, Skala 128) | HRV-Chart in ms, `UNVERIFIED` | `MEAN_MIN_MAX` (Gauge), > 0 bis 300 | FIT `hrv` | `UNVERIFIED` | Nichtpositive Werte ungültig; keine 5-Minuten-Zeile = fehlend | Nicht mit Nacht-/Wochenwert vermischen |
| `resting_heart_rate_7day` | `bpm` / `bpm` | FIT 211/0: 7-Tage-Mittel des Ruhepulses | Bleibt in der Aggregations-Allowlist, wird aber nicht als Tageswert verwendet | `MEAN_MIN_MAX` (Gauge), 1–240 | FIT `resting_heart_rate` | `PROFILE_VALID` | Kein Tageswert wird aus dem 7-Tage-Mittel erfunden | Namenskollision mit dem History-Spec-Schlüssel `resting_heart_rate` |
| `resting_heart_rate` (Tageswert) | `bpm` / `bpm` | FIT 211/1 Tageswert; Live `resting_bpm` wird in Herzfrequenzpaketen wiederholt | Ein Ruhepulswert je lokalem Tag: FIT 211/1 schlägt letzten Live-Wert | `MEAN_MIN_MAX` (Gauge), 1–240 | FIT `current_day_resting_heart_rate`; LIVE `resting_bpm` | `PROFILE_VALID` | Tag ohne Quelle fehlt; Wiederholungen zählen nicht mehrfach | `RestingPulseDaily` setzt die Tagesregel durch; 211/0 bleibt ausgeschlossen |
| `speed` | `m/s` / `m/s` | FIT-Geschwindigkeit; keine Phone-Geschwindigkeit als Athletengeschwindigkeit | Aktivitäts-/Analysegeschwindigkeit | `MEAN_MIN_MAX` (Gauge), ≥ 0 | FIT `speed` | `PROFILE_VALID` | Fehlend statt 0 | Nur Band-FIT-Speed; Sportfenster filtern 0–40 m/s |
| `skin_temperature_deviation` | `°C` / `°C` | FIT 398/1 `average_deviation` relativ zur Gerätebasis | Nachtkontext, keine Kerntemperatur | `MEAN_MIN_MAX` (Gauge) | FIT `skin_temperature_deviation` | `PROFILE_VALID` | Fehlend, keine Basiserfindung | Gerätebaseline-relativ |
| `skin_temperature_7_day_deviation` | `°C` / `°C` | FIT 398/2 `average_7_day_deviation` | 7-Tage-Kontext, nicht mit Nachtabweichung mischen | `MEAN_MIN_MAX` (Gauge) | FIT `skin_temperature_7_day_deviation` | `PROFILE_VALID` | Fehlend | Gerätebaseline-relativ |
| `distance` | `m` / `m` | FIT-Record-Distanz, kumulativ innerhalb Aktivität | Aktivitätsdistanz | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | FIT `distance` | `PROFILE_VALID` | Fehlender Counter fehlt | Rollup nimmt letzten Wert, keine Summierung von Snapshots |
| `active_time` | `s` / `s` | FIT-Monitoring 55/4 `active_time`, Skala 1000 | Monitoring-Aktivitätszeit | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | FIT `active_time` | `PROFILE_VALID` | Fehlend | Kumulativ je Aktivitätstyp; nicht über Records summieren |
| `active_calories` | `kcal` / `kcal` (Dashboard-Anzeigeeinheit leer) | FIT-Monitoring 55/19 `active_calories` (uint16 kcal), per Rang mit Aktivitätstyp gepaart | Tageswert; `MonitoringDailyTotals` summiert letzte Werte je Aktivitätstyp | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | FIT `active_calories` | `PROFILE_VALID` | Unpaarige Records werden übersprungen; nicht-monotone Tage ungültig | Record exakt lokale Mitternacht beendet Vortag; neuer File setzt Zähler zurück; Live `active` ist getrennt |
| `monitoring_cycles` | `cycles` / `cycles` | FIT-Monitoring 55/3, in `FitRetentionLedger` mit /2.0 normalisiert | Monitoring-Zyklus-Zähler, kein eigenes History-Chart | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | FIT `monitoring_cycles` | `PROFILE_VALID` | Fehlend | Normalisierung `/2.0` dokumentiert |
| `moderate_activity_minutes` | `min` / `min` | FIT 55/33 oder Live-Service-10 `moderate` | Moderate Intensitätsminuten, Herkünfte getrennt | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | FIT `moderate_activity_minutes`; LIVE `moderate` | `PROFILE_VALID` | Fehlend | Unterschiedliche Quellschlüssel; keine quellenübergreifende Summe definiert |
| `vigorous_activity_minutes` | `min` / `min` | FIT 55/34 oder Live-Service-10 `vigorous` | Intensive Intensitätsminuten, Herkünfte getrennt | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | FIT `vigorous_activity_minutes`; LIVE `vigorous` | `PROFILE_VALID` | Fehlend | Unterschiedliche Quellschlüssel; keine quellenübergreifende Summe definiert |
| `body_battery` | `device_scale` / `Geräteskala 0–100` | Live-Service-20 `body_battery` | Body Battery, Dashboard experimentell | `MEAN_MIN_MAX` (Gauge), 0–100 | LIVE `body_battery` | `UNVERIFIED` | Lücke bleibt Lücke | Proprietäre Live-Geräteskala |
| `rr_ms` | `ms` / `ms` | Live-Service-12 RR-Intervall (nicht RMSSD) | RR-Intervall | `MEAN_MIN_MAX` (Gauge), > 0 | LIVE `rr_ms` | `PROFILE_VALID` | Nichtpositiv ungültig | Keine HRV-Ableitung geändert |
| `step_goal` | `steps` / `steps` (Dashboard-Anzeigeeinheit leer) | Live-Service-7 `goal` (Tagesziel, kein kumulativer Messwert) | Schritt-Ziel neben Schritten | `LAST_VALUE_PER_BUCKET` (Counter), > 0 | LIVE `goal` | `PROFILE_VALID` | Fehlend; 0 kein gültiges Ziel | Bestehende Policy klassifiziert das Ziel als COUNTER; Katalog macht dies explizit |
| `steps` | `steps` / `Schritte (Tageszähler)` | Live-Service-7 kumulativer Tageszähler | Schritte und Sport-Recognition-Eingabe | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | LIVE `steps` | `PROFILE_VALID` | Lücken sind fehlend, nicht 0; Reset startet neue Epoche ohne negativen Delta | `LiveReadingFields` speichert `steps`; synthetische Sport-Tests nutzten historisch `count`, Algorithmus ignoriert Einheitentext |
| `calories_total` | `kcal` / `kcal` (Dashboard-Anzeigeeinheit leer) | Live-Service-8 `total` | Dashboard-Gesamtkalorien | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | LIVE `total` | `PROFILE_VALID` | Fehlend | Gerätespezifischer Live-Zähler |
| `calories_active_live` | `kcal` / `kcal` (Dashboard-Anzeigeeinheit leer) | Live-Service-8 `active` | Dashboard-Aktivkalorien | `LAST_VALUE_PER_BUCKET` (Counter), ≥ 0 | LIVE `active` | `PROFILE_VALID` | Fehlend | Getrennt von FIT `active_calories`; keine `MonitoringDailyTotals`-Paarung |
| `sleep_level` | `profile_code` / Schlafphasencode | FIT 275/0: 0 unermesslich, 1 wach, 2 leicht, 3 tief, 4 REM | Phasen-Timeline, kein Mittelwert/Rollup; erster Report öffnet die Nacht | `NONE` (Code, kein Gauge/Counter) | FIT `sleep_level` | `PROFILE_VALID` | Code 0 bleibt leer; unbekannte Codes ignoriert; keine Phase aus Stille erfunden | Profil-Enum, `SleepStages` filtert `profile_code` 0–4 |
| `hrv_last_night_average` | `ms` / `ms` | FIT 370/1 Nachtmittel | Nacht-HRV-Zusammenfassung (nicht 5-Min-Serie) | `NONE` | FIT `hrv_last_night_average` | `UNVERIFIED` | Fehlend | Eigener Schlüssel |
| `hrv_weekly_average` | `ms` / `ms` | FIT 370/0 Wochenmittel | Wochen-HRV | `NONE` | FIT `hrv_weekly_average` | `UNVERIFIED` | Fehlend | Eigener Schlüssel |
| `hrv_last_night_5_min_high` | `ms` / `ms` | FIT 370/2 Nacht-Peak | Nacht-HRV-Peak | `NONE` | FIT `hrv_last_night_5_min_high` | `UNVERIFIED` | Fehlend | Eigener Schlüssel |

## Weitere FIT-Profilfelder (Kontext, keine kanonischen Zeitreihen)

`FitHistoricalObservations.Metric` enthält darüber hinaus die vollständigen rohen FIT-Profilfelder
für Aktivitäten, Laps, Zonen, Schlafbewertungen, Naps und Geräte-Metadaten (Einheiten jeweils direkt
am Enum-Eintrag, z. B. `activity_avg_heart_rate` in `bpm`, `activity_distance` in `m`,
`sleep_assessment_*` als Score/Count ohne Zeitstempel). Diese Felder sind decoded Roh-/Kontextdaten:
- Sie sind **nicht** Teil der `AggregationMetricPolicy.fit`-Allowlist und werden nicht gerollt.
- Fehlende Zeitstempel bleiben `MISSING_TIMESTAMP` (insbesondere `sleep_assessment`), es wird keine
  Zeit erfunden.
- Profil-Codes (`profile_code`) sind Codes, keine numerischen Messwerte und werden nie gemittelt.
- Die vollständige Feldliste bleibt die einzige Quelle im Decoder-Enum und in
  `FitProfileFieldRegistry`; keine zweite Liste im UI.

## Identifizierte widersprüchliche / mehrfach implementierte Definitionen

1. **SpO₂-Einheit:** FIT speichert `percent`, Live speichert `%` (Schlüssel `spo2_percent`), Anzeige `%`.
2. **Atemfrequenz-Grenzen und -Einheiten:** History `1..60` und Anzeige `/min`; FIT-Science `> 0..100`,
   Live-Science `> 0..100` mit Statuscodes `-100/-200/-300`; Dashboard `1..100` und Anzeige
   `Atemzüge/min`; Rohspeicher `breaths/min`.
3. **Stress-Grenzen:** FIT-Science `1..100`, Live-Science/Dashboard `0..100`, History `0..100`;
   negative Live-Werte werden ausgeschlossen; derselbe gespeicherte Schlüssel `stress` dient beiden
   Herkünften.
4. **Ruhepuls-Namenskollision:** FIT-Schlüssel `resting_heart_rate` ist das 7-Tage-Mittel (211/0) und
   wird bewusst nicht als Tageswert genutzt; der History-Spec-Schlüssel `resting_heart_rate` meint
   jedoch den Tageswert aus FIT 211/1 `current_day_resting_heart_rate` bzw. Live `resting_bpm`.
5. **Kalorien-Doppeldefinition:** FIT `active_calories` (Monitoringzähler mit Rang-Paarung,
   Mitternachts-Schlussrecord und lokalem Reset) vs. Live `active` (Service-8-Zähler ohne diese
   Tagesregel); Dashboard zeigt beide ohne Einheit an.
6. **Schritte-Einheit in Fixtures:** `LiveReadingFields` schreibt `steps`, Sport-Tests verwenden
   `"count"` in synthetischen `ProjectionPoint`s; die Query/der Algorithmus filtern nach Herkunft/
   Zeit und nicht nach dem Einheitentext. (Dokumentiert; keine stille Umdeutung.)
7. **Ziel als Counter:** `goal` ist fachlich ein Tagesziel, wird von der bestehenden Policy aber als
   `COUNTER` geführt. Der zentrale Katalog bewahrt die bestehende Policy und markiert die Abweichung.
8. **Mehrfachdefinitionen außerhalb des Katalogs:** `HistoryMetricCatalog.SPECS` hält eigene
   Anzeige-Aliase/Grenzen/Einheiten; `FitHistoryReader.BandSeries` hält eigene
   `metric/unit/range`-Tupel; `ScienceSeriesLoader` hält eigene `ScienceSeriesSpec`-Grenzen;
   `MonitoringDailyTotals` implementiert die FIT-Kalorien-Tagesregel separat. Diese bleiben in
   dieser Welle unverändert, damit keine medizinische/Anzeige-Semantik ohne Golden-Abgleich
   verschoben wird; folgende Slices können sie schrittweise an `MetricCatalog` binden.
9. **Qualität / Herkunft:** `ProjectionPoint` (Zeit, Wert, Einheit) trägt keine Qualitäts- oder
   Sample-ID-/Provenienzfelder. `HistoricalObservation` trägt `provenance`/`qualityKind`/`timeBasis`;
   `UnifiedMeasurements.points` darf fehlende Metadaten nicht erfinden. `ScienceSeriesLoader` markiert
   SpO₂/HRV als `UNVERIFIED`; Sentinels werden nur nach dokumentierten Regeln ausgeschlossen.

## Verbindliche Kontextregeln (Welle 8)

`MetricDefinition.validRange` existiert nicht mehr als globale Bereichsquelle. Jede Verarbeitungsstufe wählt
ihre Regel explizit über `MetricCatalog.contextRule(key, Use, source)`:

| Verarbeitungsschritt | Regel |
|---|---|
| Rohdaten-/Vertragsvalidierung | `Use.RAW_VALIDATION` (nur explizit für Rohdaten; **nicht** für Anzeige/Wissenschaft/Aggregation) |
| FIT-/Band-Tages-/History-Serien | `Use.FIT_HISTORY_DISPLAY` (z. B. `BandSeries`) |
| History-Diagramm/-Darstellung | `Use.HISTORY_DISPLAY` (`HistoryMetricCatalog.SPECS`) |
| Dashboard-Plausibilität/-Einheit | `Use.DASHBOARD_DISPLAY` (`DashboardMeasurement`) |
| Wissenschaftliche Projektion | `Use.SCIENCE_ANALYSIS` mit `MetricSource` (`ScienceSeriesLoader`) |
| Aggregation Gauge/Counter | `AggregationMetricPolicy` / `MetricCatalog.aggregationMap` (Kinds, keine Wertebereiche) |

Die Regeln bleiben absichtlich unterschiedlich: SpO2 History 50–100 vs. Science 1–100 (`percent`/`%`),
Respiration History 1–60 vs. FIT-Science >0–100 vs. LIVE 1–100 mit Statuscodes `-100/-200/-300`, Stress FIT
1–100 vs. LIVE/Dashboard/History 0–100, Tages- vs. 7-Tage-Ruhepuls, FIT- vs. LIVE-Kalorien, Steps
`count`/`steps`, Goal-Counter-Sonderfall. Architektur- und Golden-Tests verhindern eine Rückkehr zu globalen
Bereichen oder eine Vermischung der Kontexte.
