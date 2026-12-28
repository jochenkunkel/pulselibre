# Gamification G8.8 – Abschlussbericht, Befundmatrix und Integrationsprüfung (A–H)

Stand: 2026-12-26. Dieser Bericht dokumentiert die selbstständige Umsetzung und Selbstprüfung der
Gesamtwelle G8.8 (Teil 1 A–D und Teil 2 E–H). Er ist **keine** unabhängige Abnahme; die endgültige
Freigabe erfolgt in G8.9. Es wurden keine Tickets geschlossen (`#1379`, `#1381` bleiben OPEN), keine
Merges in `main`, keine Releases und keine Hardware-, Produktivdaten- oder Produktiv-DB-Aktionen
durchgeführt. Alle Testdaten sind synthetisch; Hardware-/Energie-/Produktivaussagen werden nicht
erhoben.

## 0. Nachweisindex der 18 Pflichtpunkte

| # | Pflichtpunkt | Nachweis |
| --- | --- | --- |
| 1 | Exakte SHAs (Ausgang, Basis, Main, Feature, Integration) | Abschnitt 1 und 2 |
| 2 | PRs und Head-SHAs | Abschnitt 2 |
| 3 | Vollständige Befundmatrix A–H | Abschnitt 3 |
| 4 | Quellcodebelege mit Pfad/Funktion/Zeile | Abschnitt 4 |
| 5 | Reproduktion der bestätigten Defekte | Abschnitt 5 |
| 6 | Regressionstests je Befund | Abschnitte 3 und 5 |
| 7 | CI-Run-IDs | Abschnitt 6 |
| 8 | CI-Artefakt-IDs | Abschnitte 6 und 7 |
| 9 | Exakte Testzahlen (JVM, Instrumentierung, Python) | Abschnitt 6 |
| 10 | Screenshot-Verzeichnis | Abschnitt 7 |
| 11 | Screenshot-Manifest | Abschnitt 7 |
| 12 | Backup-Kompatibilität | Abschnitt 8 |
| 13 | Restore-/Neustartpfade | Abschnitt 8 |
| 14 | Migrationsmatrix bestehender Installationen | Abschnitt 9 |
| 15 | Maschinenlesbare 120er-Vorlagenmatrix | Abschnitt 10 |
| 16 | Performance-Messungen | Abschnitt 11 |
| 17 | Restrisiken und Aussagegrenzen | Abschnitt 12 |
| 18 | Merge-Reihenfolge und Integrationsgate | Abschnitt 13 |

## 1. Ausgangs-, Main-, Gamification- und Integrationsstände

