# Gamification G8.5 – Vorher-/Nachher-Messungen (Befunde G8-13, G8-15)

Alle Messungen sind synthetische, lokale Lastmessungen (keine Hardware-, Akku-, Energie- oder Render-Frame-Aussage).
Die API-35-Messung läuft isoliert auf dem GitHub-hosted-x86_64-Emulator (Pixel 6, KVM, `CLOUD`, Workflow
`.github/workflows/android.yml`) und misst nur den jeweiligen Code-/SQLite-/Controller-/Widget-Pfad mit einem
gefüllten Fixture. Die JVM-Messungen laufen auf dem Linux-Server (`Linux 7.0.0-48-generic`, x86_64, 4 logische
CPUs, ca. 3,3 GiB RAM, JDK 21, Gradle 9.6.0, `:gamification:test`/`:app:testDebugUnitTest`).

## Datenvolumen / Fixture

- **JVM-Domäne/Challenge/Share:** 20 Jahre = 7305 Tage mit 500 Zieländerungen (alle 14 Tage); 20 Challenge-Instanzen
  aus `ChallengeCatalog.supported()` mit 3650 Aktivitäten, 3650 Tagesschritten und 3650 Tageskalorien; Share-Plan
  mit 500 Zielhistorien-Einträgen und 365 Tagen Serie.
- **JVM-Mapping:** 56-Jahres-Anfragefenster (`1970-01-01`..`2026-12-25`) mit 3650 tatsächlich beobachteten Tagen
  (Schritte bzw. aktive Kalorien), also 20.700 Kalendertage Fenster vs. 3650 Beobachtungstage.
- **API-35/SQLite/ReadPort/Controller/Widget (`GamificationG85BenchmarkInstrumentedTest`):** 3650 Tage
  (`2016-12-26`..`2026-12-25`), 10.950 `events`-Zeilen (täglich Steps + Goal je Service 7 + Resting je Service 6),
  365 Aktivitätssessions mit je 5 `observations`-Metriken (1.825 Zeilen), 2 aktive Challenge-Instanzen, Default-Store
  mit Steps-Streak (fest 12.000). Gemessen wird der produktive `DatabaseGamificationReadPort`/`CirqaDatabase`-Pfad,
  `GamificationController`, `ChallengeEngine` und der `StreakSummaryView`-Refresh bis zur gerenderten Tageszahl;
  kein Frame-Timing, keine Batterie-/Energie-/Netz-Aussage.

## JVM-Vorher/Nachher (Median; identische Workloads, Warmup)

| Messung | Vorher (G8.4-Basis `7a0dfd14`) | Nachher (G8.5) | Hinweis |
| --- | ---: | ---: | --- |
| `streak20y500changes` (StreakEngine, 7305 Tage, 500 Zieländerungen) | 19,62 ms | 19,69 ms | Konstante Tagesauswertung dominiert bei 500 Einträgen; Zielauflösung jetzt O(D+H) statt O(D·H), Verhalten durch Regressionstest abgesichert. |
| `challenge20filled` (20 Instanzen, 3650 Aktivitäten) | 42,15 ms | 12,79 ms | ~3,3× schneller; `prepare` normalisiert einmal, `evaluatePrepared` filtert Fenster per Binärsuche. |
| `sharePlan500` (500 History-Einträge, 200 Pläne) | 0,8327 ms/Plan (184,73 ms gesamt) | 0,1241 ms/Plan (45,36 ms gesamt) | ~6,7× schneller; lineare Ein-Bereichs-Filterung statt `indexOf` je Eintrag. |
| `mapSteps` (3650 beobachtete Tage in 56-Jahres-Fenster) | 26,40 ms | 7,78 ms | ~3,4× schneller; nur beobachtete Tage + Einzelwert-Kurzpfad. |
| `mapKcal` (3650 beobachtete Tage in 56-Jahres-Fenster) | 19,21 ms | 11,13 ms | ~1,7× schneller; nur beobachtete Tage. |

JVM-Messbefehle: `gradle :gamification:test --tests ...GamificationG85PerformanceTest` bzw.
`gradle :app:testDebugUnitTest --tests ...GamificationMappingG85BenchmarkTest` (baseline temporär auf `7a0dfd14`
mit denselben Warmups/Reps gemessen, nicht committed).

