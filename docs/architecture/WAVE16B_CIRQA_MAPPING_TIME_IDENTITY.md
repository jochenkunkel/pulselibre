# Welle 16B Quest 2/3: CIRQA-Realtime-Mapping, Zeitbasis und Sample-Identität (Entwurf, nicht produktiv)

**Status:** reine, Android-freie Konzepte/Tests in `wearable-cirqa` (`CirqaCanonicalMapping.kt`,
`CirqaTimeAndSampleIdentity.kt`); **nicht** an den produktiven CIRQA-Schreibpfad angeschlossen, keine Änderung am
R1-Recorder/FIT-Pfad, keine neue Schema-/Backup-Version, keine Produktivumschaltung. Endgültige Zeitbasis-/Identitäts-
und Aktivierungsentscheidung bleibt beim Owner.

## Quellcode- und Datenbefund

- `GarminRealtime.kt` dekodiert neun Services: `6` HeartRate(bpm, restingBpm?), `7` Steps(count, goal),
  `8` Calories(total, active), `10` Intensity(moderate, vigorous), `12` Hrv(rrMs), `13` Stress(level),
  `19` SpO2(percent), `20` BodyBattery(level), `21` Respiration(breathsPerMinute). Validierungen sind vorhanden
  (z. B. HR 1..240, SpO2 1..100, Stress 0..100, BodyBattery 0..100, Respiration 1..100, HRV > 0); diese werden nicht
  verändert/verschärft.
- `CirqaMlGattClient`/`CirqaMlHandshakeProbe` liefern beim Realtime-Notify `serviceCode + Reading` nur zusammen mit
  Empfangszeit (`System.currentTimeMillis()` in `CirqaWearableComposition.startCollection`). Das Protokollpayload
  enthält **keine** Gerätemesszeit und keine stabile Event-ID. `CirqaMlHandshakeProbe.syncHistory` liefert
  Progress/Status/SessionEnded; FIT-History bleibt der bestehende FIT-Pfad.
- `GarminRealtimeWearableMapping.kt` ist der bisherige Bridge-Pfad (`metricId="cirqa.service.*"`, Pair/null-Zeit);
  die kanonische Integration überspringt diese Marker. Der neue reine Mapper ändert diese Bridge **nicht**.
- `MetricCatalog` ist die zentrale Definition für Zielmetrik/Einheit/Kind/Rohvalidierung; `MeasurementAnalysisContract`
  wird für die reine Wert-/Einheitenprüfung genutzt (keine neuen medizinischen Grenzwerte). `CanonicalObservationRecord`
  verlangt eine nicht-negative `measuredAtEpochMillis` und eine Sample-ID; deshalb erzeugt der reine Mapper bewusst
  **keine** `CanonicalObservationRecord`-Zeile, solange Messzeit/Sample-Regel ungeklärt sind.

## Vollständige Mapping-Matrix (alle tatsächlich unterstützten Realtime-Reading-Typen)

