# Separate Aktivitätsdatenbank (#1439)

Stand: 29.12.2026. Die Aktivitätsdatenbank ist eine zusätzliche, versionierte SQLite-Datei
`pulselibre_activity.db` (Schema-Version 1). Die Hauptdatenbank und der GPS-Store bleiben Quelle und
bleiben unverändert; die Aktivitätsdatenbank ist ein dauerhaftes, leseoptimiertes Archiv.

## Daten- und Zuordnungsvertrag

| Tabelle | Inhalt | Stabile Zuordnung |
| --- | --- | --- |
| `activity_bands` | FIT-Bandaktivitäten mit Typ/Sport, Start, Ende, Dauer, Status (`completeness`), Metadaten, Gerät/Quelle/SHA-256 | `activity_key` = kanonischer `band:v2:…`-Schlüssel bzw. historischer `band:<start>`-Schlüssel |
| `activity_series` | Alle tatsächlich vorhandenen und zuordenbaren Zeitreihen (Puls, SpO₂, Schritte/Kalorien, Geschwindigkeit, Strecke, Aktivitäts-/Rundenwerte), Quelle, Gerät, Qualität, Sample-ID, SHA-256 | `(activity_key, metric, unit, measured_at_ms, device_id, sample_id, source)`; Runden zusätzlich in `activity_laps` |
| `activity_laps` | FIT-Runden mit Geräte-/SHA-Bezug | `(activity_key, at_ms, metric, device_id)` |
| `activity_tracks` / `activity_track_points` | Handy-GPS-Spuren und Punkte mit Genauigkeit, Höhe, Geschwindigkeit, Kurs; laufende Spuren haben `end_ms = NULL` | `track_id` (stabile Store-ID), `track_key = gps:<start_ms>`; Punkte `(track_id, time_ms, provider)` |
| `activity_preferences` | Manuelle Änderungen: Sporttyp, ausgeblendet, gespeicherte Analyse, Ortsname, Mehrprofil-Auswahl | `activity_key` (inkl. Präferenz-Aliase gespiegelt aus den Legacy-Stores) |
| `activity_migration_state` | Phase, Cursor, Zähler, Status, letzter Fehlertyp, Legacysignatur | genau eine Zeile (`id = 1`) |

Zuordnung bei Überlappungen: Band-Sessions werden über ihren kanonischen Quellschlüssel getrennt
(`start_ms + device_id + source_sha256 + record_ordinal`), nicht über Startzeit allein. Runden werden wie
bisher nur bei passendem Zeitfenster und passendem Gerät/SHA zugeordnet. Handy-Spuren werden beim Lesen
über den bestehenden `ActivityCatalog.merge`-Vertrag (≥ 50 % Überlappung der kürzeren Aktivität) mit
Bandsitzungen verknüpft. Telefon-Spuren speichern zusätzlich die im Export-/Gesundheitsfenster (± 60 s)
verfügbaren Gesundheitsreihen, damit Karten-/GeoJSON-Exporte auch nach einer Hauptdatenbereinigung
vollständig aus der Aktivitätsdatenbank bedient werden können.

Für FIT-attribuierte Sitzungen (SHA-256 bekannt) übernimmt die Migration alle Beobachtungen dieser
Quelldatei und Geräte-SHA-Bindung. Für Legacy-Sitzungen ohne FIT-Herkunft werden ausschließlich fachlich
zugeordnete Zeitreihen desselben Geräts im Aktivitätsfenster übernommen: Aktivitäts-/Rundenwerte sowie
die Serien `bpm`, `heart_rate`, `spo2`, `spo2_percent`, `steps`, `active_calories`, `calories`,
`total_calories`, `speed`, `distance`, `active_time`, `cadence`, `power`, `altitude`, `stress`,
`respiration`, `hrv` und `rr_ms` aus `observations` (ohne FIT-Provenienz) und `unified_measurements`
(Origin `band`). Aktivitätszusammenfassungen werden nur am exakten Start/Gerät der Sitzung zugeordnet,
Runden im Sitzungsfenster inklusive 5 s Endtoleranz. Fremde Geräte, fremde Provenienzquellen und Werte
außerhalb des Fensters werden nie übernommen. Überlappt eine Legacy-Zeitreihe mehrere Sitzungen desselben
Geräts, wird sie nicht einer der beiden zugeschlagen; die betroffenen Sitzungen tragen den Zusatz
`ambiguous_series` im `completeness_reason` und bleiben als `PARTIAL` sichtbar. Die Quelldaten bleiben
unverändert. Ein wiederholbarer Nachtrag erfolgt über die versionierte Legacysignatur (`v4`): bereits
migrierte Archive mit alter Signatur werden idempotent per Upsert ergänzt, soweit Quelldaten noch
vorhanden sind; gelöschte Quellen werden weder erfunden noch aus dem Archiv entfernt.

Status und Ehrlichkeit:

- FIT-Quellen mit nachgewiesener Identität = `COMPLETE`; Altbestände ohne FIT-Herkunft = `PARTIAL`
  (`legacy_without_fit_provenance`). Laufende Spuren (`end_ms = NULL`) werden als unvollständig markiert.
- Früher bereits verdichtete oder gelöschte Rohdaten werden nicht erfunden. Es wird nur übernommen, was
  beim jeweiligen Lauf noch in den Quellen vorhanden ist; die UI zeigt den Migrationsstatus bzw. die Zahl
  unvollständiger/laufender Einträge an.
- `activity_series`/`activity_laps` werden nur per Upsert geschrieben; eine spätere Bereinigung der
  Hauptdaten kann bereits gesicherte Werte nicht mehr entfernen. Explizites Löschen über die UI entfernt
  die Aktivität (inkl. Präferenzen) aus Archiv und Legacy-Quelle.

## Migration und sicherer Übergang

1. `ActivityMigrationWork` (WorkManager, Storage-Not-Low-Constraint, exponentielles Backoff) und die
   Import-/Sync-/Startup-Pfade stoßen die Migration an.
2. Je Batch werden begrenzt (Standard 64 Einträge, maximal 4 Batches pro Worker-Lauf) Spuren
   (`TRACKS`), Bandaktivitäten inkl. Zeitreihen/Runden (`BANDS`) und manuelle Präferenzen (`PREFS`)
   transaktional übernommen; Cursor und Phase werden im selben Commit gespeichert. Nach einem
   Prozessabbruch oder Fehler wird ab dem letzten Commit fortgesetzt. Fehler werden mit
   `FAILED` + Fehlertyp gespeichert; der Worker versucht es erneut, ohne Altdaten zu löschen.
