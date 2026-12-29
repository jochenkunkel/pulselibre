# Modulare Übersichtskacheln und Tagesstatistiken (#1418)

Stand: 2026-12-29

Dieses Dokument beschreibt die Softwarearchitektur der Übersichtskacheln,
die unterstützten Statistikoptionen, die Aggregationsregeln und die bewusst
offenen Grenzen.

## Bestand und Datenpfade

- `DashboardMeasurement` beschreibt die vorhandenen Messgrößen (CIRQA-Services
  und JSON-Schlüssel) mit zentralen `MetricCatalog`-Kontextregeln.
- `DashboardSummaryReadPort` liest die Übersichtswerte gebündelt über einen
  SQLite-Helfer (CIRQA-Events bzw. kanonische Geräteauswahl). Der bestehende
  `DashboardDayReader`/`DatabaseDashboardDayReadPort` liefert den lokalen
  Tagesverlauf inklusive Rollup-Projektion und Minuten-Deduplizierung.
- `TileInsightReader` liefert den vorhandenen Tages-Insight (Live/FIT über
  denselben Identitätsvertrag zusammengeführt, 7-Tage-Vergleich zur gleichen
  Tageszeit, SpO₂-Bänder, Band-Tageswert für aktive Kalorien). Bei explizit
  gewähltem kanonischem Gerät liest er ausschließlich dessen zugelassene
  kanonische Beobachtungen; R1-Events oder FIT-Daten anderer Geräte werden
  weder für den Kopfwert noch für Tages-/Periodenstatistiken verwendet. In
  diesem Modus werden `BAND_HISTORY` und `BAND_DAY_TOTAL` nicht angeboten
  (weder im Anpassungsdialog noch als leere Standardzeile), weil der
  kanonische Pfad keine getrennte FIT-Bandserie und keine
  FIT-Monitoring-Aktivitätstyp-/Rank-Zuordnung für den Tageswert besitzt.
  Gespeicherte FIT-Optionen bleiben dabei erhalten: der Dialog erhält die
  ungefilterten gespeicherten Konfigurationen und blendet nur die Auswahl
  aus; ein Speichern im kanonischen Modus löscht sie nicht, sodass sie nach
  Rückwechsel zum Standardgerät wieder verfügbar sind.
- `DashboardPeriodReader` liest vollständige lokale Vortage über den
  bestehenden `DailyValueReadPort` und die bestehende `FitHistoryReader`-
  Bandhistorie. Auf dem Standard-CIRQA-Pfad werden Live- und FIT-Beobachtungen
  über denselben `mergeLiveAndFit`-Vertrag wie heute zusammengeführt:
  **nur exakte `(Zeitpunkt, Wert)`-Wiederholungen zählen einmal.** Es gibt
  zwischen Live-Events (Empfangszeit, CIRQA-Service) und FIT-Beobachtungen
  (Messzeit, FIT-Quelle) keine gemeinsame Sample-/Record-/Geräteidentität;
  deshalb werden gleichwertige Messungen mit unterschiedlichem Zeitstempel
  nicht heuristisch entfernt, sondern bleiben als getrennte reale Messungen
  in Min/Ø/Max/Anzahl/Abdeckung erhalten. Die Reihenfolge von Import/Log ändert
  das Ergebnis nicht; eine korrigierte FIT-Beobachtung wird nie still
  verworfen. FIT-zu-FIT-Duplikate sind bereits über `display_duplicate` in der
  Unified-Projektion markiert und werden dort einmalig geführt.
  Sind ältere Tage durch Retention kompaktiert (keine Rohzeilen mehr einer
  Quelle), nutzt der Periodenpfad exakt abgedeckte, tagesgenaue und validierte
  24-h-Rollups:
  Gauge-Mittel aus Summe/Anzahl, kumulative Zähler aus dem Tagesmaximum,
  Ruhepuls nur bei mathematisch belegbarem gewichtetem Median – sonst bleibt
  der Tag „nicht verfügbar“ statt einen Median zu erfinden. Rollups und Rohdaten
  derselben Quelle werden nie doppelt gezählt: Sind für eine Quelle noch
  Rohzeilen am Tag vorhanden, wird deren Rollup ignoriert. Rohdaten/Rollups
  verschiedener Quellen (z. B. Roh-Live-Event 70 und FIT-Tagesrollup 75)
  werden dagegen explizit kombiniert (72,5), statt eine Quelle still zu
  verwerfen; ist eine exakte Kombination nicht möglich, bleibt der Tag als
  Lücke „nicht verfügbar“. Bei gewähltem kanonischem Gerät werden
  ausschließlich dessen kanonische Beobachtungen gelesen.
