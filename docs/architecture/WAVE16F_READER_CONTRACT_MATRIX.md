# Welle 16F.4 Q8.2 – Reader-Vertrags- und Paritätsmatrix (Entscheidungsvorlage, keine Semantikänderung)

**Status:** Spezifikations-/Testdokument (Welle 16F.4). **Keine produktive Reader-Semantikänderung**, keine
Produktivumschaltung, keine neue Quellenpriorität und keine Owner-Freigabe. Alle Nachweise nutzen echte
Produktionsreader in isolierten synthetischen SQLite-/Preferences-Wurzeln (API-35-Emulator bzw. reine JVM-Verträge),
keine Produktionsdatenbank, keine Hardware, keine Energiebehauptung. Offene Entscheidungen D1–D8 bleiben offen.

**Architekturstufen:** A–C erreicht (Verträge, produktiver Einstieg, virtuelle Testadapter); **D–E für reale
CIRQA-Messwerte nicht erreicht** (D reale Erzeugung nein, E reale kanonische Persistenz nein/0 Zeilen).
Statusbegriffe: *implementiert*, *produktiv verwendet*, *isoliert getestet*, *nur spezifiziert*, *nicht freigegeben*.

## Übersicht

| # | Vertrag | Heute | Einordnung | Owner/Entscheidung |
|---|---|---|---|---|
| 1 | `calories_active_live` vs. `active_calories` | Getrennte Keys/Zeilen, keine Addition/Alias; Dashboard/Energie/Trend lesen `active_calories` | beabsichtigte Trennung + offene Consumer-Lücke | D3 |
| 2 | LIVE-/FIT-Trennung | Typisierte `FIT`/`GENERIC`/`UNATTRIBUTED`-Herkunft; FIT-Reader FIT-only, Repository gemischt | Parität der Trennung; Priorität offen | D3/D4 |
| 3 | Ruhepuls als wiederholter Tageswert | `resting_heart_rate` wiederholt; Dashboard letzter Wert, Trend-Tagesmedian; fehlend nie 0 | beabsichtigte Transparenz; Regeln zu klären | D3 |
| 4 | Counter-Reset 8000 → 200 | Tagesmaximum 8000 (Legacy-Regel), Dashboard letzter Wert 500/200 | dokumentierte Abweichung, keine Reset-Epoche | D3 |
| 5 | DST und Zeitzonenwechsel | Lokaler Tagesbeginn 23/25 h korrekt; absolute ms erhalten; kein Zone-Snapshot am Datensatz | Parität; Reise-/Anzeige-Regel offen | D3/D6 |
| 6 | Trend-Live-Stress | Legacy-Trend leer (BAND-only), kanonische Gerätesicht zeigt LIVE-Stress | beabsichtigte Transparenz; Quellenwahl offen | D3 |
| 7 | Moderate/vigorous Minuten | Kanonische Sicht zeigt LIVE-Minuten; Legacy-Trend liest `observations` und ist leer | offene Quellen-/Consumer-Lücke | D3 |
| 8 | FIT-/Generic-Überlappung | FIT-Reader FIT-only; Repository/Source getrennt; Store lehnt Sample-ID-Überlappung typisiert ab | Parität der Trennung; Priorität offen | D3/D4 |
| 9 | Reader-Priorität | Keine Quellenpriorität; Latest: Zeit, Device, Metric, Sample-ID; Default CIRQA vs. gewähltes Gerät getrennt | offene Entscheidung; deterministischer Tie-Break belegt | D3/D4 |
| 10 | Identische Same-ms-Events | Zwei Zeilen mit verschiedenen Sample-IDs; Export zwei Zeilen; tägliche Aggregation dedupliziert exakte Zeit/Wert-Paare | persistente Duplikate sichtbar, Aggregations-Dedupe bewusst | D2/D3 |
| 11 | Export-Metriknamen | Legacy-Rohfeldnamen vs. kanonische `MetricCatalog`-Keys; keine stille Umbenennung | belegte Differenz, Zielprojektion offen | D3 (D7 bei Format) |
| 12 | Export-Einheiten | Roh gespeicherte Einheit (`%` vs. `percent` bei SpO₂; sonst gleich) | belegte Differenz, keine stille Konvertierung | D3 |
| 13 | Export-Sortierung | Fixer Header; `[start,end)`; Sortierung Zeit, Device, Metric, Sample-ID | deterministisch; Tie-Break-Erweiterung offen | D3 |
| 14 | Geräteidentität und Default-Geräteauswahl | Fehlend/leer = `CirqaDefault` (Legacy), explizite Auswahl = nur dieses Gerät; lokale non-portable Präferenz | Default/Selected getrennt; stabile Geräte-ID offen | D4 |

## 1. `calories_active_live` gegenüber `active_calories`

1. **Aktuelles Verhalten:** `ActiveCaloriesSourceContract` trennt LIVE-`calories_active_live` (kcal, Service 8) von
   FIT-`active_calories` (kcal, Monitoring 55/19). Dashboard/Energie/Trend lesen auf der kanonischen Gerätesicht
   ausschließlich `active_calories`; der Legacy-Dashboard-JSON-Pfad liest `active` separat. Der tatsächliche Export
   schreibt beide Keys als getrennte Zeilen; keine Summe, kein Alias, keine automatische Umbenennung.
2. **Bekannte Abweichung:** `calories_active_live` wird im Dashboard/Energie/Trend der kanonischen Auswahl nicht
   angezeigt, weil diese Consumer `active_calories` auflösen (Shadow-Parität: Legacy 100, kanonisch leer); die
   Umkehrung ist bewusst offen (welcher Key/Welche zwei Labels der Consumer verwendet).