3. Solange `status != COMPLETE` oder die Legacysignatur abweicht, liest die Aktivitätsansicht über den
   bisherigen `DatabaseActivitiesReadPort`/`PositionTrackStore`-Pfad (sicherer Fallback) und zeigt den
   Status an. Nach `COMPLETE` lesen Liste, Detail, Diagramme, Karte sowie Gesundheits-/Trackexporte aus
   `ActivityRepository` (Aktivitätsdatenbank).
4. Spätere Importe/Korrekturen: Die Legacysignatur umfasst Aktivitäts-/Runden-/Serienwerte in
   `observations` und `unified_measurements` (`band`), FIT-Provenienz, Gesundheitswerte in
   Aktivitätsfenstern und GPS-Spuren (inkl. Gesundheitsfenster). Eine nicht existierende und eine leere
   `position_tracks.db` liefern dieselbe leere Track-Signatur; die Migration legt keine leere Track-Datenbank
   an, sodass der erste Load nach erfolgreicher Migration keinen unnötigen Neuaufbau auslöst. Echte spätere Track-/Quelldatenänderungen ändern die Signatur weiterhin. Ändert
   sie sich, wird begrenzt synchronisiert; währenddessen bleiben bereits gesicherte Einträge sichtbar und
   neue/geänderte Legacy-Einträge werden ergänzt. Nach Hauptdatenbereinigung bleiben archivierte
   Aktivitäten mit allen gesicherten Reihen/Punkten lesbar.

## Backup, Restore, Reset

- Backup-Format **v23** enthält zusätzlich `activity_database.jsonl` (strikt validierte JSONL-Zeilen für
  alle Tabellen, Größen-/Duplikat-/Referenzprüfung, Summenlimit). `prepareRestore` prüft vor jeder
  Datenmutation alle Pflichtfelder, Typen und Referenzen je Zeilenart, einschließlich `source_device`,
  `source_record`, `source_sha256`, `completeness`, State-Feldern (`status`, `phase`, Cursor, Zähler,
  Signatur) und Preference-Feldern (`hidden` Bool, `sport` nullable Ganzzahl, JSON-Texte nullable). v20–v22
  bleiben lesbar; `prepareRestore` prüft die versionsabhängige Eintragsliste. Die Kompatibilität wird mit
  den vorhandenen echten Altbuild-Fixtures (`wave15b1_v20_backup.b64`, `wave15b1_v21_backup.b64`) sowie
  einer ausdrücklich synthetisch aus v21 abgeleiteten v22-Variante (nur Manifestversion geändert) geprüft.
- Restore v23 stellt die Aktivitätsdatenbank transaktional wieder her und gleicht die gespiegelten
  Präferenzen anschließend an die tatsächlich wirksamen Legacy-Einstellungen ab (auch bei
  `includeSettings = false`). Restore ≤ v22 leert die Aktivitätsdatenbank und lässt die wiederhergestellten
  Legacy-Daten die Migration neu aufbauen.
- Rollback-Snapshot (`DatabaseRestoreJournal`) nutzt denselben v23-Backup-Pfad und enthält damit die
  Aktivitätsdatenbank. Vollständiger Datenreset (`DatabaseBackup.reset`) leert Hauptdaten, GPS-Store und
  Aktivitätsdatenbank.

## Quellensignatur und Read-Pfad-Performance

`ActivityMigration.legacySignature` bleibt der einzige Staleness-/Resync-Vertrag: die Signatur umfasst die
attributierbaren Observation-/Unified-Werte, FIT-Provenienz, Track-Health-Fenster und die GPS-/Track-Signatur.
Die Read-only-Prüfung verwendet dafür gecachte `OPEN_READONLY`-Verbindungen mit SQLite `PRAGMA data_version`
(pro Datenbankdatei, LRU-begrenzt, Schließen bei Verdrängung). Solange eine andere Verbindung nichts committet,
ist die Signaturprüfung ein günstiger Versionsvergleich; jeder Commit einer anderen Verbindung (Observation-
Korrektur, Löschung, neuer Track, Restore) invalidiert den Cache sofort und löst eine erneute Signaturprüfung
und ggf. den bestehenden Resync aus. Dateiersetzung wird über `fileKey`/Generation erkannt; fehlt die
Read-only-Verbindung, bleibt der bisherige direkte Pfad als Fallback erhalten. Die Signatur selbst, der
Stale-Vertrag und die Archive-/Fallback-Semantik sind unverändert.

Synthetischer API-35-Vergleich mit zusätzlich 100.000 Haupt-DB-Beobachtungen (30 Aktivitäten, 20 Punkte;
isolierte Datenbank, keine Geräteaussage): vor der Cache-Optimierung war die Activity-Liste mit `45,046 ms`
gleichauf mit Legacy (`44,985 ms`), weil `40,774 ms` auf die vollständige Quellensignatur entfielen; mit
Read-only-Monitor-Cache blieb die Signatur warm bei `0,334 ms` und die Activity-Liste bei `9,458 ms` gegenüber
Legacy `63,501 ms` (Lauf `52621744149`, Artefakt `18186938678` der Probe; der Regressionstest
`ActivitySourceSignatureCacheInstrumentedTest` prüft denselben Vertrag). Die Kaltberechnung bleibt einmalig
beim ersten Zugriff je Prozess/Datenbank; nach Prozessneustart wird sie erneut ausgeführt.

### Gebundene Profilserien-Abfrage

Die Profilanzeige lädt `activity_series` nur für die `activity_key`s der aktuell geladenen Bands
(`activity_key IN (?, …)`, Chunks zu 400) statt alle Profilmetriken des gesamten Archivs zu lesen und in
SQLite zu sortieren. Die Sortierung je Serie erfolgt weiterhin in der Profilauswahl; die abgeleiteten
Profile sind identisch. Auf demselben synthetischen Fixture (30 Bänder, 2 Profilwerte je Band, 100.000
Archiv-Serien unter `archive-*` mit `heart_rate`, isolierter API-35-Emulator, warme
`ActivityRepository.load`-p50 über 9 Messungen):