- Sonderkarten `Schlaf`, `Nacht-Insights` (SpO₂) und `HRV` behalten ihre
  fachlichen Diagramme/Kennzahlen und ihre verbindlichen Herkunfts-/
  Qualitätshinweise. `Ground Rules` bleibt eine reine Informationskachel ohne
  optionale Datenzeilen.
- `DashboardOverviewView` nutzt für numerische Kacheln den gemeinsamen
  `MetricCard`-Rahmen mit `ReceptionIndicatorView` und
  `MetricReferenceScaleView`.

## Gemeinsame Verträge

- `DashboardTileContract.kt` definiert stabile, sprachunabhängige Kachel-IDs
  (`metric_<measurement>` bzw. `special_*`), die Merkmalsmatrix
  (`DashboardTileFeature`), Descriptor-Sanitizing, Presets und eine tolerante
  Textkodierung für die per-Kachel-Konfiguration.
- `DashboardTileStatistics.kt` enthält die reine Aggregation:
  - Tagesstatistik Min/Ø/Max/Anzahl/Abdeckung aus dem lokalen Kalendertag
    00:00 bis jetzt. Fehlende Werte bleiben explizit „Nicht verfügbar“.
  - 7-/30-Tage-Fenster ausschließlich über vollständige lokale Vortage;
    fehlende Tage werden weder als 0 noch als gültiger Tag gezählt. Die
    Abdeckung (Tage mit Daten / Fenstertage) wird zusätzlich angezeigt; bei
    Teilabdeckung tragen die Periodenwerte einen entsprechenden
    Tage-Hinweis, und die Datenabdeckung zeigt sowohl die heutige
    Minutenabdeckung als auch die Periodenabdeckung (7/30 Tage).
    **B7-Semantik:** `validDays` zählt Tage mit mindestens einem akzeptierten
    Messwert; `singleSampleDays` weist darunter Tage mit genau einem Messwert
    separat aus. Solche Einzelmesspunkt-Tage werden in Perioden-Suffix und
    Abdeckungszeile ausdrücklich benannt und nie als vollständige Tage
    dargestellt; Lücken bleiben Lücken. Mittel sind dokumentierte
    Stichprobenmittel (nicht zeitgewichtet), Periodenmittel gewichten jeden
    Tag mit Daten gleich.
  - Vergleich zur Vorperiode (vorherige 7 Tage) mit Trendrichtung und Delta.
  - Kumulative Zähler (Schritte, Kalorien, Intensitätsminuten) liefern
    bewusst kein Tages-Min/Ø/Max aus rohen Zählerständen: das wäre kein
    Verbrauch und keine Rate. Stattdessen bleiben Tageszähler und Tagesverlauf
    sichtbar; die 7-/30-Tage-Statistik verwendet Tageswerte und ist als solche
    beschriftet.
  - **Tageswertregeln** sind zentral in `DailyAggregation.aggregate` definiert
    und werden von Verlaufskarten, Tageswertlesern und Kachelstatistiken
    gemeinsam genutzt: kumulative Tageszähler verwenden das Tagesmaximum
    (ein Zähler-Reset am selben Tag senkt einen bereits aufgezeichneten Tag
    nicht), Ruhepuls verwendet den Tagesmedian der Gerätewerte, andere
    Gauge-Messgrößen den arithmetischen Stichprobenmittelwert der
    deduplizierten gültigen Werte. Exakte Wiederholungen desselben
    Zeitpunkts/Werts zählen einmal; widersprüchliche Werte am selben
    Zeitstempel verwerfen nur diesen lokalen Tag, statt einen Wert zu
    erfinden. Periodenmittel gewichten jeden Tag mit Daten gleich.
    Stichprobenmittel sind bewusst nicht zeitgewichtet (Spot-Messungen
    definieren keine Haltedauer); die Abdeckung wird separat ausgewiesen.
  - `DashboardDailyValues` verwendet diese zentralen Tageswertregeln;
    `DashboardPeriodReader.readPoints` liefert die begrenzten Rohpunkte, aus
    denen sowohl Periodenstatistik als auch der 7-Tage-Zeitvergleich berechnet
    werden.