3. **Vorgeschlagener Zielvertrag:** Getrennte Keys und getrennte Anzeige/Export-Zeilen bleiben verbindlich; keine
   Summe/Alias. Owner legt pro Consumer fest, ob `CALORIES_ACTIVE` FIT, LIVE oder zwei explizit gelabelte Werte zeigt
   (oder ob LIVE nur im Export/Detail erscheint). Energie-/FIT-Berechnungen bleiben FIT-only, bis D3 entschieden ist.
4. **Isolierter Testnachweis:** `Wave16dMappingReaderContractInstrumentedTest.liveAndFitActiveCaloriesStaySeparateInDashboardTrendAndActualExport`
   (echte Reader + tatsächlicher Export, 2 Zeilen, keine 150er-Summe); `Wave16bShadowParityInstrumentedTest`
   (synthetische Gesamtparität, `active_calories`-Lücke); `ActiveCaloriesSourceContract`-JVM-Vertrag.
5. **Betroffene Produktionskonsumenten:** `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort`,
   `DatabaseTrendCardReadPort`, `MonitoringDailyTotals`/`EnergyLevelForecast`, `FitSelectiveRetention`,
   `DatabaseUnifiedExportReadPort`/`RawDataExport`, `UnifiedMeasurements`/`LiveReadingFields`,
   `TileActiveCaloriesReadPort`/`TileInsights`, Dashboard-/Trend-Labels.
6. **Erforderliche Owner-Entscheidung:** **D3** (Mapping-/Consumer-/Export-Key). Keine Änderung in 16F.4.

## 2. LIVE-/FIT-Trennung

1. **Aktuelles Verhalten:** `HistoricalObservationSource` trennt `FIT`, `GENERIC` und `UNATTRIBUTED`;
   `CanonicalDeviceObservationReader` erhält die Herkunft und validiert über `MeasurementAnalysisContract`;
   `DatabaseFitHistoryReadPort.readTyped` filtert `HistoricalObservationSource.FIT`; generische Provenienz bleibt
   `GENERIC`/`IMPORT` und wird nie als FIT/BAND/LIVE umetikettiert. Der Store weist FIT-/Generic-Sample-ID-Überlappung
   typisiert als `fit_sample_id_overlap` ab.
2. **Bekannte Abweichung:** Auf derselben Zeit-/Metrikposition liefert der gemischte Repository-Page beide Quellen
   (kein Quellenfilter); welcher Wert ein UI/Reader auswählt, hängt von Zeit/Tie-Break bzw. expliziter Quelle ab.
   Keine automatische FIT-vs-Generic-Priorität; Legacy-Default liest R1-Events/BAND, selektierte Gerätesicht liest
   kanonische Quellen.
3. **Vorgeschlagener Zielvertrag:** Herkunft/Qualität bleibt an jedem Datensatz typisiert; FIT-Reader bleiben
   FIT-only; generische Reader zeigen `IMPORT`/Provenienz und mischen nicht still; Quellenpriorität und
   Same-Timestamp-Konfliktregel werden nur explizit im Request/Vertrag festgelegt (keine versteckte Priorität).
4. **Isolierter Testnachweis:** `L3Wave16cExtendedShadowParityInstrumentedTest.fitAndLiveOverlapStaySeparatedInCanonicalStoreAndFitTypedRead`
   (Repository 2 Quellen, FIT-Reader 1 FIT-Zeile, Dashboard-Notiz IMPORT); neuer
   `Wave16f4ReaderContractMatrixInstrumentedTest.fitAndGenericOverlapAtSameTimestampUsesSampleIdTieBreakNotSourcePriority`
   (FIT/GENERIC parallel, FIT-only-Typed-Read, Origin-Labels); `Wave16dMappingReaderContractInstrumentedTest`.
5. **Betroffene Produktionskonsumenten:** `DatabaseFitHistoryReadPort`/`FitHistoryReader`,
   `HistoricalObservationRepository`, `CanonicalDeviceObservationReader`, Dashboard/History/Trend/Sleep/Sport-Reader,
   `DatabaseUnifiedExportReadPort`, `WearableCanonicalIntegration`/Store-Konfliktpfad.
6. **Erforderliche Owner-Entscheidung:** **D3** (Reader-/Quellenpriorität) und **D4** (Geräte-/Quellenzuordnung).

## 3. Ruhepuls als wiederholter Tageswert

1. **Aktuelles Verhalten:** `CirqaCanonicalMapping` ordnet `resting_bpm` als `REPEATED_DAILY_VALUE` der Metrik
   `resting_heart_rate` zu; fehlende optionale Werte werden weggelassen (nie 0). Die kanonische Gerätesicht zeigt im
   Dashboard den letzten Wert (nicht Median), `DailyAggregation.group(steps=false)` bildet den Tagesmedian;
   `DailyValueReadPort`/Trend transportieren die Wiederholungen; der Legacy-Dashboard-Pfad nutzt nur das neueste
   Service-6-Event (fehlendes `resting_bpm` → „Keine Messdaten“).
2. **Bekannte Abweichung:** Dashboard-Latest (Legacy Service-6-Payload vs. kanonisch letzter
   `resting_heart_rate`-Wert) und Trend-Tagesmedian sind bewusst unterschiedliche Sichten; `resting_heart_rate` ist
   keine Momentan-Gauge. Der endgültige Latest-/Tageswert-Vertrag und die Anzeige-Semantik sind offen.
3. **Vorgeschlagener Zielvertrag:** Wiederholte Tageswerte bleiben erhalten und werden nie in 0/erfundene Werte
   umgedeutet; Tagesmedian (exakte Wiederholungen einmal) bleibt getrennt von der Latest-Anzeige; Owner entscheidet
   die sichtbare Latest-/Tageswert-Regel und ob die Legacy-Service-6-Latestlücke geschlossen wird, ohne bestehende
   FIT-/R1-Pfade zu ändern.