- vorher (Lauf `52640263556`, Artefakt `18194574086`, XML 10/0/0/0): `464,242 ms`, Plan
  `SCAN activity_series USING INDEX activity_series_activity_time | USE TEMP B-TREE FOR RIGHT PART OF ORDER BY`;
- nachher (Lauf `52636049769`, Artefakt `18192209810`, XML 4/0/0/0): `7,541 ms`, Plan
  `SEARCH activity_series USING INDEX activity_series_activity_time (activity_key=? AND metric=?)`.

Die Messung ist synthetisch und keine Aussage über ein reales Gerät oder Produktionsbestände.

### Cache-Korrektheit, geordnete Quellensignatur v4 und begrenzte Live-Nachprüfung

Der Signatur-Cache ist an eigene `OPEN_READONLY`-Verbindungen für Haupt- und Track-DB gebunden und beobachtet
deren SQLite `PRAGMA data_version`. Diese Verbindungen können nicht schreiben; `data_version` ändert sich für sie
bei Commits anderer Verbindungen (App-Helper, rohe Writer, Restore/Reset-Transaktionen), nicht durch eigene
Schreibversuche. Rollback und uncommittete Transaktionen ändern die Version nicht. Dateiersetzung/-neuerstellung
wird über `fileKey`/Generation erkannt; In-Place-Überschreibungen derselben Datei über Größe/Änderungszeit und
einen Best-Effort-Inhalts-Fingerprint (FNV-1a vollständig ≤1 MB, sonst drei 64-KB-Proben). SQLite-eigene
WAL-Checkpoints/Commits auf derselben Datei ändern die Dateimetadaten, aber nicht die Generation, solange die
bestehende Read-only-Verbindung auf demselben Inode/Datei bleibt; dadurch invalidiert ein Checkpoint nicht den
gesamten Signatur-Cache. Ein gezielt präpariertes Überschreiben, das Größe/Mtime, den geprüften Inhalt und die
Verbindungsversion unverändert lässt, bleibt außerhalb dieser Best-Effort-Erkennung. LRU-Eviction schließt Monitore
fehlertolerant; Fehler in Monitor-/Marker-Abfragen werden nicht als Teil-Signatur gecacht, sondern lösen den
direkten Fallback aus.

Die frühere kommutative Aggregatsignatur (`v3`) war gegen Swaps/gegenläufige Änderungen blind (Werte-Tausch,
Zeitstempel-Tausch, gleich lange Provider-/Label-Texte, Metrik-/Einheitenwechsel, Dateiaustausch mit kollidierender
Quelle). `v4` ersetzt sie durch einen **geordneten SHA-256-Inhalts-Hash** über alle archivrelevanten Quellzeilen
und -felder in fester Table-Scan-Reihenfolge (length-framed: Observation-Felder, Unified-Band-Felder,
FIT-Provenienz, Track-Sessions und alle Track-Punktfelder inkl. Provider). Version und Zeilenmarker werden in
derselben Read-only-Transaktion wie der Hash gelesen, damit ein paralleler Commit nicht Version und Snapshot
mischt. Kein Schema-/Trigger-/Durability-Eingriff; die Signatur steht weiterhin in der bestehenden State-Spalte.
Alte `v3`-Stände lösen den bestehenden datenerhaltenden Resync aus.

#### Begrenzte Live-Nachprüfung statt synchronem Voll-Hash bei jedem Live-Commit

`ActivityMigration.legacySignature`/`isStale` bleiben der exakte, synchrone Vertrag (Worker, explizite Aufrufe,
Prozessstart). `ActivityRepository.load` nutzt für den wiederholten Activity-Load eine begrenzte Prüfung:

- Ändert sich nur `data_version` derselben Monitor-Generation und zeigt der Snapshot einen Live-Commit
  (`MAX(events.id)` gestiegen) ohne neue `observations`/`fit_observation_provenance`-Zeilen, bleibt der
  vollständige, gesicherte Archivstand sichtbar; der Load meldet `sourceCheckPending=true` und einen
  nicht-abgeschlossenen Migrationsstatus (`PENDING`, UI-Status `act_source_check_pending`, nicht als frisch
  ausgegeben). Ein einzelner Hintergrund-
  Prüfer (Daemon, ein Thread, pro Pfad koalesziert) führt die exakte Prüfung nach einem adaptiven Intervall
  `clamp(8 × letzte Hashdauer, 2 s, 30 s)` aus. Scheitert oder verzögert sich der Hintergrundprüfer, bleibt der
  Zustand pending und der nächste Load fällt auf die exakte Prüfung zurück; ein Prozessneustart verliert den
  Pending-Zustand und hashed kalt.
- Sobald eine Live-Historie existiert (mindestens ein Live-Event), werden gleichgenerationelle Quelländerungen
  mit relevanten Zeileninserts (`MAX(rowid)` in Observations/Provenienz gestiegen) sofort im Hintergrund
  eskaliert; unklassifizierte UPDATE/DELETE-Änderungen während Live-Commits bleiben pending und werden innerhalb
  der adaptiven Obergrenze sicher nachgeprüft. Dateiersetzung/-overwrite, Track-Änderungen, Schemaänderungen,
  Monitor-/Markerfehler oder fehlende Live-Historie gehen weiterhin durch die exakte synchrone Prüfung (und
  bestehende Regressionstests ohne Live-Events bleiben synchron). Eine relevante Änderung wird damit nicht
  dauerhaft übersehen; die maximale Aktualisierungslatenz für unklassifizierte gleichzeitige Updates ist durch
  Intervall + Hash + Resync begrenzt und wird gemessen.

