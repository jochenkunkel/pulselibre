# Herkunfts-/Metadatenverlust und Backup-Entscheidungsvorlage (Welle 11, Stand Welle 15A korrigiert)

**Korrekturhinweis Welle 15A:** Die Tabellen unten sind der historische Welle-11-Ausgangsstand vor der Owner-Freigabe B.
Heute existiert die additive Tabelle `generic_observation_provenance` (Schema-Version bleibt 12) mit Backup v21,
FK-Cascade und validierter Herkunft; Welle 15A (#1344) modelliert unbekanntes/fehlendes/blankes Protokoll ehrlich als
`NULL` ohne erfundene Metadaten/Exception, normalisiert Store/Repository/Backup konsistent, verhindert FIT-/Generic-
Sample-ID-Überlappungen im Store und validiert die Tabelle vollständig read-only (Spalten/Typen/PK/FK-CASCADE/CHECKs/
Index, inkompatible Tabellen fail-closed ohne Auto-Reparatur). **Welle 15B:** produktiver kanonischer Schreibpfad (pulselibre#1348), generische Geräteauswahl-UI und
Schlaf-UI-Herkunfts-/Qualitätsanzeige (pulselibre#1350) sind umgesetzt/getestet; der Store ist produktiv verdrahtet.
Der frühere Stand „Store bleibt Test-/Auditadapter“ ist für den **Code-Pfad** historisch; Welle 15B.1/Q6 stellt klar:
Der Pfad ist produktiv erreichbar, aber der reale CIRQA-Adapter emittiert `cirqa.service.*`/Pair-Werte und History
ohne `Measurement`-Events, sodass **produktiv derzeit keine kanonischen Generic-Zeilen persistiert werden**; belegt
ist kanonische Persistenz nur mit virtuellen/Testadaptern. **Welle 15B.1 umgesetzt (Owner-Freigaben):**
A2-Migration nur des exakten Welle-13C-Fingerprints (atomar, Originalerhalt, Diagnosezähler, Parität/FK) und Backup
Format v22 (v20/v21/v22 lesbar; JSON-null vs Literal `"null"`; alte Builds lehnen v22 vor Datenmutation ab); echte
Altarchive aus `79045c88`/`2d197cd1` belegen die Grenze. Details in `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md`.
`INSERT OR IGNORE`/stille Konflikte im Store sind durch typisierte Outcomes ersetzt (Welle 13C/15A).

## Informationsverlust WearableObservation → CanonicalObservationRecord → HistoricalObservation
| Information | `CanonicalObservationRecord` | `HistoricalObservation` nach Speicherung | Bewertung |
|---|---|---|---|
| Geräteidentität | `deviceId` | `deviceId` | erhalten |
| Metrikname | `metric` | `metric` | erhalten, aber ohne Quell-Namespace |
| Messzeit | `measuredAtEpochMillis` (fehlend ungültig) | `measuredAt` | erhalten; fehlende Zeit wird abgelehnt, nicht erfunden |
| Wert | `value` (Double) | `value` | erhalten; Integer/Scalar-Typ geht verloren (nur Zahlwert) |
| Einheit | `unit` | `unit` | erhalten; unbekannte Text-Einheit bleibt uninterpretiert |
| Sample-ID | `sampleId` (leer wenn fehlend) | `sampleId` blank; `sampleIdAvailability` UN/AVAILABLE | vorhandene ID erhalten; leer vs. nicht vorhanden nur über Availability unterscheidbar |
| Empfangszeit | nullable `receivedAtEpochMillis` | nullable `receivedAt` + Availability | erhalten |
| Live vs. History (Ereignisart/Quelle) | nicht enthalten | nicht enthalten | **beabsichtigt nicht persistiert** – kein Schemafeld; keine Erfindung aus Timestamp/Adapter |
| Hersteller/Modell/Metadaten | nicht enthalten; Metadata-Events werden nicht geschrieben | nicht enthalten | **bewusst nicht persistiert** im kanonischen Store (separater Live-Metadata-Store existiert, wird aber nicht verbunden) |
| Protokoll/Decoder-Version | nicht enthalten | `provenance=null` → `UNATTRIBUTED` | **bewusst nicht als FIT erfunden**; Vendor-Protokoll im Schema nicht darstellbar |
| Qualität/Zeitbasis | nicht enthalten | `qualityKind=UNKNOWN`, `timeBasis=UNKNOWN`, Availability UNAVAILABLE | **nicht attestiert** (keine Fälschung als PROFILE_VALID/DIRECT) |
| FIT-Provenienz | nicht enthalten | nur bei vorhandenen FIT-Quellen; generische Zeilen nicht | FIT-Semantik bleibt FIT-spezifisch |
| Backup/Restore | kanonische Zeile vollständig | kanonisch wiederhergestellt | Metadaten/Protokoll/Qualität/Live-Zustand fehlen auch nach Restore bewusst; `VIRTUAL_TRACKER_BACKUP_PARITY.md` trennt dies |

**Wichtig:** Ein Test mit neuen Repository-/Context-/Store-Instanzen im selben Instrumentierungsprozess ist **kein**
echter OS-Prozessneustart. Der Test heißt daher
`virtualDevicesBackupRestorePreservesBothIdentitiesConfigurationAndFreshInstances`; statische/In-Memory-Zustände
werden nicht zurückgesetzt. Backup-/Restore-Tests prüfen mehrere Geräte (Alpha/Beta), gleiche Zeitstempel
verschiedener Geräte, Konfiguration, idempotenten Re-Import und den dokumentierten Konfliktfall (geänderter Wert bei
gleicher Identität bleibt unter aktuellem `INSERT OR IGNORE` ignoriert).

## DECISION_REQUEST (langfristig benötigte Metadaten)
Das bestehende Schema kann Vendor-Protokoll/Decoder, Live-vs-History, Qualität, Zeitbasis und Geräte-Metadaten nicht
generisch darstellen. Optionen:
- **A) Status quo:** generische Zeilen bleiben unprovenanziert (`UNATTRIBUTED`/`UNKNOWN`); keine Schemaänderung,
  Verlust bleibt dokumentiert und für Analyse sichtbar. Keine Vendor-Metadatenbehauptung.
- **B) Schema vNext (nur mit gesonderter Owner-/Migrationsfreigabe):** additive nullable Provenienztabelle/Spalten für
  generische Hersteller (vendor, protocol, decoderVersion, sourceKind LIVE/HISTORY, quality, timeBasis,
  received vs measured), inkl. Backup-/Restore-/Validierungs-/Migrationsplan; FIT-Felder bleiben unverändert getrennt;
  generische Metadaten analog `live_device_metadata` mit Quelle/Beobachtungszeit.
- **C) Keine Persistenz, nur Replay/Sidecar:** nicht empfohlen (zweite Persistenz außerhalb SQLite/Backup, Risiko
  inkonsistenter Restore-Snapshots).

Bis zur Entscheidung: keine Schemaänderung/Migration, keine erfundene FIT-Provenienz, keine zusätzliche DB; der
kanonische Store bleibt Test-only. Umsetzung von B wäre ein eigener endlicher Slice (siehe AP-Matrix).


## Welle 15B Nachtrag: Welle-13C-Bestandstabellen und Backup v21/null
- Ein echter Welle-13C-Build (Commit `79045c88`) enthält `protocol TEXT NOT NULL CHECK(length(protocol) > 0)` ohne
  Trim-Checks auf optionalen Feldern. Welle 15A (#1344) akzeptiert nur die normalisierte nullable Definition; alte
  Tabellen (auch leer) werden beim Helper-Open fail-closed abgelehnt, ohne Daten zu löschen/zu überschreiben.
- Backup v21 mit `protocol=null` wird vom aktuellen Parser gelesen; Welle 13C las `protocol` mit
  `JSONObject.getString`, das JSON-`null` zum Literal `"null"` koerziert und damit ein Protokoll erfinden würde.
- Regressionstests und sicherer Migrations-/Backup-v22-Entwurf (Empfehlung A1 + v22) stehen in
  `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md`; Umsetzung erst nach Owner-Freigabe.