- `DashboardTilePreferences.kt` speichert Layout (`layout_v1`, jetzt mit
  stabilen IDs; alte Titel werden beim Lesen migriert) und
  Kachelkonfiguration (`tile_config_v1`) im bestehenden portablen Store
  `dashboard_display`. Beide Schlüssel sind in `AppSettingsBackup` für
  manuelle und automatische Backups freigegeben. Reset entfernt beide.
  Schreibvorgänge nutzen `SharedPreferences.Editor.apply()` (In-Memory-Update
  sofort, Disk-Schreiben außerhalb des UI-Threads) und invalidieren den
  Statistikcache.
- Die Konfiguration ist pro Kachel unabhängig; aktuelle Werte und Tagesverlauf
  sind Pflicht und haben keinen Abschaltschalter. Verbindliche Qualitäts-,
  Unsicherheits- und Herkunftshinweise bleiben unabhängig von der Auswahl
  sichtbar (Informationsdialog, Rahmen, Schlaf-/HRV-/Nacht-Herkunft). Die
  optionale Quellenzeile zeigt genau ein Quellen-Präfix in der aktiven
  Sprache, auch wenn die zugrunde liegende Notiz bereits mit einem Präfix
  beginnt.

## Unterstützte Anzeigen je Kachel

| Kachelgruppe | Pflicht | Zusätzlich konfigurierbar |
|---|---|---|
| Gauge-Messwerte: Herzfrequenz, Ruhepuls, RR-Intervall, SpO₂, Stress, Body Battery, Atemfrequenz | Aktueller Wert, Tagesverlauf | Heute Min/Ø/Max, Skala/Fortschritt (wenn Referenzprofil vorhanden), 7-/30-Tage Min/Ø/Max, Vorperiodenvergleich, Trend, letzte Aktualisierung, Messwertanzahl, Datenabdeckung, Quellenangabe, 7-Tage-Vergleich zur gleichen Tageszeit, Bandhistorie (wenn Bandserie vorhanden), SpO₂-Prozentbänder (nur SpO₂, standardmäßig aktiv) |
| Kumulative Tageszähler: Schritte, Kalorien gesamt/aktiv, moderate/intensive Intensitätsminuten | Aktueller Tageszähler, Tagesverlauf | 7-/30-Tage Min/Ø/Max der Tageswerte, Vorperiodenvergleich, Trend, letzte Aktualisierung, Messwertanzahl, Datenabdeckung, Quellenangabe, 7-Tage-Vergleich zur gleichen Tageszeit; bei Schritten zusätzlich Skala/Fortschritt, Zielwert, Zielerreichung; bei aktiven Kalorien Band-Tageswert. Kein Tages-Min/Ø/Max roher Zählerstände. |
| Schlaf | Schlafphasenverlauf-Titel, Datum/Navigation, Herkunft/Qualität | Schlafphasen/Details (Übersicht, Phasenstreifen, Legende, Gesamtschlafdauer), Schlafbewertung und Nachtwerte (Band-Score/Qualität, Faktoren, Nachtstatistiken) |
| Nacht-Insights / HRV | Nachtkennzahlen bzw. letzte Nacht/7 Tage/Status/Bereich, Herkunft/Unsicherheit | Nachtstunden (Messwerte), Abdeckung, T90, ODI3/ODI4 (Nacht); HRV letzte Nacht, HRV 7-Tage-Mittel, ausgeglichener Bereich, HRV-Status |
| Ground Rules | Quellen-/Grenzenhinweis | Keine optionalen Datenzeilen vorhanden; daher keine Schalter. |

Bei Puls steuert die Option „Skala/Fortschritt“ tatsächlich die sichtbare
Gauge-/Skalendarstellung; ausgeschaltet bleibt der Pflichtwert als Text
sichtbar.

