# Mehrgeräte-, Einheiten-/Qualitäts- und Paging-Verträge (Welle 11, 23.12.2026)

## Mehrgeräte-Sicherheit von HistoricalObservationSportSignalsReadPort
Befund vor Welle 11: `deviceId: String? = null` war default; bei fehlender Auswahl wurden alle Geräte gemeinsam
gelesen und in `ProjectionPoint(measuredAtMs, value, unit)` ohne Geräteidentität geworfen. Zwei Geräte mit gleichen
Zeitstempeln, eigenen Schrittzählern/Resets und unterschiedlichen Werten wurden dadurch ungewollt vermischt.

Neue explizite Auswahlverträge (`SportSignalDeviceSelection`):
- `Single(deviceId)` — genau ein Gerät; blank/leer wird abgelehnt.
- `Selected(setOf(...))` — eine nichtleere Menge bewusst ausgewählter Geräte; `read()` verweigert eine
  Zusammenführung in `ProjectionPoint` bei mehr als einem Gerät (`SportSignalSelectionException`), `readByDevice()`
  liefert pro Gerät getrennte `SportRecognitionSignals` plus `unavailableDeviceIds`.
- `Missing` — fehlende Auswahl; `read()`/`readByDevice()` verweigern mit `SportSignalSelectionException`, statt
  still alle Geräte zu mischen.
- Nicht verfügbare Geräte (keine Zeile im angefragten Fenster) erscheinen explicít in `unavailableDeviceIds` mit
  leeren Signalen; es werden keine Werte erfunden. Es gibt keine automatische Zusammenführung unabhängiger
  Schrittzähler und keine erfundene Quellenpriorität.
- Der Port prüft pro Zeile, dass `metric` und `deviceId` der Anfrage entsprechen; ein fehlerhafter Adapter, der
  Zeilen eines anderen Geräts liefert, führt zu `IllegalStateException` statt stiller Kontamination.
- Die bestehende ±60-s-Step-Fenstererweiterung bleibt je Gerät erhalten; die Device-ID ist in jeder Query gesetzt.

## Paging-/Ressourcensicherheit
Der Port liest weiterhin alle Seiten je Messgröße (keine Änderung der fachlichen Vollständigkeit), begrenzt aber:
- `pageLimit` (default 1_000): eine Seite mit mehr Zeilen bricht laut ab;
- `maxPagesPerMetric` (default 10_000): Endlosschleifen durch fehlerhafte Cursor werden beendet;
- `maxRowsPerMetric` (default neu **250_000** pro Messgröße, konfigurierbar): begrenzt den Speicherbedarf auf Android (~6–12 MB je Metric-Liste inkl. Objekt-Overhead, drei Metriken zusammen deutlich unter 100 MB); Überschreitung bricht laut ab statt still zu kürzen. 1 Mio. wurde als zu hoch für mobile Sportfenster verworfen.
- ein nicht fortschreitender oder rückwärts laufender Cursor (`next <= after` lexikografisch) bricht laut ab;
- leere Seite mit nicht-null Cursor, Zeilen außerhalb des angefragten Zeitfensters, unsortierte/überlappende/doppelte
  Zeilen, Cursor ohne Bezug zur letzten gelieferten Zeile sowie wechselnde `snapshotVersion` je Seite führen zu
  `IllegalStateException` statt stiller Teil-/Endlosschleifen;
- ein leeres/ungültiges Aktivitätsfenster (`endMs <= startMs`) liefert leere Signale und stellt keine Query;
- extrem große/kleine Zeitstempel werden bei der ±60-s-Step-Erweiterung gesättigt (kein Long-Overflow).
Keine künstliche Snapshot-Version, keine Änderung der SQLite-Transaktionsgrenzen; `TRUNCATED`/`FINAL_UNPINNED`
bleiben wie in `SNAPSHOT_AND_QUALITY_CONTRACTS.md` dargestellt.

## Einheiten- und Qualitätsvertrag für die Analyseübergabe
`MeasurementAnalysisContract` in `wearable-core` nutzt ausschließlich den bestehenden `MetricCatalog` (keine zweite
Messgrößendefinition) und trennt mathematische Einheitenauflösung von Qualitätsnachweisen:
- `Exact`: deklarierte Einheit entspricht der Katalog-/Kontextregel (z. B. `bpm`, `m/s`, `steps`, `profile_code`).
- `Alias`: dokumentierte, wertgleiche Schreibweise ohne Zahlenänderung (`count` ↔ `steps` für Schritte,
  `percent` ↔ `%` für SpO₂).
- `Converted`: mathematisch eindeutige Umrechnung (`km/h` → `m/s`, Faktor 1/3,6); nur explizit für Geschwindigkeit.
- `Incompatible`: bekannte Einheit der falschen Dimension (z. B. `bpm` für Geschwindigkeit) → abgelehnt.
- `Unknown`: unbekannte Einheit (z. B. `furlong`, `mph`, `ratio`) → abgelehnt, keine stillschweigende Interpretation.
Werte werden gegen die explizite `MetricCatalog.Use`-Regel (Kontext/Source) geprüft; Status-Codes und nicht-endliche
Werte werden abgelehnt. `MeasurementQualityEvidence` trennt `UNATTESTED` (keine Provenienz), erkannte gespeicherte
Codes (`PROFILE_VALID`, `MISSING_TIMESTAMP`, `OUTSIDE_DISPLAY_RANGE`) und `UNRECOGNIZED`; der Katalogwert
(`MetricQuality.PROFILE_VALID`/`UNVERIFIED`) bleibt davon getrennt. Fehlende oder unbekannte Qualität wird nie
automatisch als nachgewiesene Qualität behandelt.

Golden-Tests in `MeasurementAnalysisContractTest` decken bestehende CIRQA-Fixture-/Live-Daten (inkl. `bpm`,
`spo2_percent`, `steps`, Stress, Sleep) und virtuelle Alpha/Beta-Werte (ohne Provenienz → `UNATTESTED`) sowie
ungültige Werte/Einheiten ab. Bestehende Anzeige-/Analyseergebnisse werden in diesem Slice nicht umgeschaltet; eine
Einbindung in Consumer ist ein eigener Paritäts-Slice.
