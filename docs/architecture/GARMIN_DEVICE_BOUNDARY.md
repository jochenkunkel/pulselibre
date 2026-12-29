# Garmin-Gerätegrenze und gemeinsame Tagesaggregationen

Stand: 29.12.2026. Dieses Dokument trennt den jetzt umgesetzten Garmin-/Aggregationsumfang von
späterer CIRQA-Umschaltung und langfristiger Herstellerneutralität.

## Umfang und Abgrenzung

**Jetzt (dieser Auftrag):**

- Vorhandene Garmin-/CIRQA-/FIT-Komponenten werden wiederverwendet; Live- und FIT-Werte bleiben
  quellenspezifisch getrennt.
- Die zentrale Tagesaggregation für Gauges (Median) und Tageszähler (Maximum innerhalb des lokalen
  Kalendertags) sowie die explizite FIT-Monitoring-Zählerregel (lokale Mitternacht schließt den
  Vortag, letzter Wert je Aktivitätstyp, Monotonieprüfung) liegen als Android-freie Bausteine im
  Modul `datenaggregation` und werden von den bestehenden Adaptern verwendet.
- Die Garmin-Gerätegrenze bindet Live-Fähigkeiten und -Dienste an ausdrücklich belegte
  Geräte-/Modellidentitäten. FIT-Dateiunterstützung allein begründet keine Bluetooth- oder
  Live-Unterstützung.
- Vorhandene FIT-Gerätezeilen mit eigenem Geräteschlüssel sind in der Geräteauswahl sichtbar; die
  historischen CIRQA-Schlüssel (`CIRQA`, `cirqa-primary`, `cirqa-fit`) bleiben dem bestehenden
  CIRQA-Standardpfad vorbehalten und werden nicht als zusätzliche Geräte angezeigt.

**Nicht jetzt (spätere, getrennt verfolgte Arbeit):**

- Produktive CIRQA-Live-Umschaltung auf den kanonischen Schreibpfad (Epoche, Quieszenz, Cutover,
  Rollback, Hardware-/Energienachweise; siehe #1452-Folgearbeit, #1199, #1204, #1341).
- Weitere Garmin-Modelle und Fremdhersteller: Modell-/Live-Feldnachweise, gerätespezifische
  Reset-/Tageszählerregeln, eigene Transport-/Live-Protokolle und vollständige AP07-/AP11-Neutralität
  (siehe #1453-Folgearbeit).

## Garmin-Modell- und Capability-Vertrag

`GarminDeviceSupport` (`wearable-cirqa`) führt die explizit belegten Modelle. Derzeit ist
ausschließlich die bestehende CIRQA-Identität (`cirqa-primary`, Modellhinweis `CIRQA` oder leer)
aufgeführt:

- Protokolle: `garmin-ml-realtime`, `garmin-ml-history`
- Live-Dienste: die neun bestehenden `GarminRealtime`-Dienste 6, 7, 8, 10, 12, 13, 19, 20, 21
- Capabilities: `LIVE_METRICS`, `ACTIVITY_DETECTION`, `ACTIVITY_CONTROL`, `HISTORICAL_SYNC`,
  `DEVICE_METADATA`
- FIT-Dateiimport bleibt ein dateibasierter Importpfad; `capabilitiesInferredFromFitSupportOnly()`
  ist ausdrücklich leer.

`CirqaWearableProfile` leitet Unterstützung und Capabilities aus diesem Vertrag ab. Unbekannte
Garmin-Modellhinweise oder Geräte-IDs werden nicht unterstützt und erhalten keine Live-Dienste oder
Bluetooth-Capabilities. Ein neues Modell darf erst ergänzt werden, wenn seine Identität, sein
Live-Protokoll, seine Feld-/Service-Semantik und seine Capabilities belegt und getestet sind.

Die Live-Brücke in das neutrale Wearable-Modell übernimmt die jeweilige Geräte-ID der Sitzung in
die Herkunft jeder Beobachtung; zwei Geräte mit derselben dynamischen Handle-Nummer bleiben über
getrennte Service-Registrierungen und getrennte Herkunfts-IDs isoliert. FIT-Zeilen mit explizitem
Geräteschlüssel werden nur für diesen Geräteschlüssel gelesen und angezeigt; sie werden nie mit dem
CIRQA-Standard oder einem anderen Gerät vermischt.

## Gemeinsame Tagesaggregationen

`de.pulselibre.datenaggregation.DailySeriesAggregation` ist die gemeinsame, Android-freie
Tagesaggregation für bereits validierte Einzelmetrik-Proben:

- `GAUGE_MEDIAN`: Tagesmedian, exakte Wiederholungen desselben Zeit-/Wert-Paars zählen einmal.
- `CUMULATIVE_COUNTER_MAX`: Tagesmaximum für kumulative Tageszähler, solange keine belastbare
  Reset-Epoche belegt ist (bestehende dokumentierte Regel; keine erfundene Reset-Korrektur).
- Nicht-endliche Werte werden ignoriert; fehlende Tage fehlen und werden nie als 0 ausgegeben.
- Tagesgrenzen sind lokale Kalendertage der übergebenen `ZoneId` (23-/25-Stunden-DST-Tage werden
  korrekt getrennt).

`de.pulselibre.datenaggregation.DailyCounterAggregation` kapselt die explizite Semantik der
FIT-Monitoring-Zähler:

- `Reset.LOCAL_MIDNIGHT`: Ein Datensatz exakt um lokale Mitternacht trägt den abgeschlossenen
  Vortag; je Gruppe (Aktivitätstyp) zählt der letzte Wert, Gruppen werden summiert; ein Abfall
  innerhalb eines Tages markiert den Tag als nicht-monoton; `closed`/`startClosed` melden das
  Vorhandensein der Mitternachts-Schlussmarken. Negative/nicht-endliche Werte und fehlende Tage
  werden nicht als 0 geführt.
- Diese Regel wird nur für die belegte FIT-Monitoring-Semantik verwendet. Andere Geräte/Metriken
  verwenden die allgemeine Tagesaggregation oder eine später gesondert belegte eigene Regel.

Die bestehenden App-Adapter (`DailyAggregation`, `MonitoringDailyTotals`, `TrendAnalysis.median`)
delegieren an diese gemeinsamen Bausteine; die Golden-Werte der bestehenden CIRQA-Pfade bleiben
unverändert. FIT- und Live-Schlüssel für aktive Kalorien bleiben getrennt (`active_calories` vs.
`calories_active_live`/`active`); es gibt keine quellenübergreifende Summe oder stillen Alias.

## Verbleibende gerätespezifische Arbeit

- Produktive Importe mehrerer Garmin-Geräte müssen künftig einen stabilen, datenschutzfreundlichen
  Geräteschlüssel je Gerät ableiten (der bestehende Produktivpfad schreibt FIT-Dateien weiterhin
  unter dem historischen Schlüssel `cirqa-fit`; die Auswahlunterstützung für explizite FIT-
  Geräteschlüssel ist vorbereitet, aber kein neues Gerät wird dadurch als unterstützt behauptet).
- Neue Garmin-Modelle benötigen Nachweise zu Bluetooth-Transport, Live-Diensten/Feldlayouts,
  FIT-Feldabdeckung, Capabilities und Tageszähler-/Reset-Semantik.
- Fremdhersteller benötigen eigene Adapter-/Mapping-/Capability-Verträge; `MetricCatalog` und die
  gemeinsamen Tagesaggregationen sind dafür wiederverwendbar, behaupten aber keine Unterstützung.
- Reale Hardware-, Energie- und Release-Abnahmen bleiben gesonderte Gates.
