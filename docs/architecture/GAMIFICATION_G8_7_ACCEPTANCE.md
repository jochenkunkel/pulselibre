# Gamification G8.7 – Abschließende Qualitätssicherung der Entwicklungswelle

Stand: 2026-12-26. Dieser Bericht prüft die vollständige G8-Welle (Befunde G8-01 bis G8-20) gegen den
tatsächlich vorhandenen Quellcode der gestapelten PRs. Es handelt sich um eine **Selbstprüfung/QA** und nicht um
die unabhängige Endabnahme; Tickets werden nicht geschlossen und es wurden keine Merges, Releases, Hardware- oder
Produktivdaten-Aktionen durchgeführt.

## 1. Geprüfte Stände, PRs und Integration

Die G8-PRs sind gestapelt und (Stand dieses Berichts) **nicht in `main` gemergt**. `main` steht auf
`a0b5ba78` (Welle 16F.3). Der kumulative G8-Stand ist der Head des Stapels:

| Stufe | PR | Branch | Head-SHA | Inhalt |
| --- | --- | --- | --- | --- |
| G8.1 | #1393 | `feature/gamification-g8-1` | `32b051e1315a190a34135fee1633eee68dfd23b2` | G8-01–G8-03 |
| G8.2 | #1394 | `feature/gamification-g8-2` | `5f47ca0e0ee29df607486b6fe6efa169a0f17a53` | G8-04, G8-05, G8-10, G8-11 |
| G8.3 | #1396 | `feature/gamification-g8-3` | `205fcf45654a5ac6f0e2c70aab09be02e1d01e25` | G8-06, G8-07, G8-12 |
| G8.4 | #1399 | `feature/gamification-g8-4` | `7a0dfd14e46a66fd9061cd3869faaf7d819f80d8` | G8-08, G8-09, G8-14 |
| G8.5 | #1401 | `feature/gamification-g8-5` | `8248fcb499b299cbfebfadef266ceca27f220431` | G8-13, G8-15 |
| G8.6 | #1405 | `feature/gamification-g8-6` | `fc4fa1d41aefb23df9d065ed5312c92bae41b500` | G8-16–G8-20, Test-/Export-Härtung inkl. PNG-Export über MediaStore/Downloads |
| G8.7 | #1410 | `feature/gamification-g8-7` | `d2bf35a64d7ca6cf113c26dfe453d8660de9ca11` | QA-Fixes, QA-Tests, dieser Bericht/Befundmatrix |

Der kumulative Code-Head für die Prüfung ist `d2bf35a64d7ca6cf113c26dfe453d8660de9ca11` auf
`feature/gamification-g8-7` (Basis `fc4fa1d4`, aufgebaut auf `81d69449` → `8248fcb4` … `32b051e1`).
Nachfolgende reine Doku-/Berichtscommits dieses PRs ändern keinen Produktcode; der exakte finale PR-Head steht in
PR #1410 und im Abschlussbericht.

**Integrationshinweis:** Ein lokaler Merge-Test `git merge-tree origin/main 81d69449` zeigt genau einen
Textkonflikt in `.github/scripts/run-android-instrumentation.sh` (beide Seiten erweitern dieselbe Allowlist);
`.github/workflows/android.yml` und `tools/test_workflow_structure.py` mergen automatisch. Eine Auflösung/Integration
in `main` erfolgt nicht in G8.7 (keine Merges im Auftrag). Die vollständigen CI-Gates wurden auf dem gestapelten
G8.7-Code-Head ausgeführt.

## 2. Ausgeführte Prüfungen und CI-Gates

### Lokale Prüfungen (Linux x86_64, JDK 21, Gradle 9.6.0, Android SDK 37, kein lokaler Emulator)

| Prüfung | Ergebnis |
| --- | --- |
| `gradle :gamification:test` | **119 Tests, 0 Failures/Errors/Skips** (18 Testklassen) |
| `gradle :app:testDebugUnitTest` | **1513 Tests, 0 Failures/Errors/Skips** (325 Testklassen) |
| `gradle :app:compileDebugAndroidTestKotlin` | **OK** |
| `python3 -m unittest discover -s tools -p 'test_*.py'` | **183 Tests, OK** |
| `python3 tools/test_challenge_medal_assets.py` (in Python-Suite) | Original-SVGs/medals.json unverändert, Build-Time-Konverter aktuell |
| `bash -n .github/scripts/run-android-instrumentation.sh` | OK |

### CLOUD-CI / API-35-Emulator (GitHub Actions, `.github/workflows/android.yml`)

