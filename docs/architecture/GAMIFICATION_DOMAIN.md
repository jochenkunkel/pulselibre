# Gamification-Domäne (Challenges und Streaks)

Das Modul `:gamification` ist ein reines Kotlin/JVM-Modul (JDK 21, Bytecode 17, keine Android-, SQLite-, Netzwerk-
oder KI-Abhängigkeit). Es enthält die fachlichen Kerne für **PulseLibre Challenges** (#1381) und **PulseLibre
Streaks** (#1379). Beide Kerne sind unabhängig voneinander nutzbar; die App bindet Persistenz, Read-Ports und UI
getrennt an.

## Challenges

- **Deklaratives, versioniertes Regelmodell** (`ChallengeRule`, `schemaVersion = 2`): stabile `ruleId`, Zeitraum
  (`PeriodSpec`/`CalendarWindow` in lokalen Kalendertagen), beliebig viele UND-kombinierte `GoalSpec`s inkl.
  optionaler Mindestanforderungen je gezählter Aktivität (`minActivityDurationSeconds`, `minActivityDistanceMeters`),
  explizite Medaillenschwellen (`MedalSpec`, Silber/Gold optional und nur wenn im Zeitraum tatsächlich erreichbar),
  Schwierigkeit und optionale Wiederholung.
- **Generischer Evaluator** (`ChallengeEngine`): kein Prüfcode pro Vorlage. Unterstützte Teilziele: Anzahl
  Aktivitäten, Summe Distanz/Dauer/aktive kcal/Schritte, unterschiedliche Sportarten, unterschiedliche aktive Tage,
  je-Sportart-Mindestanzahl, Einzelaktivitätsschwelle. Neue gültige Kombinationen sind reine Daten.
- **Unbekannte Daten** werden weder Null noch Erfolg: fehlende Messwerte erzeugen `hasUnknownData`, erfüllen kein
  Ziel und werden nicht als Nullsumme behauptet. Doppelte Geräte-/Sessionmeldungen (gleiche Sportart und Startzeit)
  zählen einmal; ergänzende Metriken werden deterministisch zusammengeführt.
- **Eingefrorene Snapshots** (`ChallengeSnapshot`): Annahme speichert Regel, Schwellen, Fenster, Zeitzone und
  Annahmezeit. Spätere Änderungen an Vorlagen oder Einstellungen ändern laufende/abgeschlossene Challenges nicht.
  Wiederholungen erzeugen getrennte Instanzen mit eigenen Fenstern und IDs.
- **Katalog** (`ChallengeCatalog`): alle 120 Beispiele aus #1381 als strukturierte, versionierte Vorlagen mit
  stabilen IDs `catalog-001` … `catalog-120` und Kategorien. Sportarten mit vorhandenen FIT-Codes (Laufen, Rad,
  Schwimmen, Wandern, Gehen, Rudern, E-Bike, Mobilität u. a.) und Messgrößen mit validiertem Produktpfad sind
  freigeschaltet. Für Kraft, Gymnastik und Yoga existiert im Produktkatalog keine eindeutige FIT-Sportzuordnung
  (`TRAINING` 10 wird u. a. für Band-Spaziergänge verwendet); diese Vorlagen bleiben sichtbar, sind aber über
  `CapabilityStatus` explizit deaktiviert und begründet. Es werden keine Sportarten oder Messwerte erfunden.
- **Generator** (`ChallengeGenerator`): deterministisch aus Seed, nur aus freigeschalteten Sportarten/Metriken,
  realistische Zielkorridore, vermeidet vorhandene Inhaltsfingerabdrücke, vergibt stabile inhaltsbasierte IDs
  (`generated-…`), keine externe KI, vollständig offline.
- **Medaillen** (`MedalTier`): Bronze = alle Ziele erfüllt (explizite Schwelle 1,0), Silber/Gold = explizit
  definierte Übererfüllung aller Ziele (Standard 1,25/1,5, in der Regel eingefroren; nicht erreichbare höhere
  Stufen werden bei neuen Regeln begründet weggelassen oder auf die nächste tatsächlich erreichbare Stufe gehoben).
  Das sind Leistungsstufen einer persönlichen Challenge, keine Platzierung gegen andere Personen.

## Streaks

- `StreakEngine` wertet lokale Kalendertage deterministisch aus: aktuelle Serie, längste Serie, alle historischen
  Serien, Tageszustände (`REACHED`, `NOT_REACHED`, `OPEN`, `UNKNOWN`, `PAUSED`), Erfolgsanzahl, Meilensteine
  (7, 14, 30, 50, 100, 200, 365, 500, 730, 1000, 1500, 2000) und nächsten Meilenstein.
- Der laufende Tag unter Ziel unterbricht die Serie nicht; heute erreicht zählt genau einmal. Unbekannte oder
  unvollständige Tage gelten weder als Erfolg noch als Null und unterbrechen die nachweislich lückenlose Serie;
  die Auswertung ist dann `provisional`/`needsSync`. Nachträgliche Importe, Korrekturen und Löschungen ändern das
  Ergebnis durch vollständige Neuauswertung.
- **Zielhistorie** (`StreakGoalHistory`): Ziele gelten ab einem Gültigkeitsdatum vorwärts; frühere Tage behalten
  ihr Ziel. Eine rückwirkende Auswertung mit explizit gewähltem festen Ziel ist ein eigener Modus und wird als
  `retroactive` gekennzeichnet; historische dynamische Ziele werden nicht erfunden.
- **Dynamisches Schrittziel**: `StepGoalPolicy` begrenzt das vorhandene dynamische Tagesziel auf die konfigurierte
  Obergrenze; ein festes Streak-Schrittziel ist unabhängig davon. Null/ungültig bleibt unbekannt, nicht Null.
- **Energielevel**: keine neue Energieformel. Das Ziel kommt ausschließlich aus der vorhandenen Auswertung
  (`EnergyLevelForecast`) und nur für Tage mit belastbarem Ergebnis (`energyGoalSupported` + Tagesziel).
- **Erholungspausen** sind neutrale Tage: sie zählen nicht als Erfolg, unterbrechen die Serie nicht und sind in
  Serien `containsPause`/`pausedDays` explizit von einer lückenlosen Serie unterscheidbar.
- **Gerätewechsel/Duplikate**: identische Geräte-/Satzschlüssel zählen einmal; gleiche vollständige Tageswerte
  verschiedener Geräte werden einmal gewertet; widersprüchliche vollständige Werte werden als unbekannt markiert,
  weder summiert noch geraten. Aktive kcal sind explizit Aktivitätskalorien, kein Gesamtverbrauch/Defizit.

## Testabdeckung (lokal ausgeführt)

`gradle :gamification:test` deckt alle 120 Vorlagen (Struktur, Capability-Gating, synthetische Erreichbarkeit,
leere Daten), UND-Teilziele, Einzelaktivitätsschwellen, Vielfalt/aktive Tage/je-Sportart-Anzahl, Medaillenstufen,
Snapshots/Wiederholung, DST/Zeitzone/Schaltjahr, Deduplizierung, Generator-Determinismus/Capability-Filter sowie
alle Akzeptanzfälle der Streak-Domäne einschließlich 370 Tagen, 12.000/11.999-Grenze, unbekannten Tagen, Pausen,
Zielhistorie, rückwirkender Auswertung, Meilensteinen und Gerätewechsel ab.

## App-Integration (Wellen G5–G7)

- **Persistenz:** `GamificationStore` speichert den versionierten Zustand (`GamificationStateCodec`, Schema v3) als
  surrogate-sichere Blöcke `state_v3_000…` im SharedPreferences-Store `gamification`; ältere Blöcke
  `state_v1_…`/`state_v2_…` werden beim Laden technisch migriert (siehe G8.4). Der Store ist in
  `AppSettingsBackup.NEW_STORES` klassifiziert und wird über Backup/Restore mitgesichert; ein Backup ohne den Store
  setzt ihn auf Standardwerte zurück. Gespeichert werden nur Nutzerentscheidungen/Konfiguration (instanzlierte
  Snapshots, eigene Vorlagen, Zielhistorie, Pausen, explizit gewähltes rückwirkendes festes Ziel); Fortschritt,
  Medaillen und Serien werden immer neu aus vollständigen Quellendaten berechnet. Beschädigte Zustände werden als
  Fehler gemeldet, nie still auf Null zurückgesetzt.
- **Datenanbindung:** `DatabaseGamificationReadPort` nutzt `ActivitiesReadPort` (ohne Profilabfragen) für
  Band-Aktivitäten inkl. manueller Sportklassifikation, ausgeblendeter/kurzer Filterung sowie `TrendCardReadPort`
  (inkl. Geräteauswahl und bestehender Tagesaggregationen) für Schritte, aktive kcal, Bewegungsminuten und
  Geräte-Schrittzielhistorie. Keine SQL-Abfrage aus UI/ViewModel; keine zweite Sporterkennung/Energieformel.
- **Produktive UI:** eigenständige `ChallengesActivity` (Übersicht, Vorschläge, 120er-Katalog mit Capability-
  Gating, Konfigurator mit UND-Teilzielen, Vorlagen, Medaillenübersicht) und `StreakDetailActivity` (Serien,
  Tageszustände, Abzeichen, Pause, Teilen). Auf der Startseite erscheint unter Stress/Energielevel die kompakte
  `StreakSummaryView` (abschaltbar über Gamification-Einstellungen) sowie eine Challenges-Verknüpfung. Light/Dark,
  48-dp-Ziele, TalkBack-Beschreibungen, vier Sprachressourcen und kleine Displays werden berücksichtigt.
- **Einstellungen:** `GamificationSettingsDialog` trennt Gamification, Challenges, Erfolgsserien und
  Startseitenanzeige sowie einzelne Serien (Schritte fest/dynamisch mit Obergrenze, aktive kcal, Bewegungsminuten).
  Zieländerungen gelten ab morgen und schreiben keine früheren Tage um. Das Energielevelziel ist transparent
  deaktiviert, weil keine belastbare historische Auswertung im Produktpfad existiert (keine neue Formel).
- **Teilen:** `GamificationFormatting` + `GamificationSharePlanner` erzeugen nur wahrheitsgemäße Karten; „Tage in
  Folge“ erscheint ausschließlich bei nachweislich ununterbrochener Serie mit festem Ziel ohne Pause/rückwirkende
  Auswertung. Pausen, wechselnde Tagesziele, rückwirkende Auswertung und fehlende Daten erhalten explizite
  Alternativtexte. `GamificationShareImage` nutzt das bestehende FileProvider-Sharing mit eigenem Cache-Ordner.
- **Grenzen:** Lokale Emulator-Instrumentierung ist auf dem Server ohne KVM nicht ausführbar; die Tests werden
  kompiliert und über die CI (FULL) ausgeführt. Nicht validierte Heil- oder Sportmetriken außerhalb des validierten Produktpfads bleiben
  deaktiviert. Keine Cloud, kein Konto, keine externe KI zur Laufzeit.

## Nachbesserung G8.1 (Befunde G8-01 bis G8-03)

- **Historische Schrittziele (G8-01):** Das aktuelle Profilziel (`step_goal`) wird nicht mehr rückwirkend auf alle
  historischen Tage angewandt. `ProfileStepGoalHistory` speichert eigene Profilziele mit Gültigkeitsdatum
  (`step_goals`-Store, portabel via `AppSettingsBackup`); eine Migration übernimmt einen bestehenden Profilwert
  ausschließlich ab dem Migrationstag. Änderungen und Löschungen gelten vorwärts; frühere Tage behalten ihr
  historisches Ziel bzw. fallen ohne eigenes Ziel auf das historische Geräteziel zurück. Auch die
  Regelmäßigkeits-/Wochenauswertung und die Tages-Timeline verwenden die historische Zuordnung statt des heutigen
  Werts.
- **Tagesvollständigkeit (G8-02):** `GamificationSourceData` transportiert explizite Tageswerte mit
  `DayCompleteness` (COMPLETE/PARTIAL/UNKNOWN/MISSING). Der Read-Port trennt das abgeschlossene Tagesfenster
  (`completeDaysEnd` = Beginn des heutigen Tages) von den laufenden heutigen Daten, erkennt widersprüchliche
  Zeitstempel als UNKNOWN und fehlende Tage als MISSING statt als Null. Die Streak-Domäne bewahrt Vollständigkeit und
  Detailgrund pro Tag; unvollständige oder fehlende Tage unter Ziel sind weder Erfolg noch Misserfolg, lösen
  `needsSync`/`provisional` aus und werden durch spätere vollständige Daten deterministisch korrigiert.
- **Dynamische Obergrenze (G8-03):** `StepGoalPolicy.effectiveDailyStepGoal` trennt Quellen: ein gültiges eigenes
  Profilziel behält Vorrang (unverändert), das dynamische Geräteziel wird auf die konfigurierte Obergrenze begrenzt;
  ein festes Streak-Ziel bleibt davon unabhängig. Dieselbe Grenze wird im normalen Schrittzielpfad der App
  (`DashboardOverviewView`, Tages-Timeline, `StepGoalSettings.dynamicCap`) verwendet und über die
  Gamification-Einstellungen synchronisiert. Geräte- oder Hardwareziele werden nie verändert; die Grenze wirkt nur
  auf die lokale Anzeige/Auswertung.


## Nachbesserung G8.2 (Befunde G8-04, G8-05, G8-10, G8-11)

- **Deklarative Mindestanforderungen (G8-04):** `GoalSpec` trägt optionale Mindestdauer und Mindestdistanz pro
  gezählter Aktivität (Mindestkalorien pro Aktivität wurden in G8.3 entfernt, weil keine belegte
  Aktivitäts-Aktivkalorienquelle existiert). Der Evaluator filtert jede Aktivität vor der Wertung:
  eine Aktivität zählt nur, wenn alle deklarierten Mindestwerte erfüllt sind (Grenzwert inklusive). Fehlt ein
  geforderter Messwert, wird die Aktivität nicht als Erfolg gewertet und `hasUnknownData` gesetzt. „Dreimal
  mindestens 5 km laufen“ wird durch 1 km + 2 km + 12 km nicht erfüllt. Mindestwerte gelten für Zähl-, Summen-,
  Vielfalt- und Einzelaktivitätsziele; für reine Tagesschrittziele lehnt der Validator sie ab. Konfigurator und
  Generator unterstützen die Felder, der Generator erzeugt zusätzlich realistische Einzelaktivitätsschwellen.
- **Einheiten (G8-05):** Die Eingabe im Konfigurator wird zentral über `ChallengeInputUnits` in Basiseinheiten
  umgerechnet: Distanz-Ziele und Einzelaktivitäts-Distanz km → m, Dauer-Ziele und Einzelaktivitäts-Dauer
  Minuten → s, Mindestdauer Minuten → s, Mindestdistanz km → m, Kalorien direkt kcal. Damit werden insbesondere
  Einzelaktivitätsschwellen nicht mehr roh als Meter/Sekunden fehlinterpretiert; Titel und Anzeigen formatieren
  Basiseinheiten wieder als km/Minuten.
- **Zukünftige Daten und Zeiträume (G8-10):** Aktivitäten mit Startzeit nach `nowEpochMs` werden ignoriert;
  Tagesschritte werden nur für das Fenster bis einschließlich des aktuellen lokalen Tages ausgewertet. Vor
  `snapshot.startEpochMs` bleibt der Status `NOT_STARTED` und es wird weder `REACHED` noch eine Medaille gemeldet,
  auch wenn vorbefüllte Daten im späteren Fenster liegen. Aktivitäten genau zum Auswertungszeitpunkt zählen.
- **Erreichbarkeit der Medaillenschwellen (G8-11):** `ChallengeFeasibility` und `ChallengeMedalPolicy` prüfen
  alle 120 Vorlagen sowie individuelle und generierte Regeln gegen Zeitfenstertage, verfügbare validierte
  Sportarten und konservative Tageskapazitäten. Diskrete Ziele werden exakt auf ganzzahlige Schwellen geprüft;
  unerreichbare Silber-/Goldstufen entfallen oder werden auf die nächste erreichbare Stufe gehoben, statt eine
  leere Medaillenstufe anzubieten. Sichtbare Medaillentexte zeigen nur angebotene Stufen.
- **Versionierung/Migration:** Regel- und Snapshot-Schema sind Version 2, der Zustands-Container ebenfalls
  Version 2. Beim Dekodieren werden v1-Regeln und eingefrorene v1-Snapshots verlustfrei migriert: Ziele,
  Schwellen, Fenster, IDs und Zeitstempel bleiben unverändert, die neuen Mindestfelder bleiben leer (v1-Semantik).
  Unbekannte Versionen werden abgelehnt; unverschobene v1-Snapshots werden vom Evaluator nicht still akzeptiert.

### Übersicht korrigierter Challenge-Regeln (alle 120 geprüft)

Standard bleibt Bronze 1,0× / Silber 1,25× / Gold 1,5× (alle Ziele). Abweichungen ergeben sich nur aus
mathematisch/zeitlich nicht erreichbaren Stufen (die 12 capability-deaktivierten Vorlagen 51–59, 89, 93, 97
bleiben sichtbar und begründet deaktiviert; ihre Schwellen sind auf Bronze begrenzt, da kein validiertes
Sport-Mapping existiert):

| Vorlagen | Titel/Thema | Korrigierte Schwellen | Grund |
| --- | --- | --- | --- |
| 11, 21, 31, 41, 81, 92, 100, 101 | Zähl-/Vielfalt-Ziele mit Zielwert 2 (z. B. 2 Läufe/Woche, 2 Sportarten/Woche, 2 Sporttage/Woche) | Bronze 1,0× · Silber 1,25× · Gold 2,0× | 3 Einheiten ergeben bereits 1,5×; Goldschwelle 1,5× hätte Silber übersprungen. Gold verlangt nun 4 Einheiten. |
| 88 | 8 Sportarten/Quartal | Bronze 1,0× · Silber 1,25× · kein Gold | Gold 1,5× verlangt 12 Sportarten; nur 11 validierte Sportarten sind verfügbar. |
| 104 | Beide Wochenendtage aktiv | Bronze 1,0× · kein Silber/Gold | Ein Wochenende hat höchstens 2 aktive Tage; 2,5 oder 3 Tage sind unmöglich. |
| 51–59, 89, 93, 97 | Kraft/Gymnastik/Yoga bzw. Kombinationen damit | Bronze 1,0× · kein Silber/Gold | Kein validiertes Sport-Mapping; Vorlage bleibt capability-deaktiviert und begründet. |

Für kontinuierliche Ziele (Schritte, Distanz, Dauer, kcal) sowie Wochenend-Vorlagen mit erreichbaren
Steigerungen (z. B. 25.000 Schritte/Wochenende → 31.250/37.500) bleiben die Standardschwellen gültig, weil sie
innerhalb der Zeitfenster- und Tageskapazitäten liegen. Individuelle und generierte Regeln verwenden dieselbe
Prüfung und erhalten nur tatsächlich erreichbare Stufen.


## Nachbesserung G8.3 (Befunde G8-06, G8-07, G8-12)

Freigabe für die zentralen ReadPort-/Architekturänderungen wurde am 2026-12-26 ausdrücklich erteilt
(`GAMIFICATION_G8_3_CONFLICT.md`).

- **FIT-Kalorien (G8-06):** FIT-Session 18/11 `session_total_calories` (`activity_calories`) ist Gesamtenergie und
  wird nie mehr als aktive Aktivitätskalorie gemappt. `ActivityRecord.activeCaloriesKcal` und
  `GoalSpec.minActivityCaloriesKcal` wurden entfernt; `ACTIVE_CALORIES_KCAL`-Challenges (Vorlagen 71–80,
  Generator, Custom-Regeln) werten ausschließlich den vorhandenen validierten Tageszähler `active_calories`
  (FIT-Monitoring 55/19 über `TrendCardReadPort`/`MonitoringDailyTotals`) im eingefrorenen Challenge-Fenster aus.
  Keine neue Energieformel, keine Vermischung mit `calories_active_live`; `BandSession.calories` bleibt als
  Gesamtkalorien der Aktivitätsanzeige erhalten.
- **Bewegungsdauer (G8-06):** `BandSession.durationSeconds` ist explizit die verstrichene Session-Spanne
  (FIT 18/7), `movingSeconds` die FIT-Bewegungszeit (18/59 `activity_moving_time`), `timerSeconds` die Timerzeit
  (18/8). Gamification verwendet nur `movingSeconds` als `ActivityRecord.durationSeconds`; fehlt sie, bleibt der
  Dauerwert unbekannt und wird nie durch verstrichene Zeit ersetzt. Aktivitäten mit nur verstrichener Spanne
  bleiben für Zähl-/Distanzziele gültig; Dauerziele/Mindestdauer melden dann `hasUnknownData` statt Erfolg.
- **Aktivitätsidentität (G8-07):** `DatabaseActivitiesReadPort` gruppiert Sessionfelder nach kanonischer
  Provenienz (Gerät + Quell-SHA256 + Record-Ordinal) statt nur nach Startzeit; `BandSession` trägt
  `sourceDeviceId`/`sourceRecordId` und eine stabile `sessionKey`. `ActivityCatalog.merge` dedupliziert nach
  Session-Identität statt `startMs`; gleichstartige unterschiedliche Aktivitäten bleiben erhalten. Die
  Activity-Stores/Katalogschlüssel nutzen den neuen Schlüssel mit Fallback auf den bisherigen `band:<start>`-Key.
  `ChallengeEngine.normaliseActivities` dedupliziert nur noch gleiche Quell-Identität und führt unterschiedliche
  Geräte/Records mit gleichem Start/Sport nicht mehr zusammen.
- **Eingefrorene Zeitzone (G8-12):** `GamificationController` liest Daten pro benötigter Zone (aktuelle
  Gerätezone für Streaks plus jede eingefrorene Snapshot-Zone) mit explizitem Auswertungstag je Zone und
  getrenntem Geräte-Tag für die Profilziel-Migration. Aktivitäten, Tagesschritte und aktive Tageskalorien werden
  je Zone aggregiert; `ChallengeEngine` wertet jeden Snapshot weiterhin ausschließlich in `snapshot.zoneId` aus.
  Tests decken Frühlings-/Herbst-DST, Reise Berlin ↔ New York, Zeitzonenwechsel und Gerätewechsel ab.


## Nachbesserung G8.4 (Befunde G8-08, G8-09, G8-14)

- **Vollständige Historie statt Abfragefenster (G8-08):** `GamificationController` verwendet für Serien keine
  rollierende 6-Jahres-Grenze mehr, sondern fordert die vollständige verfügbare Historie ab (technische untere
  Grenze `1970-01-01`, weiterhin asynchron außerhalb des UI-Threads über die bestehenden Read-Ports). Damit bleiben
  mehrjährige Rekorde und bereits erworbene Abzeichen (bis 2000 Tage) auch erhalten, wenn die Serie längst regulär
  beendet ist und der Meilenstein älter als jedes frühere Fenster ist. Erfolge bleiben bewusst abgeleitete Daten:
  sie werden ausschließlich aus Snapshot-/Zielhistorie und vollständigen Quellendaten reproduziert, nicht als
  veraltete Kopie gespeichert. Nachträgliche Korrekturen oder Löschungen wirken deshalb deterministisch (fachlich
  notwendige Korrektur bei nachweislich falscher Datengrundlage), während technische Migrationen und Backup/Restore
  Zielhistorie, Pausen und Snapshots verlustfrei erhalten und die Erfolge daraus erneut berechnen. Die frühere
  stille 6-Jahres-Kürzung war eine technische Einschränkung, keine fachliche Zieländerung; bestehende Zielhistorien
  und Erfolge werden nicht umgeschrieben.
- **Explizit rückwirkendes festes Ziel (G8-09):** `StreakPreferences.retroactiveFixedGoals` (State-Schema v3,
  strikt validiert je Metrik) speichert ein vom Nutzer ausdrücklich gewähltes festes Ziel ausschließlich für eine
  rückwirkende Was-wäre-wenn-Auswertung. Es wird nie in `StreakGoalHistory` geschrieben, erfindet keine historischen
  dynamischen Tagesziele und ist nur über `GamificationController.setRetroactiveFixedGoal`/die explizite Aktion in
  `StreakDetailActivity` setz- oder löschbar. `StreakEngine` markiert Bewertung und Meilensteine als `retroactive`,
  jeder bewertete Tag trägt seine Zielherkunft (`StreakGoalSource.HISTORICAL_ACTUAL` vs. `RETROACTIVE_FIXED`).
  Detailansicht, Startseitenkarte und Share-Plan kennzeichnen die rückwirkende Auswertung und Abzeichen ausdrücklich
  als rückwirkend berechnet (kein historischer Nachweis); das Löschen stellt die normale historische Auswertung
  unverändert wieder her. Energielevel bleibt auch rückwirkend nicht unterstützt (keine neue Formel).
- **Konkurrierende Schreibzugriffe (G8-14):** Alle Lese-/Schreibzugriffe und Read-Modify-Write-Transaktionen des
  `GamificationStore` sind pro Prozess über einen gemeinsamen Lock serialisiert; sämtliche Controller-Mutationen
  (Accept/Cancel, Vorlagen, Einstellungen/Pausen/Ziele, Vorschlagszähler, Reset) und `AppSettingsBackup.restore`
  für den Gamification-Store laufen innerhalb dieses Locks. Konkurrierende Controller/Threads verlieren keine
  Änderungen mehr (Lost Updates). Reset bleibt eine vollständige Leerung.
- **Versionierung, Codec, Chunking, Migration/Backup:** Der Zustandscontainer ist Schema v3; v1/v2 werden streng
  dekodiert und technisch migriert (Regeln/Snapshots weiterhin v1→v2-Vertrag; fehlendes rückwirkendes Ziel bleibt
  leer). Die Chunk-Präfixversion ist `state_v3_`; `AppSettingsBackup` exportiert/restauriert weiterhin auch alte
  `state_v1_`-Chunks (plus `state_v2_`/`state_v3_`), und `GamificationStore.load` migriert sie atomar beim Laden
  unter Beibehaltung von Zielhistorie, Pausen, Vorlagen und Instanzen. Lückenhafte oder beschädigte Chunks sowie
  unbekannte Schema-Versionen werden als Fehler gemeldet, nie als leerer/Standardzustand. Chunk-Grenzen sind
  surrogate-sicher und begrenzt (`MAX_CHUNKS`). Die kleine Anpassung in der geteilten Datei
  `AppSettingsBackup.kt` erweitert nur die Allowlist-Regex für die Gamification-Chunk-Präfixe und serialisiert den
  Gamification-Restore unter demselben Store-Lock; Backup-Format/-Version und andere Stores bleiben unverändert.
- **Tests:** `StreakG84RegressionTest` deckt 2000-Tage-Rekord über >11 Jahre mit Gerätewechsel/Duplikat und
  Datenkorrektur, Zielherkunft historisch vs. rückwirkend, Validierung, v2→v3-Codec-Migration und ehrliche
  Share-Klassifikation ab; `GamificationG84InstrumentedTest` prüft Prozessneustart, vollständige Historie,
  rückwirkende Persistenz ohne Zielhistorie-Änderung, Legacy-Chunk-/Altbackup-Migration mit erhaltenem 365-Tage-
  Abzeichen, lückenhafte Chunks als Fehler sowie parallele Controller-Mutationen ohne Lost Updates;
  `GamificationPerformanceTest` prüft zusätzlich eine 20-jährige synthetische Serie, und
  `StreakSummaryViewInstrumentedTest`/`GamificationScreensInstrumentedTest` prüfen die Startseiten- und
  Detail-Kennzeichnung samt Einstieg.

## Nachbesserung G8.5 (Befunde G8-13, G8-15)

- **Startseiten-Widget-Lifecycle (G8-13):** `StreakSummaryView` betreibt keinen endgültig heruntergefahrenen
  Single-Thread-Executor mehr. `onDetachedFromWindow` beendet die laufende Generation, löscht Pending-/Loading-Zustand,
  entfernt Main-Handler-Callbacks und gibt den Executor frei; `onAttachedToWindow`/`refresh` erzeugen bei Bedarf einen
  neuen. Während eines laufenden Loads angeforderte Refreshes werden als Pending gemerkt und nach dem aktuellen Ergebnis
  nachgeholt statt verworfen; Ergebnisse einer alten Generation werden weder gerendert noch ändern sie den
  Loading-Zustand der neuen Generation.
- **Zuverlässige Aktualisierung nach Sync/late data:** `MainActivity` fordert gezielte Streak-Refreshes an nach
  Sync-/Download-Abschluss (manuell/automatisch/Retry), Band-Activity-Callbacks, Profil-/Settings-Speichern,
  Restore-/Import-Historie und beim Wechsel zur Übersicht (nach Layout, da `MainTabController` die Sichtbarkeit erst
  nach dem Callback setzt). Sichtbarkeit/Fenster werden geprüft; Polling-Refreshes werden auf maximal einen Lauf pro
  15 s gebündelt. `StreakDetailActivity` und `ChallengesActivity` nutzen gezielte Controller-Loads.
- **Gezielte, begrenzte Datenabfragen (G8-15):** `GamificationController` bietet neben dem kompatiblen
  `loadDashboard` nun `loadHomeStreak` (nur primäre Streak-Metrik, keine Aktivitäten/Challenges/History),
  `loadStreaks` (alle aktivierten Streak-Metriken, ohne Aktivitäten/Challenges) und `loadChallenges` (nur begrenzte
  Snapshot-Fenster je Zone plus 28-Tage-Aktivitätshistorie; ohne Step-Goals/Streak-Historie). `GamificationReadSpec`
  steuert Metrik-Flags und optionales Aktivitätsfenster; `DatabaseGamificationReadPort` überspringt ungenutzte
  Trend-/Aktivitätsquellen und die Projektionsaktualisierung im Activity-Pfad. `DatabaseTrendCardReadPort` führt
  nicht angefragte Serien (Resting/Stress/Active/Minutes/Goals) nicht aus und liest Steps im Canonical-Pfad in einem
  Scan; `DatabaseActivitiesReadPort.readRange` begrenzt Session-/Lap-SQL auf das Zeitfenster. Streak-Historien
  bleiben weiterhin vollständig ab `1970-01-01`; begrenzt werden nur nicht benötigte Quellen/Metriken und
  Challenge-/Aktivitätsfenster.
- **Komplexität/Repeated Work:** `StreakGoalHistory.resolve` und `ProfileStepGoalHistory.resolve` nutzen Binärsuche;
  `StreakEngine` löst Zielhistorie mit einem Cursor in einem Lauf auf, berechnet längsten Lauf und Meilensteine ohne
  wiederholtes Filtern/Sortieren. `GamificationSharePlanner` ersetzt `indexOf` je Eintrag durch `filterIndexed`.
  `ChallengeEngine.prepare` normalisiert Aktivitäten/Schritte/Kalorien einmal pro Zone/Zeitpunkt, `evaluatePrepared`
  filtert Snapshot-Fenster per Binärsuche auf den sortierten Aktivitäten und der Controller verwendet das je Zone für
  alle Challenge-Instanzen wieder. ReadPort-Mapping iteriert nur beobachtete Tage statt 1970..heute und hat einen
  Einzelwert-Kurzpfad; Controller-Loads dekodieren den Zustand nur einmal.
- **Messungen/Tests:** `GamificationG85RegressionTest` (Äquivalenz aller 108 Vorlagen zwischen Einzel- und
  Batch-Auswertung, History-Grenzen, 20-Jahres-Ergebnis), `GamificationG85PerformanceTest` und
  `GamificationMappingG85BenchmarkTest` (JVM), `GamificationG85InstrumentedTest` (Detach/Reattach,
  Pending-Refresh, Scoped-Specs, Flags/SQLite-Range) sowie `GamificationG85BenchmarkInstrumentedTest` (API-35 mit
  10-Jahres-Fixture: 3650 Tage, 10.950 Events, 365 Aktivitäten, 2 Challenges). Vorher-/Nachher-Zahlen,
  Datenvolumen und Testumgebung stehen in `docs/architecture/GAMIFICATION_G8_5_BENCHMARKS.md`. Keine Aussagen zu
  Akku-/Energieverbrauch oder UI-Frame-Zeiten.

## Nachbesserung G8.6 (Befunde G8-16 bis G8-20)

- **Vollständige Vorannahme-Anzeige (G8-16):** `GamificationFormatting.challengePreviewText` zeigt Titel, lokalisierte
  Beschreibung, konkretes Zeitfenster inkl. Zeitzone, jedes Ziel mit konkretem Zielwert/Einheit, Sportgruppe/Sportarten,
  Mindestdistanz/-dauer pro Aktivität sowie Bronze/Silber/Gold-Schwellen mit konkreten skalierten Zielwerten (nicht
  angebotene Stufen explizit). Katalog-, Vorschlags- und eigene Vorschau-Karten zeigen diese Details vor der Annahme;
  der Annahmedialog zeigt sie vollständig in einem scrollbaren Dialog und friert sie unverändert ein.
- **Vollständige Streak-Historie (G8-17):** `StreakDetailActivity` zeigt Start-/Enddatum der aktuellen und längsten
  Serie sowie die vollständige historische Serienliste (`evaluation.runs`) mit Start, Ende, Länge, aktuell/Rekord-
  Markierung und Pausen-Hinweis. Unbekannte/fehlende Tage bleiben von Erfolg und Null getrennt.
- **Teilen von Rekorden und Abzeichen (G8-18):** `GamificationSharePlanner.planStreak(forceHistoricalRecord)` und
  `planMilestone` liefern getrennte, wahrheitsgemäße Pläne; die Detailansicht hat Schaltflächen „Rekord teilen“ und je
  erreichtem Abzeichen „Teilen“ (48 dp, TalkBack-Beschreibung). Karten nennen Rekord, Abzeichendatum, Zeitraum und
  kennzeichnen rückwirkende/Pausen/wechselnde Ziele. `GamificationShareImage` erzeugt eindeutige Dateinamen
  (Zeitstempel+UUID), serialisiert Cache-Bereinigung und löscht nur Dateien, die älter als 24 h sind; gleichzeitige
  Shares können sich weder überschreiben noch gegenseitig den gerade erzeugten URI entziehen.
- **Vollständige Katalog-Lokalisierung (G8-20):** `ChallengeCatalogLocalization` enthält für alle 120 Vorlagen
  explizite englische/spanische/französische Titel (Deutsch kanonisch aus dem Katalog), lokalisierte Beschreibungen
  (lokalisierter Titel + lokalisierter Zeitraum), 12 Kategorien und Zeitraumlabels. `GamificationFormatting`
  lokalisiert Katalogtitel/-beschreibungen auch in gespeicherten Katalog-Snapshots sowie in Teilen-Karten;
  `ChallengesActivity`/`StreakDetailActivity` binden die gewählte App-Sprache per `AppLanguageSettings.wrap` ein.
- **Design/Barrierefreiheit/Assets (G8-6):** Original-SVGs/medals.json bleiben unverändert; neue Ansichten nutzen
  bestehende Palette/Typografie, 48-dp-Buttons, TalkBack-Beschreibungen, Light/Dark-Kontexte und große Schrift.
  `GamificationG86InstrumentedTest` prüft Vorannahme-Details, vier Sprachvarianten, Historie/Share-Aktionen,
  Cache-Nebenläufigkeit sowie 48-dp/TalkBack/Theme-Kontexte.
- **Visuelle Abnahmebelege (G8-8):** `GamificationScreenshotsInstrumentedTest` rendert echte PNGs (keine Mockups)
  der Ansichten und 1080×1350-Share-Karten für Bronze/Silber/Gold/kombinierte Challenges, 370-Tage-Serie,
  historischen Rekord und Abzeichen 365/730 Tage mit synthetischen Daten auf dem API-35-Emulator; der CI-Script
  zieht sie aus dem App-Verzeichnis nach `app/build/reports/gamification-screenshots/` und das Workflow-Artefakt
  `pulselibre-instrumentation-coverage` enthält die PNGs. Benutzerdokumentation: `docs/product/user/GAMIFICATION.md`
  plus Einstiege in den vier Handbüchern.

## Qualitätssicherung G8.7

- **Streak-Integrität:** Freiwillige Pausen am Serienende verlängern nicht mehr das `endInclusive` eines
  `StreakRun` (Übereinstimmung mit `currentRun`/History-/Share-Zeitraum); der tägliche Dedup-Schlüssel enthält den
  lokalen Tag, damit eine wiederverwendete Tages-Record-ID nicht tagesübergreifend verworfen wird.
- **Aktualisierung:** Der Status-Header-Einstellungspfad in `MainActivity` stößt nach `PersonalSettings`-Speichern
  nun ebenfalls `dashboardRefresh` und einen erzwungenen Streak-Karten-Refresh an.
- **Barrierefreiheit:** Spinner in `ChallengesActivity` haben eine explizite 48-dp-Mindesthöhe; die
  `GamificationG87InstrumentedTest` prüft sichtbare klickbare Elemente auf 48-dp-Touchziele/TalkBack-Labels,
  die v2-Chunk-Migration samt kombiniertem Backup/Restore und alle 120 Vorlagen in vier Sprachen.
- **Abschlussbericht/Befundmatrix:** `docs/architecture/GAMIFICATION_G8_7_ACCEPTANCE.md` dokumentiert Prüfumfang,
  exakte Commits/PRs/CI-Läufe, die Matrix G8-01 bis G8-20, zusätzliche G8.7-Fixes und ausdrückliche Restgrenzen.


## Nachbesserung G8.8 (A–D)

- **Backup-Schlüsselvertrag (G8.8-A):** Aktivitätsgebundene Einstellungen (`activity_types`, `activity_hidden`,
  `activity_saved`, `activity_places_v2`, `activity_multi_profile` sowie `activity_groups`-Fold-Schlüssel) nutzen
  den versionierten Vertrag `band:<startMs>`/`gps:<startMs>` (Legacy) und `band:v2:<startMs>:<20 Zeichen base64url>`
  (erste 120 Bit SHA-256 über Version, Start, Gerät und Record-ID; max. 45 Zeichen, Fold-Prefixe bleiben ≤ 64).
  Der alte Rohschlüssel `band:<startMs>:<sourceDeviceId>:<sourceRecordId>` ist kein portabler Backup-Schlüssel,
  wird vor Export/beim Aktivitäten-Öffnen verlustfrei auf v2 migriert und von Backup-Validierung/Ungültigtests
  weiterhin abgelehnt; Legacy-Schlüssel bleiben les-/sicherbar und als Lese-Fallback erhalten.
- **Challenge-Migration (G8.8-B):** Alte v1/v2-Regeln (u. a. sportgefilterte aktive kcal, v2-Mindestkalorien,
  nicht-strikte Alt-Medaillenschwellen, ignorierte Single-Metric-Felder) bleiben feldgenau erhalten und werden mit
  `unavailableReasons` als nicht auswertbar markiert; korrupte Regeln werden weiterhin abgelehnt. `ChallengeEngine`
  verweigert die Auswertung markierter Regeln, der Controller zeigt sie getrennt als nicht auswertbar ohne
  Erfolgs-/Medaillenbehauptung; gültige alte Regeln und eingefrorene Schwellen (z. B. Wochenend-Medaillen) bleiben
  unverändert auswertbar. Bestehende v1/v2-Backups/Chunks werden vor/nach Migration und wiederholt verlustfrei
  geladen; eine unterbrochene Chunk-Migration lässt die Altchunks gültig und versucht sie beim nächsten Laden erneut.
- **Tatsächliche Tagesvollständigkeit (G8.8-C):** Ein Messwert im „Vergangenheitsfenster“ ist kein
  Vollständigkeitsbeweis. `MonitoringDailyTotals.DayTotal.closed` ist nur true, wenn für jeden beobachteten
  Aktivitätstyp der lokale Mitternachts-Schlussrecord vorhanden ist; `GamificationReadPort` stuft aktive Kalorien
  ohne diesen Abschluss als PARTIAL (bei nicht-monotonem Verlauf UNKNOWN), Bewegungsminuten nur mit beiden
  verfügbaren Zählern (moderat + intensiv) und beider Mitternachts-Schlussrecords als COMPLETE, sonst PARTIAL/UNKNOWN,
  und Schritte nur mit explizit vom ReadPort zertifiziertem Tagesabschluss als COMPLETE. Der alte Live-Service-7-
  Schrittstrom liefert keinen solchen Nachweis und bleibt daher PARTIAL; ein belastbar gemessener kumulativer
  Partialwert ≥ Ziel darf dennoch REACHED beweisen, ein Partialwert < Ziel bleibt UNKNOWN (nie NOT_REACHED).
  `SuggestionPlanner` erfindet ohne explizite Vollständigkeit ebenfalls kein COMPLETE für vergangene Tage.
- **Historische Zielintegrität (G8.8-D):** `GoalHistoryEntry.origin` unterscheidet `RECORDED`,
  `INSTALLATION_DEFAULT` und den verlustarm erhaltenen `LEGACY_DEFAULT_1970`. Neue Installationen verankern das
  Standardziel am Installationstag (nie 1970, keine rückwirkenden Erfolge); alte synthetische 1970-Einträge bleiben
  im Zustand/Backup nachvollziehbar erhalten, werden aber nie als dokumentiertes historisches Ziel ausgewertet.
  Tatsächlich aufgezeichnete Zieländerungen bleiben erhalten und haben Vorrang vor Installationsdefaults; die
  ausdrückliche rückwirkende Auswertung gegen ein festes Ziel bleibt getrennt und in UI/Share markiert.
  Die normale dynamische Schrittziel-Obergrenze (`step_goals.dynamic_cap`, `StepGoalSettings.dynamicCap`) ist
  unabhängig vom Streak-Zielmodus (fest/dynamisch) konfigurierbar und wird im Einstellungsdialog immer angezeigt;
  der Controller spiegelt/abgleicht den Legacy-Mirror `stepDynamicCap` deterministisch mit der kanonischen
  `step_goals`-Obergrenze bei Laden/Speichern/Restore. Das Geräteziel selbst wird nie verändert.

## Nachbesserung G8.8 (E–G)

- **Quellen-/Aktivitätsidentität (G8.8-E):** Provenienzbasierte Identität bleibt Gerät + Quell-SHA256 +
  Record-Ordinal; derselbe FIT-File-Reimport und eine geänderte Decoder-Generation bleiben eine Aktivität.
  Überlappende/re-encodierte FIT-Dateien mit gleichem Gerät und exakt gleichem Inhalt werden als doppelte
  Repräsentation derselben physischen Aktivität zusammengeführt; unterschiedliche Geräte oder abweichende Inhalte
  bleiben getrennt (keine Vermutung). Legacy-Zeilen ohne vollständige Provenienz bleiben pro Gerät/Start konservativ
  zusammengefasst. Runden (`lap_*`) werden über Gerät und Quell-SHA der Session zugeordnet, nie nur über die
  Startzeit; Profile bleiben pro Session-Key getrennt. `ChallengeEngine.prepare` zählt keine zukünftigen und keine
  bereits gestarteten, aber noch nicht beendeten Aktivitäten (`start < now < start + max(elapsed, moving)`).
- **Zeitgrenzen und Tageszähler (G8.8-E):** Readings mit Zeitstempel nach dem Auswertungszeitpunkt werden in
  Schritten, aktiven Kalorien und Bewegungsminuten ignoriert. Kumulative Schrittzähler mit einem Abfall innerhalb
  des angefragten Tages werden UNKNOWN statt Maximum. `MonitoringDailyTotals.DayTotal` unterscheidet
  `closed` (Mitternachts-Schlussrecord am Tagesende) und `startClosed` (vorheriger Schlussrecord exakt am
  Tagesbeginn). Aktive Kalorien benötigen für PARTIAL einen belegten Tagesbeginn, für COMPLETE den Tagesabschluss;
  Schritte werden bei abweichender angefragter Zone (eingefrorene Challenge-Zeitzone ≠ aktuelle Gerätezone) nur
  mit explizitem `stepDayClosures`-Zertifikat einem Tag zugeordnet. Eine reine Zeitstempel-Umrechnung weist kein
  gesamtes kumulatives Tageszähler-Ergebnis einem fremden Kalendertag zu. Bewegungsminuten sind belegte
  Intervallwerte (keine kumulativen Tageszähler) und werden weiter nur bei beiden Zählern plus beider
  Mitternachts-Schlussrecords als COMPLETE geführt.
- **Gemeinsame Machbarkeit und Medaillen (G8.8-F):** `ChallengeFeasibility` prüft Anzahl, Mindestdauer und
  Mindestdistanz je Aktivität gemeinsam gegen die Fensterkapazität (max. Aktivitäten pro Tag sowie Gesamtzeit/
  -distanz). AND-Teilziele mit überschneidungsfreien Sportbereichen summieren ihre Mindestressourcen; überlappende
  Sportbereiche werden nicht spekulativ aufgeteilt. `ChallengeMedalPolicy` bietet nur gemeinsam erreichbare
  Stufen an; verdeckte oder unerreichbare Stufen werden erkannt. Alle Grenzen (`100.000` Schritte/Tag,
  `20.000` aktive kcal/Tag, `86.400` s/Tag, `1.000.000` m/Tag, `10` Aktivitäten/Tag) sind reine technische
  Plausibilitätsgrenzen, keine Trainingsempfehlung. Der Generator prüft zusätzlich technische Zielgrenzen und
  überspringt unrealistische Extremwerte; angenommene Snapshots bleiben unveränderlich. Die maschinenlesbare
  Übersicht aller 120 Vorlagen liegt in `docs/architecture/GAMIFICATION_G8_8_TEMPLATE_MATRIX.json` und wird vom
  `ChallengeTemplateMatrixTest` bytegenau gegen Katalog/Validator/Feasibility geprüft.
- **Lokalisierung/Share/UI (G8.8-G):** `GamificationFormatting` formatiert Zahlen und Datumsangaben mit der
  gewählten App-Sprache (`context.resources.configuration.locales[0]`), nicht mit `Locale.getDefault()`;
  `challengeTitle`/`challengeDescription` lokalisieren zusätzlich offline-generierte Vorschläge
  (`GeneratedChallengeLocalization`), während benutzerdefinierte Freitexttitel unverändert bleiben. Share-Karten
  verkleinern relevante Texte vor einer eventuellen Kürzung; die historische Rekordkarte nutzt im Zahlenring die
  kurze Einheit (z. B. „Tage“) und vierstellige Werte mit App-Sprach-Gruppierung (z. B. „1.000“) passen vollständig
  hinein. `GamificationController.requestSuggestions` lädt ausschließlich die 28-Tage-Aktivitätsquelle außerhalb
  des globalen Store-Locks. `GamificationG87InstrumentedTest` prüft den Status-Header-Einstellungspfad
  (`PersonalSettings` → Gamification-Speichern → sichtbare Kartenaktualisierung) mit realer UI.
