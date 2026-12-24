# Welle 15B – Kompatibilitätsbefund, Migrations- und Backup-Entwurf (DECISION_REQUEST)

Status: **Entwurf/Entscheidung erforderlich** (Welle 15B, 24.12.2026). Keine Tabellenmigration und keine neue
Backup-Formatversion sind implementiert. Bestehende Datenbanken mit Welle-13C-Provenienztabelle werden bis zur
Owner-Entscheidung **fail-closed abgelehnt**; saubere/Alt-Schema-12-Datenbanken ohne diese Tabelle funktionieren
weiterhin additiv.

## 1. Reproduzierter Befund (echter Welle-13C-Build)

- Ausgangspunkt: Welle-13C-Main `79045c88` (Merge PR #1340), enthält S2 `5560f8a3`.
- Echter Build erzeugt mit lokalem CI-Toolchain: `:app:assembleDebug`, APK SHA-256
  `bf17e6965e3270c22b7c533d6f4955c1d8ec2df8ad16b8297ef07a1a44f8cc29`
  (nicht eingecheckt). Im DEX (`classes14.dex`, String bei Offset 4017768) steht exakt:
  `CREATE TABLE IF NOT EXISTS generic_observation_provenance` mit `protocol TEXT NOT NULL CHECK(length(protocol) > 0)`
  und ohne CHECK-Constraints auf `vendor`/`decoder_version`/`quality_code`/`time_basis`.
- Welle 15A (#1344, Main `22eee973`) ersetzte das durch die normalisierte Definition mit nullable `protocol`
  und Trim-Checks auf allen optionalen Textfeldern. `CirqaDatabase.ensureGenericObservationProvenanceAvailable`
  vergleicht die vollständige normalisierte `sqlite_master`-DDL von Tabelle **und** Index exakt.
- Folge: Jede Welle-13C-Datenbank mit alter Tabelle – **auch leer** – wirft beim ersten Helper-Open
  (`onOpen`) `IllegalArgumentException: generic_observation_provenance has an incompatible schema ...`.
  Das betrifft Recorder-Event-Append, Dashboard, Repository/History, Backup-Erstellung und Restore-Start,
  unabhängig davon, ob generische Messwerte existieren. Es wird nichts gelöscht/überschrieben; die alte
  Tabelle und alle Zeilen bleiben unverändert, die App ist mit dieser DB aber nicht benutzbar.
- Saubere DBs und Alt-Schema-12-DBs **ohne** die additive Tabelle werden weiterhin additiv ergänzt (getestet).
- Backup v21: Aktueller Encoder schreibt unbekanntes Protokoll als JSON `null`. Aktueller Parser akzeptiert das
  (`nullableString`). Welle 13C (`5560f8a3`) las `protocol` mit `item.getString("protocol")`; Androids
  `org.json` wirft dabei **nicht**, sondern liefert den Literal-String `"null"`. Der alte Parser würde also das
  erfundene Protokoll `"null"` akzeptieren und in seiner alten Tabelle persistieren – ein stiller Metadatenfehler.
  Die Manifest-Version ist weiterhin **21**, daher kann ein alter Build das neue Archiv nicht schon an der
  Version ablehnen. Alte v21-Archive mit echtem Protokoll bleiben für aktuellen Code lesbar; v20 bleibt lesbar
  und wird als `UNATTRIBUTED` ohne Provenienz restoret.

## 2. Reproduzierbare Regressionstests (isoliert, synthetische DBs)

In `GenericObservationProvenanceInstrumentedTest` ergänzt (Welle 15B):
- `welle13cEmptyLegacyProvenanceTableIsRejectedFailClosedWithoutMutation`
- `welle13cFilledLegacyProvenanceTableIsKeptIntactWhenRecorderDashboardAndRestoreFailClosed`
- `backupV21WithNullProtocolIsCurrentParseableButLegacyParserCoercesNullToLiteral`
- `concurrentFreshHelperOpensCreateOneValidSchemaOnFirstObservationWriteGate`

Die Fixture-DDL ist verbatim aus dem echten Welle-13C-APK extrahiert (Kommentar im Test mit Commit/APK-SHA);
getestet werden leere und befüllte alte Tabellen, unveränderte Tabelle/Zeilen nach fehlgeschlagenem Open,
Recorder-/Dashboard-/History-/Backup-/Restore-Pfade, v21-null-Protokoll-Parser (Literal-`null`-Koerzion) und
konkurrierendes Helper-Open unter dem fairen WriteGate. Kein Produktionsdatenbank-/Hardware-/Gerätezugriff.
Targeted API35 `51647355950` (PR #1349): 9 Tests / 0 Failures / 0 Errors / 0 Skips; Haupt-Build, Dependency Review
und Dependency Graph grün. Ein erster Lauf `51646088947` zeigte die alte Parser-Annahme (JSONException) als falsch;
der Test belegt seitdem die tatsächliche Literal-`"null"`-Koerzion.

## 3. Sicherer Migrationsentwurf (nur nach Freigabe umzusetzen)

**Empfohlen: Option A – enge, transaktionale In-Place-Kompatibilitätsmigration**

1. Voraussetzung/Fingerprint: Nur die exakt bekannte Welle-13C-Tabellen-DDL (und bekannte Index-DDL bzw. fehlender
   Index) wird akzeptiert. Jede andere Abweichung (zusätzliche Spalten, andere Typen/Checks) bleibt fail-closed –
   keine automatische Reparatur.
2. Ausführungsort: zentraler Schema-Migrationsschritt vor/bei Helper-Open unter dem fairen
   `CirqaSqliteWriteGate`; nach Sperre erneut read-only prüfen (`sqlite_master`). Öffnen/Prüfen/Migrieren
   erfolgt in **einer** SQLite-Transaktion mit `PRAGMA foreign_keys`-Beachtung; bei jedem Fehler Rollback.
3. Datenübernahme: neue Tabelle mit normalisierter DDL anlegen, **alle** Zeilen und Spalten 1:1 kopieren
   (inkl. `schema_version`, `source_kind`, aller optionalen Texte), alte Tabelle erst nach erfolgreicher
   Zähl-/Stichproben-/Constraint-Prüfung verwerfen, Index neu anlegen. Keine Backfill-/Default-Werte, keine
   erfundenen Protokolle, keine gelöschten Provenienzzeilen. Zeilenzahl und alle nicht-null-Werte müssen vor
   Commit übereinstimmen; `PRAGMA foreign_key_check` muss leer sein.
4. Alt-Zeilen mit Whitespace-only-Werten in optionalen Feldern oder `protocol` (alte Checks ließen das zu,
   neue Trim-Checks nicht): **nicht still normalisieren**. Empfehlung A1: Migration bricht vor jedem Schreib-
   Commit mit typisiertem Diagnosefehler ab (Original bleibt unverändert; Nutzer können Backup/Export oder
   explizite Normalisierung wählen). Alternative A2 (nur auf ausdrückliche Owner-Freigabe): Whitespace-only
   entspricht „unbekannt“ und wird wie im 15A-Modell als `NULL` übernommen; Zeilenzahl bleibt gleich, Wert wird
   als bewusste Normalisierung dokumentiert.
5. Sichtbarkeit/Recovery: Keine Migration im Read-Pfad mit stiller Teiländerung; wenn Migration fehlschlägt,
   bleibt Tabelle alt, Fehler wird klar gemeldet („Schema-Migration erforderlich“), keine Recorder-/Restore-
   Schreibaktion. Keine neue Crash-Recovery-Semantik (SQLite-Rollback genügt; offene Journal-/Prozessfälle nur
   im Rahmen der bestehenden Restore-Journal-Logik).
6. Tests für die Umsetzung: Alt-Leer/Alt-Befüllt (inkl. Whitespace-Fall), Alt->Neu->Alt-Neu-Roundtrip mit
   Paritätsvergleich aller Provenienzwerte, paralleles Helper-Open/WriteGate, Crash/Rollback während Migration,
   Recorder/Dashboard/Backup/Restore danach, CIRQA-Golden unverändert.

**Option B – nur Backup/Restore-gestützte Neuinitialisierung:** alte Tabelle exportieren/backen und DB neu
aufbauen. Sicherer für Schemafreiheit, aber erhöht Ausfall-/Risikopfad und widerspricht der additiven
Kompatibilitätsidee; nicht empfohlen.

**Option C – Status quo fail-closed:** keine Migration; jede Welle-13C-DB bleibt bis manueller Neuinstallation
unbenutzbar. Keine Release-Eignung für Bestandsnutzer; nur als Zwischenzustand vertretbar.

## 4. Backup-Versionierungsentwurf (nur nach Freigabe umzusetzen)

**Empfohlen: explizite neue Formatversion 22**

- Neue App schreibt Manifest `version=22` (gleiche Einträge wie v21; nullable `protocol` bleibt JSON `null`,
  keine erfundenen Werte). Alte Welle-13C-App lehnt v22 wegen unbekannter Version **vor** der Datum-Validierung
  ab (klarer Fail-closed-Fehler statt `JSONException` mitten im Provenienz-Parser).
- Neuer Parser/Restore akzeptiert weiterhin v20 (→ `UNATTRIBUTED`), v21 (inkl. nullable `protocol` aus 15A)
  und v22; v21-Archive mit echtem Protokoll bleiben vollständig kompatibel.
- Alternativ (nur falls Owner keine neue Version will): v21 beibehalten und die ältere Parser-Ablehnung bei
  `protocol=null` als bekannte Einschränkung dokumentieren; nicht empfohlen, weil die Version dann nicht
  zwischen alten/neuen Provenienzsemantiken unterscheidet.
- Tests für die Umsetzung: v20/v21/v22-Roundtrips in frische isolierte Instanzen, v21-null-Lesen, v22-Ablehnung
  durch alten Versionscheck, Prüfsummen-/Entry-Validierung, `BackupRestoreParityInstrumentedTest` + Golden.

## 5. DECISION_REQUEST (Owner)

1. Migration: **A1 (streng, Abbruch bei nicht-konformen Altzeilen)** oder A2 (Whitespace→NULL normalisieren)
   freigeben? Empfehlung: **A1**, danach A2 nur falls ein realer Altbestand betroffen ist. (B/C nicht empfohlen.)
2. Backup-Format: **neue Version 22** einführen und v20/v21 weiter lesen? Empfehlung: **ja**.
3. Inventar-/Diagnose-Umfang: genügt die read-only `sqlite_master`-Prüfung + typisierte Fehlermeldung, oder
   soll zusätzlich ein Export der alten Provenienztabelle vor Migration angeboten werden? Empfehlung: zunächst
   fail-closed + Diagnose; Export nur bei Bedarf.

Bis zur Entscheidung bleiben die neuen Regressionstests als Nachweis der Fail-closed-Grenze aktiv; keine
Migrations-/v22-Implementierung.
