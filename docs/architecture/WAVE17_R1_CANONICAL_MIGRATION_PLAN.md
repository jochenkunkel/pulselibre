# Welle 17 Vorbereitung: R1-Event-zu-kanonischer-Migrations- und Rollback-Plan (nur Planung)

**Status:** reine Vorbereitung/Planungsdokument; **Welle 17 nicht ausgeführt**. Keine produktive CIRQA-Umschaltung,
keine Änderung am R1-Recorder, keine Schema-/Backup-Versionsänderung, keine destruktive Migration, keine
Produktionsdaten-/Hardware-/Release-Aktion. Alle Vorschläge mit `DECISION_REQUEST` benötigen ausdrückliche
Owner-Freigabe.

## 1. Inventar: bestehende R1-Event-Reader und Konsumenten (`events`-Tabelle)

Stand: finaler Welle-16A-Main `61d33891ea2c25acdf22bdb77fb61f277735c599`; alle Pfade in
`app/src/main/java/de/pulselibre/`.

| Reader / Konsument | Datei/Funktion | Gelesene Events/Projektion | Aktueller Konsument / Auswirkung bei Cutover |
|---|---|---|---|
| `CirqaDashboardReader` | `CirqaDashboardReader.kt` (`read`, `readCanonical`), `DashboardSummaryReadPort`/`DatabaseDashboardSummaryReadPort` | Dashboard-Latest je Service 6/7/8/10/12/13/19/20/21, Service-7-Tagesfenster, Service-8-Energie, optional `events`-Zählung | `MainActivity.readDashboard`, `MainDashboardPollingController`, Dashboard-UI; Default CIRQA-Pfad. Kanonischer Reader existiert bereits für explizite Geräteauswahl. |
| `DashboardPollingReadPort`/`DatabaseDashboardPollingReadPort` | `DashboardPollingReadPort.kt`, `CirqaDatabase.latestEventId()` | `MAX(id)`/`latestDeviceStatusReceivedAtMs` für 1-s-Polling | `MainActivity` langlebiger `pollDatabase`-Helper; Polling-Auslöser. |
| `CirqaHistoryReader`/`DatabaseHistoryReadPort` | `CirqaHistoryReader.kt`, `HistoryReadPort.kt` | Ruft `UnifiedMeasurements.refreshForRead()`, Live-/FIT-/Rollup-Query, `DatabaseHistoryReadPort.readCanonicalDevice` als Alternativpfad | `MainActivity` History-UI; Default CIRQA liest Live-Events/Unified, ausgewähltes Gerät liest nur `observations`/Generic. |
| `UnifiedMeasurements` | `UnifiedMeasurements.kt` (`refreshForRead`, `points`, `records`, `dailySummary`, `historyChartSeries`, `historyMetricCount`, `unusableLiveEvents`, `restingPulseCandidates`, …) | `events.payload_json` → `unified_measurements` (LIVE-Projektion), inkl. Service-Felder via `LiveReadingFields`; Rohzeilen für History/Export/Sport/Science | History, Trend, Sport-Fallback, Export, Sleep-/Night-Projektionen, `DatabaseHistoryReadPort`, `DatabaseUnifiedExportReadPort`, `DatabaseTrendCardReadPort` (teilweise). |
| `DatabaseDailyValueReadPort` | `DatabaseDailyValueReadPort.kt` (`readEvents`, `readEventsForNestedWindows`) | `events WHERE kind='reading' AND service=? AND payload_json LIKE ?` | `DatabaseTrendCardReadPort` Legacy-Pfad (RESTING_PULSE, STEPS) und Daily-Value-Konsumenten. |
| `DatabaseDashboardDayReadPort` | `DatabaseDashboardDayReadPort.kt` | `events.payload_json` für Tagesdetail/Histogramme | `DashboardDayReader` / `DatabaseDayTimeline…`-nahe Tagesansichten. |
| `DatabaseTrendCardReadPort` (Legacy-Zweig) | `TrendCardReadPort.kt` (`read` ohne Geräteauswahl) | `DatabaseDailyValueReadPort` (R1 Events), `UnifiedMeasurements.points(BAND,"stress")`, `MonitoringDailyTotals.readActiveCalories` (FIT), direkte `observations`-Query für moderate/vigorous | Trendkarte; Shadow-Befund: Live-Stress/Intensität werden im Legacy-Trend nicht aus R1 Events gespeist; `active_calories` vs `calories_active_live` offen. |
| `DatabaseSportRecognitionSignalsReadPort` | `activities/DatabaseSportRecognitionSignalsReadPort.kt` | `UnifiedMeasurements` `BAND`/`LIVE`/`steps` (Events) | Sport-Erkennung; kanonischer Alternativpfad `HistoricalObservationSportSignalsReadPort` mit expliziter Geräteauswahl. |
| `DatabaseUnifiedExportReadPort`/`RawDataExport` | `UnifiedExportReadPort.kt`, `RawDataExport.kt`, `DatabaseBackup`-Exportteile | `legacyLines` (LocalReadingStore), `UnifiedMeasurements.records`, Live-Rollups/Compact-Export | Export-Activity/CSV; CSV-Header und Feldnamen sind öffentlicher Vertrag (`device_id,metric,measured_at_utc,measured_at_epoch_ms,value,unit,sample_id,received_at_utc`). |
| `NightOxygenEventReadPort` | `NightOxygenEventReadPort.kt` | `events.payload_json` Service 19, Zeitfenster | Night-Oxygen-/Schlafauswertung; keine Sleep-Stages aus R1-Realtime. |
| `WearableStatusReadPort` | `WearableStatusReadPort.kt` | `events.payload_json` Service 21 (Respiration) und 6 (letzter gültiger Puls), JSON-Felder | Wearable-Status/Kachel/Diagnose. |
| `DeviceStatsReadPort` | `DeviceStatsReadPort.kt` | `events` Service-/Zeitstats, Session-/Reconnect-Kinds, Gesamt-Eventzahl | Geräteübersicht/Statistik. |
| `DatabaseDiagnosticsReadPort` → `DatabaseSqliteDiagnosticsReadPort` | `DatabaseDiagnosticsReadPort.kt` | Tabellenwhitelist inkl. `events`, `observations`, `fit_*`; `quick_check` | Diagnose-/Support-Export, read-only. |
| `DatabaseDashboardSummaryReadPort`/`DashboardSummaryReadPort` | `DashboardSummaryReadPort.kt` | Default: Latest-/Window-Events + Energie aus `events`; Selected: kanonische `observations` | Dashboard/Energie; Consumer siehe Dashboard. |
| `LiveRollups` | `LiveRollups.kt` (`liveCutoff`, `forDisplay`, `ensureRollups` etc.) | `events` Live-Payloads → kompakte Rollups | Trend/History/Export/Retention; Löschung/Compaction von Live-Rows. |
| `ObservationRollups` | `ObservationRollups.kt` (History-/Export-`forDisplay`, Rollup-Persistenz) | liest `observations`/Rollups (nicht R1-Events), aber Teil derselben Export-/History-Pipeline | History/Export/Retention; bei Cutover gemeinsam mit `LiveRollups` prüfen. |
| `LiveRetentionProtection`/`CirqaDatabase` Maintenance | `LiveRetentionProtection.kt`, `CirqaDatabase.kt` (`latestEventId`, `eventCount`, `eventBytes`, `readingLines`, `allLines`, `legacyLines`, `storage_migrations`) | Retention-/Cleanup-Entscheidungen auf `events`, Eventzählung/-export/-backup | Retention, Backup, Reset, Test-/Datenbankdiagnose. |
| `DatabaseBackup` | `DatabaseBackup.kt` (Export-/Restore-/Reset-/Journalpfade) | sichert `events` als JSONL, zählt Event-/Reading-Zeilen, restauriert `events` in bestehende Tabelle; v22 enthält zusätzlich `canonical_*`/FIT/generic | Backup/Restore/Reset; alte Builds lesen v22 nicht; v20/v21/v22-Kompatibilität dokumentiert. |
| `CirqaTestLaboratoryActivity`/Test-/Diagnoseinstrumente | `CirqaTestLaboratoryActivity.kt`, `CirqaLocalLog.kt` (`reading`, `append`, `lines`, `sizeBytes`) | synthetische/Test-Reads und `eventCount`/`eventBytes`, `CirqaLocalLog.append` | Nicht produktiver Fachpfad, aber Test-/Diagnosewerkzeuge müssen bei Writer-Wechsel angepasst/gespiegelt werden. |