| Lauf | SHA | Inhalt | Ergebnis |
| --- | --- | --- | --- |
| `51877139517` | `32b051e1` | G8.1 CLOUD/FULL | success; Emulator-XML **749 / 0 / 0 / 6** |
| `51877386959` | `5f47ca0e` | G8.2 CLOUD/FULL | success; Emulator-XML **749 / 0 / 0 / 6** |
| `51927392914` | `205fcf45` | G8.3 CLOUD/FULL (Neulauf nach bestehendem Crash-Test-Flake `51921726575`) | success; Emulator-XML **753 / 0 / 0 / 6** |
| `51928196850` | `7a0dfd14` | G8.4 CLOUD/FULL | success; Emulator-XML **759 / 0 / 0 / 6** |
| `51942752443` | `8248fcb4` | G8.5 CLOUD/FULL | success; Emulator-XML **765 / 0 / 0 / 6**, Artefakt `pulselibre-instrumentation-coverage` ID `17911008675` |
| `51943615706` | `b5c7443f` | G8.6 Targeted `GamificationG86InstrumentedTest` | **failure**: 1 Testfehler `localized title missing` (Test-Fixture: App-Sprache nicht explizit gesetzt) |
| `51945485701` | `81d69449` | G8.6 Targeted `GamificationG86InstrumentedTest` (Neulauf nach Fixture-Fix) | **success**; XML **7 / 0 / 0 / 0** |
| `51948231785` | `81d69449` | G8.6 Targeted `GamificationScreenshotsInstrumentedTest` (erster Exportversuch) | failure: Test grün (XML 1/0/0/0), aber `run-as`-Export nach Test-Ende ohne PNG (App-Paket nicht mehr per `run-as` lesbar); Fix `fc4fa1d4` schreibt PNG zusätzlich in öffentliche Downloads |
| `51951066127` | `fc4fa1d4` | G8.6 Targeted `GamificationScreenshotsInstrumentedTest` (MediaStore-/Downloads-Export) | **success**; XML **1 / 0 / 0 / 0**; Artefakt `pulselibre-instrumentation-coverage` ID `17913921279` (3.804.075 B) mit **13 PNGs + manifest** (6 Screens 1080×2400, 7 Share-Karten 1080×1350) |
| `51950541578` | `de0c9f4f` | G8.7 Targeted `GamificationG87InstrumentedTest` (QA-Teststand; unmittelbarer Vorläufer des auf `fc4fa1d4` rebasten Code-Heads `d2bf35a6`) | **success**; XML **3 / 0 / 0 / 0** (`stateV2ChunksAndCombinedBackupRestoreKeepStateAndProfileGoalHistory`, `all120TemplatePreviewsAreCompleteInAllFourLanguages`, `challengesAndStreakScreensMeetTouchAndTalkBackAudit`) |
| `51951157465` | `d2bf35a64d7ca6cf113c26dfe453d8660de9ca11` | **G8.7 CLOUD/FULL (alle Instrumentierungstests)** auf finalem Code-/Test-Head | **success**; Build/Unit/Lint/APK/R8 erfolgreich; Emulator-XML **776 / 0 / 0 / 6** (6 identische bekannte Skips, 0 Failures/Errors); Artefakt `pulselibre-instrumentation-coverage` ID `17914377181` (4.969.455 B) inkl. **13 PNGs + `manifest.txt`**; Combined-JaCoCo `17915050672`, JVM-JaCoCo `17914171091`, Update-APK `17914286149` |

Die 6 bekannten Skips sind in allen FULL-Läufen identisch: `CirqaRecordingServiceLifecycleTest.startWithoutUsableBluetoothDoesNotStayRunning`,
`HistoryReadBenchmarkTest.historyReadTimings`, 2× `Issue628S10RecoveryTest`, 2×
`LiveImportPipelineBenchmarkTest` (opt-in Benchmarks/Umgebungsvoraussetzungen). Keine neuen Skips.

### Screenshot-Artefakte

Die echten PNGs (keine Mockups) werden vom API-35-Emulator über `GamificationScreenshotsInstrumentedTest`
gerendert, in `files/gamification_screenshots` geschrieben, per `run-as`/Tar (mit `ls`/`cat`-Fallback) nach
`app/build/reports/gamification-screenshots/` gezogen und im Workflow-Artefakt
`pulselibre-instrumentation-coverage` veröffentlicht. Erwartet und im Test manifestiert:

`screen_challenges_catalog_preview.png`, `screen_challenge_bronze_overview.png`,
`screen_challenge_silver_overview.png`, `screen_challenge_gold_overview.png`,
`screen_streak_detail.png`, `screen_streak_detail_history.png`,
`share_challenge_bronze_combined.png`, `share_challenge_silver_combined.png`,
`share_challenge_gold_combined.png`, `share_streak_370_days.png`,
`share_streak_historical_record_730_days.png`, `share_streak_milestone_365_days.png`,
`share_streak_milestone_730_days.png`, `manifest.txt`.

Beleg: Targeted-Lauf `51951066127` auf `fc4fa1d41aefb23df9d065ed5312c92bae41b500`, Artefakt
`pulselibre-instrumentation-coverage` ID `17913921279` (3.804.075 B), sowie finaler FULL-Lauf `51951157465` auf
`d2bf35a64d7ca6cf113c26dfe453d8660de9ca11`, Artefakt `pulselibre-instrumentation-coverage` ID `17914377181`
(4.969.455 B). Beide enthalten alle 13 PNGs mit korrekter Signatur/Dimension (`1080×2400` für App-Ansichten,
`1080×1350` für Share-Karten) und Manifest `manifest.txt` unter `reports/gamification-screenshots/`.

## 3. Abgleich mit den Originaltickets #1379 und #1381

Beide Tickets sind weiterhin **OPEN**; die dort beschriebenen Einschränkungen sind unten ausdrücklich benannt.

### #1379 – PulseLibre Streaks

