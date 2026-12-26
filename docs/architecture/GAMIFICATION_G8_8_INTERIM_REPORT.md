# Gamification G8.8 Teil 1 (A–D) – Zwischenbericht und Befundmatrix

Stand: 2026-12-26. Dieser Zwischenbericht dokumentiert die selbstständige Umsetzung und Selbstprüfung der
Teilaufgaben G8.8-A bis G8.8-D. Es handelt sich **nicht** um die unabhängige Zwischenprüfung/Abnahme. Es wurden
keine Tickets geschlossen, keine Merges/Releases und keine Hardware-, Produktivdaten- oder Produktiv-DB-Aktionen
durchgeführt.

## 1. Ausgangs- und Zielstände, PRs

- Ausgangscommit (G8.7-Abschluss): `13a3f4718a66970a54762a54497d1ed2ffc73a3f`
- Arbeitsbranch: `feature/gamification-g8-8-a` (gestapelt auf `feature/gamification-g8-7` / PR #1410)
- G8.8-A Code-/Vertragscommit: `3349202c5f78a704d1fadec14772101c06040988` (Branch-Commit nach Rebase auf
  `13a3f471`; enthält Vertrag, Migration, Konsumenten, Tests und `BACKUP_RESTORE_COVERAGE.md`)
- G8.8-A Regressionstest-Vorlauf (vor der Korrektur): `e49953b105dc0e4f9b4105588642140084048dfa` (Testkompilierung),
  danach `7e265f97c7879bcfb760a46ea3edb055544b5f31` (nur Testkompilierungsfix; Produktcode unverändert) mit
  Targeted-Lauf `51972223540` **failure** (5 Tests, 4 Fehler: `AppSettingsBackup.ExportException` in Zeile 140
  für neue Quellschlüssel, `IllegalArgumentException: Nicht portabler Einstellungswert im Backup` beim Parsen von
  `band:v2`).
- G8.8-B/C/D Code-, Test- und Dokucommit: `d12ce5878b9a9e8d91de709a18d9202afb2a3062`
- Test-Fixture-/Restore-Setup-Korrektur (kein Produktcode): `7f71b087a0881a3a1854e37b98648795aa9995de`
- Test-/Dokucommit (UI-Test „Nicht auswertbar“, explizite Testziele, Zwischenbericht): `089565cf498924b182ae1941b2bb19fb03cb9b7a`
- PR: **#1413** (`feature/gamification-g8-8-a` → Basis `feature/gamification-g8-7`); die G8-PRs #1393/#1394/#1396/
  #1399/#1401/#1405/#1410 bleiben offen/gestapelt. Ticketstand verifiziert: **#1379 OPEN**, **#1381 OPEN**.
- Der abschließende reine Berichts-/Doku-Commit ändert keinen Produkt- oder Testcode; exakter finaler PR-Head
  siehe PR #1413.

## 1a. Befundmatrix G8.8-A bis G8.8-D (Kurzfassung)

| Befund | Priorität | Status | Quellcodebelege | Regressionstests | CI-Belege |
| --- | --- | --- | --- | --- | --- |
| G8.8-A Backup-/Schlüsselvertrag | P1 | **behoben/verifiziert** | `ActivityKeys.kt`, `ActivityCatalog.kt`, `ActivityType.kt`, `ActivitiesView.kt`, `PlaceNameLookup.kt`, `ActivityMultiProfile.kt`, `SportRecognizer.kt`, `GamificationReadPort.kt`, `AppSettingsBackup.kt` | `ActivityKeyBackupInstrumentedTest` (5), `ActivityKeysTest` (7) | vorher `51972223540` failure 4/5; finaler FULL `51985109972` (789/0/0/6) |
| G8.8-B Legacy-Challenge-Migration | P1 | **behoben/verifiziert** | `ChallengeMigrations.kt`, `ChallengeModel.kt`, `ChallengeEngine.kt`, `GamificationState.kt`, `GamificationStateCodec.kt`, `GamificationController.kt`, `ChallengesActivity.kt` | `LegacyChallengeMigrationG88Test` (5, reale v1/v2-Fixtures), `GamificationG88InstrumentedTest.legacyChallenges…` | `51983749090` success; finaler FULL `51985109972` (789/0/0/6) |
| G8.8-C Tagesvollständigkeit | P1 | **behoben/verifiziert** (Schritt-Livequelle ohne Zertifikat konservativ PARTIAL) | `GamificationReadPort.kt`, `MonitoringDailyTotals.kt`, `TrendCardReadPort.kt`, `SuggestionPlanner.kt`, `StreakDomain.kt` | `GamificationCompletenessG88Test` (5), `GamificationG88InstrumentedTest` (3 reale SQLite-Pfade), `GamificationAdapterTest`, `StepGoalRegressionTest` | `51983749090` success; finaler FULL `51985109972` (789/0/0/6) |
| G8.8-D Zielintegrität/unabhängige Konfiguration | P1/P2 | **behoben/verifiziert** | `StreakDomain.kt`, `GamificationState.kt`, `GamificationStateCodec.kt`, `GamificationController.kt`, `GamificationSettingsDialog.kt`, `StepGoalSettings.kt` (bestehend), `GamificationSharePlanner.kt`, `StreakSummaryView.kt` | `GamificationD88Test` (4), `GamificationG88InstrumentedTest.newInstall…` + `.fixedGoalAndDynamicCap…`, `StepGoalRegressionTest`, `StreakG84RegressionTest`, `GamificationG84InstrumentedTest`, `StreakSummaryViewInstrumentedTest` | `51983749090` success; finaler FULL `51985109972` (789/0/0/6) |

## 2. G8.8-A – Backup-Kompatibilität neuer Aktivitätsidentitäten (P1)

**Reproduktion vor der Korrektur:** Der Targeted-Lauf `51972223540` auf dem unveränderten Produktcode
(`7e265f97`, Testcode aus `e49953b1`) zeigt über den **echten** `DatabaseBackup.write`-/`AppSettingsBackup.export`-
Pfad: `twoActivitiesWithIdenticalStartOnDifferentDevicesStaySeparateThroughBackup`,
`sourceIdentityPreferencesRoundTripThroughRealFullBackupAndProcessRestart` und
`rawPreV2SourceKeysAreMigratedLosslesslyBeforeExportAndRestore` scheitern mit `ExportException` aus
`AppSettingsBackup.kt:140`; `backupKeyContractAcceptsOnlyVersionedAndLegacyActivityKeys` scheitert an der
v2-Schlüsselablehnung im Parser. Ursache bestätigt: `ActivityCatalog.sessionKey` erzeugte `band:<start>:<device>:
<sha256>:<ordinal>` (> 64 Zeichen, Geräte-/Recordzeichen nicht auf den Backup-Zeichenvorrat begrenzt), während
`AppSettingsBackup.DYNAMIC_KEY_RULES` nur `(band|gps):[0-9]{1,16}` und `KEY` max. 64 Zeichen zuließ.

**Entscheidung:** Kompakte, deterministische, versionierte kanonische Identität statt pauschaler Erweiterung der
Backup-Validierung. Vertrag in `activities/ActivityKeys.kt`:

| Form | Bedeutung | Portable | Maximale Länge |
| --- | --- | --- | --- |
| `band:<startMs>` | v1-Legacy (Sessions ohne Provenienz, Alt-Fallback) | ja | 21 |
| `gps:<startMs>` | v1 Phone-Track | ja | 20 |
| `band:v2:<startMs>:<20 Zeichen base64url>` | kanonische Quellidentität: erste 120 Bit SHA-256 über domain-getrennte, längenpräfigierte Felder Version/Start/Device/Record | ja | 45 (mit `activity_elevation_`-Präfix ≤ 64) |
| raw `band:<startMs>:<deviceId>:<recordId>` (G8.3–G8.7) | nur lokaler Migrations-/Lese-Alias, nie portable | **nein** | unbegrenzt |

- `ActivityCatalog.kt`: `BandSession.sessionKey`/`ActivityEntry.key` nutzen v2; `preferenceKeys` liefern kanonisch,
  alten Raw-Alias und Legacy-Fallback; `legacyKey` bleibt `band:<startMs>`.
- Konsumenten geprüft/angepasst: `ActivityTypeStore`/`ActivityHiddenStore`/`ActivitySavedStore` (Alias-Listen),
  `ActivitiesView` (Sportwahl, Ausblenden, Speichern, Löschen, Orte, Multi-Profil, Fold-Bereinigung),
  `PlaceNameLookup` (Cache-Lookup/Aliase), `ActivityMultiProfile` (Pref-Key-Aliase), `GamificationReadPort`,
  `SportRecognizer` (persönliche Modell-Beispiele werden beim Laden/Restore auf kanonische Schlüssel normalisiert).
- `AppSettingsBackup.export` migriert vor dem Export lokale Raw-Schlüssel in allen fünf Aktivitäts-Stores **und** den
  `activity_groups`-Fold-Präfixen verlustfrei/idempotent auf v2 (existiert bereits ein kanonischer Wert, gewinnt er
  deterministisch; echte Hashkollision mit unterschiedlichen Werten bricht ab); `ActivitiesView` stößt dieselbe
  Migration beim Öffnen an. Backup-Parser akzeptiert je Aktivitätsstore **nur** die drei portablen Formen und lehnt
  Raw-, zu lange, falsch versionierte, zeichenmanipulierte und syntaktisch ungültige Schlüssel weiter ab.
- Legacy-Schlüssel bleiben les-, export- und wiederherstellbar und werden als Lese-Fallback verwendet.

**Regressionen:** `ActivityKeyBackupInstrumentedTest` (5 Tests; identischer Start auf zwei Geräten, manuelle
Sportart/Hide/Save, vollständiges Backup/Restore inkl. Prozessneustart-Simulation, Legacy-Fallback, Raw-Migration
in allen Stores, ungültige/manipulierte Schlüssel) und `ActivityKeysTest` (JVM; Determinismus, Länge/Portabilität,
Kollisionsfreiheit bei gleichem Start, Record-/Geräte-/Feldgrenzen, Session-/Track-Aliase). Post-Fix-Lauf:
Targeted-Lauf `51986201134` auf `089565cf498924b182ae1941b2bb19fb03cb9b7a`: **success**, XML **5 / 0 / 0 / 0**; zusätzlich sind alle 5 A-Tests im finalen FULL `51985109972` grün. G8.8-A ist **behoben/verifiziert**; Restgrenze: ein bereits vorhandener absichtlich
manipulierter lokaler Raw-Schlüssel wird von der Migration nicht als gültig erfunden (Backup lehnt weiter ab).

## 3. G8.8-B – Migration echter alter Gamification-Daten (P1)

**Ermittelte Validierungsunterschiede** zwischen ursprünglicher v1-/G8.2-v2-Implementierung und G8.7:

| Alte gültige Regel | Aktuelle Ablehnung | Behandlung |
| --- | --- | --- |
| `ACTIVE_CALORIES_KCAL` mit `sports`/`sportGroup` (früherer per-Aktivität-Kalorienzähler) | `ChallengeModel.kt`: tägliche aktive kcal dürfen nicht sportfiltern | erhalten, `unavailableReasons` („active calories … cannot filter sports“), nicht auswertbar |
| `ACTIVE_CALORIES_KCAL` mit `minActivityDurationSeconds`/`minActivityDistanceMeters` (v2/G8.2) | Mindestanforderungen für tägliche kcal ungültig | erhalten, markiert, nicht auswertbar |
| v2-Feld `minActivityCaloriesKcal` (G8.2, später entfernt) | Feld existiert nicht mehr; stiller Verlust wäre Datenverlust | als `GoalSpec.legacyMinActivityCaloriesKcal` exakt erhalten/encoded, markiert, nicht auswertbar |
| nicht-strikte Alt-Medaillen (`silver == 1.0` oder `gold == silver`/`gold >= silver`) | v2 verlangt strikt oberhalb Bronze/Silber | `MedalSpec.legacyNonStrict` mit exakten Werten erhalten, markiert, nicht auswertbar |
| `singleActivityMetric` auf anderen Goal-Kinds (v1 akzeptiert/ignoriert) | v2/G8.2 nur für `SINGLE_ACTIVITY_THRESHOLD` | erhalten, markiert, nicht auswertbar |
| gültige v1/v2-Regeln, insbesondere frühere Wochenend-Medaillenschwellen (z. B. Silber 1.25/Gold 1.5) | weiter gültig | schema-migriert ohne Änderung von Zielen/Schwellen/Fenstern; auswertbar |

Korruption bleibt Korruption: unbekannte Enums, ungültige Zeiträume/IDs/Titel, nichtpositive/NaN-Ziele,
doppelte Goal-IDs, ungültige Medaillenordnungen (z. B. Gold < Silber) und manipulierte `unavailableReasons`
werden weiterhin als `IllegalArgumentException` abgelehnt und nicht als „nicht auswertbar“ umgedeutet.
`ChallengeMigrations.legacyUnsupportedReasons` filtert ausschließlich die bekannten Legacy-Tatbestände;
`ChallengeMigrations.migrateRule/-Snapshot` sind idempotent. `ChallengeEngine` verweigert markierte Regeln
explizit; `GamificationController` plant/evaluiert sie nicht, `ChallengeView.unavailableReasons` und
`GamificationDashboard.unavailableChallenges()` liefern sie getrennt; `ChallengesActivity` zeigt Karte und
gespeicherte Vorlage mit „Nicht auswertbar“/Begründung ohne Start-/Erfolgs-/Medaillenbehauptung (nur Abbrechen/
Löschen der eigenen Vorlage bleibt möglich); `GamificationState` akzeptiert markierte Regeln nur mit passenden
Legacy-Begründungen.

**Legacy-Fixtures/Regressionen:** `gamification/src/test/resources/legacy/gamification_v1_state.json`,
`gamification_v1_nonstrict_medals.json`, `gamification_v2_state.json` (Feldformate der tatsächlichen alten
Codecs v1/a8ede673 und v2/G8.2, inkl. `minActivityCaloriesKcal`, erreichte/abgelaufene/abgebrochene Instanzen)
und `LegacyChallengeMigrationG88Test` (v1/v2, sportgefilterte kcal, alte eigene Regeln, Wochenend-Medaillen,
gemischter Speicher, nicht-strikte Medaillen, korrupte/manipulierte Regeln, wiederholte Migration).
`GamificationG88InstrumentedTest` prüft zusätzlich echte v1/v2-Chunk-Migration, Backup **vor** und **nach**
Migration, wiederholtes Laden, gültige Auswertung neben nicht auswertbaren Instanzen sowie eine unterbrochene
Chunk-Migration (erster Commit schlägt fehl → Altchunks bleiben gültig, kein Partialzustand; nächster Ladevorgang
migriert erneut und verliert nichts). Ergebnis: Targeted-Lauf `51983749090` auf `7f71b087a0881a3a1854e37b98648795aa9995de`: **success**, XML **7 / 0 / 0 / 0** (`GamificationG88InstrumentedTest`: Legacy-Challenges/Chunks, unterbrochene Migration, reale SQLite-Schritte/Kalorien/Minuten, neuer/alter 1970-Zielzustand, unabhängige feste/dynamische Einstellungen); der danach ergänzte UI-Test für nicht auswertbare Karten ist im finalen FULL enthalten. G8.8-B ist **behoben/verifiziert** für die
dokumentierten v1/v2-Unterschiede; Restgrenze: unbekannte künftige/fremde Felder werden weiter strikt abgelehnt,
nicht geraten.

## 4. G8.8-C – Tatsächliche Tagesvollständigkeit (P1)

**Quellcodebefund bestätigt:** `GamificationReadPort.stepsByDay` behandelte jede Zeile in `completeRows`
(`completeDaysEnd` = Fenster vor heute) als `COMPLETE`, obwohl `DatabaseDailyValueReadPort`/`TrendCardReadPort`
nur ein Zeitfenster liefern; `activeCaloriesByDay` setzte jeden vergangenen monotonen Tag auf `COMPLETE` ohne
Tagesabschluss; `activeMinutesByDay` setzte auch Tage mit nur einem der beiden Zähler (moderat/intensiv) auf
`COMPLETE`; `StreakDataMapper.fromDailyValues` erfand ohne explizite Vollständigkeit für vergangene Tage `COMPLETE`.

**Umgesetzte Belege (keine Zeitfenster-Heuristik):**

| Metrik | Belegte Vollständigkeitsinformation | Ergebnis |
| --- | --- | --- |
| Schritte | alter Live-Service-7-Zählerstrom enthält keinen Tagesabschlussbeleg; nur explizit vom `TrendCardReadResult.stepDayClosures` zertifizierte Tage gelten als COMPLETE | ohne Zertifikat PARTIAL; Konflikt gleicher Zeit mit verschiedenen Werten UNKNOWN; Wert ≥ Ziel darf REACHED beweisen, Wert < Ziel bleibt UNKNOWN |
| Aktive Kalorien | `MonitoringDailyTotals.DayTotal.closed`: lokaler Mitternachts-Schlussrecord für **jeden** beobachteten Aktivitätstyp; nicht-monoton = UNKNOWN | ohne Schluss PARTIAL, mit Schluss COMPLETE; verspäteter FIT-Import/Entfernen des Schlussrecords ändert deterministisch; Partialwert ≥ Ziel beweist REACHED |
| Bewegungsminuten | beide Zähler (moderat **und** intensiv) vorhanden **und** für beide lokaler Mitternachts-Schlussrecord; gleiche-Zeit-Konflikt = UNKNOWN | ein Zähler fehlt oder Schluss fehlt → PARTIAL; beide + Schluss → COMPLETE; Partialwert ≥ Ziel darf REACHED beweisen, darunter UNKNOWN |

- `Steps`-Hinweis: Da der bestehende Live-Service-7-Strom keinen Mitternachts-Schlussmarker definiert, bleiben
  reale Alt-SQLite-Schritttage ohne externen Beleg PARTIAL/UNKNOWN (nie ein erfundener Misserfolg); der
  vollständig abgeschlossene 11.999/12.000-Fall wird in Domäne/ReadPort mit zertifiziertem Abschluss getestet.
- `StreakDataMapper.fromDailyValues` und `SuggestionPlanner`: fehlende Angabe = heute PARTIAL, Vergangenheit
  UNKNOWN (nie COMPLETE). `DayCompleteness.UNKNOWN/MISSING/PARTIAL` unterhalb Ziel bleibt `UNKNOWN`; `REACHED`
  nur bei belegtem Wert ≥ Ziel. Korrigierte Tests mit falschem Zeitfenster-Vollständigkeitsverständnis:
  `GamificationAdapterTest`, `SuggestionPlannerTest`, `GamificationReadPortMappingInstrumentedTest`.
- **Regressionen:** `GamificationCompletenessG88Test` (JVM, Adapter/Domäne), `GamificationG88InstrumentedTest`
  mit echtem SQLite + `DatabaseTrendCardReadPort`/`DatabaseGamificationReadPort` (10-Uhr-5.000-Partialfall,
  11.999 vollständig → NOT_REACHED, 12.000 → REACHED, fehlender Tag UNKNOWN, verspäteter FIT-Schlussrecord,
  Korrektur/Löschung, Konfliktwerte, aktive kcal ohne Schluss, Bewegungsminuten mit teilweise verfügbaren Zählern,
  Geräte-/Quellwechsel über Domänen-Regressionen `StepGoalRegressionTest`/`StreakEngineTest`).
- Ergebnis: Targeted-Lauf `51983749090` auf `7f71b087a0881a3a1854e37b98648795aa9995de`: **success**, XML **7 / 0 / 0 / 0** (`GamificationG88InstrumentedTest`: Legacy-Challenges/Chunks, unterbrochene Migration, reale SQLite-Schritte/Kalorien/Minuten, neuer/alter 1970-Zielzustand, unabhängige feste/dynamische Einstellungen); der danach ergänzte UI-Test für nicht auswertbare Karten ist im finalen FULL enthalten. G8.8-C ist **behoben/verifiziert**; Restgrenze: Schritte aus dem alten
  Live-Strom werden konservativ als PARTIAL geführt, solange keine Quelle einen zertifizierten Tagesabschluss
  liefert.

## 5. G8.8-D – Historische Zielintegrität und unabhängige Konfiguration

- **Neue Installation:** `GamificationState.newInstall(anchor)` verankert das Standardziel am Installationstag
  (`GoalHistoryOrigin.INSTALLATION_DEFAULT`), nicht am 01.01.1970; frühere importierte Tage haben kein Ziel
  (UNKNOWN) und keine erfundenen Abzeichen. Der Controller erzeugt diesen Zustand bei leerem Speicher mit dem
  aktuellen Tag.
- **Bestehende Installationen/Legacy-Backups:** Alte synthetische Einträge ab 1970 werden beim Decode als
  `GoalHistoryOrigin.LEGACY_DEFAULT_1970` erkannt, **feldgenau erhalten** (inkl. Wieder-Encoding) und nie als
  dokumentiertes historisches Ziel ausgewertet. Spätere tatsächlich aufgezeichnete Änderungen bleiben erhalten
  und haben Vorrang (auch vor einem Installationsdefault); Konflikte/inkonsistente Marker werden geprüft.
- **Rückwirkendes festes Ziel:** `RetroactiveGoalPolicy`/`retroactiveFixedGoals` bleiben getrennt, schreiben die
  Historie nicht um und werden in `StreakSummaryView`/`StreakDetailActivity` und Share-Karten ausdrücklich als
  rückwirkend gekennzeichnet (bestehende Tests `GamificationG84InstrumentedTest`,
  `StreakSummaryViewInstrumentedTest`, `StreakG84RegressionTest`, `GamificationG87InstrumentedTest`).
- **Unabhängige Einstellungen:** `GamificationSettingsDialog` zeigt das Feld „Obergrenze dynamisches Ziel“ jetzt
  **immer** (auch bei festem Streak-Ziel), getrennt von der Streak-Zielmodus-Wahl; der Modus blendet nur das feste
  Ziel-Feld ein/aus. Der Dialog validiert die Obergrenze unabhängig, speichert sie kanonisch in
  `step_goals.dynamic_cap` und rollt sie bei einem State-Speicherfehler zurück. `StepGoalSettings.dynamicCap`
  bleibt kanonisch; `GamificationController` (Context-Konstruktor) spiegelt/abgleicht `stepDynamicCap` beim Laden
  und Speichern deterministisch (kanonische Obergrenze gewinnt; fehlende `step_goals` migriert aus dem
  Legacy-Mirror). Profilziel-Historie (`step_goals.history_v1`) bleibt getrennt und unverändert.
- **Pflichtszenario getestet:** Geräteziel 15.000, Obergrenze 10.000, festes Streak-Ziel 12.000, gelaufen 11.000:
  normales Tagesziel 10.000 erreicht (`effectiveStepGoal`/`StepGoalPolicy`/`stepGoalStatus`), festes Streak-Ziel
  12.000 auf belegtem vollständigem Tag nicht erreicht; beide Einstellungen unabhängig; Backup/Restore und
  Neustart (neue Store-/Controller-Objekte) erhalten beide; Geräteziel bleibt unverändert 15.000. Tests:
  `GamificationD88Test` (JVM) und `GamificationG88InstrumentedTest
  .fixedGoalAndDynamicCapPersistIndependentlyAcrossRestartBackupAndInconsistentRestore` inkl. absichtlich
  inkonsistentem Restore und Backup ohne `step_goals`. Bestehende Instrumentierungstests, die zuvor den
  synthetischen 1970-Default als historisches Ziel voraussetzten, setzen ihr Testziel nun explizit ab einem
  dokumentierten Tag, ohne eine Prüfung abzuschwächen.
- Ergebnis: Targeted-Lauf `51983749090` auf `7f71b087a0881a3a1854e37b98648795aa9995de`: **success**, XML **7 / 0 / 0 / 0** (`GamificationG88InstrumentedTest`: Legacy-Challenges/Chunks, unterbrochene Migration, reale SQLite-Schritte/Kalorien/Minuten, neuer/alter 1970-Zielzustand, unabhängige feste/dynamische Einstellungen); der danach ergänzte UI-Test für nicht auswertbare Karten ist im finalen FULL enthalten. G8.8-D ist **behoben/verifiziert**; Restgrenzen: `GamificationState()`
  (nackter Domänen-Default) hat bewusst keine erfundene Zielhistorie; der Installationsdefault wird durch den
  Controller/App-Start verankert. Bestehende Alt-1970-Defaults werden nicht rückwirkend in echte Historie
  umgedeutet; ohne neue dokumentierte Änderung bleibt ihre Historie unbekannt.

## 6. Lokale Tests und CI-Gates

| Prüfung | Ergebnis |
| --- | --- |
| `gradle :gamification:test` | **128 Tests, 0 Failures/Errors/Skips** (inkl. `LegacyChallengeMigrationG88Test`, `GamificationD88Test`) |
| `gradle :app:testDebugUnitTest` | **1525 Tests, 0 Failures/Errors/Skips** (inkl. `ActivityKeysTest`, `GamificationCompletenessG88Test`) |
| `gradle :app:compileDebugAndroidTestKotlin` | **OK** |
| `:datenaggregation:test :wearable-core:test :sportanalysis:test :wearable-cirqa:test :wearable-android:testDebugUnitTest :wearable-cirqa-android:testDebugUnitTest` | **OK** (Build successful) |
| `python3 -m unittest discover -s tools -p 'test_*.py'` | **183 Tests, OK** (Workflow-/Allowlist-/Modulgrenzen) |
| `bash -n .github/scripts/run-android-instrumentation.sh` | **OK** |

**CLOUD-CI / API-35 (exakte Läufe):**

- G8.8-A Regression vor Fix: `51967018807` (Testkompilierung) failure; `51972223540` (Testkompilierung korrigiert,
  Produktcode alt) **failure** mit 5 Tests/4 Fehlern (ExportException/Parse-Ablehnung, s. o.).
- G8.8-A nach Fix (Targeted): `51986201134` auf `089565cf498924b182ae1941b2bb19fb03cb9b7a` **success**, XML
  **5 / 0 / 0 / 0**.
- G8.8 B/C/D Targeted `GamificationG88InstrumentedTest`: erster Lauf `51981818138` auf
  `d12ce5878b9a9e8d91de709a18d9202afb2a3062` **failure** mit 3 von 7 Fehlern, ausschließlich durch einen
  JSON-Syntaxfehler im neu erzeugten Test-Fixture (`preferences":{{` in der Testhilfe; `Load$Corrupt` in zwei
  Tests, dadurch falscher Restore-Aufbau im dritten) und nicht durch Produktcode. Testkorrektur `7f71b087`
  (Produktcode unverändert), Targeted-Lauf `51983749090` auf `7f71b087a0881a3a1854e37b98648795aa9995de`
  **success**, XML **7 / 0 / 0 / 0**. Danach ergänzter UI-Test für nicht auswertbare Karten + explizite Testziele
  in `089565cf`; im finalen FULL sind **8 / 0 / 0 / 0** `GamificationG88InstrumentedTest`-Tests grün.
- Finaler CLOUD/FULL `51985109972` auf `089565cf498924b182ae1941b2bb19fb03cb9b7a`: **success**.
  Build/Unit-Tests/Lint/APK/R8 (`Build, Unit-Tests, Lint, APK`) und API-35-Emulator
  (`Emulator-Instrumentationstests (API 35)`) erfolgreich; Instrumentierungs-XML **789 Tests / 0 Failures /
  0 Errors / 6 Skips** (unveränderte 6 bekannte Bestandsskips: 1 Bluetooth-Umgebungs-Skip, 1 opt-in History-Benchmark,
  2 private S10-Recovery-Args, 2 opt-in LiveImportPipeline-Benchmarks). Artefakt `pulselibre-instrumentation-coverage`
  `17927931483` mit 13 PNG-Screenshots + `manifest.txt`; kombiniertes JaCoCo `17927906649`, JVM-JaCoCo
  `17926848155`, signiertes Update-APK `17926019674`.

## 7. Backup-/Restore- und Migrationsmatrix

| Fall | Nachweis |
| --- | --- |
| Aktivität: Legacy `band`/`gps` | `ActivityKeyBackupInstrumentedTest.legacyBandAndGpsKeysRemainPortableAndUsableAsFallback`; Werte vor/nach Vollbackup/Restore erhalten, Lese-Fallback |
| Aktivität: neue Quellidentität | `sourceIdentityPreferencesRoundTripThroughRealFullBackupAndProcessRestart`; 5 Stores + Fold-Status über `DatabaseBackup.write/prepareRestore/restore`, Neustart-Kontext |
| Aktivität: gleicher Start, zwei Geräte | `twoActivitiesWithIdenticalStartOnDifferentDevicesStaySeparateThroughBackup`; keine Kollision/Vermischung |
| Aktivität: Raw-Migration | `rawPreV2SourceKeysAreMigratedLosslesslyBeforeExportAndRestore`; kein Raw-Schlüssel mehr, v2-Werte erhalten; ungültige Raw-/Manipulationsschlüssel abgelehnt |
| Challenge v1/v2 | `LegacyChallengeMigrationG88Test`; `GamificationG88InstrumentedTest.legacyChallenges...`; Chunks v1/v2 → v3, Backup vor/nach Migration, wiederholte Loads, unterbrochener Commit |
| Zielzustände | `GamificationD88Test`, `GamificationG88InstrumentedTest.newInstallLegacy1970History...`; neuer Default ab Installationstag, Legacy-1970 erhalten/nicht ausgewertet, dokumentierte Änderungen erhalten |
| Gemeinsame Einstellungen | `fixedGoalAndDynamicCapPersistIndependently...`; Profilziel-Historie + Obergrenze + Streak-Ziel im Backup/Restore, Mirror-Abgleich, Restore ohne `step_goals`, Geräteziel unverändert |

## 8. Verbleibende Einschränkungen und Überschneidungen

- Kein Merge in `main`, keine Ticket-Schließung, keine unabhängige Abnahme; der Bericht ist eine Selbstprüfung.
- Nur API-35-Emulator/Synthetik; keine Hardware-, Akku-/Energie-, UI-Frame- oder Produktivdaten-Aussage. Keine
  Gesundheitsdiagnosen oder medizinischen Schwellen erfunden.
- Schritte aus dem alten Live-Service-7-Strom haben keinen zertifizierten Tagesabschluss und bleiben daher
  PARTIAL/UNKNOWN (Wert ≥ Ziel kann REACHED beweisen; kein NOT_REACHED ohne Beleg). Ein künftiger/zusätzlicher
  Quellvertrag müsste einen echten Abschlussmarker liefern.
- Aktive Kalorien/Bewegungsminuten-Vollständigkeit hängt vom lokalen Mitternachts-Schlussrecord des FIT-Monitorings
  ab; fehlt er (z. B. unvollständiger oder nicht importierter File), bleibt der Tag konservativ PARTIAL.
- Die 120 Katalogvorlagen bleiben vollständig DE/EN/ES/FR; frei generierte/eigene Titel und Datumsformat
  `dd.MM.yyyy` bleiben wie in G8.7 dokumentiert begrenzt. Energielevel-Serie bleibt deaktiviert.
- **Überschneidung mit der parallelen Architekturwelle:** G8.8-C berührt die gemeinsam genutzten Pfade
  `TrendCardReadPort`/`TrendCardReadResult` (nur optionales Default-Feld `stepDayClosures`, keine
  Bestandsaufrufer-Änderung), `MonitoringDailyTotals.DayTotal` (additives `closed` mit Default `false`),
  `GamificationReadPort`, `StepGoalSettings`/`step_goals`-Backup und `GamificationSettingsDialog`. Die
  Architekturwelle auf `main` hat abweichende historische ReadPort-Fassungen; eine Integration muss diese additiven
  Verträge beim Merge berücksichtigen. Keine Änderung an Hardware-/Produktivpfaden oder bestehenden
  Backup-Formatversionen.