**Nicht Teil des R1-Event-Inventars:** FIT-Historie (`FitObservationCommitter`/`fit_sources`/`fit_observation_provenance`/
`fit_generation_*`) bleibt im bestehenden FIT-Pfad; `DatabaseFitHistoryReadPort.readTyped` bleibt FIT-only.
`WearableCanonicalIntegration`/`DatabaseCanonicalObservationStore` sind der separate kanonische Pfad;
`GenericObservationProvenance`/Migration v22 bleiben wie in Welle 16A.

## 2. Exklusiver Schreibpfad statt Doppelschreibung

- **Grundregel:** Jedes reale CIRQA-Realtime-Ereignis wird in genau einem autoritativen Schreibpfad persistiert:
  entweder R1-`events` (Altmodus) **oder** kanonisch (`observations` + `generic_observation_provenance`, neuer Modus).
  Kein paralleles Schreiben beider Pfade für dasselbe Ereignis, keine Shadow-Doppelschreibung in Produktion; Shadow-
  Parität bleibt isoliert/synthetisch (Welle 16B Quest 4).
- **Writer-Ownership:** Der bestehende R1-Recorder (`CirqaContinuousRecordingService`/`CirqaDatabaseEventLineStore`/
  `BoundedLiveWriteQueue`) bleibt zunächst unverändert. Ein späterer Cutover würde einen expliziten, exklusiven
  Writer-Modus mit einem einzigen Eigentümer benötigen; der jeweils andere Pfad muss vor jedem append ablehnen
  (nicht nur per UI-Flag), damit Crash/Retry/Race keine Doppelschreibung erzeugen.