„Nicht verfügbar“ wird explizit angezeigt, wenn keine belastbare Datengrundlage
vorliegt; fehlende Daten werden weder 0 noch als Erfolg/Misserfolg gewertet.
Die Heute-Zeile jeder Gauge-Kachel ist als vertikale Liste aufgebaut; Nacht-
und HRV-Indikatoren wechseln je nach Breite/Schriftgröße auf 1, 2 oder 4
Spalten, damit Werte weder überlappen noch mitten im Wort umbrechen.
Konfigurierte dynamische Zeilen (Pflicht-Tagesverlauf, Bandhistorie,
Band-Tageswert, SpO₂-Bänder) werden während des asynchronen Reads mit
Geometrie repräsentativer Endtexte inklusive Einheit/Suffix reserviert und
danach mit der größten gemessenen Platzhalterhöhe als Mindesthöhe in derselben
oder kleinerer Höhe gerendert,
sodass reale FIT-/Stundendaten und lange Einheiten die Kachelhöhe nicht
nachträglich verändern. Fehlende dynamische Optionen zeigen kein nacktes
unbenanntes „Nicht verfügbar“, sondern das Optionslabel mit „Nicht verfügbar“
(z. B. „Band-Historie (FIT): Nicht verfügbar“) bzw. eine leere Kurvenlinie.
Ein fehlgeschlagener/leerer Batch rendert sichtbar „Nicht verfügbar“ (bei
Lesefehler zusätzlich als Lesefehler gekennzeichnet) statt unsichtbarer
Platzhalterzeilen; auch eine minimale Gauge-Konfiguration ohne optionale
Textzeilen erhält bei fehlendem Ergebnis eine sichtbare Zustandszeile.
„Keine Daten“ und Lesefehler werden über Text/Tag und `contentDescription`
unterschieden, soweit der Batch-Port sie unterscheidet.
Im explizit gewählten kanonischen Gerätemodus werden die FIT-spezifischen
Optionen `BAND_HISTORY` und `BAND_DAY_TOTAL` begründet nicht angeboten und
nicht gerendert; gespeicherte Werte bleiben beim Speichern im Dialog erhalten.

## Startseite anpassen

Die bestehende Anpassung (Sichtbarkeit, Reihenfolge, Favoriten, Gesamt-Reset)
bleibt erhalten und wird pro Kachel um einen aufklappbaren Bereich mit den
unterstützten Anzeigeoptionen ergänzt. Zusätzlich vorhanden: Presets
(Kompakt/Standard/Detail), „Alles anzeigen“, „Optionale ausblenden“, Reset einer
einzelnen Kachel und Übertragung der Einstellungen auf kompatible Kacheln.
Die Übertragung zeigt eine Zielauswahl mit Bestätigung; nur gemeinsam
unterstützte Optionen werden kopiert, kachelspezifische Optionen des Ziels
(z. B. Zielwert/Zielerreichung bei Schritten) bleiben erhalten. Inkompatible
Optionen werden nie auf andere Kacheltypen übertragen. Das Ausblenden einer
Kachel oder Option ändert weder Aufzeichnung noch Speicherung.

## Aktualisierung, Cache und Performance

- `DashboardTileStatisticsCache` hält Ergebnisse kurz (60 s TTL) und
  schlüsselt sie nach Datenbank-Namespace, Kachel-ID, lokalem Tag,
  Empfangszeitpunkt, Konfigurationsmerkmalen, Geräteauswahl, Schritt-Ziel,
  globaler Daten-/Konfigurationsgeneration und – sobald der gleitende
  7-Tage-Vergleich zur gleichen Tageszeit aktiv ist – einem Minuten-Zeitfenster
  (begrenzt die Wiederverwendung des 30-Minuten-Fensters auf die TTL statt auf
  einen ganzen Tag). Ein Wechsel von Perioden-/Trend-Optionen kann daher nie
  auf zwischengespeicherte leere Periodenwerte eines Default-Renders
  zurückgreifen. Erfolgreiche FIT-/Kanonisch-Importe, R1-Schreibvorgänge,
  Retention-/Rollup-/Schlaf-Löschungen, Restore/Reset, Gerätewechsel und
  Konfigurationsspeicherungen erhöhen die Generation und leeren den Cache
  (Retention/Rollup-Abschlüsse laufen über dieselbe Invalidierung wie
  Trend-Abschlüsse); Datumswechsel ändern den Tagesschlüssel.
- Jeder Renderlauf erhält zusätzlich eine prozessweite Anfragereihenfolge.
  Ein Cache-Schreiber darf nur schreiben, wenn seine Reihenfolge nicht älter
  als der vorhandene Eintrag ist; zusammen mit der Sichtbarkeitsgeneration im
  UI verhindert das, dass ein verspäteter älterer Batch neuere Ergebnisse
  überschreibt (auch bei überlappenden Renders/Lebenszykluswechseln).
- `DashboardOverviewView.render` sammelt alle sichtbaren numerischen Kacheln
  und liest ihre Statistik gebündelt in einem Hintergrund-Thread und einer
  gemeinsamen SQLite-Sitzung (`DatabaseDashboardTileBatchReadPort`). Die
  vorhandenen typisierten Tages-, Wochen-, FIT-, Kalorien- und
  Perioden-ReadPorts werden auf diese Sitzung gebunden; bei aktivierter
  Periodenoption werden die 60-Tage-Rohpunkte einmal pro Messgröße gelesen und
  für Periodenstatistik und 7-Tage-Zeitvergleich gemeinsam genutzt. Bei
  ausgeschalteter Perioden-/Zeitvergleichsoption entfällt der jeweilige Read.
