# Welle 15B – Kompatibilitätsbefund, Migrations- und Backup-Entwurf (DECISION_REQUEST)

Status: **Owner-Freigaben umgesetzt in Welle 15B.1** (A2-Normalisierung, Backup-Format v22, counters-only Diagnose,
kein Altprovenienz-Export). Der historische Entwurf unten bleibt als Entscheidungsgrundlage erhalten; Umsetzung und
Altbuild-Evidenz stehen im Abschnitt „Umsetzung Welle 15B.1“. Bestehende Welle-13C-Datenbanken mit exakt bekanntem
Fingerprint werden nun atomar migriert; unbekannte/inkompatible Schemata bleiben fail-closed. Die neue
Backup-Version 22 wird von alten Builds vor dem Provenienzparser abgelehnt.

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


## Umsetzung Welle 15B.1 (Owner-Freigaben A2 + Backup v22 + Diagnose, kein Export)
- **A2-Migration (Q1):** `CirqaDatabase.ensureGenericObservationProvenanceAvailable` validiert weiterhin read-only;
  nur die exakte Welle-13C-Tabellen-DDL plus Index aus Build `79045c88` wird als bekannter Alt-Fingerprint akzeptiert.
  Die Migration läuft unter fairem `CirqaSqliteWriteGate` mit Recheck innerhalb einer SQLite-Transaktion:
  Rename der Alt-Tabelle→neue normalisierte DDL/Index→zeilenweise Übernahme aller Spalten (Typen/Werte erhalten;
  nur `vendor`/`protocol`/`decoder_version`/`quality_code`/`time_basis` werden mit derselben Unicode-`isBlank`-Regel
  wie der Writer normalisiert: leer/Whitespace-only→`NULL`, führende/nachfolgende Leerzeichen bleiben verbatim)→
  vollständige Zeilen-/Wertparität→`PRAGMA foreign_key_check`→Schema-Recheck→Drop Alt-Tabelle→Commit. Jeder Fehler
  rollt zurück und erhält Originaltabelle und -zeilen; `GenericProvenanceMigrationDiagnostics` speichert non-portable
  nur Status, Zeilenzahl, fünf Feldzähler und Fehlerstufe/-typ, keine Werte/IDs/Texte. Wiederöffnen führt keine DDL
  aus; paralleles Helper-Open migriert einmal; unbekannte Schemata bleiben fail-closed. Debug-only SIGKILL-Test bricht
  nach Copy vor Commit ab und belegt Originalerhalt + erfolgreiche Wiederholung. Kein Export der Altprovenienz.
- **Backup v22 (Q2):** `BACKUP_VERSION=22` mit unverändertem Eintragssatz wie v21. `prepareRestore` akzeptiert v20
  (→`UNATTRIBUTED`), v21 (→`V21_ENTRIES`) und v22 (→`V22_ENTRIES`); Prüfsummen/Manifest/Größen/Records/FK-Referenzen
  werden vor Restore validiert. JSON-`null` bleibt `null`, Literalstring `"null"` bleibt `"null"` (keine pauschale
  Umschreibung; `nullableString` trennt beides). Portable Konfiguration und gelerntes Modell bleiben erhalten;
  `measurement_device_selection` bleibt non-portable.
- **Echte Altbuild-Artefakte (isolierte API-35-Emulatoren, keine Produktionsdaten):**
  - Build `79045c88` (reale Welle-13C-App) erzeugte über die alten Produktionspfade eine alte SQLite-DB
    (339.968 Byte; `protocol TEXT NOT NULL`, 2 Provenienzzeilen, `storage_migrations`-Marker, `user_version=12`)
    und ein echtes v21-Archiv (6.337 Byte, 30 Entries, 2 Generic-Provenienzzeilen, Profil `Legacy V21 Fixture`,
    gelerntes Modell 884 Byte). Beide wurden als Base64-Testassets in die neuen Tests übernommen; die neue App
    migriert die reale Alt-DB paritätisch und restauriert das reale v21-Archiv in frische Instanzen. Ein aus dem
    realen v21-Archiv abgeleitetes v22-Archiv (Manifestversion 22, identische Entries/Prüfsummen) lehnte derselbe
    alte Build mit „Backup-Version wird nicht unterstützt“ ab; Zielzeilen und Zielprofil blieben unverändert.
    Der alte Parser (`getString("protocol")`) koerzierte bei einem v21-Line mit JSON-`null` tatsächlich zu `"null"`
    (Befund bestätigt); die neue App behandelt JSON-`null` und Literal `"null"` getrennt.
  - Build `2d197cd1` (alte App vor v21) erzeugte ein echtes v20-Archiv (5.852 Byte, 28 Entries, 2 kanonische
    Zeilen, Profil `Legacy V20 Fixture`, gelerntes Modell 531 Byte) als Testasset; die neue App liest/validiert/
    restauriert es als `UNATTRIBUTED` und erhält Profil/Modell.
  - Alte-Build-Läufe auf isolierten API-35-Emulatoren: `79045c88`-Fixture/Reject API-35 `51680245464` (5/0/0/0,
    inkl. realem DB-/v21-Export, v22-Ablehnung vor Mutation, Literal-`null`-Befund); `2d197cd1`-Fixture API-35
    `51682424374` (6/0/0/0, realer v20-Export). Keine Hardware-/Produktionsdaten.
- **Grenzen:** Kein automatischer Downgrade-Pfad/Reparatur neuer Schemata durch neue oder alte Builds; alte Builds
  können v22 nicht lesen und unterstützen nullable Protokollzeilen nicht als Downgrade-Semantik. Wiederherstellung
  eines alten Stands nur über aktuellen Build/Backup. Keine Produktionsdatenbank-, Hardware- oder Release-Aktion.