- **Mode-/Epoch-Zustand:** Ein Feature-Flag allein ist **kein** ausreichendes Rollback- oder Cutover-Konzept. Erforderlich
  ist ein dauerhaft persistierter, atomar geschriebener Writer-Modus mit Epoch/Session-Kennung, der vor dem ersten Write
  bestätigt ist und von jedem Writer vor jedem append geprüft wird. Wo dieser Zustand ohne neue Schema-/Backup-Version
  persistiert wird (z. B. bestehende Prefs/DB-Metadaten), ist eine neue Owner-Entscheidung; keine versteckte Schemaänderung.
- **Startup-Recovery:** Ein Prozessstart mit unklarem/teilweise geschriebenem Modus muss fail-closed sein (kein Writer
  startet automatisch, keine stillen Drops, Nutzer-/Diagnosehinweis). Ein Moduswechsel darf nur bei quiesziertem Recorder
  (Queue gedraint, Lease/Writer geschlossen) und nach bestätigter Persistenz erfolgen.

## 3. Umschaltstrategie (nur Plan; nicht ausführen)

1. **Entscheidungs-Gate:** Owner muss Zeitbasis (Empfangszeit nur explizit als solche oder Gerätezeit + Nachweis),
   Sample-ID-Regel, Mapping-Matrix inkl. `calories_active_live`/Konsumenten-Key, Geräte-ID/Default und Rollback-Modell
   freigeben (siehe Welle 16B Q2/Q3-Dokument `WAVE16B_CIRQA_MAPPING_TIME_IDENTITY.md`).