4. **Isolierter Testnachweis:** `Wave16dMappingReaderContractInstrumentedTest.restingPulseMissingStaysMissingAndRepeatedDayValueIsLatestNotZero`
   (echte Reader, letzter 54, leer bleibt „Keine Messdaten“); `CirqaCanonicalMappingTest.restingPulseIsRepeatedDailyValueAndRawValidationIsExplicit`
   (JVM-Mapping); `DailyCounterResetContractTest.restingPulseRepeatedValuesUseMedianPerDayAndDeduplicateExactRepeats`
   (Produktions-`DailyAggregation`); `Wave16bShadowParityInstrumentedTest` (Latest-Differenz dokumentiert).
5. **Betroffene Produktionskonsumenten:** `CirqaDashboardReader`, `DatabaseDashboardSummaryReadPort`,
   `DatabaseTrendCardReadPort`/`TrendCardDataLoader`, `DailyAggregation`, `RestingPulseDaily`,
   `DatabaseDailyValueReadPort`, `CirqaCanonicalMapping`, `DailyValueReader`, History-/Trend-UI.
6. **Erforderliche Owner-Entscheidung:** **D3** (Ruhepuls-Latest/Tageswert/Consumer-Regel).

## 4. Counter-Reset 8000 → 200

1. **Aktuelles Verhalten:** `DailyAggregation.group(rows, zone, steps=true)` nimmt je lokalem Tag das Maximum; ein
   Reset 8000 → 200 (und 500) am selben Tag bleibt 8000, ein fallender Zähler am Folgetag bleibt ein getrennter Tag;
   Out-of-order-Reihenfolge ändert das Maximum nicht. Der Dashboard-Pfad zeigt dagegen den letzten gelesenen Wert
   (500), nicht das Tagesmaximum. Es gibt keine persistierte Reset-Epoche; der Export liefert die Rohwerte 8000/200/500.
2. **Bekannte Abweichung:** Ein echter Tages-Reset ist von einem Sensorfehler/Ausreißer nicht unterscheidbar; die
   Legacy-Max-Regel ist absichtlich unverändert dokumentiert. Nach einem Reset kann ein altes Maximum den Tageswert
   dominieren; keine Epochen-/Event-ID-basierte Reset-Erkennung.
3. **Vorgeschlagener Zielvertrag:** Zählerwerte bleiben roh erhalten; eine kanonische Tagesaggregation darf erst nach
   Owner-Regel eine Reset-Grenze (z. B. explizites Reset-/Epochenereignis oder Segmentregel) berücksichtigen.
   Bis dahin gilt die dokumentierte Max-Regel unverändert, keine erfundene Reset-Korrektur.
4. **Isolierter Testnachweis:** `DailyCounterResetContractTest.stepsUseHighestCumulativeValuePerLocalDayAndResetDoesNotLowerRecordedDay`
   und `fallingCounterOnNewDayStaysSeparate...` (Produktions-`DailyAggregation`); neuer
   `Wave16f4ReaderContractMatrixInstrumentedTest.counterReset8000To200StaysDayMaximumThroughProductionReaders`
   (echte `DatabaseDailyValueReadPort`/`DatabaseTrendCardReadPort` + tatsächliche `DailyAggregation`, Legacy und
   kanonische Gerätesicht; Dashboard-Latest 500).
5. **Betroffene Produktionskonsumenten:** `DailyAggregation`, `DailyValueReader`, `TrendCardDataLoader`,
   `GamificationReadPort`, `DatabaseTrendCardReadPort`, `MonitoringDailyTotals`, `CirqaDashboardReader`/
   `DatabaseDashboardSummaryReadPort`, Export.
6. **Erforderliche Owner-Entscheidung:** **D3** (Counter-/Reset- und Epochensemantik); ggf. D6 für Retention.

## 5. DST und Zeitzonenwechsel

1. **Aktuelles Verhalten:** Der kanonische Tagesbeginn wird aus `LocalDate.atStartOfDay(ZoneId.systemDefault())`
   berechnet; `step_goal`/`steps` sind auf `[dayStart, cutoff)` begrenzt; 23-h- und 25-h-DST-Tage werden korrekt
   behandelt; verspätete Vortagsdaten bleiben am gemessenen lokalen Tag. Gespeicherte Zeitstempel sind absolute
   Epoch-Millis; `TimeZone.setDefault` ändert die Tageszuordnung, nicht die Rohwerte/Exportzeiten.
2. **Bekannte Abweichung:** Es gibt keinen gespeicherten Zone-/Offset-Snapshot je Datensatz; ein Reise-/Zeitzonenwechsel
   ordnet denselben Epoch-Zeitpunkt bei der Anzeige einem anderen lokalen Tag zu. Die wiederholte Stunde am
   Fall-Back-Tag ist nur über absolute Zeit sortierbar, nicht über lokale Wanduhrzeit; eine explizite
   Reise-/Anzeige-Regel ist offen.
3. **Vorgeschlagener Zielvertrag:** Epoch-Millis bleiben die einzige persistierte Zeitbasis; lokale Tagesgrenzen
   werden immer mit expliziter Zone/Offset-Regel berechnet (23/25 h, Fall-Back-Eindeutigkeit), niemals durch feste
   24-h-Fenster. Ein optionaler Zone-Snapshot/Owner-Regel für Reiseanzeige wird getrennt entschieden; keine
   Umrechnung/Überschreibung gespeicherter Messzeiten.
