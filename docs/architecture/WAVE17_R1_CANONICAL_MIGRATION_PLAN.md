# Welle 17 Vorbereitung: R1-Event-zu-kanonischer-Migrations- und Rollback-Plan (nur Planung)

> **Dokumenttyp: Nur Spezifikation/Planung (Welle 16B–16F.4), nicht implementiert, nicht freigegeben.** Welle 17 ist
> **nicht begonnen**; dieses Dokument beschreibt Zielverträge, offene Entscheidungen und spätere Arbeitspakete, keine
> Produktivfunktion. **Architekturstufen A–C erreicht** (Verträge/produktiver Einstieg/virtuelle Testadapter);
> **D–E für reale CIRQA-Messwerte nicht erreicht** (keine reale kanonische Erzeugung/Persistenz, 0 Zeilen).
> **D1–D8 bleiben offen**, soweit nicht ausdrücklich entschieden: Die Owner-Entscheidung zur Rollback-Sichtbarkeit
> (Welle 16F.4 Q8.3) legt fest, dass neue kanonische Daten nach einem späteren Rollback sichtbar/auffindbar bleiben
> und eine `CanonicalEpochReadView` (oder funktional gleichwertige Lösung) verpflichtender Bestandteil des späteren
> Cutover-Abnahmevertrags ist; Einzelheiten in `WAVE16F_ROLLBACK_EPOCH_CONTRACT.md`. Das ist eine Anforderung an die
> spätere Umsetzung, **keine Implementierungs-/Produktivfreigabe**. Keine Produktivumschaltung, kein Cutover, kein
> R1-/FIT-/Schema-/Backup-/Hardware-/Lease-/Recovery-/Release-Eingriff; #496/#1199/#1200 offen, #1341 Release-Blocker,
> #1204/AP06.07/S8 gesperrt. Verwandte Reader-Verträge: `WAVE16F_READER_CONTRACT_MATRIX.md`.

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


### 4.1 Konkretes Rollback-Verfügbarkeitsdesign für neue kanonische Daten (Vorschlag, Owner-Gate D6)

> **Nachtrag Welle 16F.4 Q8.3:** Die Owner-Entscheidung macht die Rollback-Sichtbarkeit kanonischer Daten und eine
> `CanonicalEpochReadView` (oder funktional gleichwertige Lösung) zum verpflichtenden Bestandteil des späteren
> Cutover-Abnahmevertrags. Verbindlicher Vertrag und isolierte Modelltests: `WAVE16F_ROLLBACK_EPOCH_CONTRACT.md`.
> Die folgenden Absätze bleiben als ursprünglicher Planungsvorschlag erhalten; Produktivimplementierung ist nicht
> freigegeben.

Damit nach einem späteren Rollback auf den R1-Pfad **neu gespeicherte kanonische Daten weiterhin verfügbar bleiben**,
wird folgendes Verhalten verbindlich vorgeschlagen:

1. **Unveränderliche Aufbewahrung:** Kanonische Zeilen in `observations` + `generic_observation_provenance` werden bei
   einem Modus-Rollback weder gelöscht noch in `events` zurückgeschrieben oder umgeschrieben. Retention/Compaction
   darf sie nur nach denselben freigegebenen Regeln wie andere Beobachtungen behandeln; vor einer etwaigen Löschung
   muss eine Sicherung/Exportmöglichkeit bestehen. Backup v22 (bzw. die freigegebene Version) exportiert sie
   unverändert; Restore stellt sie wieder her.
2. **Persistierter Modus-/Epochenwechsel:** Der Wechsel `CANONICAL_OBSERVATIONS → R1_EVENTS` wird erst nach
   Quieszenz (Admission-Stopp, Queue-Drain, History-Ende, physischer Store-Close) atomar persistiert und per
   Read-back verifiziert; bei Commit-/Read-back-Fehler bleibt der Prozess fail-closed und startet keinen Writer.
   Die neue Epoche erhält eine eigene `epochId`; die vorherige kanonische Epoche bleibt als beendete Epoche
   auditierbar. Kein Feature-Flag allein, keine zweite aktive Schreibquelle.
3. **Getrennte Lesbarkeit ohne Doppelanzeige:** Die bestehende explizite Geräteauswahl
   (`MeasurementDeviceSelectionStore`/`CanonicalDeviceObservationReader`) bleibt nach dem Rollback erhalten und
   funktioniert weiter read-only auf den kanonischen Zeilen des gewählten Geräts, während der R1-Default-Pfad
   ausschließlich `events` liest. Die UI kennzeichnet Gerät/Quelle/Epoche; es werden keine R1-Events und keine
   kanonischen Zeilen desselben Ereignisses still gemischt oder doppelt dargestellt.
4. **Optionale Default-Sichtbarkeit:** Falls der Owner neue kanonische Daten nach Rollback auch ohne explizite
   Geräteauswahl sehen will, implementiert W17-Q4 eine read-only `CanonicalEpochReadView` für die beendete
   kanonische Epoche (Zeit-/Gerätefilter aus persistierter Epoche, Kennzeichnung „kanonische Epoche“). Sie darf
   nicht mit R1-Live-Events desselben Zeitraums deduplizieren oder überschreiben; ein Mischen ist nur als
   ausdrücklich gekennzeichnete, disjunkte Zeitraumansicht zulässig. Ohne D6-Freigabe bleibt die explizite
   Geräteauswahl der verbindliche Weg.
5. **Alte Builds/Grenzen:** Ein Downgrade auf alte Builds, die kanonische Tabellen/Backups nicht kennen, kann diese
   Daten nicht anzeigen (dokumentierte Grenze; kein automatisches Löschen). Innerhalb desselben freigegebenen
   Builds bleibt die Verfügbarkeit über Punkt 3 (und optional Punkt 4) gegeben.
6. **Erneuter Cutover:** Ein späterer erneuter Wechsel auf `CANONICAL_OBSERVATIONS` startet eine neue Epoche; die
   Lesbarkeit der alten kanonischen Epoche bleibt erhalten, ohne neue Writes zu duplizieren. Jede Epoche hat genau
   einen aktiven Writer.

**Akzeptanztest für dieses Design (W17-Q4/Q6):** kanonisch schreiben (A) → Rollback auf R1 → weitere R1-Events
schreiben (B) → A über explizite kanonische Gerätesicht und B über R1-Default lesen → Backup/Restore → Export
genau einmal → kein Verlust, keine Doppelanzeige, keine `events`-Umschreibung, kein Auto-Writer-Start. Der Test
läuft ausschließlich auf isolierten synthetischen DBs/Emulator, nie auf Produktionsdaten.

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

## 11. Kleinteilige Quest-Struktur für eine spätere Umsetzung (nur Planung)

Die folgenden Arbeitspakete sind **Vorschläge für Welle 17** und werden in Welle 16B nicht begonnen. Jedes Paket
muss als eigener, kleiner PR mit exaktem Head, Pflichtchecks und eigenem Rollback erfolgen. Produktive Umschaltung
bleibt bis zur ausdrücklichen Owner-Freigabe (Abschnitt 12) gesperrt.

### W17-Q1 – Persistenter Writer-Modus und Epochen-Gate