| AP | Geprüfter Umfang | Beleg / Status |
| --- | --- | --- |
| AP1 Einstellungen | Gamification/Challenges/S streaks/Startseite separat schaltbar; dynamische Schrittziel-Obergrenze; unabhängiges festes Streak-Ziel; kcal-/Minuten-Ziele; Energielevel deaktiviert; Zielhistorie vorwärts; Migration/Backup | `GamificationSettingsDialog.kt`, `StepGoalSettings.kt`, `StreakPreferences`; `StepGoalRegressionTest`, `StepGoalSettingsInstrumentedTest` (3/3), `GamificationControllerInstrumentedTest.dynamicGoalCapFixedIndependence…`, `GamificationG87InstrumentedTest`; **behoben/verifiziert** |
| AP2 Streak-Domäne | Geräteunabhängige Domäne; aktuelle/längste Serie, Start/Ende, Gesamtzahl, Tagesfortschritt, Historie, nächster Meilenstein; rückwirkendes festes Ziel; Zustände REACHED/NOT_REACHED/OPEN/UNKNOWN/PAUSED; unbekannt nicht Null/Erfolg; späte Korrekturen/Löschungen; Gerätewechsel/Duplikate; DST/Zeitzonen/Schaltjahre; Pausen; aktive kcal nur validierter Tageszähler | `StreakDomain.kt`, `StreakDataMapper`; `StreakEngineTest` (19), `StreakG84RegressionTest` (5), `StepGoalRegressionTest` (6), `GamificationG83RegressionTest`; lokal 119 Gamification-Tests grün; **behoben/verifiziert** (G8.7-Fix Pausen-Enddatum + Tages-Dedup) |
| AP3 Startseite | Kompakte Karte unter Stress/Energielevel; Tageszahl, Ziel, Tagesfortschritt, letzte 7 Tage, Rekord, nächstes Abzeichen, Teilen, Detail-Navigation; ein-/ausblendbar; Light/Dark/TalkBack; keine teuren Abfragen im UI-Thread (ReadPort/Executor, scoped Home-Read) | `StreakSummaryView.kt`, `MainActivity.kt`; `StreakSummaryViewInstrumentedTest` (3/3), `GamificationG85InstrumentedTest` (Widget-Lifecycle/Refresh), `GamificationG86InstrumentedTest` (48-dp/TalkBack/Theme); **behoben/verifiziert**, kleine-Display-/Maximal-Font-Matrix nicht vollständig auf Hardware geprüft |
| AP4 Detailansicht/Abzeichen | Historische Serien, 28-Tage-Kalender, Rekorde, erfolgreiche Tage; Abzeichen 7…2000; bleiben nach Ende erhalten und korrigieren bei Datenkorrektur; keine Challenge-Abzeichen | `StreakDetailActivity.kt`, `StreakDomain.MILESTONES`; `StreakEngineTest`, `StreakG84RegressionTest`, `GamificationG84InstrumentedTest`, `GamificationG86InstrumentedTest`; **behoben/verifiziert** |
| AP5 Teilen | 1080×1350-Poster im PulseLibre-Design; Logo/Serienart/Tageszahl/Ziel/Zeitraum/Abzeichen/Rekord; nur lückenlose Serie mit festem Ziel als „Tage in Folge“; Alternativtexte bei Pause/variablen Zielen/rückwirkend/unbekannt; Sharesheet/FileProvider; keine privaten Zusatzdaten | `GamificationShareImage.kt`, `GamificationSharePlanner.kt`, `GamificationFormatting.kt`; `GamificationShareImageInstrumentedTest` (4/4), `GamificationSharePlannerTest` (`GamificationSharePlannerG86Test`), `GamificationG86InstrumentedTest`; PNGs `share_streak_*.png`; **behoben/verifiziert** |
| AP6 Architektur/Umsetzung | Bestehende ReadPorts/Tagesaggregationen statt UI-SQL/paralleler Formel; asynchron/begrenzt; Backup/Restore; Energielevel transparent deaktiviert; keine Hardware-/Produktivdatenaktion | `GamificationReadPort.kt`, `GamificationController.kt`, `StepGoalSettings.kt`, `docs/architecture/GAMIFICATION_DOMAIN.md`, `GAMIFICATION_G8_5_BENCHMARKS.md`; `GamificationG85*`; **behoben/verifiziert**; reale Hardware-/Energieaussage nicht Teil der Emulator-QA |

### #1381 – PulseLibre Challenges

