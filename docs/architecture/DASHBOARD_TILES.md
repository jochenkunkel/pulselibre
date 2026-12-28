# Modulare Übersichtskacheln und Tagesstatistiken (#1418)

Stand: 2026-12-28

Dieses Dokument beschreibt die Softwarearchitektur der Übersichtskacheln,
die unterstützten Statistikoptionen und die bewusst offenen Grenzen.

## Bestand und Datenpfade

- `DashboardMeasurement` beschreibt die vorhandenen Messgrößen (CIRQA-Services
  und JSON-Schlüssel) mit zentralen `MetricCatalog`-Kontextregeln.
- `DashboardSummaryReadPort` liest die Übersichtswerte gebündelt über einen
  SQLite-Helfer (CIRQA-Events bzw. kanonische Geräteauswahl). Der bestehende
  `DashboardDayReader`/`DatabaseDashboardDayReadPort` liefert den lokalen
  Tagesverlauf inklusive Rollup-Projektion und Minuten-Deduplizierung.
- `TileInsightReader` liefert den vorhandenen Tages-Insight (Live/FIT getrennt
  zusammengeführt, Exakt-Duplikate einmal, 7-Tage-Vergleich zur gleichen
  Tageszeit, SpO₂-Bänder, Band-Tageswert für aktive Kalorien).
- Sonderkarten `Schlaf`, `Nacht-Insights` (SpO₂) und `HRV` behalten ihre
  fachlichen Diagramme/Kennzahlen und ihre verbindlichen Herkunfts-/
  Qualitätshinweise. `Ground Rules` bleibt eine Informationskachel.
- `DashboardOverviewView` war der einzige Ort mit mehreren Kachelvarianten;
  die gemeinsame Rahmen-/Kopf-/Wert-/Qualitätsdarstellung bleibt `MetricCard`
  mit `ReceptionIndicatorView` und `MetricReferenceScaleView`.

## Gemeinsame Verträge

- `DashboardTileContract.kt` definiert stabile, sprachunabhängige Kachel-IDs
  (`metric_<measurement>` bzw. `special_*`), die Merkmalsmatrix
  (`DashboardTileFeature`), Descriptor-Sanitizing, Presets und eine tolerante
  Textkodierung für die per-Kachel-Konfiguration.
- `DashboardTileStatistics.kt` enthält die reine Aggregation:
  - Tagesstatistik Min/Ø/Max/Anzahl/Abdeckung aus dem lokalen Kalendertag
    00:00 bis jetzt.
  - 7-/30-Tage-Fenster ausschließlich über vollständige lokale Vortage;
    fehlende Tage werden weder als 0 noch als gültiger Tag gezählt.
  - Vergleich zur Vorperiode (vorherige 7 Tage) mit Trendrichtung und Delta.
  - Kumulative Zähler (Schritte, Kalorien, Intensitätsminuten) liefern
    bewusst kein Tages-Min/Ø/Max aus rohen Zählerständen: das wäre kein
    Verbrauch und keine Rate. Stattdessen bleiben Tageszähler und Tagesverlauf
    sichtbar; die 7-/30-Tage-Statistik verwendet Tageswerte (Tagesendstand)
    und ist als solche beschriftet.
  - `DashboardDailyValues` fasst Live-Beobachtungen je lokalem Tag zusammen:
    Gauge-Tage als Mittel der deduplizierten gültigen Werte, kumulative Tage
    als letzter monotoner Tageswert; widersprüchliche Zeitstempel und
    nicht-monotone Zählertage werden ausgelassen, nie geglättet.
  - `DashboardPeriodReader` nutzt den bestehenden `DailyValueReadPort` und die
    vorhandene `FitHistoryReader`-Bandhistorie, jeweils mit einem begrenzten
    Lesevorgang; nur aktivierte Periodenmerkmale lösen diese Reads aus.
- `DashboardTilePreferences.kt` speichert Layout (`layout_v1`, jetzt mit
  stabilen IDs; alte Titel werden beim Lesen migriert) und
  Kachelkonfiguration (`tile_config_v1`) im bestehenden portablen Store
  `dashboard_display`. Beide Schlüssel sind in `AppSettingsBackup` für
  manuelle und automatische Backups freigegeben. Reset entfernt beide.
- Die Konfiguration ist pro Kachel unabhängig; aktuelle Werte und Tagesverlauf
  sind Pflicht und haben keinen Abschaltschalter. Verbindliche Qualitäts-,
  Unsicherheits- und Herkunftshinweise bleiben unabhängig von der Auswahl
  sichtbar (Informationsdialog, Rahmen, Schlaf-/HRV-/Nacht-Herkunft).

## Unterstützte Anzeigen je Kachel

