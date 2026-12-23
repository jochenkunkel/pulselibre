# Herkunfts-/Metadatenverlust und Backup-Entscheidungsvorlage (Welle 11)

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