- **Ziel:** Genau ein autoritativer CIRQA-Writer-Modus (`R1_EVENTS` oder `CANONICAL_OBSERVATIONS`) mit persistenter
  Epoche, Crash-Recovery und fail-closed Verhalten; kein Doppelwrite durch Flag-Race.
- **Betroffene Dateien:** neu `app/src/main/java/de/pulselibre/CanonicalWriterModeStore.kt` (nur bestehende
  SharedPreferences/DB-Metadaten, keine Schema-/Backup-Versionsänderung), `RecorderStorageRecoveryGate.kt`,
  `CirqaContinuousRecordingService.kt` (nur falls Owner die Recorder-Änderung freigibt), `CirqaDatabase.kt` (nur
  lesende Modus-/Epochenkonsistenz), `WearableCanonicalIntegration.kt`; Tests neu
  `Wave17WriterModeInstrumentedTest.kt` in `app/src/androidTest/java/de/pulselibre/`.
- **Voraussetzungen/Abhängigkeiten:** Owner-Entscheidungen D1–D5 (Zeitbasis, Sample-ID, Mapping/Consumer-Key,
  Geräteidentität, Persistenzmechanismus); Welle-16B-Q1-Lifecycle; Q2/Q3-Mapping; Q4-Shadow; keine laufende
  Recorder-Sitzung/Lease.
- **Implementierungsschritte:** (1) Modus-/Epochenmodell mit validierten Zuständen und monotoner Epoche entwerfen;
  (2) atomare Persistenz über eine bestehende durable Ablage mit `commit()`-Prüfung und Read-back; (3) Writer-Gate
  so einbauen, dass jeder Append vor SQLite den Modus prüft und der nicht-autoritative Pfad typisiert ablehnt;
  (4) Startup-Recovery: fehlender/korrupter/unklarer Modus startet keinen Writer, setzt Recovery-Diagnose und
  verlangt explizite Bestätigung; (5) Quieszenz-/Lease-Übergang vor Moduswechsel; (6) Diagnosezähler ohne Werte/IDs.
- **Sicherheitsgrenzen:** Keine Änderung an R1-Autocommit/Queue/WriteGate/Recovery-Semantik ohne separate Freigabe;
  keine Queue-/Retry-/Timeout-Erhöhung; kein Batch/History-Teilcommit; kein Auto-Start im unklaren Modus; keine
  Schema-/Backup-Version; keine produktive DB-/Hardware-Aktion.
- **Regressionstests:** Prozess-Kill vor/nach Moduscommit, SharedPreferences-Commit-Fehler, korrupte Epoche,
  parallele Writer-Threads, Close während Append, Neustart mit Lease, Moduswechsel nur bei Quieszenz; bestehende
  `CanonicalObservationStoreInstrumentedTest`, Lifecycle-Test, Backup-/Restore-Tests bleiben grün.
- **Messbare Abnahmekriterien:** In 100% der getesteten Crash-/Fehlerfälle höchstens ein autoritativer Modus aktiv;
  Append im falschen Modus liefert typisiert `closed`/`writer_mode_not_active` ohne SQLite-Zugriff; Recovery-Gate
  verhindert Start bis Modus verifiziert; kein Test-Skip/Test-Abschwächen; API-35-Targeted grün auf Head.
- **Rollback:** Code-PR revertieren, solange kein Modus `CANONICAL_OBSERVATIONS` aktiv war; bei bereits aktivem
  Modus zuerst Q7-Rollback-Prozedur (R1-Modus + Kanonisch-Erhalt), dann Code-Revert. Persistierte Epoche bleibt
  auditierbar; keine automatische Datenlöschung.
- **Erforderliche Owner-Freigabe:** D5 Persistenz/Recovery; Freigabe für minimale R1-Recorder-Berührung (sonst
  bleibt W17-Q1 blockiert).

### W17-Q2 – Freigegebener CIRQA-Realtime-Adapter, Zeitbasis und Sample-ID

- **Ziel:** Realer CIRQA-Realtime-Eingang erzeugt kanonische Records ausschließlich über freigegebene Mapping-,
  Zeit- und Identitätsregeln; fehlende Werte/Einheiten nie erfunden.
- **Betroffene Dateien:** `wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaCanonicalMapping.kt`,
  `.../CirqaTimeAndSampleIdentity.kt`, `.../GarminRealtime.kt` (nur lesend/Adapter), neu
  `app/src/main/java/de/pulselibre/CirqaCanonicalRealtimeSource.kt`, `WearableCanonicalIntegration.kt`,
  `CirqaContinuousRecordingService.kt` (nur freigegebener Writer-Pfad), ggf. `CirqaLocalLog.kt` für Test-/
  Diagnoseprojektion; Tests `CirqaCanonicalMappingTest.kt`, `CirqaTimeAndSampleIdentityTest.kt`, neu
  `Wave17CirqaCanonicalRealtimeInstrumentedTest.kt`.
- **Voraussetzungen/Abhängigkeiten:** D1 Zeitbasis (A/B/C), D2 Sample-ID einschließlich Retransmission/
  Prozessneustart/Uhrzeitkorrektur/FIT-Namespace, D3 Mapping-/Consumer-Key (insbesondere
  `calories_active_live`/`active_calories`), freigegebene Geräte-ID; Q1-Modus-Gate.
- **Implementierungsschritte:** (1) Mapping-Entscheidung in reinen Code/Unit-Tests festhalten, einschließlich
  Tageszähler vs. Momentanwert, Pair-Trennung, fehlender optionaler Werte und Einheiten; (2) Zeitbasis-Typ in
  `GenericObservationProvenance.timeBasis` und Record-Zeitfeldern explizit setzen; Empfangs-/Verarbeitungszeit
  niemals als Gerätemesszeit ausgeben; (3) Sample-ID-Erzeugung gemäß Owner-Regel implementieren (keine
  Content-Fingerprint-Kollision, keine Same-ms-Kollision), FIT-Kollision typisiert ablehnen; (4) Adapter nur in
  `CANONICAL_OBSERVATIONS` an Store `appendOne` (Live, Einzel-Autocommit) anbinden, Ack erst nach bestätigtem
  `Inserted`/`IdenticalDuplicate`; (5) `PersistenceUncertain`/`StorageFailure` nicht als Erfolg, kein Retry im
  Recorder, keine Doppelschreibung.
- **Sicherheitsgrenzen:** Keine neuen medizinischen Grenzwerte/Capabilities; keine Änderung an `GarminRealtime`-
  Parsing-Semantik außer freigegebener Adapter; keine Batch-/History-Teiltransaktion; keine R1-Recorder-Änderung
  ohne D5-Freigabe; keine Hardware-/Produktionsdaten.
- **Regressionstests:** Alle 9 realen Reading-Typen + fehlende optionale Felder (nie 0), Mehrfachmetriken,
  identische Zeit/Werte, Same-ms, Retransmission, Prozessneustart, Uhrzeitkorrektur, Gerätewechsel, FIT-/Generic-
  Überlappung; Golden-Mapping; Recovery-/Crash-Fenster mit Store-Lifecycle; Q4-Shadow bleibt schreibfrei.
