# Virtueller Tracker bis zur UI — Nachweis und Grenzen (Welle 11)

Test: `VirtualTrackerUiPathInstrumentedTest` (API-35, isolierte temporäre SQLite-Datei, keine echte Hardware/BLE/
Produktionsdatenbank). Alpha und Beta werden als synthetische History-Sessions über `VirtualWearableAdapter` erzeugt,
`toCanonicalObservationRecord` → `DatabaseCanonicalObservationStore` → `UnifiedMeasurements.refreshForRead()`.

| Fachliche Ausgabe | Verwendeter produktiver Pfad | Nachweis | Verbleibende Grenze |
|---|---|---|---|
| Dashboard-Herzfrequenz | `UnifiedMeasurements.points(IMPORT, "heart_rate")` + `DashboardMetric` + `dashboardOverview` + `DashboardOverviewView.render` (Android-Main-Thread) | Test rendert echte View mit virtuellem HR/Steps; Modell zeigt Wert | produktiver `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort` liest weiterhin `events`-JSON/Service-IDs (exakte Pfade `CirqaDashboardReader.kt` read(), `DatabaseDashboardSummaryReadPort.read()`); generische IMPORT-Zeilen sind dort nicht angebunden, da eine Anzeige-Änderung bestehender Dashboard-Werte ohne fachliche Entscheidung nicht zulässig ist |
| Schrittanzeige | `UnifiedMeasurements.points(IMPORT, "steps", Tagesfenster)` + `dashboardOverview` | Tageswert + Einheit `count` aus virtueller History; Beta hat keinen Steps-Wert | oben; Display-Einheit `Schritte (Tageszähler)` bleibt CIRQA-Displaypfad |
| Historische Herzfrequenz | `DatabaseHistoryReadPort.read(HistoryReadRequest(DAY,...))` (derselbe Adapter hinter `CirqaHistoryReader`) | `chartSeries["heart_rate"].count >= 4` aus Import-Rows; `liveHeartRateCount=0`, `fitHeartRateCount=0` | `HistorySnapshot.heartRate`/`fitHeartRate`-Legacy-Felder bleiben leer; nur die produktive `chartSeries`-UI-Reihe zeigt generische Werte |
| Schlafdarstellung | `UnifiedMeasurements.points(IMPORT, "sleep_level")` → `SleepStages.of/segments` (produktive Domain/UI-Projektion) | Alpha: 4 Events/3 Segmente; Beta: keine Sleep-Zeilen | `DatabaseSleepStageReadPort.kt` liest explizit nur `MeasurementOrigin.BAND`; die produktive Sleep-Karte nutzt daher noch nicht `IMPORT` (Origin-Politik = Owner-Entscheidung D2) |
| Sportanalyse | `HistoricalObservationSportSignalsReadPort(Single(id))` + `SportSignalAnalyzer.vector` | Alpha HR/Steps ohne Speed; Beta HR/Speed ohne Steps; fehlende Capability bleibt null | Legacy `DatabaseSportRecognitionSignalsReadPort` bleibt JSON/BAND/LIVE; generische Nutzung ist explizit über neuen Port |
| Trendberechnung | `TrendCardDataLoader.load` mit `TrendCardReadPort` über kanonische Repository-Zeilen | Alpha: `stepsDaily[today-1]=7800`, `stepsWithToday[today]=7900`, `restDaily=54`; Beta: leere Steps ohne Crash | produktiver `DatabaseTrendCardReadPort` liest Rest/Steps aus `events`-JSON, Stress aus `BAND`, Minuten aus `observations`; keine generische Trend-Verdrahtung ohne Origin-/Prioritätsentscheidung |
| Fehlende Gerätefähigkeiten | Capability-Matrix des `VirtualWearableAdapter` + Query-/Port-Verhalten | Beta: keine Sleep-Zeilen, kein Steps, Speed vorhanden; Alpha: kein Speed; keine erfundenen Werte | keine Hardware-/BLE-Fähigkeitsbehauptung |

**Sicherheitsgrenze:** `VirtualWearableAdapter`/`VirtualWearableSession` und `VirtualDeviceSpec` liegen ausschließlich
in `wearable-core/src/testFixtures`; der Test wird nur über Instrumentierungs-Allowlist/Test-Class ausgeführt und ist
nicht Teil des Release-Manifests. Keine virtuelle Sonder-UI und kein Produktionspfad wurde auf Test-Fixtures verdrahtet.

**Nächster sinnvoller Slice (D2, endlich):** Owner entscheidet, ob unprovenanzierte `IMPORT`-Beobachtungen im
Dashboard/Sleep/Trend sichtbar werden dürfen. Bei Ja: `DatabaseDashboardSummaryReadPort`/`DatabaseSleepStageReadPort`/
`DatabaseTrendCardReadPort` über explizite Ports/Origin-Policy erweitern und Golden-Paritätstests für alle bestehenden
CIRQA-Anzeigen; bei Nein: dokumentierte Lücke bleibt bestehen, keine weitere UI-Arbeit.
