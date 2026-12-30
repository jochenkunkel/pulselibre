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
unverändert. Ein wiederholbarer Nachtrag erfolgt über die versionierte Legacysignatur (`v2`): bereits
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
   `position_tracks.db` sind dieselbe Signatur (`s=0:0:0.0:0.0,p=0:0.0:0.0:0.0`); die Migration legt
   keine leere Track-Datenbank an, sodass der erste Load nach erfolgreicher Migration keinen unnötigen
   Neuaufbau auslöst. Echte spätere Track-/Quelldatenänderungen ändern die Signatur weiterhin. Ändert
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

### Cache-Korrektheit und Quellensignatur v3

Der Signatur-Cache ist an eigene `OPEN_READONLY`-Verbindungen für Haupt- und Track-DB gebunden und beobachtet
deren SQLite `PRAGMA data_version`. Diese Verbindungen können nicht schreiben; `data_version` ändert sich für sie
bei Commits anderer Verbindungen (App-Helper, rohe Writer, Restore/Reset-Transaktionen), nicht durch eigene
Schreibversuche (die abgelehnt werden). Rollback und uncommittete Transaktionen ändern die Version nicht und
bleiben bis zum Commit unsichtbar. Dateiersetzung/-neuerstellung wird über `fileKey` und eine neue Generation
erkannt; fehlende Dateien werden als `absent`, beschädigte/geschlossene Monitore über den direkten Fallback
(`legacySignatureDirect`) behandelt. LRU-Eviction schließt Monitore fehlertolerant; ein Fehler in einer
Monitor-Abfrage wird nicht als Teil-Signatur gecacht, sondern wirft in den Fallback.

Die Quellensignatur (`v3`) erfasst zusätzlich zu den bisherigen Aggregaten Zeitstempel-Min/Max/Summe,
Profil-Zeitfenster, Track-Punktfelder (Genauigkeit, Höhe, Geschwindigkeit, Peilung, Provider-Länge) und
Provenienz-Quellenzahl. Änderungen an Haupt-, Track- und Unified-Datenquellen (späte Importe, Korrekturen,
Löschungen), Restore/Reset und Dateiersetzung müssen nach dem Commit beim nächsten Laden sichtbar sein; Tests
prüfen erwartete Inhalte statt Cache-Zähler. Eine einmalige Abweichung alter `v2`-Stände löst den bestehenden,
datenerhaltenden Stale-/Resync-Pfad aus (Archive werden nur upserted).

Zusätzlich zum SQLite-`fileKey`/Generationswechsel erkennt der Monitor In-Place-Überschreibungen derselben
Datei (gleicher Pfad/Inode, z. B. Copy-Over) über Größe/Änderungszeit und einen schnellen Inhalts-Fingerprint
(vollständiger FNV-1a-Hash für Dateien ≤ 1 MB, sonst drei 64-KB-Proben Anfang/Mitte/Ende). Das schließt die
reproduzierte Lücke „gleicher Pfad/Inode, andere DB-Datei“; ein gezielt präpariertes Überschreiben, das Größe,
Zeitstempel und die geprüften Bereiche unverändert lässt, bleibt außerhalb dieser Best-Effort-Erkennung.

#### Bekannte Grenze der Aggregatsignatur (Entscheidung erforderlich)

Die v3-Signatur ist bewusst eine kommutative Aggregat-/Prüfsumme, kein kryptographischer Vollhash. Auf
synthetischen Fixtures reproduziert (Probe-Lauf `52735008606`, XML 14/0/0/0, Artefakt `18235590092`):

- **Werte-Tausch in einer Transaktion** (z. B. `activity_calories` 120 ↔ 240 zwischen zwei Aktivitäten):
  `data_version`/Cache erkennen den Commit, die v3-Signatur bleibt gleich; `ActivityRepository.load` liefert
  weiter die alten Archivwerte 120/240 statt der Quelle 240/120. Kein anderer Invalidierer greift; sichtbar in
  Aktivitätsliste, `ActivityBackup` und Backup-Export.
- **Zeitstempel-Tausch in einer Transaktion** zwischen zwei Aktivitäten: Signatur gleich; Archivstartzeiten
  bleiben alt (Quelle bereits getauscht); sichtbar in Sortierung/Zeitfenstern/Export.