- **Messbare Abnahmekriterien:** 100% Mapping-Matrix-Tests grün; 0 erfundene 0-Werte/Sample-IDs/Zeitbasis; kein
  Ack ohne bestätigte Persistenz in Fehler-/Crash-Tests; FIT-Kollision führt zu typisiertem Invalid ohne Insert;
  Targeted API-35 + FULL auf exaktem Head grün (ohne neue Skips).
- **Rollback:** Modus bleibt `R1_EVENTS`/Feature bleibt aus; Code-Revert ohne Datenmigration; bereits geschriebene
  kanonische 16A/Testdaten bleiben unberührt; echte neue kanonische Daten nur gemäß Q7 sichtbar/erhalten.
- **Erforderliche Owner-Freigabe:** D1, D2, D3 sowie D4-Geräte-ID; D5-Gate vor realem Write.

### W17-Q3 – Geräteidentität, Default-Auswahl und Mehrgerätebetrieb

- **Ziel:** Stabile, dokumentierte CIRQA-Geräteidentität (inkl. Reconnect/Gerätewechsel/Mehrgerätebetrieb) und
  konsistenter `CirqaDefault`-/Auswahlpfad ohne stille Vermischung mit FIT/Generic.
- **Betroffene Dateien:** `MeasurementDeviceSelectionStore.kt`, `MeasurementDeviceDirectory.kt` (falls vorhanden;
  sonst neuer reiner Resolver), `WearableAdapterRegistry.kt`/`WearableCanonicalIntegration.kt`,
  `CirqaDashboardReader.kt`, `CirqaHistoryReader.kt`, `DatabaseDashboardSummaryReadPort.kt`,
  `DatabaseHistoryReadPort.kt`, `DatabaseSleepStageReadPort.kt`, `DatabaseTrendCardReadPort.kt`,
  `PersonalSettings.kt`; Tests im `app/src/androidTest/java/de/pulselibre/` (Gerätewechsel/Restore).
- **Voraussetzungen/Abhängigkeiten:** D4 Identifier-/Default-Regel; Q1/Q2; vorhandene 16B-Multi-Device-Verträge;
  Backup-/Restore-Semantik (non-portable Auswahl).
- **Implementierungsschritte:** (1) Mapping von realem CIRQA-Gerät auf stabile `device_id` festlegen und in
  Adapter/Resolver kapseln; (2) Reconnect/Neustart/Mehrgeräte-Fälle testen, keine Vermischung von FIT-/Generic-
  Namensräumen; (3) Default-Auswahl `CirqaDefault` für R1-Events beibehalten, explizite kanonische Auswahl
  getrennt führen; (4) UI-/Directory-Herkunft ehrlich anzeigen (keine falsche CIRQA/FIT-Zuordnung); (5) portable
  Konfiguration/Backup von non-portable Auswahl trennen.
- **Sicherheitsgrenzen:** Keine erfundenen Geräte-Capabilities; keine automatische Gerätezusammenführung; kein
  Fallback auf falsche Geräte; keine Hardware-/Reconnect-Aktion; keine Schemaänderung.
- **Regressionstests:** Zwei Geräte gleichzeitig, Reconnect nach Prozessneustart, Uhrzeit-/Zeitzonenwechsel,
  Default-CIRQA neben Generic-Gerät, FIT-Sample-ID-Überlappung, Backup/Restore mit non-portable Auswahl,
  UI-Herkunfts-/Qualitätsanzeige.
- **Messbare Abnahmekriterien:** Jede Leserausgabe hat eindeutige Geräte-ID/Provenienz; 0 vermischte FIT-/Generic-
  Zeilen; Default-Pfad liefert im Altmodus unveränderte R1-Golden-Werte; Auswahl nach Restore explizit und
  reproduzierbar; Targeted/FULL grün.
- **Rollback:** Resolver auf bisheriges Verhalten zurücknehmen, solange keine neuen kanonischen Daten an
  nicht-rückabbare IDs gebunden sind; bestehende `device_id`-Einträge nicht löschen; Q7-Rollback beachten.
- **Erforderliche Owner-Freigabe:** D4 (stabile Geräte-ID, Default/Multi-Device-Verhalten).

### W17-Q4 – Leser-Umstellung mit epochenfähiger Rollback-Sichtbarkeit

- **Ziel:** Consumer lesen im kanonischen Modus ausschließlich kanonische Daten; nach Rollback auf R1 bleiben neue
  kanonische Daten weiterhin verfügbar (explizite, keine stille Vermischung oder Doppelanzeige).
- **Betroffene Dateien:** Reader/Ports gemäß Inventar Abschnitt 1: `CirqaDashboardReader.kt`,
  `DatabaseDashboardSummaryReadPort.kt`, `CirqaHistoryReader.kt`, `DatabaseHistoryReadPort.kt`,
  `DatabaseDailyValueReadPort.kt`, `UnifiedMeasurements.kt`, `DatabaseTrendCardReadPort.kt`,
  `DatabaseSportRecognitionSignalsReadPort.kt`, `DatabaseSleepStageReadPort.kt`, `NightOxygenEventReadPort.kt`,
  `WearableStatusReadPort.kt`, `DatabaseUnifiedExportReadPort.kt`, `RawDataExport.kt`,
  `DatabaseDashboardDayReadPort.kt`, `DatabaseDiagnosticsReadPort.kt`, `DeviceStatsReadPort.kt`,
  `LiveRollups.kt`, `ObservationRollups.kt`, `CanonicalDeviceObservationReader.kt`;
  neu `CanonicalEpochReadView.kt`/`CanonicalModeReadGate.kt`; Tests je Consumer + Golden.
- **Voraussetzungen/Abhängigkeiten:** Q1-Modus/Epoche, Q2-Schreibpfad, Q3-Identität, D3-Reader-Prioritäten,
  D6-Historien-/Rollback-Sichtbarkeit; Q4-Shadow-Differenzen entschieden (Dashboard-Ruhepuls, aktive Kalorien,
  Trend-Stress/Intensität, Export-Namen/Einheiten).
- **Implementierungsschritte:** (1) Reader-Vertrag um Modus-/Epochenkontext erweitern (ohne UI-Daten zu duplizieren);
  (2) Consumer schrittweise pro PR umstellen, jeweils Golden-Parität/akzeptierte Differenz belegen; (3) R1-Reader
  bleiben für Alt-Events lesbar; im kanonischen Modus keine R1-Live-Events als Zweitquelle mischen; (4) Rollback-
  Sichtbarkeit: neue kanonische Zeilen der kanonischen Epoche über explizite kanonische Sicht (Device-/Zeitfenster
  aus persistierter Epoche) weiter lesbar halten, R1-Pfad zeigt keine erfundenen Werte; (5) UI kennzeichnet
  Herkunft/Qualität/Zeitbasis; (6) keine Reader-Pfad-Änderung an produktiven R1-Daten außerhalb des Modus.
- **Sicherheitsgrenzen:** Kein stilles Merge/Dedup über Quellen, kein Überschreiben von R1-Events, kein Löschen
  neuer kanonischer Zeilen, keine Semantikänderung an `MeasurementAnalysisContract`/`MetricCatalog` ohne Freigabe;
  keine produktive Umschaltung in 16B/Plan.