| AP | Geprüfter Umfang | Beleg / Status |
| --- | --- | --- |
| AP1 Quellcodeprüfung/Regelwerk | Deklaratives versioniertes Regelmodell, stabile IDs, Sportart/-gruppe, alle Zielarten inkl. Mindestwerte/Einzelaktivität/aktive Tage/Sportarten/je Sportart, Zeitraum, Medaillen, Wiederholung, AND-Kombination, Validierung, Capability-Gates, unbekannte Daten nie Erfolg, keine UI-SQL/zweite Sporterkennung | `ChallengeModel.kt`, `ChallengeEngine.kt`, `ChallengeCatalog.kt`, `GamificationReadPort.kt`; `ChallengeCatalogTest`, `ChallengeEngineTest`, `ChallengeG82RegressionTest`, `ChallengeG83RegressionTest`, `GamificationG85RegressionTest`; **behoben/verifiziert** |
| AP2 Generator/Katalog | 120 konkrete Vorlagen als Daten; 108 freigeschaltet, 12 capability-deaktiviert mit Begründung; deterministischer regelbasierter Generator ohne Duplikate/ungültige Kombinationen; Test je Vorlage/Tier | `ChallengeCatalog.kt`, `ChallengeCatalogLocalization.kt`, `ChallengeGenerator.kt`; `ChallengeCatalogTest`, `ChallengeGeneratorTest`, `ChallengeCatalogLocalizationTest`, `GamificationG87QualityTest`; **behoben/verifiziert** (inhaltlicher Abgleich aller 120 Titel/Werte mit Ticket #1381; zwei Titel sind satzanfangsbedingt großgeschrieben: #100 „Je …“, #104 „Beide …“; Restgrenze: Generator-Freitexttitel in Erstellungssprache, s. Abschnitt 5) |
| AP3 Personalisierung | 28-Tage-Historie, unzureichende Historie konservativ (nur leicht/normal), ausreichende Historie alle Schwierigkeiten und Sport-Präferenz, deterministisch, keine automatische Teilnahme/Zielerhöhung; aktive kcal = Tageszähler | `SuggestionPlanner.kt`, `ChallengeGenerator.kt`, `GamificationController.requestSuggestions`; `SuggestionPlannerTest` (4/4), `ChallengeGeneratorTest`, `GamificationControllerInstrumentedTest.suggestions…`; **behoben/verifiziert** |
| AP4 Eigene Challenges | Zeitraum Tag/Wochenende/Woche/Monat/Quartal/Jahr/eigener Zeitraum, Sportarten, Messgrößen/Einheiten, mehrere AND-Teilziele, Vorschau/Validierung, Vorlagen speichern, wiederkehrende Instanzen mit eigenen Fenstern | `ChallengesActivity.kt` (`renderCustom`, `showGoalDialog`, `buildCustomRule`), `ChallengeInputUnits.kt`, `ChallengeSnapshots.accept`; `ChallengeG82RegressionTest`, `ChallengeEngineTest` (Wiederholung), `GamificationControllerInstrumentedTest.suggestionsCustomRules…`; **behoben/verifiziert**; UI-Dialoge nicht als vollständiger End-to-End-Klicktest automatisiert |
| AP5 UI/Lebenszyklus | Eigenständige Übersicht mit laufend/abgeschlossen/abgelaufen/abgebrochen/Vorschlägen/Katalog/Medaillen, Fortschritt je Teilziel, Restzeit, Medaille, mehrere Challenges, eine Aktivität für mehrere Challenges aber nicht doppelt je Regel, Kalender-/Zeitzonen-/DST-/Einheiten-/Dedup-Grenzen, keine fiktiven Erfolge, Light/Dark/TalkBack/Lokalisierung | `ChallengesActivity.kt`, `GamificationController.kt`, `GamificationFormatting.kt`, `ChallengeEngine.kt`; `GamificationG86InstrumentedTest`, `GamificationG87InstrumentedTest` (Touch/TalkBack), `GamificationG85InstrumentedTest` (Zonen/Specs), `GamificationScreensInstrumentedTest`, `GamificationG84/G85/G86`; **behoben/verifiziert** mit den in Abschnitt 5 genannten Restgrenzen |
| AP6 Medaillen/Teilen | Original-SVGs/medals.json erhalten, Android-Canvas-Renderer, Palettenoriginal, Schwellen vor Annahme sichtbar/eingefroren, 1080×1350-Poster mit Tier/Titel/Sport/Ergebnis/Zeitraum/Teilzielen, Sharesheet/Content-URI, keine Platzierung | `assets/challenges/*`, `ChallengeMedalRenderer.kt`, `MedalArtworkData.kt`, `GamificationShareImage.kt`, `ChallengesActivity`; `MedalArtworkDataTest` (4/4), `tools/test_challenge_medal_assets.py`, `GamificationShareImageInstrumentedTest`, `GamificationG86InstrumentedTest`, PNGs `share_challenge_*`; **behoben/verifiziert** |
| AP7 Persistenz/Performance | Versionierte lokale Persistenz (State v3, Legacy v1/v2), Backup/Restore und Reset-Semantik, deterministische Neubewertung nach Sync/Import/Korrektur/Löschung, Gerätewechsel/Duplikate, asynchron/begrenzte Abfragen, Cache-/Refresh-Invalidierung, mehrjährige Historie | `GamificationStore.kt`, `GamificationStateCodec.kt`, `AppSettingsBackup.kt`, `GamificationController.kt`, `DatabaseGamificationReadPort`; `GamificationG84InstrumentedTest`, `GamificationG85InstrumentedTest`, `GamificationG85RegressionTest`, `GamificationG85PerformanceTest`, `GamificationMappingG85BenchmarkTest`, `GamificationG87InstrumentedTest`, `StepGoalSettingsInstrumentedTest`, `AppSettingsBackupTest`; **behoben/verifiziert** (Reset-Abgrenzung zu Profil-Schrittziel-Historie und synthetische Performance-Grenzen beachten) |
| AP8 Akzeptanz/DoD | 120 Vorlagen getestet, Generator, AND/Mindestwerte/Einzelaktivität/Vielfalt, Duplikate/Mehrgeräte/parallele Challenges/Zeitgrenzen/DST/Schaltjahr/Importe/Korrekturen/Löschungen, eingefrorene Ziele, keine falschen Erfolge, Medaillen/Share/BACKUP/UI/A11y/Lokalisierung/Performance/CI | Alle oben genannten lokalen und CI-Tests; Screenshot-Artefakt; **behoben/verifiziert**; unabhängige Abnahme durch Review ausstehend |

## 4. Befundmatrix G8-01 bis G8-20

Status: **behoben/verifiziert** = Fix im Quellcode vorhanden, Regressionstest vorhanden und im lokalen/CI-Lauf
grün; **behoben mit Restgrenze** = Fix vorhanden, aber eine dokumentierte Einschränkung bleibt; **nicht
überprüfbar** = nicht im vorliegenden Code/Umfeld belegbar.

| Befund | Gegenstand | Status | Quellcodebeleg (Pfad/Funktion) | Regressionstest / Nachweis |
| --- | --- | --- | --- | --- |
| G8-01 | Historische Profil-Schrittziele werden nicht rückwirkend projiziert | behoben/verifiziert | `gamification/.../StepGoalHistory.kt` (`ProfileStepGoalHistory`); `app/.../StepGoalSettings.kt` (`history`, `recordProfileGoal`, Migration); `app/.../gamification/GamificationReadPort.kt` (`stepGoalsForDays`); `TrendCardView.kt`, `WeekSummary.kt`, `DayTimelineDialog.kt` | `StepGoalRegressionTest.profileStepGoalHistoryIsForwardOnlyValidatedAndRoundTrips`; `StepGoalSettingsInstrumentedTest` (3/3); `GamificationReadPortMappingInstrumentedTest.historicalProfileGoalChangesAreForwardOnlyAndNeverRetroactive`; `GamificationG87QualityTest.profileGoalHistoryMigrationNeverBackfillsOldDaysAndClearStaysForwardOnly` |
| G8-02 | Tagesvollständigkeit COMPLETE/PARTIAL/UNKNOWN/MISSING statt Null | behoben/verifiziert | `StreakDomain.kt` (`DayCompleteness`, `evaluateDay`, `normaliseDaily`); `SuggestionPlanner.kt` (`StreakDataMapper`); `GamificationReadPort.kt` (`stepsByDay`, `activeCaloriesByDay`, `activeMinutesByDay`) | `StepGoalRegressionTest.acceptanceBoundary12000Versus11999AndCompletenessStates`, `explicitMissingAndUnknownObservations…`; `GamificationReadPortMappingInstrumentedTest.classifiesCompletePartialMissingAndConflictingStepDays`; `StreakEngineTest.unknownDayIsNeitherSuccessNorZero…`, `partialPastDayBelowGoalIsUnknownNotFailure` |
| G8-03 | Dynamisches Schrittziel mit Obergrenze; festes Streak-Ziel unabhängig | behoben/verifiziert | `StreakDomain.kt` (`StepGoalPolicy.cappedDynamicGoal/effectiveDailyStepGoal`); `DashboardOverview.kt` (`applyLocalStepGoal`); `DayTimelineDialog.kt`; `StepGoalSettings.dynamicCap`; `GamificationSettingsDialog.kt` | `StepGoalRegressionTest.stepGoalPolicyKeepsPriorityAndCapsOnlyDynamicDeviceGoal`, `dynamicCapProfileHistoryAndFixedGoalRemainDistinct`; `DashboardOverviewTest` (G8.1-Fälle); `StepGoalSettingsInstrumentedTest.dynamicCapMigrates…`; `GamificationControllerInstrumentedTest.dynamicGoalCapFixedIndependence…` |
| G8-04 | Mindestanforderungen je Aktivität deklarativ und wirksam | behoben/verifiziert | `ChallengeModel.kt` (`GoalSpec` Mindestfelder, Validator); `ChallengeEngine.kt` (`evaluateGoal` Filter vor Wertung, `GoalProgress.hasUnknownData`); `ChallengeGenerator.kt`, `ChallengesActivity.kt` | `ChallengeG82RegressionTest.minimumDistancePerActivityRejectsSplitShortRuns…`, `minimumDurationAndDistanceApplyTogetherAndToTotals`, `generatorProducesMinimumRequirements…`; `ChallengeCatalogTest.everySupportedTemplateAcceptsAndReachesWithSyntheticData` |
| G8-05 | Einheitenumrechnung im Konfigurator (km/min/m/s) | behoben/verifiziert | `ChallengeInputUnits.kt`; `ChallengesActivity.kt` (`showGoalDialog` → `targetValue`, `minimumDurationSeconds`, `minimumDistanceMeters`); `GamificationFormatting.kt` Anzeige in km/Min | `ChallengeG82RegressionTest.configuratorInputUnitsUseBaseUnitsCorrectly`; `GamificationG86InstrumentedTest.preAcceptPreviewShowsConcreteGoalsMinimumsUnits…` |
| G8-06 | FIT-Aktivitätskalorien nicht als aktive Kalorien; Bewegungsdauer statt verstrichener Zeit | behoben/verifiziert | `ActivityCatalog.kt` (`BandSession`: elapsed/moving/calories getrennt); `ActivitiesReadPort.kt` (`groupBandSessions`); `ChallengeModel.kt`/`ChallengeEngine.kt` (täglich `active_calories`, movingSeconds); `GamificationReadPort.kt` | `BandSessionGroupingTest` (4/4); `ChallengeG83RegressionTest.movingDurationIsNotSubstitutedByElapsedTime`, `dailyActiveCaloriesUseFrozenLocalDaysAndIgnoreFutureDays`, `activeCaloriesChallengeUsesDailyCounterOnly…`; `GamificationReadPortMappingInstrumentedTest.mapsMovingDurationSourceIdentityAndNeverUsesSessionTotalCaloriesAsActive`; `GamificationAdapterTest.activeCaloriesUseRequestedZone…` |
| G8-07 | Geräte-/Quellidentität und Deduplizierung statt Startzeit-Dedup | behoben/verifiziert | `ActivitiesReadPort.kt` (provenienzbasierte Gruppierung `sourceSha256`/`recordOrdinal`); `ActivityCatalog.kt` (`sessionKey`, `merge`); `ActivityType.kt` (Session-/Legacy-Keys); `ChallengeEngine.kt` (`normaliseActivities` nur Quellidentität); `GamificationReadPort.kt` | `ChallengeG83RegressionTest.distinctActivitiesWithSameStartAndSportAreNotMerged`; `BandSessionGroupingTest.distinctSourcesWithIdenticalStartStaySeparate…`, `duplicateFieldsOfOneProvenanceSessionStayOneSession`; `ChallengeEngineTest.invalidAndDuplicateActivitiesAreIgnoredOrCountedOnce`; `GamificationG87QualityTest.sameSourceRecordIdReusedOnDifferentDays…` |
| G8-08 | Vollständige Streak-Historie statt 6-Jahres-Fenster; alte Rekorde/Abzeichen bleiben | behoben/verifiziert | `GamificationController.kt` (`STREAK_HISTORY_START = 1970-01-01`, Planfenster); `StreakDomain.kt` (`runs`, Meilensteine 7…2000); `StreakDomain.kt` (Round-Runs, Cursor) | `StreakG84RegressionTest.multiYearRecordAnd2000DayBadgeSurvive…`; `GamificationG84InstrumentedTest.multiYear2000DayRecordAndBadgesSurviveProcessRestartAndDataCorrection`; `GamificationG85RegressionTest.historyResolution…`/`GamificationPerformanceTest` |
| G8-09 | Explizit rückwirkendes festes Ziel ohne Verfälschung der Zielhistorie | behoben/verifiziert | `GamificationState.kt` (`retroactiveFixedGoals`); `StreakDomain.kt` (`RetroactiveGoalPolicy`, `retroactive`, `StreakGoalSource`); `GamificationStateCodec.kt` (v3); `StreakDetailActivity.kt` (Dialog/Aktion); `GamificationFormatting.kt`/`GamificationShareImage.kt` Kennzeichnung | `StreakG84RegressionTest.historicalGoalsAndExplicitRetroactiveFixedGoals…`, `retroactiveFixedGoalValidationAndPreferenceBoundary`, `sharePlanMarksRetroactive…`; `GamificationG84InstrumentedTest.explicitRetroactiveFixedGoalPersistsIsMarkedAndNeverRewritesGoalHistory`; `StreakSummaryViewInstrumentedTest` |
| G8-10 | Zukünftige Aktivitäten/Tage und NotStarted-Fenster nie als Erfolg | behoben/verifiziert | `ChallengeEngine.kt` (`prepare` Filter `startedAtMs <= nowEpochMs`, NotStarted/Medal-Gate, Tagesfenster `elapsedEndExclusive`); `ChallengeModel.kt` (`CalendarWindow` Halboffenheit) | `ChallengeG82RegressionTest.futureActivitiesStepsAndNotStartedWindowsNeverProduceSuccess`; `ChallengeEngineTest.statusTransitionsAndExpiry`, `timezoneAndLeapYearBoundaries…` |
| G8-11 | Medaillenschwellen erreichbar und für alle 120 Vorlagen korrekt | behoben/verifiziert | `ChallengeFeasibility.kt` (`check`, `capacity`, `ChallengeMedalPolicy.feasibleMedals`); `ChallengeCatalog.kt` (`rule` → `feasibleMedals`); `ChallengesActivity.kt` Custom-Konfigurator | `ChallengeCatalogTest.all120TemplatesHaveFeasibleThresholdsAndEveryOfferedTierIsReachable`, `boundedWindowTemplatesUseReachableMedalThresholds…`; `ChallengeG82RegressionTest.customLimitedWindowsGetReachableMedals…`; `GamificationG87QualityTest.bindingCatalogueCoversAll120Templates…` |
| G8-12 | Zeitzonen/DST/Reise: eingefrorene Snapshot-Zone; Tagesgrenzen | behoben/verifiziert | `GamificationController.kt` (Zonenpläne je Snapshot-/Gerätezone, `today`/`deviceToday`); `GamificationReadPort.kt` (Zone je Request, Tagesaggregation); `ChallengeEngine.kt` (Snapshot-Zone); `CalendarWindows` | `ChallengeG83RegressionTest.frozenZoneDecidesLocalDayAcrossTravelAndDst`; `ChallengeEngineTest.timezoneAndLeapYearBoundaries…`; `GamificationAdapterTest.stepsByDayUsesRequestedFrozenZoneAcrossTravelAndDstBoundaries`; `GamificationG85InstrumentedTest.scopedLoadsUseBoundedSpecs…` (2 Zonen) |
| G8-13 | Startseiten-Widget-Lifecycle (Detach/Reattach, Pending-Refresh, reliable Refresh) | behoben/verifiziert | `StreakSummaryView.kt` (Executor nullable, Generation/Pending, Handler-Cleanup); `MainActivity.kt` (`requestStreakSummaryRefresh`, 15s-Bündelung, Callbacks); G8.7-Zusatzfix Status-Header-`PersonalSettings.onSaved` (`MainActivity.kt:778-788`) | `GamificationG85InstrumentedTest.homeWidgetUpdatesAfterDetachReattachAndLateDataChange`, `refreshDuringInFlightLoadIsReplayedInsteadOfDropped`; `StreakSummaryViewInstrumentedTest` (3/3); Status-Header-Fix durch Code-Review/Compile belegt (kein separater UI-Klicktest) |
| G8-14 | Konkurrierende Schreibzugriffe/Lost Updates im Store und Backup-Restore | behoben/verifiziert | `GamificationStore.kt` (`LOCK`, `withLock`, `withGlobalLock`); `GamificationController.kt` (alle Mutationen unter Lock); `AppSettingsBackup.kt` (Restore-Lock); `GamificationStore` Chunks atomic | `GamificationG84InstrumentedTest.concurrentControllersSerializeReadModifyWriteWithoutLostUpdates`; `GamificationControllerInstrumentedTest.suggestionsCustomRulesCorruptionBackupChunksAndReset`; `GamificationG84InstrumentedTest.legacyV2ChunksAndOldBackupMigrateToV3WithoutLosingGoalsOrAchievements`; `GamificationG87InstrumentedTest.stateV2ChunksAndCombinedBackupRestore…` |
| G8-15 | Gezielte, begrenzte Abfragen und Beseitigung quadratischer Komplexität | behoben/verifiziert | `GamificationController.kt` (`loadHomeStreak/loadStreaks/loadChallenges`, `ZonePlan`); `GamificationReadPort.kt` (`GamificationReadSpec`, `DatabaseGamificationReadPort.readFor`, Mapping nur beobachtete Tage); `TrendCardReadPort.kt` (Flags); `ActivitiesReadPort.kt` (`readRange`); `StreakDomain.kt` (History-Cursor/Binärsuche), `ChallengeEngine.prepare/evaluatePrepared`, `GamificationSharePlanner` linear | `GamificationG85InstrumentedTest.scopedLoadsUseBoundedSpecsAndSkipUnneededSources`, `gamificationReadPortSkipsTrendQueryForActivityOnlyAndBoundsActivityRange`, `trendReadFlagsSkipUnrequestedMetricsAndDatabaseActivitiesHonorRange`; `GamificationG85RegressionTest` (4/4); `GamificationG85PerformanceTest`, `GamificationMappingG85BenchmarkTest`; Vorher/Nachher in `docs/architecture/GAMIFICATION_G8_5_BENCHMARKS.md` (JVM + API-35 `51931938104`/`51938272141`) |
| G8-16 | Vollständige Vorannahme-Anzeige (Ziele, Mindestwerte, Einheiten, Fenster, Medaillen) | behoben/verifiziert | `GamificationFormatting.kt` (`goalDetail`, `challengeGoalLines`, `challengeWindowText`, `challengeMedalThresholdLines`, `challengePreviewText`); `ChallengesActivity.kt` (Katalog-, Vorschlags-, Custom-Karten und scrollbarer Annahmedialog); `GamificationG87InstrumentedTest` | `GamificationG86InstrumentedTest.preAcceptPreviewShowsConcreteGoalsMinimumsUnitsWindowAndAllMedalThresholds`, `catalogCardShowsLocalizedDetailsBeforeAccept`, `largeFontScalePreviewKeepsAllGoalsMinimumsWindowAndMedals`; `GamificationG87InstrumentedTest.all120TemplatePreviewsAreCompleteInAllFourLanguages` |
| G8-17 | Vollständige Streak-Historie mit Start/Ende, aktueller/längster Serie | behoben/verifiziert | `StreakDetailActivity.kt` (Ranges, vollständige `evaluation.runs`-Liste, Tags aktuell/Rekord/Pause); `StreakDomain.kt` (`runs`, `currentRun`, `longestRun`, Pausen-Enddatum-Fix G8.7) | `GamificationG86InstrumentedTest.streakDetailShowsCompleteHistoryRangesAndShareActions`; `GamificationG87QualityTest.trailingRecoveryPauseDoesNotExtendRunEndDate…`; `StreakEngineTest.pauseIsNeutralNotSuccess…` |
| G8-18 | Teilen historischer Rekorde und erreichter Meilensteine | behoben/verifiziert | `GamificationSharePlanner.kt` (`planStreak(forceHistoricalRecord)`, `planMilestone`, `MilestoneSharePlan`); `GamificationFormatting.kt` (`streakShareContent`, `milestoneShareContent`); `StreakDetailActivity.kt` (`shareRecord`, `shareMilestone`) | `GamificationSharePlannerTest` (G8.6-Klasse `GamificationSharePlannerG86Test`: `forcedHistoricalRecordUsesLongestRunInsteadOfCurrentRun`, `milestonePlanUsesItsAchievementRunAndDate`, `milestonePlanCarriesRetroactiveAndPauseQualifiers`); `GamificationG86InstrumentedTest.streakDetailShows…`; `GamificationShareImageInstrumentedTest`; Screenshot `share_streak_historical_record_730_days.png`/`share_streak_milestone_365_days.png` |
| G8-19 | Konflikte gleichzeitig erzeugter Share-Bilder und Cache-Bereinigung | behoben/verifiziert | `GamificationShareImage.kt` (`createShareFile` UUID-Dateiname, Lock, `cleanupStaleShareFiles` 24h-Retention); `res/xml/share_paths.xml` eigener Cache-Pfad | `GamificationG86InstrumentedTest.concurrentShareImageFilesAreUniqueAndCleanupOnlyDeletesStaleEntries` (im Lauf `51943615706` bestanden, im Neulauf `51945485701` grün); `GamificationShareImageInstrumentedTest` |
| G8-20 | Alle 120 Challenge-Titel/Beschreibungen in DE/EN/ES/FR vollständig | behoben/verifiziert (Restgrenze) | `ChallengeCatalogLocalization.kt` (120 Titel je EN/ES/FR, 12 Kategorien, Periodenlabels, Beschreibungen); `GamificationFormatting.kt` (`challengeTitle/Description/Category`); `ChallengesActivity.kt`/`StreakDetailActivity.kt` (`AppLanguageSettings.wrap`) | `ChallengeCatalogLocalizationTest` (4/4: 120×4, Kategorien, Perioden, DE≠EN/ES/FR); `GamificationG86InstrumentedTest.interpolatedPreviewIsLocalizedInAllFourLanguages`; `GamificationG87InstrumentedTest.all120TemplatePreviewsAreCompleteInAllFourLanguages`; `StringResourcesParityTest` (alle Keys/Platzhalter/4 Sprachen). Restgrenze: dynamisch generierte Vorschlagstitel und selbst eingegebene eigene Titel werden in der Erstellungs-/Benutzersprache gespeichert; Datumsausgabe bleibt `dd.MM.yyyy`. |

### Zusätzliche G8.7-Befunde/Fixes

| ID | Befund | Status | Beleg / Fix |
| --- | --- | --- | --- |
| G8.7-A | G8.6-Targeted-Test `51943615706` scheiterte an `catalogCardShowsLocalizedDetailsBeforeAccept` (`localized title missing`), weil der Test die App-Sprache nicht deterministisch setzte und die Erwartung am ungesetzten Basis-Context bildete. Produktcode war korrekt. | behoben/verifiziert | Commit `81d69449` (Test-Fixture setzt `app_appearance.language=de` und nutzt passenden `deContext`; hinzugefügte Fehlermeldung mit erwartetem Text); Neulauf `51945485701`: **7/0/0/0** |
| G8.7-B | Status-Header-Einstellungen (`PersonalSettings.show` im `MainStatusViewController`) riefen nach Speichern weder `dashboardRefresh` noch `requestStreakSummaryRefresh(force=true)` auf; Änderungen an Profil-Schrittziel/Dynamik-Obergrenze konnten die Startseiten-Übersicht/Serienkarte bis zum nächsten Poll verzögert lassen. | behoben | `MainActivity.kt` (`onSettingsRequested.onSaved` ergänzt um `dashboardRefresh?.invoke()` und `requestStreakSummaryRefresh(force=true)`) in `d2bf35a64d7ca6cf113c26dfe453d8660de9ca11`; durch Compile/Unit/CI und bestehende Widget-Refresh-Tests flankiert; kein separater End-to-End-UI-Klicktest |
| G8.7-C | `StreakEngine.buildRuns` ließ bei einer freiwilligen Pause am Serienende `endInclusive` auf den Pausentag laufen (Diskrepanz zu `currentRun`, Share-Zeitraum); `normaliseDaily` deduplizierte bei nicht-leerer `sourceRecordId` ohne Tagesanteil und konnte eine am selben Tag wiederverwendete Tages-ID über Tagesgrenzen hinweg verwerfen. | behoben/verifiziert | `gamification/.../StreakDomain.kt` (`flush` nutzt letzten erfolgreichen Tag; Dedup-Key enthält `day`); Tests `GamificationG87QualityTest.trailingRecoveryPauseDoesNotExtendRunEndDate…`, `sameSourceRecordIdReusedOnDifferentDays…` |
| G8.7-D | Screenshot-Export war nach Test-Ende nicht auslesbar (App-Paket für `run-as` nicht mehr verfügbar); Screenshot-Test wartete nicht explizit auf Layout und renderte Share-Karten außerhalb des Main-Threads. | behoben/verifiziert | Commit `81d69449` (`waitForLaidOut`, `renderOnMain`, robuste Capture; Tar-/`ls`/`cat`-Fallback, Pflicht-PNG-Prüfung) + `fc4fa1d4` (zusätzliche Veröffentlichung als PNG/Manifest über `MediaStore.Downloads` nach `/sdcard/Download/PulseLibreGamificationScreenshots` und `adb pull`); Targeted-Lauf `51948231785` bewies Test grün/XML 1/0/0/0, aber Export leer; Neulauf `51951066127`: **success**, XML 1/0/0/0, 13 PNGs + Manifest im Artefakt `17913921279` |

## 5. Offene, nicht behobene oder nicht überprüfbare Punkte

- **Unabhängige Endabnahme:** Dieser Bericht ist QA/Selbstprüfung. Die endgültige Abnahme erfolgt durch den
  unabhängigen Review; Tickets #1379/#1381 bleiben offen, es wurden keine Tickets geschlossen.
- **Kein Merge in `main`:** G8.1–G8.7 bleiben als PR-Stapel offen. Der Merge-Test gegen `main` (`a0b5ba78`) zeigt
  einen trivialen Allowlist-Konflikt in `.github/scripts/run-android-instrumentation.sh`, der bei der späteren
  Integration aufgelöst werden muss.
- **Restlokalisierung (nicht G8-20):** Die 120 Katalogvorlagen sind vollständig in DE/EN/ES/FR lokalisiert.
  Dynamisch generierte Vorschlagstitel (`ChallengeGenerator`), benutzerdefinierte eigene Titel und einige
  gespeicherte Freitexte bleiben in der Erstellungs-/Nutzersprache; `GamificationFormatting.formatDate` nutzt
  weiterhin das feste Muster `dd.MM.yyyy`. Das ist als Restgrenze dokumentiert, nicht als Fehler der 120
  Katalogtitel.
- **Reset-Grenze:** „Gamification zurücksetzen“ löscht den `gamification`-Store (Challenges, eigene Vorlagen,
  Streak-Zielhistorie, Pausen, rückwirkendes Ziel, Vorschlagszähler). Die separate Profil-Schrittziel-Historie
  (`step_goals`, auch für die normale App-Schrittzielanzeige genutzt) wird nur beim Löschen des Profils entfernt.
  Dies ist in der Benutzerdokumentation als Abgrenzung zu verstehen; kein Datenverlust von Messdaten.
- **Energielevel-Serie und 12 Capability-Vorlagen:** Energielevel-Streaks bleiben mangels belastbarer
  historischer Auswertung deaktiviert (keine neue Formel); die Vorlagen 51–59, 89, 93, 97 bleiben sichtbar, aber
  capability-deaktiviert. Beides ist explizit gewollt/dokumentiert.
- **Emulator-/Synthetikgrenze:** Alle Android-Instrumentierungsbelege stammen vom API-35-Emulator mit
  synthetischen Daten (ausgenommen bestehende Emulator-Setups). Keine physische Hardware, kein reales CLOUD-Gerät,
  keine Produktivdatenbank, keine Akku-/Energie-/Render-Frame-Behauptung. Es wurde kein lokaler Emulator genutzt
  (Server ohne KVM).
- **Nicht direkt automatisierter UI-Klicktest:** Der G8.7-Fix am Status-Header-Einstellungs-Callback
  (`MainActivity.onSettingsRequested.onSaved`) ist durch Quellcodeänderung, Compile und die bestehenden
  Widget-/Settings-Tests belegt; ein separater End-to-End-Test, der den gesamten Klickpfad
  Status-Header → PersonalSettings → Speichern → sichtbare Serienkarte prüft, existiert nicht. Die
  Kern-Widget-Aktualisierung ist durch `GamificationG85InstrumentedTest` abgedeckt.
- **Datumsformat/Accessibility-Restprüfung:** 48-dp-/TalkBack-Prüfungen decken die Gamification-Aktivitäten,
  zentrale Karten/Buttons und die Hauptansichten ab; Schriftgröße 1,3× wurde für die vollständige
  Preview-/Formatierungsausgabe geprüft, nicht als vollständiger Screenshot-Durchlauf aller Dialoge. Eine
  systemweite TalkBack-/Font-Scale-Matrix auf einem echten Gerät ist nicht Teil dieser Emulator-QA.

## 6. Reproduktion und Evidenz

``bash
# JVM/Unit/Android-Testkompilierung (JDK 21, Gradle 9.6.0, Android SDK 37)
gradle :gamification:test :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin
python3 -m unittest discover -s tools -p 'test_*.py'

# API-35-Targeted (CLOUD)
gh workflow run android.yml --repo jochenkunkel/pulselibre \
  --ref <sha-oder-branch> -f run_environment=CLOUD -f test_scope=QUICK \
  -f instrumentation_class=de.pulselibre.gamification.GamificationG87InstrumentedTest

# API-35-FULL (CLOUD)
gh workflow run android.yml --repo jochenkunkel/pulselibre \
  --ref <sha-oder-branch> -f run_environment=CLOUD -f test_scope=FULL -f instrumentation_class=ALL
``

Alle Testdaten sind synthetisch. Die vollständige Test-/Benchmarkdokumentation liegt in
`docs/architecture/GAMIFICATION_DOMAIN.md`, `docs/architecture/GAMIFICATION_G8_3_CONFLICT.md` und
`docs/architecture/GAMIFICATION_G8_5_BENCHMARKS.md`; Benutzerhinweise in `docs/product/user/GAMIFICATION.md`.
