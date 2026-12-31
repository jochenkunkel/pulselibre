# #1438 – Startseiten-Karte „Deine Erfolgsserien“: Designquelle und Umsetzung

Stand: 2026-12-29. Designfreigabe siehe Ticket #1438.

## Asset-Quelle und Umwandlung

- Quelle: [`docs/design/assets/streak-trail.svg`](assets/streak-trail.svg), die im Ticket #1438 freigegebene dekorative
  Laufweg-/Berglandschaftsvorlage (320×200, keine Texte, keine persönlichen Daten, keine Markenassets).
- Native Android-Umsetzung: [`app/src/main/res/drawable/streak_trail.xml`](../../app/src/main/res/drawable/streak_trail.xml)
  ist ein lokales `VectorDrawable` mit denselben Pfaden und linearen Verläufen (minSdk 26, keine Remote-Abhängigkeit,
  kein WebView, keine neue Bibliothek). Die optionale Schuhgrafik ist das lokale, eigenständig gezeichnete
  [`ic_streak_shoe.xml`](../../app/src/main/res/drawable/ic_streak_shoe.xml); Abzeichen-/Pokal-/Zahnrad-Icons liegen
  ebenfalls als kleine lokale Vektoren in `app/src/main/res/drawable/ic_streak_*.xml`.
- Die Illustration ist rein dekorativ (`importantForAccessibility = NO`); Fortschritt, Status, Tageszustände,
  Rekord und Abzeichen sind dynamische native Views mit Accessibility-Semantik.

## Wiederverwendbare Bausteine

- `StreakCardComponents.kt`: `StreakCardModel` (reine Darstellungsregeln: Fortschrittsfraktion nur bei bekanntem Wert
  und Ziel, Tagesstatus/Symbol/Wochentag, Einheiten, ehrliche Phrase über `GamificationSharePlanner`), sowie
  `StreakProgressRingView` (Canvas-Track + Fortschrittsbogen, visuell auf 100 % begrenzt).
- `StreakSummaryView.kt`: eigenständige Karte (dunkelvioletter/Light-Theme-Verlauf, Kopfzeile mit Metrik-/Aktionsicons,
  Illustration/Status/Ring, sieben Tageskacheln mit Legende, Rekord-/Abzeichenzeile, vorläufiger Hinweis nur wenn
  zutreffend, kompakte Details-Navigation). Sie liest weiterhin ausschließlich den bereits geladenen
  `GamificationDashboard` aus `GamificationController.loadHomeStreak()`; es gibt keine zusätzlichen DB-Abfragen,
  keine neue Serienberechnung und keine Änderung an Share-, Settings-, Persistenz- oder Backup-Verträgen.
- Rekordzeile/Abzeichen: Die Rekordzeile nutzt die Android-Pluralressource `plurals/gm_streak_record`
  (0/1/mehrere Tage in DE/EN/ES/FR korrekt); Detail- und Share-Pfade verwenden dieselbe Ressource.
- `MainActivity.kt`/`BodyProfileCardBuilder.kt`: die Karte liegt jetzt als eigenständiger Übersichtsblock direkt unter
  der Körper-/Stress-/Energie-Karte (nicht mehr in deren Innenfläche). Zielarten (Schritte, aktive kcal,
  Bewegungsminuten) verwenden dieselbe Karte, denselben Ring und dieselben Tageskacheln.

## Zustände und Grenzen

- Ring/Fortschritt nur bei bekanntem Tageswert und wirksamem Ziel; pausiert/unbekannt/fehlendes Ziel zeigt keine
  erfundene Füllung. „Tagesziel erreicht“ nur bei `DayState.REACHED`.
- 7 Tage: rollierendes lokales Fenster (ältester links, heute rechts, lokalisiertes Wochentagskürzel, heutige Kachel
  hervorgehoben, Symbol zusätzlich zu Farbe, Datum + Status je Kachel für TalkBack, kompakte Legende).
- Serienphrase nutzt die bestehende Share-/Domänenklassifikation (`unbrokenFixedGoal`, Pause, variables Ziel,
  rückwirkende Auswertung, Rekord-Fallback); keine pauschale „in Folge“-Behauptung bei Lücken/Pause/variabler Zielbasis.
- Keine Änderung an `StreakEngine`, `StreakDomain`, `GamificationSharePlanner`, `GamificationController` oder
  Datenquellen.