2. **Shadow-Nachweis:** Synthetische Golden-/Shadow-Parität (Quest 4) plus gezielte API-35- und FULL-Läufe auf exaktem
   Head; alle Differenzen (Dashboard/RESTING-Latest, aktive Kalorien, Trend-Stress/Intensität, Export-Feldnamen/Unit-
   Alias) sind entweder behoben oder vom Owner als akzeptierte Änderung dokumentiert.
3. **Vor-Cutover-Freeze:** Keine neuen Messdaten in Produktionsdatenbank während des Fensters; Quieszenz/Writer-Lease
   beenden, Queue drainieren, physischen Store schließen, Backup/Before-Image verifizieren (bestehende Restore-/
   Quieszenz-Mechanik beibehalten). Keine Produktionsdatenbank-Experimente ohne gesonderte Freigabe.
4. **Modus aktivieren:** Persistierten Writer-Modus atomar auf kanonisch setzen und verifizieren; alter R1-Writer bleibt
   gesperrt (kein Doppelwrite). Einziger aktiver Writer ist der kanonische Pfad; R1-Event-Reader bleiben im Altmodus
   verfügbar, werden im kanonischen Modus aber nicht mehr mit neuen Live-Events versorgt.
5. **Kanonischer Live-Pfad:** CIRQA-Realtime → freigegebenes Mapping → `CanonicalObservationRecord` (inkl. entschiedener
   Zeitbasis/Sample-ID) → `WearableCanonicalSession`/`DatabaseCanonicalObservationStore.appendOne` (Einzel-Autocommit) mit
   Queue-Ack erst nach bestätigter Persistenz. Keine Batch-Transaktion im Recorder, keine Retry-/Timeout-Erhöhung, keine
   stillen Drops; `PersistenceUncertain` wird nie als Erfolg bestätigt.
6. **Reader-Umstellung:** Gestufte Umstellung der Inventar-Consumer auf kanonische Ports/Reader, jeweils golden-/paritäts-
   geprüft, mit Default `CanonicalDeviceSelection.CirqaDefault` weiterhin kompatibel (explizite Auswahl für kanonische
   Gerätedaten; kein automatisches Mischen von CIRQA-Events und kanonischen Zeilen). R1-Reader bleiben für Alt-Events
   lesbar, bis die Historie-Entscheidung (Abschnitt 4) abgeschlossen ist.
7. **Nachbeobachtung:** Fehler-/Latenz-/Queue-/WAL-/Speicher-Metriken, Support-Diagnose, Backup-/Restore-Proben in
   isolierter Umgebung; bei Verletzung der Abnahmebudgets oder fachlicher Abweichung Abbruch nach Abschnitt 6.

## 4. Behandlung historischer R1-Events und Datenverfügbarkeit nach Rollback

- **H1 – Alt-Events unangetastet lassen (empfohlener Ausgangspunkt):** Bestehende `events`-Zeilen bleiben unverändert
  in der DB/dem Backup und für Alt-Reader/Rollback lesbar. Keine automatische Konvertierung, kein Löschen, keine
  Umschreibung. Neue kanonische Zeilen werden nach Cutover separat gespeichert. Retention/Compaction darf Alt-Events
  nicht entfernen, solange sie einzige Quelle historischer R1-Daten sind.
- **H2 – Einmalige genehmigte Kopie/Konvertierung:** Nur als eigenes, ausdrücklich freigegebenes Migrationsprojekt mit
  Zeitbasis-/ID-Entscheidung, Validierung, Paritätsnachweis, Backup/Before-Image und Abbruchkriterien. Fehlende
  Gerätezeit/Event-ID dürfen dabei nicht erfunden werden; unbekannte/optionale Werte bleiben null/fehlend. Nicht Teil von
  16B/17-Vorbereitung.
