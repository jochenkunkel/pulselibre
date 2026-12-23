# S2: Vendor-Provenienz und Metadaten — technische Entscheidungsvorlage (Welle 12)

Status: **Owner-Entscheidung 23.12.2026: Option B freigegeben.** Additive generische Provenienztabelle inkl. Schema-,
Migrations- und Backup-Erweiterung wird in Welle 13C implementiert; der frühere Status „nur Vorlage“ ist überholt. Bestehendes Schema bleibt unverändert;
generische Zeilen bleiben `UNATTRIBUTED`/`UNKNOWN` (siehe `PROVENANCE_LOSS_AND_BACKUP_DECISION.md`).

## Tatsächlich benötigte Felder vs. optionale Zukunftswünsche
| Feld | Bedarf | Begründung |
|---|---|---|
| vendor/Hersteller-ID | erforderlich für echte Mehrhersteller-Herkunft | sonst Geräte nicht unterscheidbar; keine Ableitung aus FIT/Protocol |
| protocol/protocolVersion | erforderlich | Transport-/Datenprotokoll (z. B. synthetischer Test vs. späterer echter Adapter) |
| decoderVersion | erforderlich | Rohdecoder-Revision für Replay-/Qualitätszuordnung |
| sourceKind `LIVE`/`HISTORY` | erforderlich | geht heute verloren; beeinflusst Zeitbasis/Retention, nicht erfinden |
| qualityCode/qualityKind | erforderlich | `PROFILE_VALID` vs. unbestätigt/unknown; keine Erfindung |
| timeBasis | erforderlich | Messzeit vs. Empfangszeit/Zeitbasis muss trennbar bleiben |
| receivedAt | **bereits vorhanden** (`observations.received_at_ms`) | nur Provenienz-Relation ergänzen |
| deviceId/metric/measuredAt/sampleId/value/unit | **bereits vorhanden** | kein Duplikat in Nebentabelle nötig; Relation über PK |
| Hersteller-/Modell-Metadaten (Name, Modellnummer, Firmware, Batteriekontext) | optional/separat | oft live bezogen; bestehendes `live_device_metadata` hat Beobachtungszeit/Quelle; nicht als Pflichtfeld in Provenienz mischen |
| Rohprotokoll/JSON/Binary | optional (nicht empfohlen im Kern) | Datenschutz/DB-Größe; besser Quellarchive/Export, nicht Standardpflicht |

## Varianten
- **A Status quo:** keine Schemaänderung; UI/Analyse zeigen nur `UNATTRIBUTED`/`UNKNOWN`, keine Vendor-Qualität. Vorteil: null
  Migrationsrisiko; Nachteil: echte Mehrgeräte-Herkunft langfristig nicht beweisbar.
- **B Additive generische Provenienztabelle** (empfohlene Vorlage, falls Produktbedarf bestätigt):
  `generic_observation_provenance(device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
  source_kind CHECK IN ('LIVE','HISTORY'), quality_code, time_basis, schema_version)` mit zusammengesetztem FK auf
  `observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE`; keine Änderung der bestehenden
  `observations`-Spalten. Hersteller-Metadaten bleiben im bestehenden Metadatenpfad oder werden separat versioniert.
  Migration: additive Erstellung + keine Backfill-Erfindung (alte Zeilen bleiben ohne Provenienzzeile =
  `UNAVAILABLE`); Backup: neue JSONL-Datei/Manifestfeld mit Validierung/Referenzprüfung, ältere Backups ohne Eintrag
  bleiben lesbar und ergeben `UNAVAILABLE`; Rollback: Tabelle ist additiv, alte Builds ignorieren sie, aber kein
  Downgrade-Schreiben nach Schema-Upgrade; DB-Größe: ca. 2–4 kleine Text-/Integerfelder pro Zeile plus Index,
  Schätzung in Tests mit synthetischen 100k-Zeilen zu messen; Query-Kosten: nur bei Provenienzabfrage per PK-Join,
  Standard-`Observations`-Reads unverändert. Erfordert Schema-/Migrations-/Backup-Owner-Freigabe (S2).
- **C Provenienz als JSON-Spalte in `observations`:** einfacher Join, aber Schemaänderung an heißer Tabelle,
  untypisierte Abfragen/Validierung; nicht empfohlen.

## Restore-/Backup- und Datenbestand
- Ältere Backups: generische Provenienz fehlt → `UNAVAILABLE`/`UNKNOWN`, keine erfundenen Werte.
- Restore auf älteren Build: additive Tabelle bleibt ungenutzt; keine Datenlöschung; Migration muss idempotent sein.
- Keine Änderung an `fit_observation_provenance`/FIT-Semantik; generische Tabelle ersetzt FIT nicht.
- DECISION_REQUEST S2: A beibehalten oder B mit Schema/Migration/Backup-Freigabe beauftragen; zuvor keine Implementierung.
