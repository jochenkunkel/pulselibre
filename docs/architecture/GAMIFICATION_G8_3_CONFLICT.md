# G8.3 – Befund- und Konfliktbericht (G8-06, G8-07, G8-12)

Stand: 2026-12-26, Worktree `gamification-g8-3` auf Basis `feature/gamification-g8-2` (`5f47ca0e`).
Dieser Bericht dokumentierte den vor Umsetzung zentraler ReadPort-/Architekturänderungen verlangten Konflikt.
**Freigabe erteilt am 2026-12-26** (zentrale ReadPort-/Store-Änderungen inkl. Bewegungsdauer und
Tagespfad `active_calories`); die Umsetzung ist unten im Abschnitt „Umsetzung nach Freigabe“ dokumentiert.

## Befunde im vorhandenen Code

### 1. FIT-Kalorien einer Aktivität (G8-06)

- `FitProfileFieldRegistry` ordnet FIT-Session-Feld 18/11 `session_total_calories` der Metrik
  `activity_calories` zu. Es ist ausdrücklich `total_calories`, nicht `active_calories`.
- `ActivitiesReadPort.readBandSessions` übernimmt `observations.metric='activity_calories'` in
  `BandSession.calories`; `DatabaseGamificationReadPort` setzt daraus bislang
  `ActivityRecord.activeCaloriesKcal = session.calories`.
- Damit werden Gesamtkalorien einer Aktivität ohne Nachweis als aktive Kalorien interpretiert.
  `activity_metabolic_calories` (18/196) ist ebenfalls keine belegte aktive Aktivitätskalorie.
- Der bestehende kanonische Tagespfad `active_calories` (FIT-Monitoring 55/19) wird bereits von
  `TrendCardReadPort.activeCalories` → `MonitoringDailyTotals` → `GamificationSourceData.dailyActiveCalories`
  gelesen und ist als Tageszähler dokumentiert/validiert. Er ist nicht mit Gesamtkalorien einer Aktivität
  gleichzusetzen und darf nicht mit `calories_active_live` gemischt werden.

### 2. Aktivitätsdauer: verstrichene Zeit statt Bewegungsdauer (G8-06)

- `FitProfileFieldRegistry` mappt FIT-Session-Feld 18/7 `session_total_elapsed_time` auf
  `activity_duration`. `ActivitiesReadPort` verwendet diesen Wert als `BandSession.durationSeconds`.
- Gamification verwendet diese verstrichene Zeit bislang als Aktivitätsdauer für Dauerziele,
  Einzelaktivitäts-Dauer, Mindestdauer und Gültigkeitsprüfung.
- `BandSession.timerSeconds` wird aus FIT 18/8 (`activity_timer_time`) bereits gelesen, ist aber
  Timer-Zeit (nicht zwingend Bewegungszeit). FIT 18/59 `session_total_moving_time` wird als
  `activity_moving_time` zwar dekodiert/gespeichert, aber von `ActivitiesReadPort`/`BandSession`
  nicht exponiert. Ohne zentrale Erweiterung ist eine belegte Bewegungsdauer für Gamification nicht
  verfügbar; verstrichene Zeit darf nicht stillschweigend als Bewegungsdauer gelten.

### 3./4. Aktivitätsidentität und Deduplizierung (G8-07)

- `ActivitiesReadPort.readBandSessions` gruppiert alle Beobachtungen ausschließlich nach
  `measured_at_ms` (Session-Start). Zeilen verschiedener Geräte/Synchronisationen mit gleichem Start
  überschreiben sich; gleichstartige unterschiedliche Aktivitäten gehen verloren.
- `ActivityCatalog.merge` dedupliziert zusätzlich `distinctBy { it.startMs }`; `ActivityEntry.key`
  und die Persistenzschlüssel (`ActivityTypeStore`, `ActivityHiddenStore`, `ActivitySavedStore`,
  `ActivityDataDeletion`) sind an `band:${startMs}` gebunden.
- `DatabaseGamificationReadPort` erzeugt für jede Session `sourceDeviceId = "band"` und
  `sourceRecordId = "band:${startMs}"`. `ChallengeEngine.normaliseActivities` gruppiert nach
  `(sportId, startedAtMs)` und führt auch unterschiedliche Aufzeichnungen mit gleichem Start/Sport
  zusammen. Echte Identität (Quelle/Datei/Sample/Session-Datensatz) geht auf dem Weg verloren.

### 5. Eingefrorene Challenge-Zeitzone

- `ChallengeEngine` verwendet `snapshot.zoneId` korrekt für Aktivitäts-Tag und Fenster.
- `GamificationController.loadDashboard` liest Daten aber nur einmal mit der aktuellen Gerätezone
  (`zone()`) und einem aus lokalen Challenge-Fenstern verschiedener Zonen gemischten Datumsbereich.
  `GamificationReadPort` aggregiert Tagesschritte, aktive Kalorien/Minuten und Tagesziele in dieser
  aktuellen Zone. Nach Reise/Zeitzonenwechsel passen die Tageskarten nicht mehr zur eingefrorenen
  Snapshot-Zone; Randaktivitäten können außerhalb des Lesebereichs liegen.
- `DatabaseGamificationReadPort` nutzt zudem einen eigenen `todayProvider` (Systemuhr) statt des
  Auswertungszeitpunkts/der Zone des Controllers.

## Vorgeschlagene zentrale Änderungen (Freigabe erforderlich)