- **Rollback-Verfügbarkeit neuer kanonischer Daten:** Nach einem Rollback auf Altmodus bleiben neu geschriebene kanonische
  Zeilen in `observations`/`generic_observation_provenance` (und im v22-Backup) erhalten, werden aber von Alt-Readern
  nicht angezeigt, solange diese ausschließlich `events` lesen. Ein Rollback innerhalb desselben Builds kann optional
  eine explizite kanonische Lesefallback-Ansicht behalten; ein Downgrade auf alte Builds kann kanonische Zeilen nicht
  darstellen (dokumentierte Grenze). Sie dürfen weder still gelöscht noch in R1-Events zurückgeschrieben werden, ohne
  dass ein verlustfreier, freigegebener Konverter existiert. Der Rollback-Plan muss vorab entscheiden, ob neue kanonische
  Daten nach Rollback (a) unzugänglich aber erhalten, (b) über eine aktuelle-Build-Lesefallback-Ansicht verfügbar oder
  (c) nur nach erneutem Upgrade verfügbar sind.

## 5. Geräteidentität und CIRQA-Default

- `CanonicalDeviceSelection.CirqaDefault` bleibt der unveränderte Standardpfad; keine automatische Vermischung von
  CIRQA-Events/FIT und kanonischen Generic-Zeilen.
- Der reale CIRQA-Adapter nutzt heute eine feste Geräte-ID (`cirqa-primary`) und keine stabile Event-ID/privilegierte
  Zeitbasis. Vor einer Produktivumschaltung muss der Owner die Abbildung auf stabile Geräteidentitäten (inkl. Reconnect/
  Gerätewechsel/Mehrgerätebetrieb) und die Default-Auswahl festlegen. Bis dahin bleibt die Geräteauswahl non-portable;
  portable Konfiguration/Modelle bleiben im Backup; nach Restore ist eine explizite Auswahl nötig.
- FIT-Provenienz und Generic-Provenienz bleiben getrennte Tabellen/Namensräume; FIT-Sample-IDs dürfen nicht von
  generic IDs überschrieben werden (`fit_sample_id_overlap`/`Invalid`). Keine neuen Gerätefähigkeiten erfinden.

## 6. Ack, Queue, WriteGate, Recovery und Lease (unverändert zu erhaltende Verträge)

- **R1 heute:** Einzel-Autocommit pro Event unter fairer `CirqaSqliteWriteGate`; Queue begrenzt; Ack an Aufrufer erst
  nach bestätigter Persistenz; Fehler/Overflow explizit; physischer Close fail-closed; Recovery-Gate/Session-Marker
  blockiert Auto-Start bis zur verifizierten Lease-/Store-Initialisierung.
- **Kanonischer Pfad:** Live `appendOne` bleibt Einzel-Autocommit (mit Provenienz gemeinsamer Commit), History bleibt
  atomare Transaktion; `DatabaseCanonicalObservationStore` nutzt den lifecycle-eigenen Helper aus 16B Q1. Ack nur nach
  bestätigtem `Inserted`/`IdenticalDuplicate`-Erfolg; `StorageFailure`/`PersistenceUncertain`/`Invalid`/`IdentityConflict`
  sind kein Erfolg. Keine Erhöhung von Queue-/Retry-/Timeout-Grenzen; keine stillen Drops; kein Doppelwrite-Fallback bei
  Fehler. Lease-Release erst nach Queue-Drain und physischem Close; Close-Fehler halten Lease/Gate fail-closed.
- **Lock-Reihenfolge:** gemäß 16A/16B Q1: Writer-Lease/Exklusivität → Queue-Monitor nur Admission/Snapshot, Callbacks
  außerhalb → Live-Store-Lock/Lifecycle-Lock → fairer WriteGate → Helper-/DB-Monitor → SQLite. Keine Callback-/Queue-
  Sperre während SQLite/WriteGate; `close()` hält den Lifecycle-Lock nicht während des physischen Close.