| Service | Quellfeld / Reading | Zielmetrik (MetricCatalog) | Einheit | Werttyp / Semantik | Zeitbasis im Vorschlag | Qualität | Provenienz | Bestehende Auswertungskonsumenten (canonical/readers) | Ungeklärt |
|---|---|---|---|---|---|---|---|---|---|
| 6 | `HeartRate.bpm` | `heart_rate` | `bpm` | Integer→Double, Gauge, Momentanwert | `UNKNOWN_DEVICE_MEASUREMENT_TIME`; Empfangszeit separat | `qualityCode=null` → UNATTESTED, keine Erfindung | `protocolId=garmin-realtime`, `sourceKind=LIVE`, keine Zeitbasis | `CirqaDashboardReader` (canonical PULSE), `DashboardSummaryReadPort`, `HistoryReadPort`/`UnifiedMeasurements`, `DatabaseTrendCardReadPort`, `HistoricalObservationSportSignalsReadPort`/`SportSignalAnalyzer` | Zeitbasis, Sample-ID, Produktivaktivierung |
| 6 | `HeartRate.restingBpm` | `resting_heart_rate` | `bpm` | Integer→Double, Gauge, Momentanwert | wie oben | wie oben | wie oben | `CirqaDashboardReader` RESTING_PULSE, History, Trend (`restingPulseRows`), `UnifiedMeasurements` | bei `null`: **weggelassen**, nie `0`; Zeitbasis/ID |
| 7 | `Steps.count` | `steps` | `steps` | UInt32→Double, **Tageszähler** (kumulativ) | wie oben | wie oben | wie oben | Dashboard STEPS, History/Unified, Trend (`stepsRows`/`stepsWithTodayRows`), Sport/Step-Activity | Tageswechsel/Reset-Semantik, Zeitbasis/ID |
| 7 | `Steps.goal` | `step_goal` | `steps` | UInt32→Double, **Tagesziel**, kein Messwert | wie oben | wie oben | wie oben | Dashboard GOAL, Trend/Goal-Anzeigen | `0` = ungesetzt → **weggelassen** (MetricCatalog-Regel); kein 0-Ziel |
| 8 | `Calories.total` | `calories_total` | `kcal` | UInt32→Double, **Tageszähler** | wie oben | wie oben | wie oben | Dashboard CALORIES_TOTAL (canonical Reader), `DashboardSummaryReadPort` | Trennung von `active_calories` (FIT) wahren |
| 8 | `Calories.active` | `calories_active_live` | `kcal` | UInt32→Double, **Tageszähler** | wie oben | wie oben | wie oben | MetricCatalog LIVE; **bestehender canonical Dashboard/Energy-Pfad sucht `active_calories`**; Legacy-R1-Dashboard nutzt JSON `active` | **DECISION_REQUEST/offener Konsumenten-Key**: `calories_active_live` ≠ `active_calories`; keine stille Umbenennung oder Vermischung mit FIT |
| 10 | `Intensity.moderate` | `moderate_activity_minutes` | `min` | UInt16→Double, **Tageszähler** | wie oben | wie oben | wie oben | Dashboard MODERATE, History/Trend, `UnifiedMeasurements` | getrennter LIVE-Key von FIT; Zeitbasis/ID |
| 10 | `Intensity.vigorous` | `vigorous_activity_minutes` | `min` | UInt16→Double, **Tageszähler** | wie oben | wie oben | wie oben | Dashboard VIGOROUS, History/Trend, `UnifiedMeasurements` | getrennter LIVE-Key von FIT; Zeitbasis/ID |
| 12 | `Hrv.rrMs` | `rr_ms` | `ms` | UInt16→Double, Gauge, **RR-Intervall, kein RMSSD** | wie oben | wie oben | wie oben | Dashboard RR (`RR-Intervall (kein RMSSD)`), `UnifiedMeasurements`/Live-Rollups, History-All-Data | **nicht** `hrv` (Fit-only 5-min-HRV); History-HRV-Chart bleibt FIT; keine RMSSD-Ableitung |
| 13 | `Stress.level` | `stress` | `device_scale` | UInt8→Double, Gauge, Geräteskala 0–100 | wie oben | wie oben | wie oben | Dashboard STRESS, History/Unified, Trend, Science | Legacy-Bridge nutzte Einheit `level`; kanonische Einheit ist `device_scale` (MetricCatalog) |
| 19 | `SpO2.percent` | `spo2` | `percent` | UInt8→Double, Gauge, Prozent; keine medizinische Aussage | wie oben | wie oben | wie oben | Dashboard OXYGEN, History, NightStats/Science, Position/Sleep-Invalidierung | Legacy-Bridge nutzte `%`; Contract akzeptiert Alias `%`/`percent`; Einheit im Shadow-Vergleich prüfen |
| 20 | `BodyBattery.level` | `body_battery` | `device_scale` | UInt8→Double, Gauge, Geräteskala 0–100 | wie oben | wie oben | wie oben | Dashboard BODY_BATTERY, History/Unified | Legacy-Bridge nutzte `%`/`level`; Zielunit ist `device_scale` (Contract prüfen) |
| 21 | `Respiration.breathsPerMinute` | `respiration` | `breaths/min` | UInt8→Double, Gauge | wie oben | wie oben | wie oben | Dashboard RESPIRATION, History, NightStats/Science, Sleep-Invalidierung | Einheit `breaths/min` (nicht `/min` der History-Display-Regel) |
| — | `Sleep` | **keine** Zuordnung | — | — | — | — | — | Realtime enthält keine Sleep-Stages; Sleep bleibt FIT/`sleep_level`-Pfad | kein Schlaf erfinden; Sleep-Parität nur soweit Quelle FIT/History |