1. **Aktivitäts-/Session-Identität im zentralen ReadPort**
   - `BandSession`/`ActivitiesReadSnapshot` um stabile Quellidentität erweitern (mindestens
     Geräte-/Sample-/Session-Datensatz-ID aus vorhandener Provenienz; kompatibel für Altzeilen ohne
     Provenienz mit explizit unbekannter ID).
   - `DatabaseActivitiesReadPort.readBandSessions` nach Session-Identität statt nur nach Startzeit
     gruppieren; gleichstartige unterschiedliche Sessions erhalten bleiben.
   - `ActivityCatalog.merge`/`ActivityEntry.key` und die `band:${startMs}`-gebundenen Stores/Deletion
     auf die neue Identität migrieren bzw. kompatibel fortführen; `DayTimelineStripsReadPort` und
     `ActivityMultiProfile` einbeziehen.
   - `DatabaseGamificationReadPort` auf diese Identität abbilden; `ChallengeEngine` dedupliziert nur
     noch echte gleiche Quell-/Sync-Identität und führt unterschiedliche Aktivitäten mit identischem
     Start/Sport nicht mehr zusammen.

2. **Bewegungsdauer explizit exponieren**
   - `BandSession` um `movingSeconds`/`elapsedSeconds` (aus bereits gespeicherten FIT-Feldern
     18/59 `activity_moving_time` bzw. 18/7 `activity_duration`) erweitern; UI-Verhalten für
     `durationSeconds` klären. Gamification nutzt ausschließlich belegte Bewegungsdauer; fehlt sie,
     bleibt der Messwert unbekannt (nie Fallback auf verstrichene Zeit). Falls `activity_moving_time`
     nicht als ausreichend belegt gilt, bleibt die Dauer-Capability explizit deaktiviert.

3. **Aktivitätskalorien nicht als aktive Kalorien**
   - Keine Änderung der zentralen Aktivitätsanzeige nötig, um die falsche Gamification-Interpretation
     zu stoppen; mittelfristig sollte `BandSession.calories` als Gesamtkalorien benannt/konsumiert
     werden. Für Gamification wird `session.calories` nicht als `activeCaloriesKcal` gemappt.
   - Vorschlag zur Bewertung: `ACTIVE_CALORIES_KCAL` in Challenges auf den vorhandenen kanonischen
     Tagespfad `TrendCardReadPort.activeCalories` (FIT 55/19) umstellen (keine neue Energieformel),
     oder die Aktivitäts-Kalorien-Capability explizit deaktivieren. Mindestkalorien pro Aktivität
     bleiben ohne belegte Aktivitätsquelle nicht unterstützbar.

## Ohne zentrale ReadPort-Änderung machbare Teile

- **Zeitzone:** `GamificationController`/`GamificationReadPort` können pro benötigter Zone
  (aktuelle Gerätezone + alle eingefrorenen Snapshot-Zonen) lesen, `today`/`now` konsistent übergeben
  und die Tagesaggregation je Zone bilden; Tests für DST/Reise/Zeitzonenwechsel/Gerätewechsel.
- **Domain-Deduplizierung:** `ChallengeEngine.normaliseActivities` kann bereits auf explizite
  Quell-Identität umgestellt werden (Voraussetzung: zentrale IDs werden geliefert).
- **Kalorien-/Dauer-Semantik im Gamification-ReadPort:** Gesamtkalorien nicht mehr als aktiv mappen;
  Dauer-Semantik erst nach Freigabe der zentralen Bewegungsdauer-Exposition endgültig umstellen.

## Nicht vorhanden / nicht verwendet

Keine parallele Sporterkennung, keine eigene Energieformel, keine neue Hardware-/Produktiv-DB-Aktion;
die bestehenden kanonischen Pfade (`ActivitiesReadPort`, `TrendCardReadPort`, `MonitoringDailyTotals`,
`StepGoalSettings`) bleiben die einzigen Quellen.

## Umsetzung nach Freigabe (2026-12-26)

- `ActivitiesReadPort`/`BandSession`: Provenienzbasierte Session-Identität (`sourceDeviceId`,
  `sourceRecordId` aus Gerät + Quell-SHA256 + Record-Ordinal), `sessionKey` mit Legacy-Fallback
  `band:<start>`, `movingSeconds` aus FIT 18/59, Gesamtkalorien bleiben `calories`; Profilzuordnung
  zusätzlich nach Session-Key (`profilesBySessionKey`) für gleichstartige Sessions.
- `ActivityCatalog`/Activity-Stores: `ActivityCatalog.merge` dedupliziert nach Session-Identität,
  nicht mehr nach Startzeit; `ActivityEntry.key` nutzt den Session-Key; Typ-/Hidden-/Saved-Lookup
  und Löschung berücksichtigen den bisherigen `band:<start>`-Schlüssel als Fallback.
  `ActivityDataDeletion` behält seine konservative Eigentümerprüfung (mehrere Quellen am selben
  Start bleiben geschützt).
- Gamification: `ActivityRecord` enthält keine Aktivitäts-Aktivkalorien mehr und trennt
  Bewegungsdauer von `elapsedSeconds`; `ChallengeEngine` dedupliziert nach Quell-Identität und
  bewertet `ACTIVE_CALORIES_KCAL` ausschließlich über `ChallengeData.dailyActiveCalories`
  (validierter FIT-55/19-Tagespfad). Mindestkalorien pro Aktivität wurden aus Modell/UI entfernt.
- Zeitzone: `GamificationController` liest pro Zone (Gerätezone + Snapshot-Zonen), übergibt
  `todayInZone` und `deviceToday`; `GamificationReadPort` aggregiert Schritte/aktive Kalorien/
  Minuten in der angeforderten Zone. Der eingefrorene Snapshot wertet nur noch seine `zoneId` aus.