4. **Isolierter Testnachweis:** `Wave16dDashboardDayBoundaryInstrumentedTest` (`dst23And25HourDaysUseLocalCalendarDayStartNotFixed24Hours`,
   `exactLocalDayBoundariesAndDelayedArrival...`, Multi-Device/Out-of-order); `L3Wave16cExtendedShadowParityInstrumentedTest.dayRolloverCounterResetOutOfOrderAndDstScenarios`
   (DST-Fall-Back + Zeitzonenwechsel New York); `Wave16f4ReaderContractMatrixInstrumentedTest` prüft die
   Zeitzonen-/Tageszuordnung mit Produktionsreadern und unveränderten Epoch-Werten.
5. **Betroffene Produktionskonsumenten:** `CirqaDashboardReader`, `DatabaseDashboardSummaryReadPort`,
   `DatabaseTrendCardReadPort`, `DailyAggregation`, `DatabaseDailyValueReadPort`, `DatabaseDashboardDayReadPort`,
   `TileWeekTimeReadPort`/`TileInsights`, Export/Backup (absolute Zeiten).
6. **Erforderliche Owner-Entscheidung:** **D3** (Zeit-/Tagesanzeige bei Reise/Zeitzonenwechsel), **D6** (Retention/
   Historie); keine Änderung in 16F.4.

## 6. Trend-Live-Stress

1. **Aktuelles Verhalten:** Der Legacy-Trend (`DatabaseTrendCardReadPort` ohne Geräteauswahl) liest Stress nur aus
   `UnifiedMeasurements` Quelle `BAND`; reine LIVE-Stress-Events erscheinen dort nicht (leer). Die explizit gewählte
   kanonische Gerätesicht liest `stress` aus den kanonischen Beobachtungen (Mapping Service 11) und zeigt LIVE-Stress;
   Herkunft/Qualität werden in der Notiz gekennzeichnet. Dashboard/History zeigen Stress nach ihren jeweiligen
   Pfaden; es wird nie BAND als LIVE oder umgekehrt erfunden.
2. **Bekannte Abweichung:** Trend-Live-Stress ist nur im kanonischen Gerätepfad verfügbar; Legacy-Trend bleibt leer,
   obwohl das Dashboard denselben LIVE-Stress anzeigen kann. Quellenpriorität/Anzeige zwischen BAND und LIVE ist
   nicht entschieden; eine Mischung beider Quellen in einer Kurve wäre eine neue Semantik.
3. **Vorgeschlagener Zielvertrag:** Stress bleibt mit expliziter Herkunft (`BAND` vs. kanonisch/LIVE) getrennt;
   LIVE-Stress darf in einer ausdrücklich gewählten Quellenansicht sichtbar sein, aber nicht still mit BAND gemischt
   oder als BAND bezeichnet werden. Owner entscheidet, ob der Trend zwei getrennte Spuren oder eine explizite
   Quellen-/Prioritätsauswahl zeigt.
4. **Isolierter Testnachweis:** `Wave16bShadowParityInstrumentedTest` (Legacy-`stressRows` leer, kanonische
   Gerätesicht nicht leer, Dashboard-Werte/Notizen vergleichend); `Wave16dMappingReaderContractInstrumentedTest`
   (Reader-/Exporttrennung); `CirqaCanonicalMappingTest` (Service-11-Mapping, Einheit/Qualität).
5. **Betroffene Produktionskonsumenten:** `DatabaseTrendCardReadPort`, `TrendCardDataLoader`/`TrendCardView`,
   `UnifiedMeasurements`, `HistoricalObservationRepository`/`CanonicalDeviceObservationReader`,
   `CirqaCanonicalMapping`, History/Dashboard-Stress.
6. **Erforderliche Owner-Entscheidung:** **D3** (Quellenpriorität/Anzeigevertrag; D4 bei Gerätewahl).

## 7. Moderate/vigorous Aktivitätsminuten

1. **Aktuelles Verhalten:** `CirqaCanonicalMapping` bildet Service-10-Felder `moderate`/`vigorous` auf
   `moderate_activity_minutes`/`vigorous_activity_minutes` (Tageszähler-Metrik, Einheit Minuten) ab. Die kanonische
   Gerätesicht liefert diese Minuten im Trend; der Legacy-Trend liest die `observations`-Tabelle und ist ohne
   kanonische Zeilen leer; Dashboard/History zeigen die verfügbaren Minuten entsprechend ihres Pfads, fehlende
   Werte bleiben leer (nie 0). Ein FIT/BAND-Mischen findet nicht statt.
2. **Bekannte Abweichung:** LIVE-/Generic-Minuten erscheinen im Legacy-Trend nicht; ein Produktivgerät erzeugt
   derzeit keine kanonischen Zeilen, daher ist die kanonische Sicht im Alltag nicht befüllt (Stufe D/E).
   Zähler-/Reset-/Quellenregeln für Minuten sind noch nicht endgültig entschieden.
3. **Vorgeschlagener Zielvertrag:** Minuten bleiben typisierte Zähler mit Herkunft/Qualität und Tages-/Reset-
   Semantik gemäß D3; die Trend-Anzeige muss die Quelle explizit kennzeichnen und darf LIVE/FIT/BAND nicht still
   mischen oder fehlende Minuten als 0 darstellen. Produktive Anbindung erst nach D1–D8/D5-Freigabe.
4. **Isolierter Testnachweis:** `Wave16bShadowParityInstrumentedTest` (Legacy-Minuten leer, kanonische Minuten
   vorhanden); `CirqaCanonicalMappingTest.semanticKinds...`/Mapping-Golden für Intensitätsminuten;
   `Wave16dMappingReaderContractInstrumentedTest` (Export-/Reader-Trennung der Metriken).