- **Regressionstests:** Für jeden Consumer Golden A/B (Q4-Shadow + reale synthetische Zeitfenster/Tageswechsel/
  Reset/Mehrfachmessungen/fehlende Werte); Rollback-Test: kanonisch schreiben → Modus R1 → neue R1 schreiben →
  beide Zeiträume lesbar ohne Doppelanzeige; Restore/Backup; UI-Screenshots/Modelle; FULL.
- **Messbare Abnahmekriterien:** Jede dokumentierte Differenz entweder behoben oder Owner-akzeptiert; 0 doppelte
  Event-Anzeige; nach Rollback 100% der neuen kanonischen Zeilen über die vereinbarte Sicht abrufbar; keine
  stillen 0/null-Ersatzwerte; Pflichtchecks grün.
- **Rollback:** Modus zurück auf `R1_EVENTS`; Reader-Code kann auf vorherigen Stand zurück, während kanonische
  Sichtbarkeits-Ansicht (Q7) erhalten bleibt; keine Datenlöschung; golden-verifizierte Rückkehr.
- **Erforderliche Owner-Freigabe:** D3 Reader-Prioritäten, D6 historische R1-Events/Rollback-Sichtbarkeit.

### W17-Q5 – Backup, Restore, Retention, Verdichtung und Export-Parität

- **Ziel:** Alle Daten (R1-Alt, neue kanonische, Provenienz, FIT) bleiben in Backup/Restore/Retention/Export
  verlustfrei und rollback-fähig; Export-Vertrag eindeutig.
- **Betroffene Dateien:** `DatabaseBackup.kt`, `CirqaDatabase.kt` (nur lesende Kompatibilitätsprüfung/Epoche),
  `LiveRollups.kt`, `ObservationRollups.kt`, `FineObservationRollups.kt`, `AggregationMaintenance.kt`,
  `FitSelectiveRetention.kt`, `SleepPhaseRetention.kt`, `UnifiedExportReadPort.kt`, `RawDataExport.kt`,
  `DatabaseUnifiedExportReadPort.kt`, `DatabaseDiagnosticsReadPort.kt`; Tests `BackupRestoreParity...`,
  neue `Wave17BackupRetentionExportInstrumentedTest.kt`.
- **Voraussetzungen/Abhängigkeiten:** D3 Export-Vertrag, D6 Retention/Aufbewahrung, D7 neue Backup-/Schema-
  Freigabe **nur falls zwingend** (sonst bestehende v22-Semantik); Q4-Rollback-Sicht; Q1-Epoche.
- **Implementierungsschritte:** (1) Export-Projektionsmatrix (Metric-Namen, Einheiten, Sample-ID, Zeitbasis,
  Reihenfolge, Dedup) festlegen und golden testen; (2) Backup-/Restore-Roundtrip mit gleichzeitig vorhandenen R1-
  Events + kanonischen Zeilen + Provenienz + Epoche; keine Waisen, keine Doppelimporte; (3) Retention/Compaction
  darf Alt-Events nicht entfernen, solange sie einzige Quelle sind, und keine neuen kanonischen Rohdaten still
  verdichten; (4) Restore-/Reset-/Quieszenz-Verweigerung bei aktiver Session beibehalten; (5) Diagnose/Statistik
  nur aggregiert, keine Werte/IDs.
- **Sicherheitsgrenzen:** Keine neue Schema-/Backup-Version ohne separate Owner-Freigabe; keine destruktive
  Retention, kein Datenverlust, keine Änderung der Quieszenz-/Lease-/Recovery-Semantik; keine produktiven DB-
  Experimente.
- **Regressionstests:** v20/v21/v22-Backups + neuer Modus; Alt-Events + kanonische Zeilen gleichzeitig; Retention/
  Rollup mit beiden Quellen; Export-Golden (CSV-Header unverändert, keine Duplikate); Restore bei aktiver Lease;
  FIT-getrennte Provenienz.
- **Messbare Abnahmekriterien:** 0 verlorene/doppelte Zeilen im Roundtrip; Export enthält jedes Event genau einmal
  unter vereinbarten Namen/Einheiten; Alt-Events bleiben nach Rollback vollständig; keine neue Schema-/Backup-
  Version ohne Freigabe; FULL/Targeted grün.
- **Rollback:** Backup-/Export-Code revertieren; Daten unangetastet; bei Formatentscheidung nur mit vorherigem
  Backup/Before-Image und Owner-Freigabe; Q7-Prozedur.
- **Erforderliche Owner-Freigabe:** D3 Export-Vertrag, D6 Retention/Historie, ggf. D7 Schema-/Backup-Version.

### W17-Q6 – Cutover-/Rollback-Prozedur und Drill (isolierte Umgebung)

- **Ziel:** Reproduzierbare, getestete Umschalt- und Rollback-Prozedur mit Nachweis, dass neue kanonische Daten
  nach Rollback verfügbar bleiben und kein Doppelwrite entsteht.
- **Betroffene Dateien:** Doku `docs/architecture/WAVE17_CUTOVER_ROLLBACK_RUNBOOK.md` (neu) sowie Testcode
  `Wave17CutoverRollbackInstrumentedTest.kt`; Verweise auf Q1-Q5-Komponenten; keine produktive Ausführung.
- **Voraussetzungen/Abhängigkeiten:** Q1–Q5 gemergt und grün; Owner-Freigaben D1–D6; isolierte Testgeräte/DB;
  keine Hardware-Lease/Produktionsdaten (S8/AP06.07 separater Gate).
- **Implementierungsschritte:** (1) Runbook mit Vor-Cutover-Freeze/Quieszenz/Drain/Close/Backup-Verifikation;
  (2) Modus aktivieren + verifizieren; (3) Beobachtungskriterien; (4) Rollback-Trigger, Modus zurück auf R1,
  kanonische Sichtbarkeit prüfen; (5) Drill synthetisch: schreiben (kanonisch) → rollback → weiter R1 schreiben →
  Lesen/Export/Backup prüfen → erneut Cutover optional; (6) Ergebnisbericht mit Run-IDs/Head-SHAs.
- **Sicherheitsgrenzen:** Nur isolierte synthetische DBs/Emulator; keine produktive CIRQA-Umschaltung; keine
  Hardwareaktion/Lease; kein neues Schema/Backup-Format; Abbruch bei jeder ungeklärten Abweichung.
- **Regressionstests:** Vollständiger Cutover-/Rollback-Drill, Prozess-Kill an jedem Schritt, Backup/Restore vor/
  nach Rollback, paralleler Reader während Umschaltung, Queue-/Ack-Verhalten; Golden-Vergleich.
- **Messbare Abnahmekriterien:** Drill beweist 0 Doppelwrites, 0 verlorene neue kanonische Zeilen nach Rollback,
  klare Sichtbarkeit der kanonischen Epoche, alle Abbruchkriterien getestet; Runbook vollständig; FULL grün.
- **Rollback:** Plan selbst ist Rollback-Werkzeug; bei fehlgeschlagenem Drill zurück auf `R1_EVENTS`, synthetische
  Testdaten verwerfen, keine Produktionsdaten berühren.