- **Fehlerfälle/Abbruch:** Modus-Persistenzfehler → alter Pfad/kein Start; Queue-Überlauf → explizites Reject;
  Schreibfehler/Commit-Unsicherheit → kein Ack, FehlerDiagnose/Recovery-Gate, Stop fail-closed; Close-/Helper-Fehler →
  `FAILED`, keine Lease-Freigabe; Prozess-Kill zwischen Drain und Moduswechsel → Startup fail-closed, kein Doppelwriter;
  Restore/Reset während aktiver Session → Quieszenz/Lease verweigert, kein Zustandswechsel; FIT-Overlap/Duplikat →
  typisiert, kein Überschreiben. Ein Abbruch vor dem ersten kanonischen Write kann zum Altmodus zurückkehren, ohne Daten
  zu verlieren; nach dem ersten kanonischen Write gelten die Rollback-Regeln aus Abschnitt 4.

## 7. Backup/Restore, Retention und Langzeitverdichtung

- **Backup/Restore:** Bestehendes v22 sichert R1-Events, kanonische `observations`/`generic_observation_provenance`, FIT
  und portable Konfiguration; kein neues Backup-Format in 16B/17-Vorbereitung. Restore muss vor Quieszenz/Writer-Start
  abgeschlossen sein; Modus/Epoch muss konsistent gesetzt oder fail-closed zurückgesetzt werden. Alte Builds können v22
  nicht lesen; Rollback-Binary-Grenze dokumentieren. Paritätstests: v20/v21/v22, Alt-Events + neue kanonische Zeilen
  gleichzeitig, keine Waisen, keine Doppel-Importe, Geräteauswahl non-portable.
- **Retention/Compaction:** Bestehende R1-Retention/LiveRollups/ObservationRollups bleiben im Altmodus unverändert. Im
  kanonischen Modus müssen Alterungs-/Kompressionsregeln für `observations`/Rollups dieselbe Aufbewahrungshistorie und
  Exportfähigkeit garantieren wie zuvor; Alt-Events dürfen nicht gelöscht werden, bevor ihre einzige Quelle gesichert/
  abgelöst ist. Keine neue Retention-Dauer oder Rollup-Semantik ohne Owner-Freigabe; Verdichtung darf keine Rohdaten
  still verlieren und muss Backup/Restore/Export golden-parität erhalten.
- **Langzeitverdichtung:** Für neue kanonische Metriken (Tageszähler vs. Gauge, siehe Mapping-Matrix) sind Aggregations-
  regeln aus `MetricCatalog` (LAST_VALUE_PER_BUCKET vs. MEAN_MIN_MAX) zu verwenden; Tageswechsel/Reset und fehlende
  optionale Werte dürfen nicht zu erfundenen 0/null-Ersatzwerten führen. Eigene Entscheidung für neue Verdichtungsfenster.

## 8. Export-Parität

- Aktueller Export (`RawDataExport`/`DatabaseUnifiedExportReadPort`) hat festen CSV-Header und leitet Live-Felder über
  `LiveReadingFields`/`UnifiedMeasurements` ab; Welle-16B-Shadow zeigt konkret: Legacy-Metriknamen (`bpm`, `resting_bpm`,
  `goal`, `total`, `active`, `moderate`, `vigorous`, `spo2_percent`, `breaths_per_min`) unterscheiden sich von kanonischen
  Keys (`heart_rate`, `resting_heart_rate`, `step_goal`, `calories_total`, `calories_active_live`,
  `moderate_activity_minutes`, `vigorous_activity_minutes`, `spo2`, `respiration`), SpO₂-Einheit `%` vs. `percent`-Alias,
  `calories_active_live` hat noch keinen passenden Dashboard-/Energy-Konsumenten (`active_calories`).
- Vor Cutover muss eine **eindeutige Export-Projektion** (Metric-Namen, Einheiten, Sample-ID-/Geräte-Semantik, Reihenfolge,
  Dedup) entschieden und golden-getestet werden; keine doppelte Ausgabe desselben Events, keine stillen CSV-Vertrags-
  brüche, keine erfundenen Sample-IDs. Backup-JSONL (v22) und CSV-Export sind getrennte Verträge und beide zu prüfen.