5. **Betroffene Produktionskonsumenten:** `DatabaseTrendCardReadPort`, `TrendCardDataLoader`, `DailyAggregation`,
   `MeasurementAnalysisContract`/`MetricCatalog`, `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort`,
   `CirqaCanonicalMapping`, Export.
6. **Erforderliche Owner-Entscheidung:** **D3** (Minuten-/Quellen-/Tagesregel), **D5/D7** falls neue Persistenz/
   Schema- oder Exportregel nötig.

## 8. FIT-/Generic-Überlappung

1. **Aktuelles Verhalten:** FIT- und generische Zeilen liegen getrennt in der Herkunftsprojektion; ein FIT-Reader
   (`FitHistoryReader.readTyped`) liefert ausschließlich FIT; das Repository liefert bei gemischtem Zeitfenster beide
   Quellen mit getrennten `source`-Werten; der kanonische Store prüft FIT-`sample_id`-Überlappung und weist sie
   typisiert ab. `CanonicalDeviceObservationReader` ordnet jede Zeile FIT bzw. GENERIC zu und mischt keine Herkunft.
2. **Bekannte Abweichung:** FIT- und Generic-Werte derselben Metrik/Zeit können gleichzeitig im Repository und in
   der gemischten Gerätesicht sichtbar sein; welcher Wert einen Latest-/Dashboard-Platz gewinnt, ist derzeit nur
   durch Zeit und Sample-ID-Tie-Break bestimmt, nicht durch eine fachliche FIT-/Generic-Priorität. Ein FIT-Reader
   bleibt FIT-only; gemischte Sichten müssen die Quelle sichtbar kennzeichnen.
3. **Vorgeschlagener Zielvertrag:** Beide Quellen bleiben getrennt und verlustfrei; ein Request, der beide Quellen
   zulässt, muss Herkunft/Qualität je Zeile erhalten und eine vom Owner festgelegte Prioritäts-/Anzeigeregel
   anwenden. FIT-only-Reader bleiben FIT-only; keine FIT-Umdeutung von Generic und keine automatische Vermischung.
4. **Isolierter Testnachweis:** `L3Wave16cExtendedShadowParityInstrumentedTest.fitAndLiveOverlapStaySeparated...`
   (Repository 2 Quellen, FIT-Typed 1 Zeile, Dashboard IMPORT); neuer
   `Wave16f4ReaderContractMatrixInstrumentedTest.fitAndGenericOverlapAtSameTimestampUsesSampleIdTieBreakNotSourcePriority`
   (überlappende FIT-/Generic-Zeitstempel, `FitHistoryReader.readTyped` FIT-only, Origin-Erhalt);
   `GenericObservationProvenanceInstrumentedTest`/`CanonicalObservationStoreInstrumentedTest` für FIT-Sample-ID-
   Überlappung/Provenienz.
5. **Betroffene Produktionskonsumenten:** `HistoricalObservationRepository`, `CanonicalDeviceObservationReader`,
   `DatabaseFitHistoryReadPort`/`FitHistoryReader`, `DatabaseUnifiedExportReadPort`, Dashboard/History/Trend/Sleep/
   Sport, `DatabaseCanonicalObservationStore`/`GenericObservationProvenance`.
6. **Erforderliche Owner-Entscheidung:** **D3** (Quellenpriorität/Anzeige), **D4** (Geräte-/Quellenzuordnung).

## 9. Reader-Priorität

1. **Aktuelles Verhalten:** Ohne Geräteauswahl läuft der unveränderte Legacy-/CIRQA-Default (`events`/JSON/BAND/FIT);
   mit explizit gespeicherter Geräte-ID lesen Dashboard, History, Trend, Sleep und Sport nur die kanonischen Zeilen
   dieses einen Geräts über `MeasurementDeviceSelectionStore`/`CanonicalDeviceObservationReader`. Innerhalb des
   Repositories gilt für Latest: `measured_at_ms DESC, device_id DESC, metric DESC, sample_id DESC`; für Seiten:
   aufsteigend nach Zeit/Device/Metric/Sample-ID. Es gibt keine automatische Quellenpriorität (FIT vs. GENERIC),
   keine Vermischung des Legacy-Defaults mit kanonischen Zeilen und keinen stillen Fallback auf ein anderes Gerät.
2. **Bekannte Abweichung:** Bei gleicher Zeit entscheidet die Sample-ID (lexikographisch), nicht die Quelle oder
   Qualität; ein FIT-Wert kann gegenüber einem Generic-Wert nur wegen seines Sample-ID-Namens gewinnen/verlieren.
   Die Default-Auswahl ist implizit Legacy; eine kombinierte „alle Geräte/Quellen“-Ansicht gibt es nicht.
3. **Vorgeschlagener Zielvertrag:** Default bleibt `CirqaDefault` (Legacy) unverändert; jede nicht-default Sicht
   verlangt eine explizite Geräte-ID und kennzeichnet Herkunft/Qualität. Owner legt eine deterministische
   Quellenpriorität/Tie-Break-Regel (und ggf. eine getrennte Mehrquellenansicht) fest; ohne Entscheidung bleibt der
   Zeit-/Device/Metric/Sample-ID-Tie-Break und es werden keine Werte still überschrieben.
4. **Isolierter Testnachweis:** neuer
   `Wave16f4ReaderContractMatrixInstrumentedTest.fitAndGenericOverlapAtSameTimestampUsesSampleIdTieBreakNotSourcePriority`
   (Flippen der Sample-ID-Namen dreht den Gewinner, ohne Quellenpriorität), `...defaultDeviceAndExplicitSelectionKeepReaderSourcesIsolated`
   (Default vs. selected vs. clear); `GenericDeviceUiIntegrationInstrumentedTest` (Alpha/Beta/Dashboard/History/
   Sleep/Trend/Backup); `Wave16bShadowParityInstrumentedTest`.