- **Erforderliche Owner-Freigabe:** D6 und explizite Abnahme des Runbooks; produktiver Cutover bleibt separater
  Owner-Beschluss (nicht Teil von Welle 16B/17-Planung).

### W17-Q7 – Performance-, Speicher-, Batterie- und Release-Gates

- **Ziel:** Nachweisbare Ressourcen-/Energiebudgets und Release-Gates für den späteren Cutover.
- **Betroffene Dateien:** bestehende Benchmarks `Wave16bCanonicalStoreBenchmarkInstrumentedTest.kt`,
  `Wave16bCanonicalStoreLifecycleInstrumentedTest.kt`, `WriteGateMixedLoadInstrumentedTest.kt`,
  `Wave15b...`-Messungen; ggf. neue `Wave17MigrationPerformanceInstrumentedTest.kt`; Doku-Abschnitt im Runbook.
- **Voraussetzungen/Abhängigkeiten:** Q1–Q5; Baseline-Messwerte (16B-Q1: 1k/10k/50k; 15B.1 Mixed-Load); freigegebene
  Budgetschwellen (Owner); S8/AP06.07-Hardware-/Lease-Freigabe nur für reale Batterieabnahme.
- **Implementierungsschritte:** (1) Budgets für Latenz/Durchsatz/Queue/WAL/DB/Heap/GC/CPU/PSS/AvailMem und
  Energie festlegen; (2) realistische Mischlast inkl. History/Backup/Retention messen; (3) keine Regression
  gegenüber 16A/16B-Baseline ohne Owner-Ausnahme; (4) Diagnose-/I/O-Kosten messen; (5) Bericht mit Methodik,
  Geräte-/API-Angabe und ehrlicher Abgrenzung (Emulator ≠ Energie/Hardware).
- **Sicherheitsgrenzen:** Keine Retry-/Timeout-/Queue-Erhöhung; keine stillen Drops; keine Hardwareaktion ohne
  Lease; keine Batteriebehauptung aus Emulator; Abbruch bei Budget-/Stabilitätsverletzung.
- **Regressionstests/Messungen:** 1k/10k/50k + Live-1k + Mixed-Load + Backup/Retention/Export unter Lock; GC/
  Heap-Sampling; Crash-/Close-Races; FULL.
- **Messbare Abnahmekriterien:** Alle Budgets eingehalten oder dokumentierte Owner-Ausnahme; 0 Busy-Retries in
  kontrollierter Last; WAL/DB-Wachstum innerhalb vereinbarter Grenzen; FULL grün auf exaktem Kandidaten-Head.
- **Rollback:** Bei Budgetverletzung kein Cutover; Modus bleibt R1; Code-Revert der letzten Änderung, Daten
  unberührt.
- **Erforderliche Owner-Freigabe:** Budgetschwellen, S8/AP06.07-Hardware-/Lease (separat), #1204/#1341-Gates.

### W17-Q8 – Finale Integration und Abnahme (erst nach Q1–Q7)

- **Ziel:** Alle Pakete regulär mergen, finalen Main-SHA verifizieren, FULL/Checks/Dependency auf exaktem Head,
  Dokumentation/Memory/Research-Tickets aktualisieren, getrennte Abschlussberichte.
- **Betroffene Dateien:** `docs/architecture/WAVE17_CUTOVER_ROLLBACK_RUNBOOK.md`,
  `AP_ACCEPTANCE_MATRIX.md`, `DATA_FLOW_COMPARISON.md`, `STORAGE_RESPONSIBILITIES.md`, Memory-Dateien unter
  `/home/smiler/projects/`.
- **Voraussetzungen/Abhängigkeiten:** alle Owner-Freigaben; alle vorherigen PRs gemergt; keine offenen Pflichtchecks;
  #1199/#1200/#496 bleiben offen; #1341 bleibt fachlicher Release-Blocker trotz formaler Schließung.
- **Implementierungsschritte:** (1) PR-für-PR Merge mit exaktem Head; (2) finalen Main-SHA festhalten; (3) API-35
  FULL auf exaktem Main ausführen und XML-Rohdaten/Artefakte prüfen; (4) Dependency Checks/Submission prüfen;
  (5) Research #31 Checkpoints/Abschlussbericht und öffentliche Tickets aktualisieren; (6) AP-Matrix/Architektur-
  doku widerspruchsfrei halten; (7) keine Release-/Hardware-Aktion.
- **Sicherheitsgrenzen:** Kein Force-Push/Admin-Merge/Check-Umgehung; keine neuen Skips/Testabschwächung; keine
  Produktivumschaltung ohne separaten expliziten Owner-Beschluss.
- **Regressionstests:** Pflichtchecks je PR + final FULL + gezielte Cutover-/Rollback-/Backup-Tests; XML-Analyse
  auf Failures/Errors/Skips; Abgleich der 6 bekannten Bestands-Skips.
- **Messbare Abnahmekriterien:** alle PRs regulär gemergt; finaler FULL 0 Failures/Errors und nur bekannte Skips;
  Dependency Checks grün; Dokumente konsistent; Abschlussbericht vollständig.
- **Rollback:** auf letzten grünen Main-Commit zurück; keine Daten-/Schema-Aktion; bei Fehler nach Cutover Q6-
  Runbook; Merge-Historie nicht umschreiben.
- **Erforderliche Owner-Freigabe:** Abnahmebericht und separater Produktiv-Cutover-Beschluss; Hardware-/Release-
  Gates.


## 13. Implementierbare Writer-Zustandsmaschine und Crash-Vertrag (Welle 16D Q6, nur Spezifikation)

**Status:** Spezifikation/Vorbereitung; keine Implementierung, keine Produktivumschaltung. Persistenzmedium und
Schema-/Backup-Version bleiben Owner-Gate D5/D7.

### 13.1 Persistenter Modus-/Epochen-Datensatz

Ein einziger atomar ersetzter Kontroll-Datensatz (Name `writer-mode-v1`, kein paralleles Flag) enthält:

| Feld | Typ/Bedeutung |
|---|---|
| `revision` | monoton steigende Ganzzahl; jede erfolgreiche Zustandsänderung +1 |
| `activeMode` | `R1_EVENTS` oder `CANONICAL_OBSERVATIONS` (nur stabile aktive Modi) |
| `activeEpochId` | UUID/ULID der aktiven Writer-Epoche; bei Mode-Wechsel neu vergeben |
| `previousCanonicalEpochId` | letzte kanonische Epoche (für Rollback-Sichtbarkeit), sonst null |
| `intent` | `NONE`, `TO_CANONICAL(epoch)`, `TO_R1(epoch)` (nur während Quieszenz-Übergang; persistiert vor Commit) |
| `checksum` | Prüfsumme über obige Felder (z. B. SHA-256); Länge/Versionskennung im Kopf |

Regeln: (1) Genau ein Datensatz; Update per atomarem Replace (temporäre Datei + fsync + rename oder bestehende
SQLite-Transaktion/metadata — Medienwahl D5) mit anschließendem Read-back und Bytevergleich; (2) `revision` streng
monoton; (3) fehlender, unlesbarer, falscher Version/Checksum oder widersprüchlicher Datensatz (z. B.
`activeMode`/`intent` passen nicht zusammen) ⇒ **FAIL_CLOSED_STARTUP**; (4) `activeEpochId` darf sich nur bei
erfolgreichem Moduswechsel ändern; jede Epoche hat genau einen aktiven Writer.