**Allgemeine Regeln:** Pair-/Mehrfeld-Readings werden nur nach explizit dekodierten Feldern getrennt; fehlende
optionale Felder werden mit typisierter `CirqaMappingOmission` weggelassen (nie `0`). Jedes Proposal trägt
`measuredAtEpochMillis=null`, `timeBasis=UNKNOWN_DEVICE_MEASUREMENT_TIME` und die Empfangszeit getrennt. Alle Werte
laufen durch `MeasurementAnalysisContract.assess(..., qualityCode=null, use=RAW_VALIDATION)` (Welle 16D: explizite
technische Speicherzulassung, kein impliziter SCIENCE_ANALYSIS-Fallback) und damit die bestehende Katalog-
Validierung (keine neuen Grenzwerte). Ruhepuls ist `REPEATED_DAILY_VALUE`; aktive Kalorien bleiben gemäß
`ActiveCaloriesSourceContract` getrennt (`calories_active_live` vs. `active_calories`, Details
`WAVE16D_MAPPING_READER_CONTRACTS.md`). Unbekannte/unpassende Service-Reading-Paare und negative
Empfangszeiten werden ohne Proposal abgelehnt.

## Quest 3: Zeitbasis-Entscheidungsmatrix

| Option | Beschreibung | Vorteile | Risiken/Quellbelege | Empfehlung |
|---|---|---|---|---|
| A | Kein produktiver kanonischer Write aus CIRQA-Realtime; reine Vorschläge/Shadow (Status quo) | Keine erfundene Messzeit/ID, R1/FIT unverändert, Owner-Gates bleiben | Produktiv weiterhin 0 kanonische CIRQA-Zeilen (offener AP07.01/Q6-Befund) | **Kurzfristig verbindlich**, bis Owner Zeitbasis/ID entscheidet |
| B | Empfangszeit als kanonisches `measuredAt` mit explizit deklarierter `timeBasis="RECEPTION_CLOCK"` (oder gleichwertig) | Einfach, sofort messbar; ehrlich als Empfangszeit gelabelt | Semantische Änderung: Empfangszeit ist keine Gerätemesszeit; Uhrzeitkorrektur/Reconnect/Retransmission; History/Trend-Zeitachsen verschieben sich; braucht Owner-Freigabe und Backup-/Export-Semantikklärung | **Nur mit ausdrücklicher Owner-Entscheidung**; nie als `DEVICE_CLOCK`/gemessene Zeit ausgeben |
| C | Gerätemesszeit + explizite Basis aus Provider/Protokoll verlangen | Korrekte Messzeit, bessere Dedupe/Retransmission | Aktueller `GarminRealtime`-Payload enthält keine Zeitbasis/Zeitstempel; ohne Protokollnachweis nicht implementierbar; keine Erfindung | **Empfohlen für neue Protokolle**, für CIRQA derzeit nicht belegt |
| D | Verarbeitungszeit als Messzeit | technisch verfügbar | Noch schlechter als B (Latenz/Jitter/Queue) | **verworfen**; `processedAtEpochMillis` bleibt separates Diagnosefeld |