| Stand | Wert |
| --- | --- |
| Ausgangscommit (G8.7-Abschluss) | `13a3f4718a66970a54762a54497d1ed2ffc73a3f` |
| Gemeinsame Basis Gamification-Stapel / Main | `9c73cc34d57e02927318610ea177d37cd5728c2b` |
| Main bei erster Integrationsprüfung | `9fff26d09e8ce957a20e5f082f96aca321285dd4` (PR #1414) |
| Main nach Fortschritt während der Bearbeitung | `9fff26d0` → `917b1e2c` (#1415) → `f6b84223` (#1420) → `600178c450794f9fbe881049ae0687ab76a3505f` (#1422; erneut integriert) |
| Live-Main bei Berichtsabschluss | `600178c450794f9fbe881049ae0687ab76a3505f` (Merge PR #1422; vor Berichtscommit erneut geprüft) |
| Teil 1 PR #1413 (A–D) | `feature/gamification-g8-8-a` → `70d9cd5457cf701757c92f45ce53d9b4c47bd9bd` |
| Teil 2 Branch (E–H) / PR #1417 | `feature/gamification-g8-8-b` → verifizierter Code-/Test-Head `46ef20a4aff9a7a08c9acf992dcf4d6f8bda2c27` (finaler Berichtscommit liegt als reiner Doku-Commit darüber) |
| Kumulativer Integrationsbranch | `server/gamification-g8-8-integration` (Main + korrigierte Gamification-Welle), FULL-verifizierter Integrationshead `e4c386b187179bb736901f7d727ea798194ba261` (finaler Doku-Merge danach) |
| Zwischenbericht Teil 1 | `docs/architecture/GAMIFICATION_G8_8_INTERIM_REPORT.md` |

Die gemeinsame Basis des vorhandenen G8-Stapels und `main` war `9c73cc34` (16F.1). Seit dieser Basis
kamen auf `main` die Wellen 16F.2–16F.4 sowie #1414 (`9fff26d0`), #1415 (`917b1e2c`, W16H1 Q1),
#1420 (`f6b84223`, W16H1 Q7 Handoff) und #1422 (`600178c4`, W16H1 D Test-Fixture-Reihenfolge) hinzu.
Alle Änderungen seit der Basis wurden geprüft. Textuelle Konflikte bestanden ausschließlich in den
additiven Instrumentierungs-Allowlisten (`.github/scripts/run-android-instrumentation.sh`,
`.github/workflows/android.yml`, `tools/test_workflow_structure.py`); sie wurden additiv gelöst, ohne eine
Testklasse zu entfernen. Die Main-Änderungen an `DatabaseCanonicalObservationStore.kt`,
`WearableCanonicalIntegration.kt`, `CanonicalObservationWriteContract.kt`, `CirqaTimeAndSampleIdentity.kt`,
`WearableCanonicalDiagnostics.kt` und `Wave16h1PartitionContractTest.kt` überschneiden sich nicht mit dem
Gamification-Code; die String-Ressourcen beider Wellen wurden automatisch und schlüsselgetrennt
zusammengeführt. `main` ist während der Bearbeitung mehrfach fortgeschritten (`9fff26d0` → `917b1e2c` →
`f6b84223` → `600178c4`); jeweils wurde erneut integriert und ein vollständiger CLOUD/FULL-Lauf auf dem
neuen Stand durchgeführt (Zwischenläufe und finale Ergebnisse in Abschnitt 6).

## 2. PRs mit exakten Head-SHAs

| PR | Inhalt | Branch | Head-SHA |
| --- | --- | --- | --- |
| #1380 | Design-Vorlage Medaillen (Assets unverändert; kein Merge im Auftrag) | `design/challenge-medals` | `f0e422faf9b8c4a6d54131d2feb2f03dd7c230b5` |
| #1393 | G8.1 Grunddomäne/Store/UI | `feature/gamification-g8-1` | `32b051e1315a190a34135fee1633eee68dfd23b2` |
| #1394 | G8.2 Mindestanforderungen/v2 | `feature/gamification-g8-2` | `5f47ca0e0ee29df607486b6fe6efa169a0f17a53` |
| #1396 | G8.3 Quellidentität/Kalorien/Dauer | `feature/gamification-g8-3` | `205fcf45654a5ac6f0e2c70aab09be02e1d01e25` |
| #1399 | G8.4 Historie/rückwirkendes Ziel/v3 | `feature/gamification-g8-4` | `7a0dfd14e46a66fd9061cd3869faaf7d819f80d8` |
| #1401 | G8.5 Lifecycle/Scoped Reads/Benchmarks | `feature/gamification-g8-5` | `8248fcb499b299cbfebfadef266ceca27f220431` |
| #1405 | G8.6 Vorannahme/Share/Lokalisierung/Screens | `feature/gamification-g8-6` | `fc4fa1d41aefb23df9d065ed5312c92bae41b500` |
| #1410 | G8.7 Abschluss-QA | `feature/gamification-g8-7` | `13a3f4718a66970a54762a54497d1ed2ffc73a3f` |
| #1413 | G8.8 Teil 1 A–D | `feature/gamification-g8-8-a` | `70d9cd5457cf701757c92f45ce53d9b4c47bd9bd` |
| #1417 | G8.8 Teil 2 E–H (gestapelt auf #1413) | `feature/gamification-g8-8-b` | `46ef20a4aff9a7a08c9acf992dcf4d6f8bda2c27` (Code/Test; Doku-Commit danach) |
| — (PR #1421 DRAFT) | Kumulativer Integrations-/Prüfbranch (kein Main-Merge) | `server/gamification-g8-8-integration` | `e4c386b187179bb736901f7d727ea798194ba261` (FULL-verifiziert; Doku-Merge danach) |

Die PRs #1393–#1410 bleiben gestapelt offen; alle Ticket-/PR-Aktionen beschränkten sich auf den
Gamification-Branch. Der parallele offene Architektur-PR #1416 (`server/wave16h1-b-partition`) ist
nicht in `main` und nicht Teil des Integrationsstands.

## 3. Vollständige Befundmatrix G8.8-A bis G8.8-H

| Befund | Priorität | Status | Quellcodebelege | Regressionstests | CI-Belege |
| --- | --- | --- | --- | --- | --- |
| **A** Backup-Kompatibilität neuer Aktivitätsidentitäten | P1 | **behoben/verifiziert** | `activities/ActivityKeys.kt` (`sourceKey` 49, `preferenceKeys` 80, `migrateLegacyPreferences` 97), `ActivityCatalog.kt` (`sessionKey` 48, `merge` 121), `AppSettingsBackup.kt`, `ActivitiesView.kt`, `PlaceNameLookup.kt`, `ActivityMultiProfile.kt`, `SportRecognizer.kt`, `GamificationReadPort.kt` | `ActivityKeysTest` (7), `ActivityKeyBackupInstrumentedTest` (5) | vorher `51972223540` failure 4/5; nachher `51986201134` 5/0/0/0; FULL `51985109972` |
| **B** Migration echter alter Gamification-Daten | P1 | **behoben/verifiziert** | `ChallengeMigrations.kt`, `ChallengeModel.kt` (`legacyMinActivityCaloriesKcal`, `legacyNonStrict`), `ChallengeEngine.kt`, `GamificationStateCodec.kt`, `GamificationController.kt`, `ChallengesActivity.kt` | `LegacyChallengeMigrationG88Test` (5), `GamificationG88InstrumentedTest` Legacy-Fälle | G88 `51983749090` 7/0/0/0; FULL `51985109972` |
| **C** Tatsächliche Tagesvollständigkeit | P1 | **behoben/verifiziert** (Live-Service-7-Schritte ohne Zertifikat konservativ PARTIAL/UNKNOWN) | `MonitoringDailyTotals.kt` (`DayTotal.closed` 71, `totals` 91), `TrendCardReadPort.kt` (`stepDayClosures`), `GamificationReadPort.kt` (228–355), `StreakDomain.kt`, `SuggestionPlanner.kt` | `GamificationCompletenessG88Test` (5), `GamificationG88InstrumentedTest` reale SQLite-Pfade, `GamificationAdapterTest`, `SuggestionPlannerTest`, `GamificationReadPortMappingInstrumentedTest` | G88 `51983749090`; FULL `51985109972` |
| **D** Historische Zielintegrität/unabhängige Konfiguration | P1/P2 | **behoben/verifiziert** | `StreakDomain.kt` (`GoalHistoryOrigin`, `resolveForEvaluation`), `GamificationState.kt` (`newInstall`), `GamificationStateCodec.kt`, `GamificationSettingsDialog.kt` (19), `StepGoalSettings.kt`, `GamificationController.kt` | `GamificationD88Test` (4), `GamificationG88InstrumentedTest` (u. a. `fixedGoalAndDynamicCapPersist…`), `StepGoalRegressionTest`, `StreakG84RegressionTest`, `GamificationG84InstrumentedTest`, `StreakSummaryViewInstrumentedTest` | G88 `51983749090`; FULL `51985109972` |
| **E** Quellen-/Aktivitätsidentität und Zeitgrenzen | P2 | **behoben/verifiziert** für bestätigte Defekte (Frozen-Zone-Tageszähler, Future-Readings, Laufzeitgrenze, Runden-/Profilzuordnung, inhaltsgleiche FIT-Dubletten); übrige Prüfpunkte ohne Defekt dokumentiert | `ActivitiesReadPort.kt` (`groupBandSessions` 139, `readBandSessions` 191, `LapKey` 222), `ActivityCatalog.kt` (`BandLap` 62, `BandLaps.assign` 78, `sourceSha256` 41), `MonitoringDailyTotals.kt` (`startClosed` 71/91), `GamificationReadPort.kt` (`GamificationReadSpec` 38, `readFor` 102, `stepsByDay` 228, `activeCaloriesByDay` 275, `activeMinutesByDay` 306, `latestGoalPerDay` 361), `ChallengeEngine.kt` (`prepare` 169, `normaliseActivities` 263, `completesAt` 313), `GamificationController.kt` (`loadScoped` 172) | `GamificationE88Test` (5), `ChallengeE88RegressionTest` (7), `BandLapsTest` (+1), `BandSessionGroupingTest` (+1), `ActivityProfileMetricTest` (+1 reale SQLite-Runden/Profile), `GamificationAdapterTest` (korrigiert), `GamificationCompletenessG88Test` | G87 `52003953741` 5/0/0/0; FULL `52016473095` (XML 839/0/0/6) |
| **F** Medaillenschwellen und kombinierte Mindestanforderungen | P2 | **behoben/verifiziert** (Mischprüfung Anzahl/Dauer/Distanz/Fenster; 120 Vorlagen weiter 108/12) | `ChallengeFeasibility.kt` (`check` 52, `combinedIssues` 145, `capacity` 243, `maxActivities` 279), `ChallengeMedalPolicy.feasibleMedals` 352, `ChallengeGenerator.kt` (`generate` 54, `plausibleTargets` 83), `ChallengeTemplateMatrixTest.kt` | `ChallengeF88RegressionTest` (10), `ChallengeTemplateMatrixTest` (1), `ChallengeCatalogTest`, `ChallengeGeneratorTest`, `ChallengeG82RegressionTest`, `ChallengeG87QualityTest` | FULL `52016473095` (XML 839/0/0/6); Matrixdatei `docs/architecture/GAMIFICATION_G8_8_TEMPLATE_MATRIX.json` (120/120 PASS) |
| **G** Lokalisierung, Sharing und Performance-Restprüfung | P2/P3 | **behoben/verifiziert** (Locale, abgeschnittener Rekord-Ring, Titel, Vorschlags-Quellen/Lock, Status-Header-UI-Test; Share-Texte verkleinern statt kürzen) | `GamificationFormatting.kt` (`formatDate` 20, `number` 29, `integer` 35, `challengeTitle` 66, `challengeDescription` 74, `streakShareContent` 378), `GeneratedChallengeLocalization.kt` (10/14/51), `GamificationShareImage.kt` (`fitText` 130, `renderChallenge` 226, `renderStreak` 320), `GamificationController.kt` (`requestSuggestions` 487), `GamificationSettingsDialog.kt` (19), `MainActivity.kt` (70/780/910) | `GamificationG87InstrumentedTest` (5 inkl. 4-Sprachen-/Locale-Test und Status-Header-UI-Regression), `GamificationG85InstrumentedTest` (+1 Vorschlags-Spec/Lock/240-Instanzen), `GamificationG85BenchmarkInstrumentedTest` (Formatierungsanpassung), `GamificationScreenshotsInstrumentedTest` (23 PNGs), `GamificationShareImageInstrumentedTest`, `StreakSummaryViewInstrumentedTest` | Screenshot `52000612744` (23 PNGs+Manifest, Artefakt `17931759478`), G87 `52003953741` 5/0/0/0, FULL `52016473095` (XML 839/0/0/6, Artefakt `17939354996`) |
| **H** Integrationsvorbereitung und abschließende CI | verpflichtendes Gate | **verifiziert** (Main 16F.4/#1414/#1415/#1420/#1422 integriert, Allowlists additiv, FULL auf kumulativem Stand) | Integrationbranch `server/gamification-g8-8-integration`; Konfliktauflösung additiv in `.github/scripts/run-android-instrumentation.sh`, `.github/workflows/android.yml`, `tools/test_workflow_structure.py` | Alle Architekturregressionen des aktuellen Main (`Wave16f1…` bis `Wave16h1OutcomeIntegrityInstrumentedTest` 13/0) plus alle Gamification-Tests; Python `tools` 183 OK | FULL `52016473095` (Build/Unit/Lint/APK/R8 + API-35-Emulator XML 839/0/0/6), Artefakt `17939354996` |

## 4. Quellcodebelege mit Pfad, Funktion und Zeile

| Bereich | Datei | Funktion/Zeile | Beleg |
| --- | --- | --- | --- |
| A | `app/src/main/java/de/pulselibre/activities/ActivityKeys.kt` | `sourceKey` 49, `preferenceKeys` 80/88, `migrateLegacyPreferences` 97 | versionierter v2-Schlüssel, portable Formen, Raw-Alias-Migration |
| A | `app/src/main/java/de/pulselibre/activities/ActivityCatalog.kt` | `BandSession.sessionKey` 48, `BandLap` 62, `BandLaps.assign` 78, `ActivityCatalog.merge` 121 | Identität statt Startzeit, geräte-/quellgebundene Runden, Katalog-Merge |
| B | `gamification/src/main/kotlin/de/pulselibre/gamification/ChallengeMigrations.kt` | Migration/`legacyUnsupportedReasons` | v1/v2-Erhalt, unavailable-Markierung, idempotent |
| B | `gamification/src/main/kotlin/de/pulselibre/gamification/ChallengeModel.kt` | `GoalSpec`/`MedalSpec`/`ChallengeRuleValidator` | Legacy-Felder, strikte Validierung/Korruptionsablehnung |
| C | `app/src/main/java/de/pulselibre/MonitoringDailyTotals.kt` | `DayTotal` 71, `totals` 91 | `closed` (Tagesende), `startClosed` (Tagesbeginn), monotone Prüfung |
| C/E | `app/src/main/java/de/pulselibre/gamification/GamificationReadPort.kt` | `GamificationReadSpec` 38, `readFor` 102, `stepsByDay` 228, `activeCaloriesByDay` 275, `activeMinutesByDay` 306, `latestGoalPerDay` 361 | Future-Cutoff, Start-/Endbelege, Cross-Zone-Schutz, Zählermonotonie |
| E | `app/src/main/java/de/pulselibre/activities/ActivitiesReadPort.kt` | `groupBandSessions` 139, `readBandSessions` 191, `LapKey` 222 | Provenienzgruppierung, Legacy-Fallback, geräte-/quellgebundene Rundenabfrage |
| E | `gamification/src/main/kotlin/de/pulselibre/gamification/ChallengeEngine.kt` | `prepare` 169, `normaliseActivities` 263, `completesAt` 313 | Future-/Laufzeitgrenze, Quell-/Inhalts-Dedup, Quellidentität |
| E/G | `app/src/main/java/de/pulselibre/gamification/GamificationController.kt` | `loadScoped` 172, `requestSuggestions` 487 | Zonen-/Now-Weitergabe, Vorschläge nur Aktivitäten außerhalb Store-Lock |
| F | `gamification/src/main/kotlin/de/pulselibre/gamification/ChallengeFeasibility.kt` | `check` 52, `combinedIssues` 145, `capacity` 243, `maxActivities` 279, `ChallengeMedalPolicy.feasibleMedals` 352 | gemeinsame Mindestanforderungen, disjunkte Sportbereiche, Medaillenprädikate |
| F | `gamification/src/main/kotlin/de/pulselibre/gamification/ChallengeGenerator.kt` | `generate` 54, `plausibleTargets` 83 | technische Plausibilitätsgrenzen für generierte Vorschläge |
| G | `app/src/main/java/de/pulselibre/gamification/GamificationFormatting.kt` | `formatDate` 20, `number` 29, `integer` 35, `challengeTitle` 66, `challengeDescription` 74 | App-Sprach-Nummern/Daten, generierte Titel lokalisiert, Freitext unverändert |
| G | `gamification/src/main/kotlin/de/pulselibre/gamification/GeneratedChallengeLocalization.kt` | `title` 14, `description` 51 | vier-sprachige Rekonstruktion offline generierter Titel |
| G | `app/src/main/java/de/pulselibre/gamification/GamificationShareImage.kt` | `fitText` 130, `renderChallenge` 226, `renderStreak` 320 | Verkleinern statt Abschneiden, kurze Ringeinheit, 4-stellige Gruppierung |
| G | `app/src/main/java/de/pulselibre/MainActivity.kt` | `streakControllerFactoryForTest` 70, `onSettingsRequested` 780, Injektion 910 | Status-Header-Pfad und realer UI-Test-Seam |
| G | `app/src/main/java/de/pulselibre/gamification/GamificationSettingsDialog.kt` | `show` 19, DialogProbe-Track | unabhängige Obergrenze/festes Ziel, Testzugriff, Rollback |

## 5. Reproduktionsfälle vor der Korrektur und Regressionstests danach

### G8.8-A bis D (Teil 1, Details im Zwischenbericht)
- **A:** `51972223540` (Produktcode `7e265f97`) 5 Tests / 4 Fehler: `AppSettingsBackup.ExportException` in
  `AppSettingsBackup.kt:140` für neue Quellschlüssel sowie `Nicht portabler Einstellungswert im Backup` für
  `band:v2`. Nach Fix `3349202c` + Tests: `ActivityKeyBackupInstrumentedTest` 5/0 und `ActivityKeysTest` 7/0.
- **B/C/D:** v1/v2-Feldformate, sportgefilterte kcal, Alt-Mindestkalorien, nicht-strikte Medaillen,
  Zeitfenster-Vollständigkeit, 1970-Default und unabhängige Cap-Einstellung reproduziert in den in
  `GAMIFICATION_G8_8_INTERIM_REPORT.md` dokumentierten Fixtures/Tests; nach Fix `d12ce587`/`7f71b087`/`089565cf`
  grün (G88 7/0 vor UI-Test, final FULL 8/0).

### G8.8-E
- **Frozen-Zeitzone/Finale Kalorien-Tageszähler:** Der Ausgangscode wertete dieselben kumulativen
  Kalorienproben in `GamificationAdapterTest.activeCaloriesUseRequestedZoneAndMidnightClosingRecordAcrossDst`
  auch in New York als Tageswerte (200/500) und markierte sie als PARTIAL; der neue Test fordert ohne
  NY-Mitternachtsbeleg UNKNOWN/null. `startClosed` in `MonitoringDailyTotals.totals` und die Strenge in
  `GamificationReadPort.activeCaloriesByDay` beheben die Zeitstempel-Fehlzuordnung.
- **Future-Readings:** Alter `stepsByDay`/`activeCaloriesByDay`/`activeMinutesByDay` hatte keinen
  `nowEpochMs`-Filter und zählte Messwerte nach der Auswertungszeit (z. B. 11-Uhr-Wert um 10 Uhr). Neuer Test
  `GamificationE88Test.futureReadingsWithinTodayNeverCountForStepsCaloriesOrMinutes` prüft 5.000/300/25 statt
  12.000/900/105. `GamificationReadSpec.nowEpochMs` wird vom Controller gesetzt.
- **Laufende Aktivitäten:** `ChallengeEngine.prepare` filterte nur `startedAtMs <= now`; eine um 11:30
  gestartete, bis 13:00 laufende Aktivität wurde um 12:00 bereits als abgeschlossen gezählt. Neuer Filter
  `completesAt` zählt sie erst nach Ende; Test `ChallengeE88RegressionTest.activityStartedInPastButEndingInFuture…`.
  Gleichzeitig gestartete Aktivität exakt zum Auswertungszeitpunkt bleibt für Zählziele gültig (bestehender
  Test `futureActivitiesStepsAndNotStartedWindowsNeverProduceSuccess`).
- **Runden/identische Startzeit:** Alte Rundenabfrage in `ActivitiesReadPort.readBandSessions` las `lap_*` ohne
  Geräte-/Dateibindung und `BandLaps.assign` ordnete nur nach Zeitfenster zu; zwei gleichstartige Sessions
  erhielten fremde Runden. Neue Abfrage trägt `LapKey(deviceId, atMs, sourceSha256)` und `BandLaps.assign`
  matcht Gerät und Quell-SHA; Instrumentierungstest
  `ActivityProfileMetricTest.sameStartSessionsKeepTheirOwnDeviceLapsAndProfileSamples` prüft reale SQLite-Daten
  inklusive getrennter Herzfrequenz-Profile.
- **Dedup/Wiederholimport/überlappende FIT-Dateien:** `ChallengeEngine.normaliseActivities` gruppierte nur
  nach Quell-ID; zwei FIT-Dateien mit identischem Gerät, Start und Inhalt wurden doppelt gezählt. Zweite
  Inhaltsgruppe (Gerät + Start + Sport + Dauer + Distanz) führt exakt gleiche physische Aktivitäten zusammen;
  unterschiedliche Geräte oder abweichende Werte bleiben getrennt. Tests in `ChallengeE88RegressionTest`
  (Reimport, Decoder-Provenienz, überlappende Dateien, Geräte-/Inhaltsunterschied, Legacy).
- **Schritte bei Zeitzonenwechsel/Abfall:** `stepsByDay` nahm früher `max` ohne Monotonieprüfung und konnte
  bei gefrorener Zone oder Reset innerhalb des Tages den höchsten Wert dem falschen Tag zuordnen. Neu:
  `cumulativeValue` liefert bei Abfall/Konflikt null/UNKNOWN; ohne `zone == deviceZone` oder explizites
  `stepDayClosures` bleibt ein Tag UNKNOWN. Tests `counterDecreaseInsideRequestedDayIsUnknownNotHighestValue`,
  `crossZoneCumulativeStepsAreNotAssignedByTimestampConversionWithoutClosure`.
- **DST/Mitternachtsreset:** Bestehende Tests `MonitoringDailyTotalsTest` (Frühjahr/Herbst, Mitternachtsrecord,
  monoton/nicht-monoton) plus `GamificationE88Test.frozenZoneCaloriesNeedLocalResetBoundaryProofAcrossTravelAndDst`
  und `utcMidnightRecordInsideBerlinDayIsNotTreatedAsResetMarker` decken DST, lokalen Reset und
  Offset-Grenzen ab. `GamificationCompletenessG88Test`-Fixtures wurden um den vorherigen Mitternachts-Schlussrecord
  ergänzt, damit ein PARTIAL-Tag realistisch belegt ist (keine Abschwächung).
- **Ohne Defekt bestätigte Prüfpunkte:** Reimport derselben FIT-Datei (gleiche SHA+Ordinal → eine Session),
  Decoder-Generationswechsel (Identität ohne Decoder-Version), getrennte Geräte bei gleicher Startzeit
  (`ActivityKeysTest`, `BandSessionGroupingTest`), `DayTimelineStripsReadPort` nutzt die zentrale
  `readBandSessions`-Identität, `ActivityDataDeletion` bleibt bei mehreren Quellen am selben Start konservativ
  (`MULTIPLE_FIT_SOURCES`).

### G8.8-F
- **Kombinierte Mindestanforderungen:** Das alte `ChallengeFeasibility.check` prüfte Anzahl, Mindestdauer und
  Mindestdistanz nur einzeln gegen `windowDays * MAX_*`; z. B. 5 Aktivitäten je 5 h an einem Tag oder 3 Läufe
  + 3 Radtouren je 5 h an einem Tag (30 h > 24 h) passierten die Einzelprüfungen. Neu prüft `maxActivities`
  die Aktivitätskapazität mit Mindestdauer/-distanz und `combinedIssues` die gemeinsamen Zeit-/Distanz-/
  Aktivitätsbudgets; Sportbereiche ohne Schnittmenge werden addiert, überlappende nicht spekulativ.
  Regressionen `ChallengeF88RegressionTest` (Anzahl+Dauer, disjunkte Sportbereiche, gleiche Sportart,
  `SPORTS_WITH_MIN_ACTIVITIES`, gemeinsame Medaillenprädikate, verdeckte/ unerreichbare Stufen).
- **Medaillen/Generator:** `ChallengeMedalPolicy.feasibleMedals` nutzt die gemeinsame Prüfung; verdeckte
  Stufen werden weiter erkannt; `ChallengeGenerator.plausibleTargets` begrenzt generierte Ziele technisch
  (8 h/Tag, 100 km/Tag, 30.000 Schritte/Tag, 2.500 kcal/Tag, max. 10 Aktivitäten/Tag) und verwirft
  unrealistische Kandidaten vor der Annahme. 120 Katalogvorlagen bleiben 108 unterstützt / 12 capability-
  deaktiviert (51–59, 89, 93, 97); `ChallengeTemplateMatrixTest` prüft die committete JSON-Matrix
  bytegenau (120 Einträge, je stabiler ID, Zeitraum, Ziele, Mindestanforderungen, Bronze/Silber/Gold,
  Capability-Status und Testergebnis). Snapshots bleiben unveränderlich; Wiederholungs-/Fensterberechnung
  in `ChallengeF88RegressionTest.acceptedSnapshotStaysUnchanged…`/`repetitionRestartAndWindowCalculation…`.
- **Technische Grenzen (keine Trainingsempfehlung):** `MAX_STEPS_PER_DAY=100.000`,
  `MAX_ACTIVE_CALORIES_PER_DAY=20.000`, `MAX_SECONDS_PER_DAY=86.400`, `MAX_DISTANCE_METERS_PER_DAY=1.000.000`,
  `MAX_ACTIVITIES_PER_DAY=10` sind reine rechnerische Plausibilitätsgrenzen, keine medizinische oder
  Trainingsaussage.

### G8.8-G
- **Zahlen/Datum/App-Sprache:** `GamificationFormatting` nutzte `Locale.getDefault()` für Zahlen und festes
  `dd.MM.yyyy` für Daten; die CI-Screenshots zeigten auf deutschen Karten „12,000“ statt „12.000“. Neu wird
  `context.resources.configuration.locales[0]` verwendet (`formatDate`, `number`, `integer`), inklusive
  `streakShareContent.heroNumber`. `GamificationG87InstrumentedTest.numbersDatesAndGeneratedTitlesUseSelectedAppLanguageNotSystemLocale`
  setzt absichtlich eine abweichende Systemsprache und prüft DE/EN/ES/FR für Zahlen, Daten, Katalogtitel,
  generierte Titel, unveränderten Freitext und 4-stellige Share-Karten.
- **Abgeschnittener Rekord-Ring:** `streakShareContent` setzte für den historischen Rekord die lange
  Beschriftung „Tage – persönlicher Rekord“ als Ringeinheit; `renderStreak` kürzte sie mit Ellipse. Jetzt ist
  die Ringeinheit kurz (`Tage`/`days`/`días`/`jours`), der Rekordtitel steht in Eyebrow/Headline; `fitText`
  verkleinert relevante Texte bis zur Mindestgröße, statt sofort zu kürzen; 4-stellige Werte mit
  App-Sprach-Gruppierung („1.000“) werden innerhalb des Rings verkleinert, nicht abgeschnitten. Aktualisierte
  PNGs zeigen dies (siehe Abschnitt 7).
- **Generierte/benutzerdefinierte Titel:** `GeneratedChallengeLocalization` rekonstruiert offline generierte
  Titel in vier Sprachen aus der gespeicherten Struktur; `GamificationFormatting.challengeTitle`/
  `challengeDescription` nutzen dies nur für `generated-`-Regeln. Benutzerdefinierte Freitexttitel bleiben
  bytegenau unverändert.
- **Vorschlagsabfragen/Store-Lock:** `requestSuggestions` rief zuvor `readPort.read(...)` (alle Quellen) und
  hielt dabei `store.withLock` über den gesamten Datenbank-Lesevorgang. Neu wird ein
  `GamificationReadSpec` mit `includeActivities=true` und allen anderen Quellen `false`, `nowEpochMs` und
  `deviceZone` genutzt; der Lesevorgang läuft vor dem Store-Lock, nur Nonce-/State-Prüfung/Speicherung sind
  gelockt. Test `GamificationG85InstrumentedTest.suggestionsLoadOnlyActivitiesOutsideStoreLockAndKeepOlderInstancesBounded`
  blockiert den Port, prüft parallelen State-Write ohne Blockade, Spec-Flags und 240 ältere
  Challenge-Instanzen in begrenzter Zeit.
- **Status-Header-UI-Regression:** `GamificationG87InstrumentedTest.savingPersonalSettingsRefreshesHomeStreakCardThroughStatusHeaderPath`
  startet MainActivity mit injiziertem isoliertem Controller, öffnet über den echten Status-Header
  `PersonalSettings` → „Gamification: …“-Button das Gamification-Einstellungen-Dialog, schaltet die
  Erfolgsserien-Anzeige im Formular ab, speichert und prüft, dass die sichtbare Startseiten-Streak-Karte
  ohne Neuöffnen auf GONE wechselt und die Einstellung persistiert ist. Die Zwischenfehler der Testhilfen
  (`51997536532` falscher Dialogtitel, `52000615260` nicht getrackter Gamification-Dialog) wurden behoben
  (Dialog-Titel aus Activity-Kontext; `DialogProbe.track` im Gamification-Dialog); der finale Lauf
  `52003953741` auf `f7facd26` ist 5/0/0/0 grün.
- **Screenshots/Performance-Grenzen:** 23 echte PNGs + `manifest.txt` inkl. Fix für 1000-Tage-Historie
  (`52000612744` success, Artefakt `17931759478`; initialer Lauf `51998082471` scheiterte nur an zu kurzer
  synthetischer Goal-Historie im Screenshot-Fixture). Bestehende Messungen werden korrekt bewertet:
  Challenge-Auswertung wurde in G8.5 deutlich verbessert; der Home-Widget-Pfad berechnet weiterhin die
  vollständige Streak-Auswertung; die bisherigen Emulator-Messungen belegen keine absolute Verbesserung der
  Startseiten-Reaktionszeit gegenüber dem Ausgangsstand (Host-/Emulatorvarianz); es werden keine
  Akku-/Energie-/Frame-Zeit-Behauptungen abgeleitet. Keine Optimierung auf Verdacht; die neue
  Vorschlagsabfrage vermeidet nachweislich ungenutzte Quellen und hält den Store-Lock nicht während des
  Datenbanklesens.

## 6. Tatsächliche CI-Runs, Artefakte und exakte Testzahlen

| Run/Aufgabe | Stand/Head | Ergebnis | XML/Details | Artefakt |
| --- | --- | --- | --- | --- |
| G8.8-A Regression vor Fix | `7e265f97` | failure 5 Tests / 4 Fehler (ExportException/Parse-Ablehnung) | `51972223540` | — |
| G8.8-A Targeted nach Fix | `089565cf` | success | `51986201134`, XML 5/0/0/0 | `17927904819` |
| G8.8 G88 Targeted (vor UI-Test) | `7f71b087` | success | `51983749090`, XML 7/0/0/0 | — |
| Teil 1 CLOUD/FULL | `089565cf` | success | `51985109972`, XML 789/0/0/6 (6 bekannte Skips), 13 PNGs+Manifest | `17927931483` |
| Teil 2 Screenshot Targeted | `2fb9e2bc` | success | `52000612744`, 23 PNGs+`manifest.txt` (initialer Fixture-Fehler `51998082471`) | `17931759478` |
| Teil 2 G87 Targeted | `f7facd26` | success | `52003953741`, XML 5/0/0/0 (vorher `51997536532`/`52000615260` Testhilfenfehler) | `17933632973` |
| Integrations-FULL (erste Main-Basis `9fff26d0`) | `b7038725` | abgebrochen nach Main-Fortschritt; ersetzt | `52005594728` | — |
| Integrations-FULL (Main `917b1e2c`) | `2adc1046` | failure 833 Tests / 2 NPE-Fehler / 6 bekannte Skips: die neuen E-Fixtures enthielten keine Schlussmarke am Tagesbeginn (strikte `startClosed`-Regel); Korrektur `46ef20a4` ergänzt reale Start-/Schlussrecords | `52006425251` | `pulselibre-instrumentation-coverage` `17935379370` (0 PNGs, da Instrumentierung fehlschlug) |
| Integrations-FULL (Main `f6b84223`) | `78e45696` | failure 839 Tests / 1 Fehler / 6 bekannte Skips: geerbter Main-Test `Wave16h1OutcomeIntegrityInstrumentedTest.liveWriteContract…` scheiterte an `SQLiteDatabaseLockedException` (Fixture-Reihenfolge); auf Main durch #1422 (`53c367bc`) behoben, erneut integriert | `52011944718` | — |
| PR #1421 Draft-Checks (kein Main-Merge, AUTO QUICK) | `e4c386b1` | success: Build/Unit/Lint/APK pass (5m27s), dependency-review pass, Gradle-Dependency-Graph pass; Emulator skipped (QUICK) | `52016478640`, `52016478580`, `52016478568` | — |
| **Finaler kumulativer CLOUD/FULL** | `e4c386b1` = Main `600178c4` (#1422) + Feature-Code/Test `46ef20a4` + integrierte Gamification-Welle | **success** | **52016473095**, XML **839/0/0/6** (6 bekannte Bestandsskips), 23 PNGs + `manifest.txt` | `pulselibre-instrumentation-coverage` **17939354996**; `pulselibre-combined-jacoco` **17939937182**; `pulselibre-jvm-jacoco` **17939431040**; `pulselibre-signed-release-update-apk` **17938952447** |
| Lokal JVM `gradle :gamification:test` | Integrationsstand `e4c386b1` | success | **146** Tests (0 Failures/Errors/Skips), BUILD SUCCESSFUL in 5m 40s | Gradle-Report |
| Lokal JVM `gradle :app:testDebugUnitTest` | Integrationsstand `e4c386b1` | success | **1539** Tests (0 Failures/Errors/Skips), BUILD SUCCESSFUL in 5m 40s | Gradle-Report |
| Lokal Python/Architektur-Boundaries | Integrationsstand `e4c386b1` | success | `python3 -m unittest discover -s tools -p 'test_*.py'`: **183 Tests OK** (9,255 s) | — |

Der finale FULL-Lauf `52016473095` lief auf dem exakten Integrationshead `e4c386b1`
(Main `600178c4` + Feature-Code/Test `46ef20a4`). Der abschließende Berichts-/Doku-Commit auf
`feature/gamification-g8-8-b` und dessen Merge in `server/gamification-g8-8-integration` enthalten
ausschließlich `docs/architecture/GAMIFICATION_G8_8_ACCEPTANCE.md`; die FULL-verifizierten Code-/Test-SHAs
bleiben `46ef20a4` (Feature) und `e4c386b1` (Integration). Die XML-Datei des FULL-Laufs ist
`TEST-test(AVD) - 15.xml` im Artefakt `17939354996` (839 Tests, 0 Failures, 0 Errors, 6 Skips; die 6 Skips
sind unverändert dieselben bekannten Bestandsskips `startWithoutUsableBluetoothDoesNotStayRunning`,
`historyReadTimings`, 2× `Issue628S10RecoveryTest`, 2× `LiveImportPipelineBenchmarkTest`).

## 7. Screenshot-Verzeichnis und Manifest

- Verzeichnis: `app/build/reports/gamification-screenshots/` im Workflow-Artefakt
  `pulselibre-instrumentation-coverage` (`17939354996`), Manifest `manifest.txt`.
- Enthaltene 23 PNGs (1080×2400 UI bzw. 1080×1350 Share-Karten, synthetische Daten, API-35-Emulator):
  `screen_challenges_catalog_preview.png`, `screen_challenge_bronze_overview.png`,
  `screen_challenge_silver_overview.png`, `screen_challenge_gold_overview.png`,
  `screen_challenge_combined_multi_goal.png`, `screen_challenge_long_title_fr.png`,
  `screen_streak_detail.png`, `screen_streak_detail_history.png`, `screen_home_streak_card.png`,
  `screen_home_streak_card_light.png`, `screen_home_streak_card_dark.png`,
  `screen_home_streak_card_large_font.png`, `screen_home_streak_card_four_digits.png`,
  `screen_settings_dynamic_cap_fixed_goal.png`, `share_challenge_bronze_combined.png`,
  `share_challenge_silver_combined.png`, `share_challenge_gold_combined.png`,
  `share_challenge_long_title_fr.png`, `share_streak_370_days.png`, `share_streak_1000_days.png`,
  `share_streak_historical_record_730_days.png`, `share_streak_milestone_365_days.png`,
  `share_streak_milestone_730_days.png`.
- Visuelle Prüfung der erzeugten PNGs: historischer Rekord zeigt „Tage“ vollständig im Ring (nicht
  abgeschnitten), 4-stellige Serie „1.000“ passt vollständig, französischer langer Titel umbricht ohne
  Abschneiden, Einstellungsdialog zeigt gleichzeitig festes Streichziel 12000 und unabhängige Obergrenze
  10000, Light-/Dark-Mode und 1,35-fache Schriftgröße sind getrennt belegt. Die Original-Medailen-Assets
  (SVG/medals.json/README aus #1380) wurden nicht verändert.

## 8. Nachgewiesene Backup-/Restore-Kompatibilität

- Teil 1 (A/B/D) hat den Backup-Vertrag erweitert/erhalten: portable Aktivitätsschlüssel nur
  `band:<start>`/`gps:<start>`/`band:v2:<startMs>:<20 base64url>`; Raw-Schlüssel werden vor Export/beim
  Öffnen migriert und nie exportiert; Backup-Parser lehnt Raw-/zu lange/manipulierte Schlüssel weiter ab.
  `AppSettingsBackup.export` migriert alle fünf Activity-Stores + `activity_groups`; Legacy-Schlüssel
  bleiben lesbar/restaurierbar. Gamification v1/v2-Chunks, v2-StateRegeln, 1970-Legacy-Ziele, Zielhistorie,
  Pausen, rückwirkende Ziele, Cap (`step_goals` + Legacy-Mirror) und kombinierte Backups wurden real über
  `DatabaseBackup.write/prepareRestore/restore` und Prozessneustart-Simulationen geprüft.
- Teil 2 E–H ändert **keine** Backup-Formatversion, keine Store-Namen und keine persistenten Schlüssel;
  die zusätzlichen Tests verwenden dieselben Zustände/Backup-Pfade. Der finale FULL-Lauf enthält alle
  A–D-/Backup-Regressionen und die vorhandenen Architektur-Backup-/Restore-Tests des aktuellen Main.
  Artefakte/Belege: `ActivityKeyBackupInstrumentedTest` (5/0), `GamificationG88InstrumentedTest`
  (Backup/Migration/Neustart-Fälle), `BackupRestoreParityInstrumentedTest`, `DatabaseBackupTest` etc.

## 9. Migrationsmatrix für vorhandene Nutzerinstallationen

| Ausgangslage | Behandlung | Nachweis |
| --- | --- | --- |
| Altbackup/Installation mit v1/v2-Gamification-Chunks | atomare technische Chunk-Migration auf `state_v3_`; Altchunks bleiben bei Fehler gültig | `GamificationG88InstrumentedTest` (inkl. unterbrochener Commit), `GamificationStateCodecTest` |
| Alte v1/v2-Challenge-Regeln (sportgefilterte kcal, Alt-Mindestkalorien, nicht-strikte Medaillen, `singleActivityMetric` auf anderem Kind) | feldgenau erhalten, als nicht auswertbar markiert, keine Erfolgs-/Medaillenbehauptung | `LegacyChallengeMigrationG88Test`, `GamificationG88InstrumentedTest` |
| Korrupte/manipulierte Regeln oder Chunks | weiter `IllegalArgumentException`/Corrupt, nie stiller Reset/Erfolg | `LegacyChallengeMigrationG88Test`, `GamificationStateCodecTest`, `GamificationStore` |
| Gültige alte Regeln (z. B. Wochenend-Medaillen Silber 1,25×/Gold 1,5×) | unverändert auswertbar, eingefrorene Snapshots unverändert | `LegacyChallengeMigrationG88Test`, `ChallengeCatalogTest`, `GamificationG88InstrumentedTest` |
| Aktivitäts-Raw-Schlüssel aus G8.3–G8.7 | verlustfreie/idempotente Migration auf v2 in 5 Stores + Fold-Präfixe; Kollision bricht ab | `ActivityKeyBackupInstrumentedTest`, `ActivityKeysTest` |
| Legacy-Zielhistorie ab 1970 | `LEGACY_DEFAULT_1970` erhalten, nicht historisch ausgewertet | `GamificationD88Test`, `GamificationG88InstrumentedTest` |
| Neue Installation | `newInstall(anchor)` ab Installationstag, keine erfundenen Abzeichen | `GamificationD88Test`, FULL |
| Getrennte `step_goals`-Cap vs. Streak-Ziel | Cap kanonisch, Mirror deterministisch abgeglichen, Geräteziel unverändert | `GamificationD88Test`, `GamificationG88InstrumentedTest`, `StepGoalRegressionTest` |

## 10. Maschinenlesbare Prüfmatrix aller 120 Challenge-Vorlagen

`docs/architecture/GAMIFICATION_G8_8_TEMPLATE_MATRIX.json` enthält für alle 120 Vorlagen:
`templateId`/`ruleId`/`catalogNumber`, `period` (inkl. Mindestfenster), `goals` (Kind, Zielwert, Sportarten/
Sportgruppe, Einzelaktivitätsmetrik, Mindestdauer/-distanz), `medals` (Bronze/Silber/Gold),
`capability` (supported/reasons), `feasibility` (windowDays/issues) und `testResult`
(`structuralValidation`, `acceptance`, `emptyDataNoFalseSuccess`, `overall`). Ergebnis:
**120/120 overall PASS**, **108 unterstützt**, **12 capability-deaktiviert** (51–59, 89, 93, 97; keine
Aktivierung ohne belastbare Datengrundlage), alle `thresholdsFeasible=true`. Die JSON-Datei wird durch
`ChallengeTemplateMatrixTest` gegen den aktuellen Katalog/Validator/Feasibility erzeugt und bytegenau
verglichen; die angebotenen Medaillenstufen aller unterstützten Vorlagen werden zusätzlich in
`ChallengeCatalogTest.all120TemplatesHaveFeasibleThresholdsAndEveryOfferedTierIsReachable` synthetisch
erreicht.

## 11. Performance-Messungen und Aussagegrenzen

- Bestehende dokumentierte Messungen (`GAMIFICATION_G8_5_BENCHMARKS.md`) bleiben gültig:
  Challenge-Auswertung deutlich verbessert (z. B. `challenge20filled` ca. 42,15 → 12,79 ms;
  Share-Plan 500 Einträge ca. 0,83 → 0,12 ms je Plan; Home-Read vermeidet ungenutzte Quellen); die
  Home-/Detail-Serie berechnet weiterhin die vollständige Streak-Auswertung, und die damaligen Emulatorwerte
  belegen wegen Host-/Emulatorvarianz **keine absolute Verbesserung der Startseiten-Reaktionszeit**
  gegenüber dem Ausgangsstand. Keine Akku-/Energie-/Frame-Timing-/Hardwarebehauptung.
- Teil 2 vermeidet neu: vollständige Quellenabfrage in `requestSuggestions` (nur Aktivitäten) und Halten des
  globalen `GamificationStore`-Locks während des Datenbanklesens; Test mit blockiertem Port und parallelem
  State-Write belegt das. `GamificationG85InstrumentedTest` prüft 240 ältere Challenge-Instanzen mit
  vollständigem historischen Zeitraum als begrenzte, deterministische Verarbeitung (keine neue absolute
  Latenzbehauptung). Alle neuen Tests sind synthetisch; Hardware-/Produktivdatenmessungen stehen aus.

## 12. Verbleibende Risiken und nicht überprüfbare Punkte

- Nur API-35-Emulator und synthetische Daten; keine Hardware-, Energie-/Akku-, UI-Frame- oder
  Produktivdaten-Aussage. Keine medizinischen Diagnosen oder erfundenen Schwellen.
- **Schritte:** Der alte Live-Service-7-Strom liefert keinen zertifizierten Tagesabschluss; reale
  Alt-SQLite-Schritttage bleiben daher PARTIAL/UNKNOWN (belastbarer Wert ≥ Ziel kann REACHED belegen).
  Vollständige Schritttage werden über explizite `stepDayClosures`/Domain-Fixtures getestet; ein künftiger
  Quellvertrag müsste einen echten Schlussmarker liefern. Bei abweichender aktueller Gerätezone und
  eingefrorener Challenge-Zone werden Schritte ohne Zertifikat bewusst nicht umgedeutet.
- **Aktive Kalorien/Bewegungsminuten:** Vollständigkeit hängt vom lokalen Mitternachts-Schlussrecord des
  FIT-Monitorings ab; fehlt er, bleibt der Tag konservativ PARTIAL/UNKNOWN. Bewegungsminuten sind belegte
  Intervallwerte (keine kumulativen Tageszähler) und benötigen beide Zähler plus Schlussrecords für COMPLETE.
- **Cross-Zone-Historie:** Ohne gleiche Zone oder explizites Quellzertifikat werden kumulative Tageszähler
  keinem fremden Kalendertag zugeordnet; das ist konservativ und kann bei Reisen historische PARTIAL-Werte
  verbergen, bis ein Quellabschluss vorliegt.
- **Identität:** Exakt inhaltsgleiche gleiche-Gerät/Start-Aktivitäten werden als Duplikat zusammengeführt;
  abweichende Decodierung/Werte oder fremde Geräte werden nie geraten zusammengeführt. Legacy-Daten ohne
  Provenienz bleiben pro Gerät/Start konservativ zusammengefasst. Runden/Profile werden pro Quellidentität
  getrennt; bei identischer Startzeit auf demselben Gerät mit überlappenden Dateien bleibt die
  Profilzuordnung gerätegebunden (keine Erfindung einer Sessionzuordnung ohne Provenienz).
- **Konfigurierbare Obergrenze:** Die Obergrenze wirkt nur auf das normale dynamische Tagesziel, nicht auf
  ein festes Streak-Ziel und nicht auf das Geräteziel; bestehende Altdaten mit 1970-Default werden nicht in
  echte Historie umgedeutet.
- **Plausibilitätsgrenzen:** Technische Grenzen (Abschnitt 5/F) sind keine Trainingsempfehlungen. Die 12
  capability-deaktivierten Vorlagen bleiben ohne belastbare Datengrundlage deaktiviert.
- **Architekturüberschneidung:** `TrendCardReadResult.stepDayClosures` (Default leer), `MonitoringDailyTotals.
  DayTotal.closed/startClosed` (additive Defaults), `GamificationReadPort`, `StepGoalSettings`/
  `step_goals`-Backup, `GamificationSettingsDialog`/`MainActivity`-Test-Seams sind gemeinsame Pfade; beim
  Merge mit künftigen Architekturwellen sind diese additiven Verträge und die Allowlisten abzugleichen.
- **Main-Fortschritt:** `main` bewegte sich während der Bearbeitung von `9fff26d0` über `917b1e2c`,
  `f6b84223` (#1420) auf `600178c4` (#1422); #1416 ist inzwischen über #1421/1422 hinaus in `main`
  integriert (enthalten in `600178c4`). Jede Änderung wurde geprüft, integriert und mit erneutem FULL-Lauf
  geprüft; der Zwischenfehler in `52011944718` lag im geerbten Main-Testfixture und wurde durch #1422 auf
  Main behoben, nicht durch Abschwächung in der Gamification. Sollte `main` vor der eigentlichen
  Integration weiter fortschreiten, ist der Integrationsbranch erneut zu aktualisieren und der FULL-Lauf
  zu wiederholen.

## 13. Vorgeschlagene Merge-Reihenfolge

1. Design-/Asset-Voraussetzung #1380 bleibt unverändert; die Medaillen-Assets sind bereits in der
   Gamification-Welle unverändert eingebunden.
2. Gestapelten Gamification-Stapel von unten nach oben regulär mergen, jeweils nach grünen Pflichtchecks:
   **#1393 → #1394 → #1396 → #1399 → #1401 → #1405 → #1410 → #1413 → #1417**.
3. Der kumulative Prüfzweig `server/gamification-g8-8-integration` ist **kein** Main-Merge; er dient als
   Nachweis, dass der gesamte Stapel mit dem aktuellen Main (`600178c4`) konfliktfrei zusammenspielt und
   alle vollständigen CI-Gates besteht (FULL `52016473095` auf `e4c386b1`). Vor der eigentlichen
   Integration erneut `origin/main` in den Integrationsbranch integrieren und FULL wiederholen, falls
   `main` weiter fortgeschritten ist.
4. Keine Ticket-Schließung (#1379/#1381) und kein Release im Rahmen von G8.8; die endgültige Freigabe
   erfolgt durch die unabhängige G8.9-Kontrolle.