Regressionstests (`ActivitySourceSignatureCacheInstrumentedTest`, 44 Tests) enthalten die fünf unveränderten
v3-Kollisionsregressionen (Werte-/Zeitstempel-Tausch, gleich lange Provider-/Label-Änderungen, Metrik-/Einheiten-
wechsel, Dateiaustausch/Copy-Over; Anzeige, ActivityBackup-Export, DatabaseBackup) sowie zusätzliche Tests für
Pending-Sichtbarkeit, Hintergrund-Nachprüfung, relevante Inserts während Live-Commits, begrenzte unbekannte
Updates, Restart/Abort, Restore, Reset, Dateiaustausch und gesicherte Alt-Serien. Die fünf Kollisionsfälle schlagen
auf `v3`-Basis fehl (Lauf `52752726457`, XML 19/5/0/0, Artefakt `18242885714`) und bestehen mit `v4`; nach den
Review-Fixes (Head `1e79fd55c3b8a5bdf58e93bf9d16a3ec13d5679b`) besteht die gesamte Klasse mit **32/0/0/0** (Lauf
`52875704337`, Artefakt `18293882452`); nach der P2-Fehlerpfad-Nachbesserung (Head
`bef9c79140191a398b0def99f16a266d37935dc0`) mit **33/0/0/0** (Lauf `52941143173`, Artefakt `18320609045`);
nach der Synchronpfad-/Backup-Nachbesserung (Head `e4ff359d42ff82446c6cf4f7c48b63075cea80c0`) mit **41/0/0/0**
(Lauf `52964041885`, Artefakt `18330077665`); nach den Review-Bedingungen F1460-1..4 (Code-Head
`59554e35ea62443f9f965a8ef2a4afea3596c5dd`, Merge mit aktuellem Main) mit **44/0/0/0** (Lauf `53014493536`,
Artefakt `18351013115`).
Frühere v4-Referenz: Lauf `52812589773`, XML 25/0/0/0, Artefakt `18266727906`, Head
`8e2ba19487577077b81ee08ffd587fdc20c57052`.

#### Gesichertes Archiv nach Korrekturen

`activity_bands` folgt der aktuellen Quelle (z. B. calories null / distance 4200 nach Metrikwechsel); Track-Punkte
werden für Zeitstempel, die in der Quelle vorkommen, vor dem Einfügen ersetzt. `activity_series`/`activity_laps`
bleiben upsert-only, und Track-Punkte an in der Quelle fehlenden Zeitstempeln bleiben erhalten. Dadurch bleiben
bewusst im Archiv und in `ActivityBackup.export`/`DatabaseBackup` sichtbar: ersetzte alte Metrik-/Einheitenreihen
(z. B. alte `activity_calories`-Serie neben neuer `activity_distance`-Serie) und Punkte gelöschter Track-Zeitstempel.
Die Activity-Karte zeigt die aktuellen BAND-Felder; Profilabfragen lesen die gesicherten Serien der aktiven
Band-Keys (deshalb kann eine bewusst archivierte alte Serie dort weiter erscheinen). Explizites Löschen einer
Aktivität/Spur über die UI entfernt sie gemäß Vertrag. Ein eigener Test prüft Anzeige, Export und Backup auf diese
Alt-Serien/Alt-Punkte (Head `8e2ba194`, Lauf `52812589773`).

#### Synchronpfad-Nachbesserung (Head `e4ff359d`, Lauf `52964041885`)

- **Ursache des 4,83-s-Loads:** Ein einzelner Activity-Load bei 300k führte `sync_source_changed` aus, weil
  (a) ein SQLite-Checkpoint die Main-Datei ändert, ohne `PRAGMA data_version` zu erhöhen, und der Monitor die
  Verbindung deshalb verwarf (neue Generation) und/oder (b) der FIT-Import `ObservationRollups.ensureSchema`
  Tabellen anlegt und damit `schema_version` ändert; `checkFreshness` erzwang dafür einen synchronen Voll-Hash.
  Der Checkpoint-Test reproduziert (a) vorher (Load blockiert), der neue Schema-Test deckt (b) deterministisch ab.
- **Fix ohne Schema-/Durability-Änderung:** `ReadOnlySourceMonitor` behält die Verbindung gleicher Generation bei
  Metadaten-/Content-Änderung ohne `data_version`-Wechsel und rotiert eine Epoch im Token; `checkFreshness` kann
  den Cache dadurch nie als frisch wiederverwenden. Bei vorhandener Live-Historie (Events-Marker) wird die
  Verifikation sofort im Hintergrund geplant, der Load liefert in ~5–19 ms den letzten verifizierten Archivstand
  mit `sourceCheckPending=true`/`PENDING`. Ohne Live-Historie bleibt der bestehende synchrone Overwrite-Pfad
  (Dateiaustausch/In-Place-Overwrite-Tests unverändert sofort sichtbar). Auch eine Schemaänderung während
  Live-Historie wird als pending Hintergrund-Recheck behandelt; ohne Live-Historie bleibt exakt synchron.
  Ein Fehler im Hintergrund bleibt als pending/failed sichtbar; der nächste Load fällt auf die exakte Prüfung
  zurück. Keine Änderung an Recorder-Queue/Recovery/BLE, kein Schema-/Durability-Eingriff.
- **Aufrufer/UI-Thread:** `ActivitiesView.refresh()` lädt auf einem eigenen Hintergrund-Thread (Main-Looper bleibt
  frei; Test `REVIEW_UI_SYNC_HASH mainHeartbeatMs=3,569 syncHashMs=1431 source=ActivitiesView.refresh`).
  `ExportActivity.pickPositionTrack`/`writePositionTrack` nutzen den bestehenden Executor; Backup/Restore laufen
  in `ExportActivity`-Executor bzw. `DailyBackupWorker`/`DatabaseRestoreJournal`; `ActivityBackup.export` wird
  produktiv nur aus `DatabaseBackup` (Worker/Executor) aufgerufen. Der UI-Hauptthread führt keinen langen
  Quell-Hash aus. `REVIEW_SYNC_LOAD checkpointLoadMs=5,321 pendingAfter=true syncTrigger=false` und
  `schemaChangeLoadMs=3,598 pendingAfter=true syncTrigger=false` belegen die nicht-blockierende Pending-Route.
- **Neue Regressionen:** `checkpointMetadataChangeStaysFastPendingAndConvergesWithoutSyncHash`,
  `schemaChangeDuringLiveHistoryStaysPendingInsteadOfSyncBlocking`,
  `activitiesViewRefreshKeepsMainLooperResponsiveDuringSyncSourceHash`, plus Backup-/Restore-Tests für
  Snapshot-Trennung, Archiv-/Signaturfehler während Backup, Track-Änderung nach Track-Snapshot, fehlgeschlagenen
  Restore/Prozessabbruch mit vorherigen Werten sowie PENDING-Reader-Validierung (`ActivityBackup.validateAll`).
  Export-Tests decken Fehler/leer/Retry, Rotation, Dismiss/Re-Klick, Destroy-Race und synthetischen GeoJSON-Export ab.