- Die Statistikberechnung läuft auf Hintergrundthreads; die UI liest nur
  vorbereitete Werte. `DashboardTileStatisticsCache` verhindert unnötige
  Wiederholungsreads bei identischen Eingaben.
- Bestehende Caches und inkrementelle Aktualisierungspfade
  (`DashboardOverviewView.render`, `dashboardRefresh` nach Import/Restore)
  bleiben erhalten.

## Tests und Grenzen

- JVM: `DashboardTileContractTest`, `DashboardTileStatisticsTest`,
  `DailyAggregationTest`, `DailyCounterResetContractTest`,
  `Dashboard1418IndependentReviewTest`, `TileInsightsTest` und
  `DashboardTilePerformanceTest` (reiner JVM-Orientierungs-Mikrobenchmark der
  Aggregationsfunktionen, ausdrücklich kein Vorher-/Nachher-Beleg des
  produktiven Android-Pfads).
- JVM zusätzlich: `Dashboard1418RereviewUnitTest` (übernommene unabhängige
  Gegenfälle) und `Dashboard1418Followup2UnitTest` (B6-Identitätsvertrag ohne
  ungesicherte Quellenpaarung, B7-Einzelwerttage, N1-Rollupregeln ohne
  erfundenen Median, N5-Ausblendung).
- Instrumentierung: `DashboardOverviewViewTest` prüft Heute-Zeile, kumulative
  Ausnahmen, Skalen-Option, aufklappbare Kachelkonfiguration,
  Zielauswahl/Bestätigung, Backup/Restore/Reset/Migration, vier Sprachen,
  große Schrift/schmale Breite sowie Hell/Dunkel. Zusätzliche
  Regressions-/Abnahmeprüfungen liegen in `Dashboard1418RereviewInstrumentedTest`
  (unabhängige Gegenfälle zu B6/N1/N2/N3 inklusive echtem SQLite-Retention-
  Pfad), `Dashboard1418Followup2InstrumentedTest` (Live-Retention/Rollups,
  kanonische Optionsausblendung, stabile Höhe bei befüllten dynamischen Daten,
  B7-Einzelwerttage), `Dashboard1418Review2InstrumentedTest` (B6 ohne
  Quellenheuristik, gemischter Roh-/Rollup-Tag, lange Einheiten/Trendhöhe,
  Dialog-Speichern im kanonischen Modus, minimale Konfiguration),
  `Dashboard1418Followup3InstrumentedTest` (beschriftete Unavailable-Zeilen,
  Höhenstabilität bei langen Einheiten/Trend-/Vorperiodentexten in vier
  Sprachen), `Dashboard1418L3ReviewInstrumentedTest`,
  `Dashboard1418FollowupInstrumentedTest` und
  `Dashboard1418L3ReviewScreenshotInstrumentedTest` (synthetische
  API-35-Screenshots, keine Hardware-Sichtabnahme).
- **Evidenzgrenze Performance:** Ein belastbarer Vorher-/Nachher-Vergleich des
  vollständigen produktiven Dashboard-Pfads zwischen `main` und diesem Stand
  auf identischem Gerät/Fixture (inkl. SQLite und UI-Rendering) liegt weiterhin
  nicht vor; die Lücke bleibt offen dokumentiert. Vorhanden sind:
  JVM-Mikrobenchmark (nur Orientierung), strukturierte Batch-/Sitzungszählung
  (eine Sitzung pro Renderlauf) und ein synthetischer API-35-Vergleich von
  gebündeltem Batch-Read gegen den bisherigen kachelweisen Read auf demselben
  Fixture (Laufzeit-/Abfragezahlen im privaten Abnahmebericht). Keine Aussage
  zu Frame-Zeiten, Energie, Hardware oder Medizin.
- Nicht behauptet werden: physische Hardware-/S10/S25-Abnahme, Energie-/
  Akkulaufzeit, Frame-Zeiten, medizinische Aussagen. Hardware-Sichtabnahme
  bleibt ein separater Gate.
- Bestehende Grenzen der Datenpfade (getrennte CIRQA-/FIT-/kanonische
  Herkunft, vorhandene Tagesdialog-Semantik) bleiben erhalten und werden nicht
  durch neue Schätzungen ersetzt.