5. **Betroffene Produktionskonsumenten:** alle Reader/Ports in §14.1 des `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md`
   (Dashboard, History, Daily/Trend, Sleep, Sport, Status, Export, Diagnostics), `MeasurementDeviceSelectionStore`,
   `MeasurementDeviceDirectory`, `HistoricalObservationRepository`, `CanonicalDeviceObservationReader`.
6. **Erforderliche Owner-Entscheidung:** **D3** (Priority/Tie-Break) und **D4** (Device/Default/Multi-Gerät).

## 10. Identische Same-ms-Events

1. **Aktuelles Verhalten:** Die kanonische Identität enthält `sample_id`; zwei Ereignisse mit gleicher Zeit, Metrik,
   Gerät und gleichem Wert, aber verschiedenen Sample-IDs werden als zwei Zeilen gespeichert, von
   `CanonicalDeviceObservationReader.readRange` als zwei Zeilen zurückgegeben und im tatsächlichen Export als zwei
   Zeilen (deterministisch nach Sample-ID) ausgegeben. Das Dashboard-Latest wählt eine Zeile über den
   Sample-ID-Tie-Break; `DailyAggregation.group` dedupliziert exakte gleiche `(Instant, value)`-Paare (`distinct()`,
   dokumentierte Legacy-Regel). Der Q6-Session-Sequenzprototyp würde same-ms-identischen Ereignissen verschiedene
   IDs geben, ist aber nicht produktiv aktiviert.
2. **Bekannte Abweichung:** Persistente/Reader-/Export-Sicht behält zwei Zeilen, die tägliche Aggregation kann
   identische Zeit-/Wert-Wiederholungen jedoch auf einen Wert reduzieren; ohne Geräte-Event-ID ist eine echte
   Retransmission von einem zweiten identischen Ereignis fachlich nicht unterscheidbar. Dashboard wählt nur eine
   Zeile (keine Duplikatanzeige); eine explizite Same-ms-Dedupe-/Retransmissionsregel ist offen.
3. **Vorgeschlagener Zielvertrag:** Ereignisse werden über eine persistierte, stabile Identität (Geräte-Event-ID
   oder freigegebene Session-/Nonce-Regel) unterschieden; identische Same-ms-Events mit unterschiedlicher ID bleiben
   erhalten, Retransmissionen werden nur über diese ID dedupliziert, nie über Inhalt/Zeit allein. Die tägliche
   Aggregation und Export-Sortierung dokumentieren ihre Dedupe-/Tie-Break-Regel; ohne D2/D3-Entscheidung keine
   stille Kollabierung persistenter Zeilen.
4. **Isolierter Testnachweis:** neuer
   `Wave16f4ReaderContractMatrixInstrumentedTest.sameMillisecondIdenticalCanonicalEventsRemainTwoRowsAndExportInDeterministicOrder`
   (zwei persistierte Zeilen, zwei ReadRange-Zeilen, zwei Export-Zeilen in Sample-ID-Reihenfolge);
   `CanonicalObservationStoreInstrumentedTest` (PK/Duplikat/Reimport); `DailyCounterResetContractTest` (exakte
   Wiederholungs-Dedupe im Tagesmedian); `Wave16f3SampleIdentityConcurrencyTest` (Prototyp-Grenzen).
5. **Betroffene Produktionskonsumenten:** `DatabaseCanonicalObservationStore`,
   `CanonicalDeviceObservationReader`/`HistoricalObservationRepository`, `CirqaDashboardReader`,
   `DatabaseUnifiedExportReadPort`/`RawDataExport`, `DailyAggregation`, `CirqaHistoryReader`, Backup/Restore.
6. **Erforderliche Owner-Entscheidung:** **D2** (Sample-/Event-ID und Retransmission), **D3** (Aggregations-/
   Tie-Break-/Exportregel).

## 11. Export-Metriknamen

1. **Aktuelles Verhalten:** `DatabaseUnifiedExportReadPort` schreibt den festen Header
   `device_id,metric,measured_at_utc,measured_at_epoch_ms,value,unit,sample_id,received_at_utc`. Legacy-Events
   exportieren Rohfeldnamen (`bpm`, `resting_bpm`, `goal`, `total`, `active`, `moderate`, `vigorous`,
   `spo2_percent`, `breaths_per_min`); kanonische Zeilen exportieren ihre `MetricCatalog`-Keys (`heart_rate`,
   `resting_heart_rate`, `step_goal`, `calories_total`, `calories_active_live`, `moderate_activity_minutes`,
   `vigorous_activity_minutes`, `spo2`, `respiration`). Geräte-ID bleibt `CIRQA` im Legacy-Pfad bzw. die kanonische
   Geräte-ID; Werte/Zeiten sind nach dokumentierter Namensprojektion paritisch.
2. **Bekannte Abweichung:** Derselbe Sachverhalt hat je nach Quelle unterschiedliche Metriknamen; ein externer
   CSV-Konsument muss den Namen mappen. Eine verbindliche Export-Projektion/ein Schema-Vertrag für den späteren
   Cutover ist offen; kein stilles Umbenennen in 16F.4.
3. **Vorgeschlagener Zielvertrag:** Ein expliziter Export-Vertrag legt eine stabile kanonische Namensliste
   (inklusive Mapping der Legacy-Namen und Kennzeichnung der Quelle) fest; bestehende Exportzeilen werden bis zur
   Owner-Freigabe nicht umbenannt. Export enthält beide Active-Calorie-Keys getrennt; keine Summe/Alias.
