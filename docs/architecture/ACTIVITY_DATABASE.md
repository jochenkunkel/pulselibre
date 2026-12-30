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

### Cache-Korrektheit und geordnete Quellensignatur v4

Der Signatur-Cache ist an eigene `OPEN_READONLY`-Verbindungen für Haupt- und Track-DB gebunden und beobachtet
deren SQLite `PRAGMA data_version`. Diese Verbindungen können nicht schreiben; `data_version` ändert sich für sie
bei Commits anderer Verbindungen (App-Helper, rohe Writer, Restore/Reset-Transaktionen), nicht durch eigene
Schreibversuche. Rollback und uncommittete Transaktionen ändern die Version nicht. Dateiersetzung/-neuerstellung
wird über `fileKey` und Generation erkannt; In-Place-Überschreibungen derselben Datei zusätzlich über
Größe/Änderungszeit und einen Best-Effort-Inhalts-Fingerprint (FNV-1a vollständig ≤1 MB, sonst drei 64-KB-Proben).
Ein gezielt präpariertes Überschreiben, das Größe/Mtime und die geprüften Bereiche unverändert lässt, bleibt
außerhalb dieser Best-Effort-Erkennung. LRU-Eviction schließt Monitore fehlertolerant; Fehler in
Monitor-Abfragen werden nicht als Teil-Signatur gecacht, sondern lösen den direkten Fallback aus.

Die frühere kommutative Aggregatsignatur (`v3`) war gegen Swaps/gegenläufige Änderungen blind (Werte-Tausch,
Zeitstempel-Tausch, gleich lange Provider-/Label-Texte, Metrik-/Einheitenwechsel, Dateiaustausch mit kollidierender
Quelle). `v4` ersetzt sie durch einen **geordneten SHA-256-Inhalts-Hash** über alle archivrelevanten Quellzeilen
und -felder in fester Table-Scan-Reihenfolge (length-framed: Observation-Felder, Unified-Band-Felder,
FIT-Provenienz, Track-Sessions und alle Track-Punktfelder inkl. Provider). Kein Schema-/Trigger-/Durability-Eingriff;
die Signatur steht weiterhin in der bestehenden State-Spalte. Alte `v3`-Stände lösen den bestehenden
datenerhaltenden Resync aus (Archive werden per Upsert ergänzt).

Archiv-Abgleich: Track-Punkte werden für Zeitstempel, die in der Quelle weiterhin vorkommen, vor dem Einfügen
ersetzt (Provider-/Koordinatenkorrektur), während Punkte an in der Quelle fehlenden Zeitstempeln als gesichertes
Archiv erhalten bleiben. BAND-Zusammenfassungen werden beim Resync aktualisiert; `activity_series`/`laps` bleiben
wie dokumentiert upsert-only, sodass eine Metrik-/Einheitenänderung die BAND-Felder und die neue Serie aktualisiert,
die alte Serie aber als gesichertes Archiv erhalten bleibt.

Regressionstests (`ActivitySourceSignatureCacheInstrumentedTest`, 20 Tests) prüfen Anzeige, Archiv und
Backup/Export nach Werte-/Zeitstempel-Tausch, gleich langen Provider-/Label-Änderungen, Metrik-/Einheitenwechsel
sowie Dateiaustausch/Copy-Over. Die fünf Kollisionstests schlagen auf dem `v3`-Ausgangsstand fehl
(Lauf `52752726457`, XML 19/5/0/0, Artefakt `18242885714`) und bestehen mit `v4` (Lauf `52771479976`, XML
20/0/0/0, Artefakt `18249819331`).

Kostenvergleich (API-35, synthetisch, 30 Aktivitäten/30 Tracks/600 Punkte; Kalt-/Warm-Signatur und
Activity-Liste+Punkte, 3 Warmups + 11 alternierende Samples):
- **Option A (data_version → Zwangs-Resync, nicht implementiert):** der gemessene Resync-Pfad kostet als
  Proxy `67,9 ms / 666,4 ms / 5,1 s / 45,6 s` bei 0/20k/100k/300k Zusatzbeobachtungen (Lauf `52765599743` bzw.
  `52771479976`) und würde bei jedem Live-Commit sowie beim Prozessstart anfallen; wegen dieser Kosten verworfen.
- **Option B (`v4`-Content-Hash, implementiert):** Kalt-Signatur `6,4 ms / 157,9 ms / 1.014,3 ms / 4.487,5 ms`
  bei 0/20k/100k/300k Zusatzbeobachtungen (gleiche Fixture), warme Signatur `1,013 / 0,727 / 0,699 / 0,714 ms`;
  Activity-Liste+Punkte Median `7,613 / 6,426 / 5,809 / 6,433 ms` (SD `0,448 / 2,163 / 1,597 / 1,607`) gegenüber
  Legacy `26,324 / 26,003 / 49,050 / 114,363 ms` (p95 `30,120 / 33,100 / 65,220 / 128,310`). Lauf `52771479976`.
- **Live-Last (20k Zusatzbeobachtungen + Provenienz, paralleler `CirqaLocalLog`-Writer):** warme Signatur
  `0,673 ms`; Rehash nach Live-Commit `159,4 ms`; drei Activity-Loads `[11,1; 166,4; 207,1] ms`; 22 Live-Appends
  persistiert, Median `4,2 ms`, Max `8,7 ms` – Live-Writes werden durch den Read-Snapshot-Hash nicht blockiert.
- Grenze: Kalt-Hash und Rehash sind linear in der Zeilenzahl und damit bei großen Beständen teuer (300k-Zusatz-
  fixture ~4,5 s kalt); die ~2,9-GB-Produktionsdatenbank und S25-Hardware wurden nicht gemessen. Wenn sub-sekündige
  Kalt-/Live-Kosten bei 2,9 GB gefordert sind, wäre Option C (persistenter Änderungszähler/Trigger, Schema-/
  Durability-Änderung) eine gesonderte Owner-Entscheidung; Option B ist die kleinste korrekte Lösung ohne Schema-
  oder Trigger-Änderung.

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