## API-35 / SQLite / ReadPort / Controller / Startseiten-Widget

| Messung (Median) | Vorher (G8.4-Basis, `server/g85-baseline` @ `342ef4a6`, CI `51931938104`) | Nachher (G8.5 `0d70bb0e`, CI `51938272141`) | Änderung |
| --- | ---: | ---: | --- |
| `readport_full_1970_today` (`DatabaseGamificationReadPort.read` 1970..heute) | 220,18 ms | 281,71 ms | Anderer Emulatorlauf ~28 % langsamer (auch dieser Basispfad stieg); kein Regressionsursprung im Code. |
| `readport_home_steps_only` (nur Steps/Goals, keine Aktivitäten) | n. a. (Pfad neu) | 101,06 ms | ~2,8× schneller als der Full-Read im selben Lauf (281,71 ms) |
| `controller_loadDashboard_full` (alter UI-Pfad: alle Streaks + Challenges + History) | 454,50 ms | 553,22 ms | Gleicher Vollpfad, Laufvarianz wie oben |
| `controller_loadHomeStreak_scoped` (neuer Home-Pfad) | n. a. | 518,82 ms | ~6 % unter Full-Dashboard im selben Lauf; Restdomäne ist die vollständige Streak-Auswertung |
| `controller_loadStreaks_scoped` (Detail-Pfad) | n. a. | 517,98 ms | Analog Home-Pfad |
| `controller_loadChallenges_scoped` (Challenges-Pfad) | n. a. | 13,93 ms | ~33× schneller als der alte Dashboard-Pfad (454,50 ms Baseline) / ~40× vs. Full im selben Lauf |
| `home_widget` Konstruktion | 16,83 ms | 15,97 ms | nahezu unverändert |
| `home_widget` refreshToRender (Executor + Load + State + SQLite + Render-Scheduling, inkl. 10-ms-Polling) | 481,77 ms | 583,09 ms | Laufvarianz; normiert um Full-Read-Faktor ≈456 ms (~5 % unter Baseline); vollständige Streak-Auswertung dominiert |

Die API-35-Rohlogs stehen in den genannten Workflow-Läufen (`GamificationG85Bench`-Logzeilen). Vorher wie nachher
wurden dieselben Fixture-Daten und dieselbe Seed-Logik verwendet; die G8.5-Läufe müssen wegen der geänderten
Produktionspfade getrennt bewertet werden (die neuen `*_scoped`-Pfade existieren vorher noch nicht; der alte UI-Pfad
war `loadDashboard`). Der After-Lauf lief auf einem merklich langsameren Emulator-/CPU-Zustand (derselbe unveränderte
Voll-Read stieg von 220 auf 282 ms); deshalb sind die Rohwerte nicht 1:1 vergleichbar und die Query-Einsparung wird
zusätzlich im selben Lauf (Home-Read 101 ms vs. Full-Read 282 ms; Challenges 14 ms vs. Full-Dashboard 553 ms) belegt.
Die vollständige 10-Jahres-Streak-Auswertung bleibt bewusst erhalten und dominiert beim Home-/Detail-Pfad; eine
Aussage zu UI-Frame-Zeiten oder Akkulaufzeit wird daraus nicht abgeleitet.

## Bewertung / Grenzen

- Historische Streak-Rekorde/Meilensteine bleiben vollständig erhalten: Streak-Abfragen starten weiterhin bei der
  technischen Untergrenze `1970-01-01`; begrenzt werden nur nicht benötigte Metriken/Quellen, Challenge-Fenster,
  Aktivitätsfenster und 28-Tage-Vorschlagshistorie.
- Entfernt wurden: unnötige Resting-/Stress-/Active-/Minutes-/Activity-Abfragen und die `UnifiedMeasurements`-
  Projektionsaktualisierung im Gamification-Activity-Pfad, 1970..heute-Kalendertagsschleifen in der Abbildung,
  wiederholte Zustandsdekodierung pro Load, wiederholte Aktivitätsnormalisierung je Challenge-Instanz sowie
  O(D·H)/O(H²)-Schleifen in Zielauflösung und Share-Planung.
- Keine Aussage zu Akkuverbrauch, Energieverbrauch, UI-Frame-Zeiten, Netzwerk oder realer Hardwareperformance.
