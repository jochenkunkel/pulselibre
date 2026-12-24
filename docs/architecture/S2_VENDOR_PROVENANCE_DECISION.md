# S2: Vendor-Provenienz und Metadaten — technische Entscheidungsvorlage (Welle 12)

Status: **Owner-Entscheidung 23.12.2026: Option B freigegeben und in Welle 13C umgesetzt.** Additive generische
Provenienztabelle inkl. Schema-, Migrations- und Backup-Erweiterung ist implementiert und getestet; der frühere Status
„nur Vorlage“ ist überholt. Bestehende `observations`-Spalten und FIT-Provenienz bleiben unverändert; Bestandszeilen
ohne Provenienz bleiben `UNATTRIBUTED`/`UNKNOWN` (siehe `PROVENANCE_LOSS_AND_BACKUP_DECISION.md`).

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

## Umsetzung Welle 13C (Option B)
- **Schema:** additive Tabelle `generic_observation_provenance(device_id, metric, measured_at_ms, sample_id, vendor,
  protocol, decoder_version, source_kind CHECK LIVE/HISTORY, quality_code, time_basis, schema_version)` mit
  zusammengesetztem Primärschlüssel und `FOREIGN KEY ... REFERENCES observations(...) ON DELETE CASCADE`. Sie wird in
  `onCreate` angelegt und in `onOpen` idempotent geprüft/nachgezogen (`ensureGenericObservationProvenanceAvailable`);
  `user_version` bleibt **12**, sodass alte Builds dieselbe DB weiterhin öffnen können und die Tabelle ignorieren. Kein
  Backfill, keine Erfindung von Metadaten für Bestandszeilen (bleiben `UNATTRIBUTED`); FIT-Tabelle/-Provenienz unverändert.
- **Konsistenz:** `DatabaseCanonicalObservationStore` schreibt Beobachtung und optionale generische Provenienz in
  derselben Atomik (History-Transaktion bzw. gemeinsamer Live-Commit); Provenienzunterschiede sind
  `IdentityConflict(PROVENANCE)` (kein stilles Enrichment/Überschreiben). FK-Constraints verhindern Waisen;
  Löschung/Retention/Rollup/Reset löschen Rohzeilen samt Provenienz per Cascade, erzeugen aber keine Provenienz für
  Aggregatbuckets.
- **Backup/Restore:** `BACKUP_VERSION=21` mit Eintrag `canonical_generic_observation_provenance.jsonl`, Manifest-Metadaten,
  Prüfsummen/Zeilenvalidierung, FK-/FIT-Überlappungsvalidierung vor Bestätigung; `replaceAllStoredRows` löscht/ersetzt
  Provenienz im selben Restore und insertet validiert. Alte v20-Backups (ohne Eintrag) bleiben lesbar und stellen
  Beobachtungen als `UNATTRIBUTED` wieder her; neue v21-Backups erhalten Herkunft/Qualität exakt. Konfiguration/
  Sportmodell bleiben erhalten (Backup-Paritätstests). Kein destruktives Downgrade: Schema-Version unverändert,
  v21-Backups werden von alten Builds fail-closed abgelehnt.
- **Produktivanbindung:** `HistoricalObservationRepository` liest `generic_observation_provenance` und trennt
  `FIT`/`GENERIC`/`UNATTRIBUTED` inklusive `source`-Filter; `HistoricalObservation.genericProvenance` ist nie FIT;
  `CanonicalDeviceObservationReader` führt Qualität und Herkunft weiter, UI-Notizen in Dashboard/History/Trend zeigen
  Vendor/Protokoll/SourceKind und den gespeicherten Qualitätscode (nicht als FIT/BAND/LIVE umgedeutet); Schlaf-/Analysepfade
  behalten Contract-Prüfung.
- **Nachweise:** `GenericObservationProvenanceInstrumentedTest` (Alt-v12-Migration ohne Backfill, FK-Cascade bei
  Delete/Sleep-Retention/Rollup/Reset, v21-Roundtrip vs. v20-Altbackup mit Config/Sportmodell, Orphan-Backup-Ablehnung),
  `CanonicalObservationStoreInstrumentedTest` (Provenienz-Persistenz/-Konflikt/Rollback), `GenericDeviceUiIntegrationInstrumentedTest`
  (Herkunft/Qualität in UI nach Backup/Restore), `BackupRestoreParityInstrumentedTest`, `DatabaseBackupTest`.
  Messung 10k/100k synthetischer Beobachtungen in `GenericObservationProvenanceMeasurementInstrumentedTest`.

## Messung Welle 13C (API 35, synthetisch)
`GenericObservationProvenanceMeasurementInstrumentedTest` (finaler FULL-Lauf `51491796974` auf finalem Head
`9c386657a1068a322a36a08a34007527ea45d498`; isolierte SQLite-Instanz, keine Hardware-/Energieaussage;
`scope=synthetic_sqlite_backup_query_no_hardware_no_energy`):

| Zeilen | DB-Basis (Bytes) | DB mit Provenienz (Bytes) | Delta (Bytes) | Delta/Zeile | Insert Basis (ms) | Insert Provenienz (ms) | `latest(GENERIC)` (ms) | Backup (ms) | Backup (Bytes) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10.000 | 1.765.376 | 4.227.072 | 2.461.696 | 246,2 | 106,1 | 109,2 | 18,02 | 1.000,1 | 155.703 |
| 100.000 | 15.015.936 | 39.911.424 | 24.895.488 | 249,0 | 876,9 | 1.084,2 | 123,18 | 10.461,5 | 1.501.482 |

Die Messung belegt lineare Zeilenkosten der additiven Provenienztabelle, erfolgreichen `latest(GENERIC)`-Join und
v21-Backup mit Provenienz; sie ersetzt keinen echten Geräte-/Hardware-Nachweis und ist kein Release-Nachweis.
Vorheriger gezielter Lauf `51468371574` auf `ad7e56dd` lag im gleichen Rahmen (10k 246,2 B/Zeile; 100k 249,0 B/Zeile).
Finale Nachweise auf `9c386657`: gezielt API-35 `GenericObservationProvenanceInstrumentedTest` `51488830569` 4/0,
`GenericDeviceUiIntegrationInstrumentedTest` `51488907740` 3/0, `BackupRestoreParityInstrumentedTest` `51490824121` 5/0;
FULL `51491796974` XML 562/0/0/6; PR #1339 Merge `5a4b63d5db5d82dd956007a08b1f3a62f52a316f`.