4. **Isolierter Testnachweis:** `Wave16dMappingReaderContractInstrumentedTest.actualExportReaderParityUsesProductionPathAndIdentifiesDifferences`
   (echter `DatabaseUnifiedExportReadPort`, 7 Legacy-/7 kanonische Zeilen, Namens-Mapping-Vergleich, getrennte
   Active-Calories-Zeilen); `Wave16bShadowParityInstrumentedTest` (27/27-Werteparität, Namensdifferenzen);
   `RawDataExport`-JVM-Tests (Header/CSV).
5. **Betroffene Produktionskonsumenten:** `DatabaseUnifiedExportReadPort`, `RawDataExport`/`exportRows`,
   `ExportActivity`, `UnifiedMeasurements.records`, externe CSV-Konsumenten, Backup/getrennte Exportverträge.
6. **Erforderliche Owner-Entscheidung:** **D3** (Export-Projektionsvertrag; **D7** nur bei Format-/Schemaänderung).

## 12. Export-Einheiten

1. **Aktuelles Verhalten:** Der Export gibt die gespeicherte Einheit unverändert aus; Beispiel SpO₂: Legacy-`%`
   versus kanonisch `percent` (aus `MetricCatalog`), sonst in den geprüften Fixtures identisch (`bpm`, `steps`,
   `kcal`, `ms`, `/ 100`, `/ min`). Es findet keine stillen Einheitenumrechnung oder Alias-Ersetzung im Export statt;
   `MeasurementAnalysisContract` validiert/normalisiert nur im Reader-Pfad.
2. **Bekannte Abweichung:** `%` vs. `percent` ist eine belegte, inkompatible Schreibweise für denselben
   SpO₂-Sachverhalt; weitere Vendor-/FIT-Einheiten können je nach Quelle abweichen. Eine verbindliche Einheiten-
   Projektion/Validierung im Export ist offen; der Rohwert bleibt unverändert.
3. **Vorgeschlagener Zielvertrag:** Exporteinheiten werden gegen eine explizite kanonische Einheitenliste
   validiert und bei Owner-Freigabe deterministisch projiziert (inkl. SpO₂-Alias und Quellenkennzeichnung); keine
   stillen Umrechnungen ohne D3/D7-Entscheidung. Bis dahin bleibt der tatsächliche Rohwert sichtbar.
4. **Isolierter Testnachweis:** `Wave16dMappingReaderContractInstrumentedTest.actualExportReaderParityUsesProductionPathAndIdentifiesDifferences`
   (SpO₂ `%` vs. `percent` explizit geprüft; `kCal`/andere Einheiten der Fixture-Zeilen verglichen);
   `MetricCatalog`-/`MeasurementAnalysisContract`-JVM-Golden für kanonische Einheiten.
5. **Betroffene Produktionskonsumenten:** `DatabaseUnifiedExportReadPort`, `RawDataExport`,
   `UnifiedMeasurements.records`, `MeasurementAnalysisContract`/`MetricCatalog`, `DatabaseTrendCardReadPort`/
   `CanonicalDeviceObservationReader` (Reader-Normalisierung, nicht Export), Export-UI/CSV-Konsumenten.
6. **Erforderliche Owner-Entscheidung:** **D3** (Einheiten-/Exportvertrag; **D7** bei neuer Format-/Schema-/Backup-
   Projektion).

## 13. Export-Sortierung

1. **Aktuelles Verhalten:** `RawDataExport.exportRows` filtert `[startInclusive, endExclusive)`, verwirft leere
   Geräte-/Metrik-/Einheitfelder, negative Zeiten, nicht-endliche Werte und negative Empfangszeiten und sortiert
   aufsteigend nach `measuredAtEpochMillis`, `deviceId`, `metric`, `sampleId ?: ""`. Der tatsächliche
   `DatabaseUnifiedExportReadPort` nutzt dieselbe Exportreihenfolge (auch über chunked Zeitfenster); Header und
   Zeilenformat bleiben fest.
2. **Bekannte Abweichung:** Der Sortierschlüssel enthält weder `receivedAt` noch Wert oder Quelle; bei gleicher
   Zeit/Device/Metric entscheidet die Sample-ID (leer zuerst). Die stabile Reihenfolge für zukünftige zusätzliche
   Quellen/Spalten (z. B. Quelle/Epoche/Backup-ID) ist offen; keine Änderung in 16F.4.
3. **Vorgeschlagener Zielvertrag:** Die dokumentierte deterministische Sortierung bleibt für v22/CSV erhalten;
   eine spätere Export-Projektion (D3/D7) erweitert den Schlüssel nur explizit und golden-getestet, ohne bestehende
   Konsumenten still umzusortieren. Chunk-Grenzen dürfen die globale Reihenfolge nicht verändern.
4. **Isolierter Testnachweis:** neuer
   `Wave16f4ReaderContractMatrixInstrumentedTest.sameMillisecondIdenticalCanonicalEventsRemainTwoRowsAndExportInDeterministicOrder`
   (zwei gleiche Zeitstempel, Ausgabe `same-ms-a` vor `same-ms-b`, Header/Metrik/Einheit/Device); 
   `Wave16dMappingReaderContractInstrumentedTest.actualExportReaderParity...` (Zeit-Sortierung im tatsächlichen
   Export); `ExportFileWriterTest`/`ExportDateRangeTest` (JVM-Grenzen/Header).
5. **Betroffene Produktionskonsumenten:** `DatabaseUnifiedExportReadPort`, `RawDataExport`/`exportRows`/
   `writeChunkedExport`, `ExportActivity`, externe CSV-Auswertungen, Backup-Export (getrennt).