| Kachelgruppe | Pflicht | Zusätzlich konfigurierbar |
|---|---|---|
| Gauge-Messwerte: Herzfrequenz, Ruhepuls, RR-Intervall, SpO₂, Stress, Body Battery, Atemfrequenz | Aktueller Wert, Tagesverlauf | Heute Min/Ø/Max, Skala/Fortschritt (wenn Referenzprofil vorhanden), 7-/30-Tage Min/Ø/Max, Vorperiodenvergleich, Trend, letzte Aktualisierung, Messwertanzahl, Datenabdeckung, Quellenangabe, 7-Tage-Vergleich zur gleichen Tageszeit, Bandhistorie (wenn Bandserie vorhanden), SpO₂-Prozentbänder (nur SpO₂) |
| Kumulative Tageszähler: Schritte, Kalorien gesamt/aktiv, moderate/intensive Intensitätsminuten | Aktueller Tageszähler, Tagesverlauf | 7-/30-Tage Min/Ø/Max der Tageswerte, Vorperiodenvergleich, Trend, letzte Aktualisierung, Messwertanzahl, Datenabdeckung, Quellenangabe, 7-Tage-Vergleich zur gleichen Tageszeit; bei Schritten zusätzlich Skala/Fortschritt, Zielwert, Zielerreichung; bei aktiven Kalorien Band-Tageswert. Kein Tages-Min/Ø/Max roher Zählerstände. |
| Schlaf | Schlafphasenverlauf, Dauer/Legende, bewertete Schlafwerte (nur Band), Herkunft/Qualität | Keine generischen Min-/Ø-/Max-Optionen; fachliche Schlafdetails bleiben wie bestehend. |
| Nacht-Insights / HRV | Nachtkennzahlen bzw. letzte Nacht/7 Tage/Status/Bereich, Herkunft/Unsicherheit | Keine generischen Min-/Ø-/Max-Optionen. |
| Ground Rules | Quellen-/Grenzenhinweis | Keine Statistikoptionen. |

„Nicht verfügbar“ wird explizit angezeigt, wenn keine belastbare Datengrundlage
vorliegt; fehlende Daten werden weder 0 noch als Erfolg/Misserfolg gewertet.

## Startseite anpassen

Die bestehende Anpassung (Sichtbarkeit, Reihenfolge, Favoriten, Gesamt-Reset)
bleibt erhalten und wird pro Kachel um einen aufklappbaren Bereich mit den
unterstützten Anzeigeoptionen ergänzt. Zusätzlich vorhanden: Presets
(Kompakt/Standard/Detail), „Alles anzeigen“, „Optionale ausblenden“, Reset einer
einzelnen Kachel und Übertragung der Einstellungen auf kompatible Kacheln.
Inkompatible Optionen werden dabei nie auf andere Kacheltypen übertragen.
Das Ausblenden einer Kachel oder Option ändert weder Aufzeichnung noch
Speicherung.

## Aktualisierung, Cache und Performance

- Die Statistikberechnung läuft auf Hintergrundthreads; die UI liest nur
  vorbereitete Werte. `statsCache` hält Ergebnisse kurz (60 s) und schließt
  Tagesdatum sowie Empfangszeitpunkt in den Schlüssel ein, sodass neue
  Messwerte/neue Tage nicht aus einem alten Cache erscheinen.
- Perioden-Reads werden nur ausgeführt, wenn eine Perioden-/Trendoption
  aktiviert ist. Standardmäßig wird nur der vorhandene Tages-Insight gelesen.
- Bestehende Caches und inkrementelle Aktualisierungspfade
  (`DashboardOverviewView.render`, `dashboardRefresh` nach Import/Restore)
  bleiben erhalten. Es wurde keine neue Dashboard- oder Aggregationsarchitektur
  eingeführt.

## Tests und Grenzen

- JVM: `DashboardTileContractTest` (IDs, Migration, Matrix, Sanitizing,
  Presets, Kodierung), `DashboardTileStatisticsTest` (Tages-/Periodenwerte,
  kumulative Semantik, fehlende Daten, Zeitzonen/DST, Duplikate/Konflikte),
  `DashboardTilePerformanceTest` (JVM-Mikrobenchmark der reinen Aggregation).
- Instrumentierung: `DashboardOverviewViewTest` prüft Heute-Zeile, kumulative
  Ausnahmen, Skalen-Option, aufklappbare Kachelkonfiguration, Presets/
  Kompatibilitätsübertragung, Backup/Restore/Reset/Migration, vier Sprachen,
  große Schrift/schmale Breite sowie Hell/Dunkel.
- Nicht behauptet werden: physische Hardware-/S10/S25-Abnahme,
  Energie-/Akkulaufzeit, Frame-Zeiten, medizinische Aussagen oder ein neuer
  Screenshot-Export. Die reine JVM-Messung ist keine Android-/Geräteperformance.
- Bestehende Grenzen der Datenpfade (insbesondere die getrennte
  CIRQA-/FIT-/kanonische Herkunft und die vorhandene Tagesdialog-Semantik)
  bleiben erhalten und werden nicht durch neue Schätzungen ersetzt.