### 13.2 Zustände und Transitionstabelle

| Zustand | Erlaubter Übergang | Vorbedingung/Aktion |
|---|---|---|
| `R1_ACTIVE(epoch)` | → `QUIESCING_TO_CANONICAL` | neuer Modus-Cutover angefordert (D5/D7/D8-Freigabe); Admission stoppen, Queue drainieren, History beenden, Store physisch schließen, Lease/Writer freigeben |
| `QUIESCING_TO_CANONICAL` | → `R1_ACTIVE` (Abbruch vor Commit) oder → `CANONICAL_ACTIVE(newEpoch)` | persistiertes `intent=TO_CANONICAL`; keine Writes mehr; Crash ⇒ Startup FAIL_CLOSED |
| `CANONICAL_ACTIVE(epoch)` | → `QUIESCING_TO_R1` | Rollback angefordert; Quieszenz wie oben; kanonische Zeilen bleiben unberührt |
| `QUIESCING_TO_R1` | → `CANONICAL_ACTIVE` (Abbruch) oder → `R1_ACTIVE(newEpoch)` | `intent=TO_R1`; Crash ⇒ Startup FAIL_CLOSED; `previousCanonicalEpochId` bleibt erhalten |
| `FAIL_CLOSED` | nur explizite Owner-/Diagnose-Freigabe (kein Auto-Start) | Startup mit fehlendem/korruptem Datensatz, READ-BACK-Mismatch, unklarem Commit oder inkonsistentem Intent |

**Append-Gate:** Sowohl R1- als auch kanonischer Writer prüfen vor jedem Append den verifizierten aktiven Modus und
`activeEpochId` unter derselben Exklusivitäts-/Lease-Grenze. Der nicht aktive Pfad lehnt typisiert ab
(`writer_mode_not_active`/`closed`) und darf weder SQLite öffnen noch schreiben. Kein Auto-Fallback zwischen Pfaden.
**Quieszenz-Vorbedingung:** Moduswechsel nur wenn Queue leer/gestoppt, keine History-Transaktion aktiv, Store
physisch geschlossen, Lease freigegeben und kein Writer-Thread registriert; sonst Transition verweigert.

### 13.3 Crash-Matrix (jeder Zwischenzustand)

| Crash-Zeitpunkt | Persistierter Zustand | Startup-Ergebnis | Daten/Writer |
|---|---|---|---|
| vor Quieszenz | `R1_ACTIVE`, `intent=NONE` | normaler R1-Start nach bestehendem Recovery-Gate/Lease | R1 unverändert, keine kanonischen Writes |
| während Drain/Queue/History | `R1_ACTIVE` + ggf. `intent=TO_*` | **FAIL_CLOSED** wenn Intent gesetzt; sonst normaler Recovery-Gate | keine neuen Writes während Drain; Queue-/Lease-Konsistenz aus bestehendem Recovery-Gate |
| nach physischem Close, vor Mode-Commit | alter Modus, ggf. `intent=TO_*` | FAIL_CLOSED bei Intent; kein Auto-Writer | keine Writes; alte Daten unverändert |
| während atomarem Mode-/Intent-Commit | Datei alt/neu/teilweise/korrupt | bei alt/neu mit passendem Intent ggf. FAIL_CLOSED; korrupt/Read-back-Mismatch FAIL_CLOSED | **kein** Writer startet automatisch; double-write unmöglich |
| nach Commit, vor Start des neuen Writers | `ACTIVE` neuer Modus, neuer Epoch | nur neuer Modus/Writer startet (nach Lease/Recovery) | neue Epoche; keine Second-Writer |
| während neuem Writer | `ACTIVE` neuer Modus | neuer Modus startet nach Recovery; alte Epoche bleibt historisch | keine Rückkehr zum alten Auto-Writer |
| während Rollback analog | `intent=TO_R1`/`R1_ACTIVE` | FAIL_CLOSED bei offenem Intent; sonst R1 | kanonische Zeilen erhalten, nicht gelöscht/umgeschrieben |
| Read-back-Mismatch/CommitReturnedFalse/Exception | beliebig | FAIL_CLOSED_STARTUP, Diagnosecode ohne Werte/IDs | kein Auto-Start, kein Auto-Retry des Mode-Wechsels |

**Invarianten:** (I1) höchstens ein aktiver Writer je Zeitpunkt; (I2) keine Writes während Quieszenz/unklarem Modus;
(I3) Modus-/Epochenwechsel nur nach verifiziertem Read-back; (I4) kein Auto-Start im FAIL_CLOSED-Zustand;
(I5) Alt-Events und kanonische Zeilen werden bei Rollback nicht gelöscht/umgeschrieben; (I6) jede Epoche ist
eindeutig und monoton; (I7) das Append-Gate prüft Modus+Epoche atomar mit der Lease-/Writer-Exklusivität.

### 13.4 Backup/Restore, Retention, wiederholter Cutover und Downgrade

- **Backup/Restore v22:** Enthält `writer-mode-v1` derzeit nicht (non-portable Kontrollzustand bzw. neue
  Backup-Version wäre D7). Restore läuft unter Quieszenz; nach Restore fehlt der Mode-Datensatz ⇒ Startup
  FAIL_CLOSED, Nutzer/Owner muss Modus explizit bestätigen. Eine spätere v23-Freigabe könnte Mode/Epoche atomar
  mit Backuplich prüfen; bis dahin keine automatische Wiederherstellung eines Writer-Modus.
- **Retention:** Alt-R1-Events werden bei kanonischem Modus nicht gelöscht, solange sie einzige Quelle sind;
  kanonische Zeilen werden nicht gelöscht/überschrieben. Retention-/Compaction-Entscheidungen bleiben H1/D6.
- **Wiederholter Cutover/Rollback:** Jeder Wechsel erzeugt neue `activeEpochId` und erhöht `revision`; endete
  kanonische Epochen bleiben in `previousCanonicalEpochId`-Historie/Zeilen erhalten und über explizite
  Geräte-/Epoch-Sicht lesbar (D6). Kein Umschreiben alter Zeilen, keine erneute Verwendung alter Epochen-IDs.
- **Downgrade auf ältere App-Versionen (realistische Grenze):** Ein neuer Build kann einen Downgrade nicht
  verhindern. Ältere Stände kennen `writer-mode-v1` nicht, ignorieren ihn und schreiben weiter R1-Events in
  `events`; v22-Backups können sie nicht lesen und kanonische Zeilen sind für sie unsichtbar. Ein Downgrade kann
  dadurch R1- und kanonische Daten parallel erzeugen (kein Doppelwrite desselben Ereignisses durch neuen Code,
  aber getrennte Writers über Zeit). Technisch durchsetzbar sind nur: Versions-/Schema-Gate im neuen Build,
  dokumentierte Nicht-Unterstützung, kein automatisches Löschen/Reparieren, und die Owner-/Release-Policy, die ein
  Downgrade untersagt. Eine Durchsetzung gegen eine bereits installierte alte Binary ist nicht möglich.