## 9. Performance-/Energie- und Speicherabnahme

- Vor Produktivfreigabe sind auf exaktem finalem Kandidaten-Head mindestens: Live-Latenz p50/p95/p99/max, Queue-Wartezeit/
  Auslastung/Overflow, Helper-Open-/Close-Zahlen, WAL-/DB-Größe, CPU/PSS/Heap/GC und Schreibdauer bei realistischer
  Mischlast (inkl. Historie/Backup/Retention) zu messen; die 16B-Q1-Benchmarks und 16A-History-/Live-Messungen liefern
  die Vergleichsbasis (synthetisch, keine reale Batterieabnahme).
- Reale Energie-/Hardwareabnahme (S8/AP06.07) bleibt gesperrt bis Owner-Freigabe + exklusive Geräte-Lease; keine
  Batterie-/Energiebehauptung aus Emulator-/Heap-Messungen. Schwellenwerte/Abbruchbudgets sind vor Cutover mit dem Owner
  zu vereinbaren; Überschreitung oder #1341-Feldrisiko → kein Cutover.

## 10. Abbruch-/Abnahmegates und erforderliche Owner-Freigaben

**Harte Abbruchbedingungen vor/nach Cutover:** Mapping-/Golden-Differenz ungeklärt; Zeitbasis/Sample-ID nicht entschieden;
FIT-Overlap/Doppel-ID; Doppelschreibung oder unklarer Writer-Modus; Ack ohne Persistenz/`PersistenceUncertain` als Erfolg;
Queue-/Retry-/Timeout-Erhöhung oder stille Drops; Lease-/Gate-/Close-Fail-Closed verletzt; Backup-/Restore-Parität
gebrochen; Retention/Export-Datenverlust; #1341-Feldblocker oder AP06.07/S8/#1204 nicht freigegeben.

**Erforderliche Owner-Entscheidungen (DECISION_REQUEST):**
1. Zeitbasis: Empfangszeit ausdrücklich als `RECEPTION_CLOCK` (Option B) vs. Gerätezeit-Nachweis abwarten (Option C) vs.
   kein produktiver Write (Option A, Status quo).
2. Sample-ID-Regel inkl. Retransmission/Prozessneustart/Uhrzeitkorrektur und FIT-Namespace-Schutz.
3. Mapping-Matrix inkl. `calories_active_live`↔Dashboard/Energy-Konsument, RR vs. FIT-HRV, Stress/SpO2/BodyBattery-
   Einheiten und welche Reader zuerst umgestellt werden.
4. Geräteidentität (`cirqa-primary` vs. stabile Geräte-ID), Default-CIRQA-Kompatibilität und Multi-Device-Verhalten.
5. Persistenter Writer-Modus/Epoch/-Recovery-Mechanismus ohne neue Schemaversion (oder Freigabe einer neuen Version).
6. Historie: H1 Alt-Events unangetastet vs. H2 genehmigte Konvertierung; Rollback-Sichtbarkeit neuer kanonischer Daten.
7. Export-Vertrag und Retention-/Langzeitverdichtungsregeln.
8. Hardware-/Energieabnahme S8/AP06.07 + exklusive Lease sowie Release #1204; #1199/#1200/#496 bleiben offen, #1341
   bleibt fachlicher Release-Blocker.

**SAFE_NEXT:** Keine Welle-17-Implementierung. Zuerst Owner-Entscheidungen einholen; danach ggf. separater, kleiner
Umsetzungsauftrag für Writer-Modus/ID-Entscheidung mit isolierten Mutationstests und erneutem FULL. Bis dahin bleibt
Option A (R1/FIT produktiv, kanonischer CIRQA-Pfad 0 reale Zeilen) verbindlich.