- **Gleich lange Provider-Texte oder Track-Label** (`gps-aa` ↔ `gps-bb`, `Alpha` → `Bravo`): Signatur gleich;
  archivierte/exportierte Provider bzw. Track-Label bleiben alt.
- **Metrik-/Einheitenfeldänderung** (`activity_calories`/`kcal` → `activity_distance`/`m`) ohne
  Aggregatänderung: Signatur gleich; Archiv zeigt weiter `calories=120`, obwohl die Quelle keine
  Kalorienzeile mehr hat.
- **Haupt-DB-Austausch am selben Pfad** (atomarer Dateirename, gleiche Dateipfade) mit einer Quelle, deren
  aggregierte Signatur gleich ist: Dateiwechsel wird erkannt, Signatur bleibt gleich; das alte Aktivitätsarchiv
  bleibt erhalten und passt nicht mehr zur neuen Quelle.
- **In-Place-Copy-Over am selben Pfad/Inode**: Vor dem Inhalts-Fingerprint wurde die Dateiänderung gar nicht
  erkannt (alte Inhalte blieben); mit dem Fingerprint wird sie erkannt, bei kollidierender Quelle bleibt aber
  dasselbe Signaturproblem.
- **Restore (v23)**: `DatabaseBackup.restore` schreibt das Aktivitätsarchiv über `ActivityBackup.restore`
  unabhängig von der Signatur neu (bzw. leert es bei Altbackups für die Migration); der wiederhergestellte
  Archivinhalt passt zur wiederhergestellten Quelle (Probe: 120/240 nach Restore korrekt). Dieser Mechanismus
  ist wirksam, deckt aber keine normalen Quellkorrekturen ab.

Vollständige Änderungserkennung ist mit einer festen Menge kommutativer SQL-Aggregate nicht erreichbar
(Swaps/gegenläufige Änderungen erhalten Summen, Summenquadrate, Min/Max und Längen). Optionen zur Entscheidung:
(A) dokumentierte Aggregatgrenze akzeptieren (nur vertrauenswürdige Schreibpfade, die entweder die Signatur
mitändern oder ein Resync erzwingen), (B) geordneter Zeilen-Content-Hash (Kotlin-Streaming oder SQLite-Hash)
mit höheren Kaltkosten und häufigerer Neuberechnung bei Live-Commits, oder (C) persistenter Änderungszähler/
Trigger auf den Quelldaten (Schema-/Durability-Änderung, gesonderte Freigabe nötig).

Die gebundene Profilabfrage (`activity_key IN (...)`, Chunks zu 400) ist für 0, 1, 400, 401 und viele Bänder sowie
fremde, fehlende und mehrdeutige Quellen (mehrere Geräte am selben Start, `unified_band`-Vorrang vor Observation)
getestet. `ActivitySourceSignatureCacheInstrumentedTest` deckt außerdem Commit/Rollback/ungespeicherte Transaktionen,
parallele Writer/Loads, Haupt-/Track-DB-Neuerstellung, Backup/Restore/Reset, späte Importe, Korrekturen, Löschungen,
LRU-Eviction, geschlossene Monitor-Verbindungen mit Fallback sowie die Skalenstufen 0/20k/100k/300k ab.

Synthetische Skalenmessung (`ACTIVITY_SCALE`, 30 Aktivitäten/30 Tracks/600 Punkte, API-35, 3 Warmups + 11
alternierende Stichproben; 0/20k/100k/300k zusätzliche Haupt-DB-Beobachtungen + Provenienz, mit Inhalts-
Fingerprint): Kalt-Signatur `6,983/21,106/57,386/160,336 ms`, warme Signatur `1,525/1,199/1,187/1,162 ms`,
Activity-Liste+Punkte `10,603/10,128/9,140/8,773 ms` Median gegenüber Legacy-Liste+Punkte
`40,564/37,547/64,487/141,508 ms` Median; Streuung (SD) der DB-Messung `1,284/1,958/0,558/0,551 ms` (Max
`14,348/15,733/10,410/9,873 ms`). Lauf `52739859110` (Artefakt `18236964045`, XML 14/0/0/0, Head `9b106d06`).
Die Werte sind synthetisch und keine Aussage über reale Geräte oder die ~2,9-GB-Produktionsdatenbank.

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