### 13.5 Modelltests

`app/src/test/java/de/pulselibre/Wave17WriterStateMachineModelTest.kt` modelliert den Zustandsautomaten
(test-only, keine Produktionsimplementierung) und prüft die Invarianten I1–I7, die Crash-Matrix, atomaren
Read-back, FAIL_CLOSED, Epochenmonotonie, Rollback-Erhalt/Sichtbarkeit und die nicht durchsetzbare
Downgrade-Grenze. Keine neue Schema-/Backup-Version und keine Änderung an R1/Recovery/Lease.

## 14. Vollständige Consumer-Inventur und Rollback-Matrix (Welle 16D Q7)

### 14.1 Direkte SQL-Leser der R1-`events`-Tabelle (Quellcode-Suche)

| Reader/Datei (Aufrufstelle) | Datenquelle | R1-Abhängigkeit | Geplanter kanonischer Reader | Verhalten nach Rollback | Erforderliche Tests | Offene Entscheidung |
|---|---|---|---|---|---|---|
| `DatabaseDashboardSummaryReadPort`/`DashboardSummaryReadPort.kt:75-106,125-145,155-165` (DashboardSummaryReadPort, `CirqaDashboardReader`) | `events` Latest/Service-7-Fenster/Service-8-Energie/Zählung | vollständig; Default CIRQA | `CanonicalDeviceObservationReader.readRange/latest` je Metrik (Dashboard `step_goal`/`steps` lokal begrenzt) | Default R1 liest `events`; explizite Gerätesicht liest erhaltene kanonische Zeilen | Q3 Tagesgrenzen, Shadow-Dashboard, Energie-/Export-Parität | D3 `active_calories`-Key, Ruhepuls, Reader-Priorität |
| `CirqaDashboardReader.kt:37-106` (`MainActivity.readDashboard`/Polling) | via `DashboardSummaryReadPort` + JSON Service-6/7/8 | ja (CIRQA-JSON/Default) | `readCanonical` über `DashboardSummaryReadPort`/`CanonicalDeviceObservationReader` | Default R1; kanonische Auswahl bleibt read-only | Dashboard-Golden, DST/Tagesziel, UI-Render, Energie | D3/D4 |
| `DatabaseDailyValueReadPort.kt:18-80` (`DatabaseTrendCardReadPort`, DailyValueReader) | `events` Service-JSON per LIKE | ja | `CanonicalDeviceObservationReader.readRange(last)` je Metrik | R1-Default liest `events`; kanonische Zeilen via Gerätesicht | Daily-Parität, 23/25h, Reset, out-of-order | D3 Counter-/Reset-Regel |
| `DatabaseDashboardDayReadPort.kt` (`DashboardDayReader`/Tile/Dashboard) | `events` Service-JSON | ja | `CanonicalDeviceObservationReader` readRange/aggregate | R1-Default; kanonische Gerätesicht | Tagesdetail/Histogramm-Parität, fehlende Werte | D3/D4 |
| `UnifiedMeasurements.kt:280-330, ...` (`CirqaHistoryReader`, `DatabaseUnifiedExportReadPort`, `DatabaseSportRecognitionSignalsReadPort`, `DatabaseTrendCardReadPort` Stress) | `events.payload_json` → `unified_measurements` (LIVE), plus BAND/IMPORT | ja (Live-Refresh) | `CanonicalDeviceObservationReader`/Repository + `UnifiedMeasurements.historyChartSeries`/Export | R1-Default/Projection aus `events`; Rollback liest Alt-Events, kanonische Sicht separat | Refresh-/Export-/History-/Sport-Parität, Replay/Reset | D3 Reader-Prioritäten; keine Quellenvermischung |
| `LiveRollups.kt:151,289` (`LiveRollups.forDisplay/ensureRollups`) | `events` Payload/Rollups | ja (Live-Rollups/Retention) | Rollups auf `observations`/`CanonicalDeviceObservationReader` (W17-Q5) | Alt-R1-Rollups bleiben für Alt-Events; keine Löschung | Rollup-/Retention-/Backup-Parität | D6 Retention |
| `CirqaDatabase.kt:90,1159,2341-2435` (`latestEventId`, `readingLines`, `allLines`, `eventCount`, `eventBytes`) | `events` (Polling/Backup/Maintenance/Diagnose) | ja | zukünftige Modus-/Epochen-Sicht + `observations`-Zählung (Q5) | Altablesung bleibt für Alt-Events; keine Löschung | Backup-/Diagnose-/Polling-/Reset-Tests | D5/D6/D7 |
| `DeviceStatsReadPort.kt:50-85` | `events` Service-/Zeitstatistik/Session-Kinds | ja | Modusbewusste Statistik (`observations` + `events` ohne Vermischung) | Altstatistik aus `events`; kanonische separat kennzeichnen | Statistik-Parität, keine Doppelzählung | D3/D6 |
| `DatabaseDiagnosticsReadPort.kt`/`DatabaseSqliteDiagnosticsReadPort` | Tabellenwhitelist inkl. `events`/`observations`/`fit_*`, `quick_check` | ja (Diagnose) | um kanonische Tabellen/Modusstatus erweitern (nur lesend, aggregiert) | Diagnose bleibt lesend; keine Werte/IDs | Diagnose-Export, Tabellen-/Integritätsprüfung | keine personenbezogenen Daten; D5 |
| `NightOxygenEventReadPort.kt:31` | `events` Service 19 | ja (Night-Oxygen) | `CanonicalDeviceObservationReader` `spo2` + Zeitfenster | Alt-Events bleiben lesbar; keine Schlafstufen erfinden | Night-Oxygen-Parität, fehlende Werte | D3/D6 |
| `WearableStatusReadPort.kt:30,49` | `events` Service 21/6 | ja (Status/Kachel) | kanonische `respiration`/`heart_rate` Statusprojektion | Altstatus aus `events`; kanonisch separat | Status-/Kachel-Tests, fehlende Werte | D3/D4 |
| `TileWeekTimeReadPort.kt:19-59` (`TileInsights.kt:98,105`) | `events` via `windows JOIN events` (±30 min Vortage) | **ja; war in 16B-Inventar fehlend** | `CanonicalDeviceObservationReader`/Repository readRange für gewählte(s) Gerät + Zeitfenster; kumulativ letzter Wert, Gauge-Mittel | Alt-Events liefern Vortage; kanonische Epoche separat/explizit | 23/25h, lokale ±30-min-Fenster, fehlende Tage, kumulativ/Gauge, Mehrgeräte, keine Vermischung | D3/D4/D6 |
| `LiveRetentionProtection.kt:85-110` | `events` Retention-Schutz/Payload | ja (Löschschutz) | erweiterter Löschschutz für Alt-Events + kanonische Zeilen | Alt-Events werden nicht vor Sicherung gelöscht | Retention-/Backup-/Restore-Tests | D6 H1/H2 |
| `DatabaseBackup.kt`/`CirqaDatabase.kt` Export/Maintenance | `events` JSONL/Restore/Reset/Replay | ja | v22-sichert Alt + kanonisch; Mode/Epoche = D5/D7 | Alt-Events + kanonische Zeilen erhalten; Restore fail-closed ohne Modus | v20/v21/v22, Alt+kanonisch, Mode-Restore | D5/D6/D7 |
| `CirqaTestLaboratoryActivity`/`CirqaLocalLog.kt` (`reading/append/lines/sizeBytes`) | Test-/Diagnose-Reads/`eventCount` | Test-/Diagnose | Testadapter getrennt; keine Produktivdaten | synthetisch isoliert | Testlabor-Isolation | keine Produktivfreigabe |