6. **Erforderliche Owner-Entscheidung:** **D3** (Export-Reihenfolge/Schema; **D7** nur bei Formatänderung).

## 14. Geräteidentität und Default-Geräteauswahl

1. **Aktuelles Verhalten:** `MeasurementDeviceSelectionStore.read` liefert ohne/bei leerem Wert
   `CanonicalDeviceSelection.CirqaDefault`; explizite, nicht-leere geschriebene Geräte-ID liefert
   `CanonicalDeviceSelection.Device(id)`. Default liest den bestehenden Legacy-CIRQA-/FIT-/BAND-Pfad; Selected liest
   nur kanonische Zeilen des exakten `deviceId` über alle Geräte-Reader (Dashboard/History/Sleep/Trend/Sport),
   inklusive Herkunfts-/Qualitätsnotiz; `select`/`clear` persistieren lokal in SharedPreferences und invalidieren
   nur `TrendCache`/`SleepStageInvalidation` nach erfolgreichem Commit. Die Auswahl ist non-portable (nicht im
   Backup) und wird nicht automatisch auf ein anderes Gerät umgelenkt. Der reale CIRQA-Adapter liefert derzeit
   keine akzeptierten kanonischen Beobachtungen (D/E 0 Zeilen); kanonische Geräte-IDs existieren produktiv nur über
   virtuelle/Testadapter.
2. **Bekannte Abweichung:** Es gibt noch keine durchgängig stabile reale CIRQA-Geräteidentität/Reconnect-/Default-
   Regel; die Geräteauswahl ist eine lokale UI-Präferenz und nicht portabel; Default ist implizit Legacy, nicht
   „kein Gerät“; Export ist nicht auswahlgefiltert (er exportiert alle gespeicherten Quellen). Mehrgeräte-/
   Quellenpriorität und Reconnect-Semantik sind offen.
3. **Vorgeschlagener Zielvertrag:** Default `CirqaDefault` bleibt unverändert Legacy; ausschließlich explizite
   nicht-leere Geräte-IDs aktivieren die kanonische Einzelgerätesicht; jede Zeile trägt Device-ID und Herkunft,
   keine stille Gerätevermischung, fehlende Geräte/Capabilities liefern leer statt 0; Owner legt stabile Geräte-ID
   (inkl. Reconnect/Mehrgeräte) und Portabilität der Auswahl/Exportfilterung fest. Bis dahin keine Produktiv-
   änderung an Auswahl/Store/Readern.
4. **Isolierter Testnachweis:** neuer
   `Wave16f4ReaderContractMatrixInstrumentedTest.defaultDeviceAndExplicitSelectionKeepReaderSourcesIsolated`
   (Default CIRQA 72 bpm, Device A 80, Device B 88, Clear zurück zu 72, keine Vermischung);
   `GenericDeviceUiIntegrationInstrumentedTest` (Alpha/Beta, Dashboard/History/Sleep/Trend, Rückkehr zu Default,
   Backup/Restore-Auswahl); `Wave16bShadowParityInstrumentedTest` (Default-Legacy vs. kanonische Gerätesicht);
   `PersonalSettingsDialogTest` (UI-Auswahl/Fehler/Async).
5. **Betroffene Produktionskonsumenten:** `MeasurementDeviceSelectionStore`, `MeasurementDeviceDirectory`,
   `PersonalSettings`/`PersonalSettingsDialog`, `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort`,
   `CirqaHistoryReader`/`DatabaseHistoryReadPort`, `DatabaseTrendCardReadPort`/`TrendCardDataLoader`,
   `DatabaseSleepStageReadPort`/`DashboardOverviewView`, Sport-Reader, `TrendCache`/`SleepStageInvalidation`,
   `DatabaseUnifiedExportReadPort` (nicht selection-gefiltert), Backup/Prefs-Grenze.
6. **Erforderliche Owner-Entscheidung:** **D4** (stabile Geräte-ID/Reconnect/Mehrgeräte/Default), **D3**
   (Export-/Readerfilter), **D7** (falls neue persistierte/portable Auswahl-/Backup-Struktur).

## Isolations- und Grenznachweis

- Alle neuen Matrixnachweise laufen in `Wave16f4ReaderContractMatrixInstrumentedTest` auf isolierten temporären
  SQLite-/Preferences-Wurzeln mit echten Produktionsreadern (`CirqaDashboardReader`,
  `DatabaseDailyValueReadPort`/`DatabaseTrendCardReadPort`, `CanonicalDeviceObservationReader`,
  `HistoricalObservationRepository`, `DatabaseFitHistoryReadPort`/`FitHistoryReader`,
  `DatabaseUnifiedExportReadPort`) und synthetischen Testdaten. Keine Produktionsdaten, keine Hardware/Lease,
  keine Energiebehauptung, keine Schema-/Backup-Änderung.
- Bestehende Nachweise: `Wave16dMappingReaderContractInstrumentedTest`, `Wave16bShadowParityInstrumentedTest`,
  `L3Wave16cExtendedShadowParityInstrumentedTest`, `Wave16dDashboardDayBoundaryInstrumentedTest`,
  `DailyCounterResetContractTest`, `CirqaCanonicalMappingTest`, `GenericDeviceUiIntegrationInstrumentedTest`,
  `DatabaseFitHistoryReadPortTest`, `CanonicalObservationStoreInstrumentedTest`.
- Die Matrix ändert **keine** produktive Reader-Semantik. Alle offenen Zielverträge benötigen eine ausdrückliche
  Owner-Entscheidung (D1–D8); die Architekturstufen D–E für reale CIRQA-Messwerte bleiben nicht erreicht.