#### Review-Bedingungen F1460-1..4 (Code-Head `59554e35`, Lauf `53014493536`)

- **F1460-1 (Hintergrundprüfung vs. Restore/Reset):** `runPendingVerification` übernimmt denselben
  `RestoreQuiescenceGate.beginWriter()`-Lease wie `ActivityMigrationWorker` und prüft vor Hash, nach Hash sowie vor
  und nach dem Migrationsbeginn `RestoreQuiescenceGate.isExclusive()`/`PendingRestoreRecovery.isRunning`. Ist der
  exklusive Gate aktiv oder beginnt eine Recovery, wird die Prüfung mit 2-s-Retry verschoben (kein Schreiben der
  Activity-Datenbank, kein `failed`-Marker, kein Datenverlust); die Prüfung wird nach Freigabe erneut ausgeführt.
  Drei deterministische Latch-Tests decken aktiven Hash + erfolgreicher Restore, Migrationsbeginn + Reset sowie
  Hash + fehlgeschlagener Restore/Rollback + Prozessneustart ab; Archivwerte/Status bleiben während Exclusive
  unverändert, Reset wird nicht wiederbelebt, danach Konvergenz.
- **F1460-2 (API < 35):** Der künstliche `Build.VERSION.SDK_INT < 35`-Zwang zum synchronen Fallback wurde entfernt;
  Read-only-Monitor, Signaturcache und Pending-Hintergrundpfad gelten nun auch auf älteren unterstützten APIs.
  `withReadSnapshot` nutzt auf API ≥ 35 `beginTransactionReadOnly`; auf API < 35 laufen dieselben Read-only-Abfragen
  ohne Cross-Table-Transaktion (gemischte Snapshots sind möglich und führen nur zu zusätzlichen Rechecks, nie zu
  COMPLETE ohne Signaturgleichheit). Ein echter API-<35-Emulatorlauf ist in dieser Umgebung nicht verfügbar und
  bleibt dokumentierte Testgrenze; alle Perf-/Lastwerte sind API-35-synthetisch.
- **F1460-3 (Failed-Marker):** Ein bekannter fehlgeschlagener Hintergrundprüfer, eine fehlende Snapshot-Signatur
  oder ein bereits als `FAILED`/`source_check_failed` markierter Zustand schreibt im Activity-Export/Backup nun
  `status=FAILED` + `error=source_check_failed` (nicht bloß `PENDING/source_check_pending`). Nur ein laufender
  Mismatch ohne bekannten Fehler bleibt `PENDING/source_check_pending`. Tests prüfen Export, DatabaseBackup,
  Restore-Konvergenz und unverändert fallende historische COMPLETE-Assertions (nicht überschrieben).
- **F1460-4 (selectedTrackId):** `ExportActivity` speichert `selectedTrackId` in `onSaveInstanceState` und stellt es
  in `restoreSelection` wieder her; der synthetische GeoJSON-Exporttest recreatet die Activity vor
  `writePositionTrack` und prüft Feld- und Dateierhalt. Keine Vertrags-/Schemaänderung.
- **Altbuild-v23-Lücke:** Ein echter älterer v23-Build ist nicht verfügbar; nur aktueller Reader/`validateAll` +
  Restore sowie statische Parser-Kompatibilität sind belegt. Keine Altbuild-Abnahme behauptet.
- **Aktueller 44-Test-Lauf:** Lauf `53014493536`, XML **44/0/0/0**, Artefakt `18351013115`; 300k synthetische Last:
  Load p50/p95/max `8,803/14,523/653,027 ms` (n=121, einzelner Scheduling-Ausreißer), 0 rejected/failed/busy,
  Backup-Audit COMPLETE, `sync_source_changed` nicht im Live-Lauf; Details im Abschlussbericht.

#### Review-Fixes B1/P1/P2/U1 (Head `1e79fd55`, Lauf `52875704337`; P2-Fehlerpfad-Nachbesserung `bef9c791`, Lauf `52941143173`)

- **B1 (ehrliche Backups/Exporte):** `DatabaseBackup.write` erstellt einen konsistenten Track-Snapshot
  (`VACUUM INTO`, temporär im Cache, danach geschlossen/gelöscht) und berechnet `ActivityMigration.sourceSignatureForBackup`
  über genau den Main-Snapshot und Track-Snapshot, die in die ZIP geschrieben werden. `ActivityBackup.export`
  setzt den State nur dann auf `COMPLETE`, wenn gespeicherte Signatur und erwartete Snapshot-Signatur übereinstimmen
  (sonst `PENDING` mit Phase `TRACKS`, Cursor -1, `signature=null`, `error=source_check_pending` bzw.
  `source_check_failed`; Archivzeilen bleiben erhalten, keine Schema-/Versionsänderung, v23 bleibt kompatibel).
  `ActivityRepository.load` erkennt diese Marker und migriert/rekonstruiert synchron beim ersten Load; alte
  v23-Backups bleiben unverändert lesbar. Standalone-`ActivityBackup.export` prüft dieselbe Signatur. Abgedeckt:
  Pending-Export/Backup, Hintergrundfehler, Quelleänderung während Snapshot/Backup, Restore/erster Load, Neustart,
  alte vollständige v23-Backups.
- **P1 (Loads während Hintergrund-Hash):** `stateLock` schützt nur noch kurze Snapshot-/Cache-/Statuszugriffe;
  lange Hashes laufen unter `hashLock` mit eigenen Read-only-Snapshot-Verbindungen außerhalb von `stateLock`.
  Normale Loads bleiben während laufender Prüfung pending und zeigen den letzten verifizierten Archivstand; es gibt
  keinen Monitor-Lock mehr, der sie für die Hashdauer blockiert. Generation-/Completion-Races, relevante Inserts,
  Fehler, konkurrierende Loads und Restart sind deterministisch getestet (inkl. `generationChangeDuringBackgroundHash...`).
  Im neuen Test `REVIEW_P1 loadDuringHashMs=2,466 backgroundHashMs=1059,0 loadsConcurrent=pending+lastVerified`.