### 14.2 Indirekte Konsumenten/Aufrufer (über obige Ports)

`MainActivity`/`ui/main/MainDashboardPollingController` (Dashboard/Polling/Maintenance), `ExportActivity` (CSV),
`DashboardOverviewView`/`TrendCardView`/`SleepStageStripView` (View-Projektionen), `RecorderAttemptGate`
(Recorder-Status), `FitStorageSettings`/`FitFileInventory` (FIT-spezifisch, nicht R1-Eventquelle),
`BleCapture`/`Cirqa5050PostWriteEvidence`/`NocturnalOxygen` (Status-/Diagnose-/Night-Projektion),
`DatabaseSportRecognitionSignalsReadPort` (Sport über Unified/Events), `DatabaseFitHistoryReadPort` (FIT-only,
nicht `events`), `DatabaseSleepStageReadPort` (FIT/BAND, nicht R1-Events) sind über die obigen Ports erfasst; bei
jedem Readerwechsel sind Aufrufer, Golden-/UI-Tests und Modus-/Rollback-Verhalten mitzuprüfen.

### 14.3 TileActiveCaloriesReadPort/TileInsights (FIT-Quelle, indirekter Consumer)

`TileActiveCaloriesReadPort.kt:38-60` (`DatabaseTileActiveCaloriesReadPort`) liest FIT `MonitoringDailyTotals`
(`fit_generation_observations`/Point-Samples), nicht `events`; `TileInsights.kt:96-141` kombiniert
`TileWeekTimeReadPort` (events), `DashboardDayReader` (events/JSON), `FitHistoryReader` (FIT) und
`TileActiveCaloriesReadPort`. Nach einem R1-Cutover müssen Tile-Insights: (a) `TileWeekTimeReadPort` auf kanonische
Gerätesicht umstellen (Q4), (b) `TileActiveCaloriesReadPort` gemäß `ActiveCaloriesSourceContract` strikt getrennt
halten (`active_calories` FIT vs. `calories_active_live` LIVE; keine Addition) und (c) bei Rollback Alt-Events bzw.
explizite kanonische Epoche getrennt anzeigen. Tests: gemischtes FIT+LIVE-Tile, fehlende Vortage, Zeitfenster,
Rollback, keine Quellenvermischung. Offene Entscheidungen: D3 Key-/Reader-Vertrag, D4 Geräteidentität, D6
Rollback-Sicht.

## 15. Fünf Architekturstufen A–E (Welle 16D, unverändert)

- **A Herstellerneutrale Verträge:** JA (`WearableAdapter`/`Session`/`Event`, `MeasurementAnalysisContract`,
  `MetricCatalog`, reine Module `wearable-core`/`wearable-cirqa`/`datenaggregation`/`sportanalysis`, neue
  `ActiveCaloriesSourceContract`/Zeit-/Sample-ID-Prototypen).
- **B Produktive Einstiegspunkte:** JA (`WearableAdapters.openCanonicalSession` in
  `CirqaContinuousRecordingService`/`MainActivity`, `DatabaseCanonicalObservationStore` erreichbar; R1/FIT bleiben
  Default/produktiv).
- **C Virtuelle Adapter:** JA, nur Test-Fixtures (laufen über produktive Ports/Store; keine Produktion).
- **D Reale CIRQA-Messwerte kanonisch erzeugt:** **NEIN**; `cirqa.service.*`/Pair/fehlende Messzeit werden
  übersprungen; Mapping/Zeit/ID sind reine, nicht angeschlossene Prototypen.
- **E Reale CIRQA-Messwerte kanonisch persistiert:** **NEIN/0 Zeilen**; R1-`events`/FIT bleiben produktiv. Keine
  Migration/Cutover-Implementierung, keine falsche Vollständigkeitsbehauptung.

## 12. Owner-Entscheidungen als explizite Gates (D1–D8)

| ID | Entscheidung | Empfohlener Ausgangspunkt | Blockiert |
|---|---|---|---|
| D1 | Zeitbasis: Empfangszeit ausdrücklich `RECEPTION_CLOCK` vs. Gerätezeit-Nachweis vs. Option A (kein Write) | Option A bis Nachweis; Empfangszeit nie als Gerätezeit | W17-Q2/Q4, jeder reale kanonische Write |
| D2 | Sample-ID-Regel (same-ms, identische Werte, Retransmission, Neustart, Uhrzeitkorrektur, Gerätewechsel, FIT-Schutz) | keine ID ohne Geräte-Event-ID/ausdrückliche Owner-Regel; FIT-Namespace getrennt | W17-Q2/Q4 |
| D3 | Mapping-/Consumer-/Export-Vertrag (`calories_active_live`↔`active_calories`, RR vs. FIT-HRV, Einheiten, Reader-Reihenfolge) | Q2/Q3-Matrix + Q4-Differenzen explizit entscheiden | W17-Q2/Q4/Q5 |
| D4 | Geräteidentität/Default (stabile ID, Reconnect, Mehrgeräte, non-portable Auswahl) | `cirqa-primary` nur als provisorisch behandeln; Default unverändert | W17-Q3/Q4 |
| D5 | Persistenter Modus/Epoche/Recovery ohne neue Schema-/Backup-Version; ggf. Freigabe einer neuen Version | bestehende durable Ablage + fail-closed, keine neue Version | W17-Q1 |
| D6 | Historische R1-Events (H1 erhalten vs. H2 Konvertierung), Retention und Rollback-Sichtbarkeit neuer kanonischer Daten | H1 Alt-Events unangetastet; kanonische Epoche über explizite Sicht verfügbar | W17-Q4/Q5/Q6 |
| D7 | Schema-/Backup-Version oder Export-/Verdichtungsänderung | keine neue Version; nur bei zwingendem Nachweis | W17-Q5 |
| D8 | Hardware-/Energieabnahme S8/AP06.07 + exklusive Lease; Release #1204; #1341-Feldblocker | gesperrt bis Freigabe; keine Emulator-Energiebehauptung | W17-Q7/Q8 und jeder Produktiv-Cutover |

Bis zu diesen Entscheidungen bleibt **Option A** verbindlich: R1/FIT produktiv, CIRQA-kanonischer Pfad 0 reale Zeilen,
Shadow-/Mapping-Tests synthetisch und schreibfrei.

**SAFE_NEXT:** Keine Welle-17-Implementierung. Zuerst Owner-Entscheidungen einholen; danach ggf. separater, kleiner
Umsetzungsauftrag für Writer-Modus/ID-Entscheidung mit isolierten Mutationstests und erneutem FULL. Bis dahin bleibt
Option A (R1/FIT produktiv, kanonischer CIRQA-Pfad 0 reale Zeilen) verbindlich.