`CirqaObservationTimeEvidence` trennt `receivedAtEpochMillis`, `processedAtEpochMillis` und
`deviceMeasuredEpochMillis`/typisierte `deviceClockEvidence` (Welle 16D: freier String ersetzt durch
`CirqaConfirmedProtocolTimestamp` mit Enum-Protokoll/Feld); `canonicalMeasuredAtEpochMillisOrNull()` liefert nur bei
`DEVICE_CLOCK_CONFIRMED` einen Wert, sonst `null` (Details `WAVE16D_TIME_AND_SAMPLE_IDENTITY.md`). Tests belegen: Empfangs-/Verarbeitungszeit werden nie als
gemessene Zeit zurückgegeben; Gerätezeit ohne nichtleere Basis bleibt `UNKNOWN`.

## Quest 3: Sample-ID-Entscheidungsmatrix

| Alternative / Regel | Mehrere Events in derselben ms | Mehrere Metriken pro Reading | Identische Werte in verschiedenen Events | Reconnect/Retransmission | Prozessneustart | Uhrzeitkorrektur | Gerätewechsel | FIT-/Generic-Überlappung | Risiko / Empfehlung |
|---|---|---|---|---|---|---|---|---|---|
| Gerät-Event-ID (`deviceProvidedEventId`) | eindeutig, falls Gerät ID liefert | eindeutig pro Event/Metrik | eindeutig | ideal dedupebar, falls stabil | stabil | stabil | mit Device-ID scoped | Namespace-Kollision prüfen | **Beste Option**, aber aktueller CIRQA-Realtime liefert keine ID → nicht erfinden |
| Session-Nonce + monotoner Ordinal (`sessionSequence`) | löst same-ms-Kollision | PK enthält Metrik, ID bleibt Event-bezogen | unterscheidet echte Events | **retransmittierte Events erhalten neue ID** (Duplikat möglich) | neuer Nonce → neue ID, keine Kollision mit alten Events, aber Dedupe verloren | unabhängig von Uhrzeit | mit Device-ID scoped | Präfix/Namespace nötig; FIT-Overlap prüfen | **Testprototyp/Fallback nur mit Owner-Entscheidung**; Retransmission/Restart-Semantik explizit dokumentieren |
| Empfangs-ms + Service + Metrik | **kollidiert** bei zwei Events derselben Metrik in derselben ms (`rx1==rx2`) | Metrik im PK trennt Felder | kollidiert nur bei gleicher ms | je nach Neuempfangszeit nicht stabil | neuer Empfang neue ID | Uhrzeitkorrektur ändert ID | nur Device-ID scoped | Namespace nötig | **nicht ausreichend allein**; nur mit Kollisions-/Retry-Konzept |
| Content-/Value-Fingerprint | kollidiert bei identischen Messwerten, auch wenn Events verschieden sind | Metrik im PK trennt | **verwirft echte identische Ereignisse** | dedupliziert evtl. Retransmission, aber auch echte Wiederholungen | stabil | stabil | Device-ID scoped | Namespace nötig | **nicht akzeptabel als Primär-ID**; höchstens Zusatz-Dedupe mit Owner-Entscheidung |
| FIT-/Generic-Namespace | getrennte Namensräume nötig | — | — | — | — | — | — | `fit_observation_provenance.sample_id` teilt kanonische ID; Store liefert heute `fit_sample_id_overlap`/`Invalid` | **Pflicht:** kein FIT-Sample überschreiben; Präfix-/Prüfregel und Fehlerpfad im Migrationsplan festlegen (ohne Schemaänderung) |

**Empfehlung (nicht produktiv entschieden):** Zuerst klären, ob der CIRQA-Adapter eine explizite Geräte-Event-ID
oder einen fachlich belegten Empfangszeit-Modus liefern darf. Ohne diese Entscheidung bleibt Option A (kein
produktiver Write). Falls ein synthetischer Fallback beschlossen wird: gerätebezogene Session-ID mit
Retransmission-/Prozessneustart-Regel plus explizite FIT-Overlap-Prüfung; keine Content-Dedupe als Identität,
keine Uhrzeitkorrektur als Identität, keine stillen `0`-Werte.