- **P2 (Export-Picker off-main):** `ExportActivity.pickPositionTrack()` lädt Katalog/Punktzahlen über den
  bestehenden `executor` außerhalb des Hauptthreads; Request-Generation und Lade-Guard verhindern Doppelklicks,
  deaktivieren den Button während der Arbeit, öffnen den Dialog nur auf dem Main-Thread und verwerfen späte
  Ergebnisse nach `onDestroy`. Der Instrumentierungstest prüft Main-Looper-Heartbeat während blockiertem Loader,
  Re-Klick, Dialog/Dismiss und Destroy-Race; `ExportActivityTest` bleibt unverändert kompatibel.
- **U1 (Statuswortlaut):** eigene Strings `act_source_check_pending`/`act_source_check_failed` sowie
  `pos_export_load_failed` (Track-Ladefehler) in `values`,
  `values-de`, `values-es`, `values-fr`; `ActivitiesView` priorisiert pending/failed vor `act_db_migrating` und
  behauptet nie einen frischen Stand. `ActivityRepository.load` liefert `sourceCheckFailed=true` bei
  Quellprüfungsfehler; Read-only-Fehlerpfade nutzen einen No-op-`DatabaseErrorHandler`, damit eine beschädigte
  Quelle nicht still gelöscht/neu angelegt wird, sondern als Fehler sichtbar bleibt und nach Reparatur wieder
  `FRESH` wird.

Unveränderte unabhängige Reviewtests (`ActivityCacheIndependentReviewInstrumentedTest`,
`server/agent2-1460-review-rerun-1e79fd55` @ `5b7713e6`, Lauf `52875846656`, XML **10/3/0/0**, Artefakt
`18293149299`): 7/10 bestehen; die drei B1-Charakterisierungstests
`pendingArchiveIsShownAsPreviousDataButBackupActivityStateRemainsComplete`,
`backupTakenDuringPendingIsMismatchedButRestoreConvergesToBackupSource`,
`backgroundVerifierFailureIsVisibleThroughOldArchiveAndRecoversOnNextLoad` schlagen ausschließlich an ihren
alten `COMPLETE`-Erwartungen fehl (`expected:<[COMPLETE]> but was:<[PENDING]>`) — genau der behobene B1-Befund.
Die Tests wurden nicht verändert; die neuen B1-Tests decken die korrigierte Recovery ab.

#### Wiederholte Live-Last: identische Harness vorher/nachher (API-35, synthetisch, keine Hardware)

Harness: 60 s je Größe (0/20k/100k/300k Zusatz-Observations + Provenienz, 30 Aktivitäten/30 Tracks/600 Punkte),
Live-Angebote alle 250 ms über `BoundedLiveWriteQueue` (Kapazität 64) und `CirqaLocalLog`, Activity-Liste/Details
alle ~500 ms, FIT-Import mit neuer Aktivität nach 15 s, Roh-Korrektur nach 5 s, paralleler `DatabaseBackup.write`
nach 25 s; Gate-Haltedauer per 1-ms-Sampling der fairen WriteGate-Sperre, PSS per `Debug.getPss()`. Der
Fixture deklariert eine aktive FIT-Generation für die Zusatzquelle (der frühere Fixture ohne aktive Generation
löste beim ersten SQLite-Helfer einen ungewollten historischen Generationen-Kopiervorgang aus, der Migration und
Backup künstlich verlängerte; frühere 300k-Migrationswerte von ~58 s sind deshalb nicht mit dieser Harness
vergleichbar). Vorher = `v4`-Baseline `server/agent2-v4-baseline-live-harness` mit gleicher Harness/Probe/Fixture:
Lauf `52806926711`, Head `6575ce98a8fe790b126441c0579381fd20551a39`, XML 21/0/0/0, Artefakt `18265198830`
(nur Mess-Probe; Produktverhalten unverändert v4). Zwischenstand vor Review-Fixes = Lauf `52812589773`, Head
`8e2ba19487577077b81ee08ffd587fdc20c57052`, XML 25/0/0/0, Artefakt `18266727906`; die Harness-Methode ist
zwischen beiden Läufen identisch. Nach den Review-Fixes (Head `1e79fd55`) wurde dieselbe Harness mit identischem
Fixture/Probenumfang erneut ausgeführt (Lauf `52875704337`, XML 32/0/0/0, Artefakt `18293882452`, siehe Tabelle
unten).

| Größe (Zusatz-Obs/Prov) | Version | Rehashes im 60-s-Fenster | Activity-Load p50 / p95 / max | Detail p50 / p95 / max | Live-Update FIT / Korrektur | Live-Appends | Queue-Peak | Live-Write p95 / max | Gate-Hold p50/p95/max | Backup | DB/WAL nachher | PSS Peak |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 0 | Vorher `6575ce98` | 120 (`legacy_rehash`) | 8,89 / 15,49 / 116,06 ms | 1,45 / 2,27 / 5,65 ms | 115 / 109 ms | 241/241 | 1 | 2,20 / 13,59 ms | 1,12 / 3,30 / 13,26 ms | 119 ms | 540 KB / 437 KB | 109 MB |
| 0 | Nachher `8e2ba194` | 24 (`background_recheck` 23, `sync` 1) | 7,91 / 14,27 / 95,59 ms | 1,12 / 2,98 / 4,22 ms | 96 / 510 ms | 241/241 | 1 | 1,94 / 18,31 ms | 1,11 / 2,25 / 13,63 ms | 111 ms | 541 KB / 445 KB | 105 MB |
| 20k | Vorher | 122 | 162,82 / 173,57 / 420,99 ms | 1,54 / 1,89 / 5,43 ms | 423 / 409 ms | 241/241 | 1 | 2,16 / 11,48 ms | 1,11 / 3,34 / 6,66 ms | 1,96 s | 8,40 MB / 449 KB | 111 MB |
| 20k | Nachher | 24 | 7,68 / 169,46 / 256,30 ms | 1,09 / 1,62 / 6,13 ms | 260 / 511 ms | 241/241 | 1 | 2,02 / 13,56 ms | 1,11 / 2,26 / 14,07 ms | 2,02 s | 8,40 MB / 449 KB | 112 MB |
| 100k | Vorher | 61 | 989,46 / 1.082,13 / 4.069,31 ms | 1,54 / 2,63 / 5,45 ms | 4.925 / 4.419 ms | 242/242 | 5 | 4,37 / 1.138,96 ms | 1,12 / 10,14 / 1.144,26 ms | 10,84 s | 40,91 MB / 1,94 MB | 120 MB |
| 100k | Nachher | 9 (`bg` 6, `explicit` 1, `sync` 2) | 7,22 / 738,53 / 1.160,10 ms | 1,07 / 3,64 / 4,48 ms | 1.425 / 4.917 ms | 242/242 | 1 | 1,93 / 9,29 ms | 1,10 / 6,47 / 60,52 ms | 10,03 s | 40,96 MB / 515 KB | 118 MB |
| 300k | Vorher | 15 | 4.738,35 / 19.260,32 / 19.260,32 ms | 1,52 / 2,23 / 2,23 ms | 5.338 / 23.074 ms | 247/247 | 29 | 3,67 / 4.787,25 ms | 1,12 / 99,72 / 4.539,41 ms | 38,85 s | 123,06 MB / 2,28 MB | 124 MB |
| 300k | Nachher | 2 (`bg` 1, `sync` 1) | 7,23 / 12,64 / 4.838,71 ms | 1,16 / 2,08 / 5,40 ms | 4.844 / 14.855 ms | 241/241 | 1 | 2,02 / 18,70 ms | 1,11 / 3,41 / 11,24 ms | 36,53 s | 123,01 MB / 525 KB | 116 MB |

Alle 241/242/247/241 Angebote wurden in beiden Versionen persistiert (0 rejected/failed, 0 busy retries in der
finalen Version; 1 busy retry mit 250 ms in der Vorher-300k-Stufe). Kalte Signatur final: `3,73 / 157,44 /
1.019,56 / 4.595,56 ms` (0/20k/100k/300k); warm `0,62–0,97 ms`. Der finale 300k-Max-Load (`4,84 s`) ist ein
einzelner Load, der während der einen Hintergrund-Hashprüfung auf den Hash-Monitor wartet; p95 bleibt `12,6 ms`.
Die 300k-FIT/Korrektur-Aktualisierung (`4,84 s`/`14,85 s`) liegt im bestehenden linearen Hash-/Resync-Pfad.
Weiterhin gilt: ~2,9-GB-Produktionsdatenbank und S25-Hardware wurden nicht gemessen; aus ≤123 MB
Emulator-Fixtures wird kein Verhalten für 2,9 GB/S25 abgeleitet.

##### Fix-Nachher (B1/P1/P2/U1, Head `1e79fd55`, Lauf `52875704337`)

Identische Harness und Datenparität; `backupAudit{...}` prüft zusätzlich, dass der Live-Backup-State `COMPLETE`
mit Signatur und passenden Quell-/Archivwerten für FIT und Korrektur ist (kein stiller Mismatch).

| Größe | Activity-Load p50 / p95 / max | Detail p50 / p95 / max | Live-Write p95 / max | Gate-Hold p50/p95/max | Backup | Backup-Audit | Queue-Peak | Rehashes |
|---|---|---|---|---|---|---|---|---|
| 0 | 7,25 / 14,86 / 96,39 ms | 1,04 / 2,59 / 4,57 ms | 1,81 / 6,00 ms | 1,10 / 2,24 / 9,17 ms | 111 ms / 19.638 B | COMPLETE, Werte gleich | 1 | 25 |
| 20k | 6,91 / 13,19 / 243,62 ms | 1,02 / 1,47 / 4,11 ms | 1,84 / 5,08 ms | 1,10 / 3,54 / 5,51 ms | 2,19 s / 237.315 B | COMPLETE, Werte gleich | 1 | 25 |
| 100k | 7,14 / 11,32 / 1.132,97 ms | 1,05 / 1,53 / 4,51 ms | 1,87 / 5,48 ms | 1,11 / 3,96 / 6,64 ms | 11,13 s / 1.186.897 B | COMPLETE, Werte gleich | 1 | 9 |
| 300k | 7,29 / 11,42 / 4.826,97 ms | 1,08 / 1,81 / 5,23 ms | 1,83 / 7,55 ms | 1,11 / 3,38 / 6,75 ms | 40,85 s / 2.934.991 B | COMPLETE, Werte gleich | 1 | 4 |

Alle Angebote wurden persistiert (241/241/241/242; 0 rejected/failed/busy, 0 Busy-Retries). `REVIEW_P1` misst
getrennt: `loadDuringHashMs=2,466` während `backgroundHashMs=1059,0` (100k-Hash, paralleler Load pending mit
letztem verifizierten Wert). Der einzelne 300k-Max-Load (`4,83 s`) ist ein synchroner `sync_source_changed`-Hash
nach Generationswechsel (z. B. Checkpoint/Datei-Metadaten), nicht der Hintergrund-Hash; p95 bleibt `11,42 ms`.
Backup enthält jetzt zusätzlich die Konsistenzsignatur über Main-/Track-Snapshot (300k Backup `40,85 s` vs.
`36,53 s` vorher, bedingt durch den zusätzlichen Snapshot-Hash); der Backup-Audit ist in allen Größen konsistent.

##### Nachbesserung Synchronpfad (Head `e4ff359d`, Lauf `52964041885`) vs. Vorstand (`1b269439`, Lauf `52941143173`)

Identische synthetische Harness (60 s je Größe, 0/20k/100k/300k Zusatz-Observations+Provenienz, 4 Hz Live-Angebote,
Load/Detail alle ~500 ms, FIT bei 15 s, Korrektur bei 5 s, Backup bei 25 s; `scope=synthetic_no_hardware`).
Vorher = `1b269439` Lauf `52941143173`; Nachher = `e4ff359d` Lauf `52964041885` (XML 41/0/0/0, Artefakt
`18330077665`). Alle Angebote 241/241/241/241 (Nachher) persistiert, 0 rejected/failed/busy, 0 Busy-Retries;
Backup-Audit in allen Nachher-Größen `COMPLETE`, Signatur vorhanden, Quell-/Archivwerte gleich.

| Größe | Stand | Load p50/p95/max (n) | Detail p50/p95/max | Live-Write p50/p95/max | QueueWait p50/p95/max | Gate p50/p95/max (n) | FIT/Korrektur observed | Rehashes / Trigger | Backup | Main DB/WAL; PSS Peak |
|---|---|---|---|---|---|---|---|---|---|---|
| 0 | vorher | 9,563/21,501/145,198 ms (121) | 1,449/2,377/5,763 ms | 0,579/2,247/10,388 ms | 0,124/0,168/1,405 ms | 1,111/2,298/11,058 ms (91) | 137/506 ms | 26 / bg24, backup1, sync1 | 153 ms / 19.650 B | 540.672/440.872 B; 122.651 KB |
| 0 | nachher | 5,823/11,248/44,625 ms (121) | 0,829/2,028/14,132 ms | 0,488/1,768/14,112 ms | 0,080/0,160/40,145 ms | 1,093/3,285/13,690 ms (95) | 520/530 ms | 25 / bg24, backup1 | 73 ms / 19.630 B | 540.672/436.752 B; 127.285 KB |
| 20k | vorher | 9,164/15,964/562,791 ms (121) | 1,425/3,048/6,250 ms | 0,615/2,278/16,010 ms | 0,108/0,176/0,699 ms | 1,113/3,676/22,981 ms (86) | 556/512 ms | 26 / bg23, backup1, explicit1, sync1 | 3,136 ms / 237.379 B | 8.396.800/449.112 B; 127.903 KB |
| 20k | nachher | 5,743/8,752/10,339 ms (121) | 0,825/2,513/4,366 ms | 0,410/1,632/6,452 ms | 0,075/0,117/0,253 ms | 1,096/2,222/4,433 ms (81) | 512/508 ms | 25 / bg24, backup1 | 1.405 ms / 237.316 B | 8.400.896/449.112 B; 124.251 KB |
| 100k | vorher | 9,942/18,548/1.497,199 ms (119) | 1,502/3,123/5,112 ms | 0,555/2,291/8,747 ms | 0,123/0,321/6,113 ms | 1,112/5,862/11,701 ms (78) | 1.493/7.514 ms | 7 / bg4, backup1, explicit1, sync1 | 15.584 ms / 1.186.931 B | 40.914.944/524.288 B; 131.795 KB |
| 100k | nachher | 5,443/8,215/11,247 ms (121) | 0,823/1,240/4,564 ms | 0,443/1,405/19,720 ms | 0,077/0,127/0,224 ms | 1,094/3,265/19,052 ms (75) | 1.015/2.512 ms | 11 / bg9, backup1, explicit1 | 7.600 ms / 1.186.871 B | 40.910.848/449.112 B; 130.279 KB |
| 300k | vorher | 9,838/17,630/6.215,309 ms (110) | 1,550/2,635/6,194 ms | 0,614/2,793/22,615 ms | 0,128/0,741/3,095 ms | 1,118/5,580/14,728 ms (98) | 6.219/16.230 ms | 4 / bg2, backup1, sync1 | 57.337 ms / 2.935.070 B | 123.015.168/524.288 B; 135.018 KB |
| 300k | nachher | 5,794/9,394/18,697 ms (121) | 0,971/2,609/3,478 ms | 0,503/1,788/7,554 ms | 0,095/0,192/2,925 ms | 1,099/3,304/5,591 ms (73) | 3.524/13.533 ms | 4 / bg2, backup1, explicit1 | 27.718 ms / 2.934.993 B | 123.011.072/524.288 B; 136.587 KB |

Cold-Signaturen nachher `3,882/123,594/739,169/3.256,085 ms`, warm `0,425–0,794 ms`, initiale Migration
`65/59/82/125 ms` (0/20k/100k/300k). `REVIEW_P1 loadDuringHashMs=1,628 backgroundHashMs=1479` (100k) getrennt.
Die 300k-Aktualisierungsverzögerung für FIT/Korrektur (`3.524/13.533 ms`) bleibt der ehrliche Pending/Background-
Pfad (Intervall `clamp(8×Hashdauer,2 s,30 s)`), nicht ein UI-/Load-Block; `pendingLoads` 116/120/120/120.
Backup wächst durch den Snapshot-Signatur-Hash (300k `27,7 s`), bleibt konsistent. 2,9-GB-/S25-Ableitung: keine.

#### Option C (nicht implementiert, nur Vorschlag bei Owner-Entscheidung)

Falls für 2,9 GB sub-sekündige Kalt-/Live-Kosten gefordert sind, wäre eine persistente Änderungsverfolgung nötig:
Main-DB-Schema v13 mit einer Zeile `activity_source_state(id=1, revision)` und persistenten Triggern auf
`observations`, `fit_observation_provenance` und `unified_measurements` (nur `origin='band'`), die den Zähler bei
INSERT/UPDATE/DELETE erhöhen; Activity-DB-State speichert die zuletzt migrierte Revision (Bestand NULL → einmaliger
v4-Hash). Load vergleicht dann nur die Revision (O(1)) und resynct bei Änderung ohne Voll-Hash. Risiken: Row-Level-
Trigger-Overhead auf FIT-Massenimporten (vor Implementierung messen), Schema-/Backup-/Restore-Kompatibilität
(v23-JSONL + Trigger-Neuschreibung nach Restore/Reset, Altbackups), Durability-/Write-Gate-Änderung; nichts davon
ist in #1460 implementiert.

## Grenzen

- Ein grafischer Aktivitätseditor mit manueller Änderung von Anfang/Ende existiert im Produkt noch nicht;
  das Schema und die Synchronisation sind dafür vorbereitet (Start/Ende/Status in `activity_bands`).
- Bereits vor diesem Feature verdichtete oder gelöschte Quellreihen können nicht rekonstruiert werden;
  solche Bestände bleiben als `PARTIAL` erkennbar.
- Die Performance-Messung ist ein synthetischer Instrumentierungstest (30 Aktivitäten mit Profilen,
  Runden und 20 GPS-Punkten je Spur; 3 Durchläufe, Minimum). Gemessen auf dem API-35-Emulator
  (`ActivityDatabaseInstrumentedTest`, Lauf `52453631270`): Listen-/Detail-Gesamtladung Legacy
  `16.094 ms` vs. Aktivitätsdatenbank `10.947 ms`; einzelne 20-Punkt-Spur Legacy `0.638 ms`
  vs. Archiv `1.235 ms` (absolute Differenz < 1 ms, feste Query-Kosten; Testgrenze 5 ms).
  Die Werte werden im Log als `ACTIVITY_DB_PERF` ausgegeben und sind keine Aussage über reale
  Geräte-Hardware oder große Produktionsbestände.
