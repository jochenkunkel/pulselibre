# Architektur und technische Übersichten

## Hauptbildschirm

`MainActivity` besitzt weiterhin den Android-Lifecycle und die App-weite
Koordination. `MainTabController` kapselt die Auswahl der Haupttabs, die
Sichtbarkeit ihrer bereits aufgebauten Views sowie die tabbezogenen
Aktualisierungs- und Freigabe-Callbacks. Die Views werden dabei nicht neu
erstellt; Scroll- und UI-Zustand bleiben erhalten. BLE-, Berechtigungs- und
Synchronisierungsabläufe verbleiben vorerst in `MainActivity` und werden in
getrennten, kleinen Schritten untersucht.

- Tab-Strip und Navigation: `ui.main.MainNavigationView`
- Sichtbarkeit und Eintrittsaktionen der Haupttabs: `ui.main.MainTabController`
- Tab-Content-Platzierung und initiale Sichtbarkeit: `ui.main.MainTabContentBuilder` verwaltet die Views je Tab unter dem gemeinsamen Scroll-Root und gibt die View-Listen an den Tabcontroller weiter.
- Dashboard- und Verlauf-Refresh: `ui.main.MainDashboardPollingController` (1-s-Ereignisabfrage, begrenzte UI-Aktualisierung)
- Körperprofilkarte: `ui.main.BodyProfileCardBuilder` baut die Ansicht und liefert Refresh-/Dialogaktionen an die Activity zurück.
- Passiver BLE-Scan: `ble.scan.CirqaPassiveScanController` besitzt den begrenzten Scan-Lifecycle samt Timeout und Fehlerbereinigung; Berechtigungsprüfung, Scan-Ergebnisdarstellung und CIRQA-Statuskarte bleiben in `MainActivity`.
- Aufzeichnungssteuerung: `ui.device.CirqaRecorderControlsView` rendert laufenden/angeforderten Zustand und delegiert Start-/Stopp-Aktionen an `MainActivity`, die Bestätigung, Berechtigungen und Foreground-Service-Aufrufe besitzt.
- Gruppierter Geräte-Tab-Aufbau: `ui.device.DeviceGroupBuilder` platziert Geräteansichten in gespeicherte `FoldTiles`-Gruppen und gibt deren sichtbare Wurzelansichten sowie Top-Level-Gruppeninhalte an den Tabcontroller weiter.
- Passive BLE-Scan-Zeilen: `ui.device.DeviceScanRowBuilder` rendert formatierte Anzeigenbeschreibungen als zugängliche Diagnosezeilen; Evidence-Erfassung und Zeilenverwaltung bleiben bei `MainActivity`.
- CIRQA-Verbindungsstatuskarte: `ui.device.CirqaConnectionCardTextBuilder` rendert Pairing-, Scan-, GATT- und Linkstatus in der bestehenden Reihenfolge; Zustandsabfragen und Kartenaktualisierung bleiben bei `MainActivity`.
- Header-Zustand des historischen Downloads: `ui.main.HistoryDownloadHeaderController` bindet Fortschrittsmeldungen an die aktuelle Download-Generation und den gültigen Retry-Versuch; Android-Handler und Ansicht bleiben bei `MainActivity`.
- CIRQA-Verbindungsmodus: `ui.main.MainConnectionModePolicy` entscheidet anhand von Sichtbarkeit, ausgewähltem Tab, Aufzeichnungszustand und der Aktivitätswache zwischen sichtbarer Echtzeit, Wache, Stop und unverändertem Zustand; `ui.main.MainConnectionModeController` koordiniert Stop-/Start-Dispatch und führt die Berechtigungs- und Service-Callbacks der Activity in stabiler Reihenfolge aus.
- Header-Tragezustand: `ui.main.MainHeaderWearStateController` leitet den Status aus Puls-/Atemevidenz ab, überbrückt kurze Evidenzlücken und begrenzt die Statusabfrage im abgenommenen Zustand; Datenbank-/Bluetooth-Abfrage und UI-Aufruf bleiben in `MainActivity`.
- Dashboard-Navigationskarten: `ui.main.MainDashboardTeaserBuilder` baut die Links zu Analysen und Tagesansicht und leitet Klicks über Callbacks an die Activity weiter.
- Historischer Sync-Status: `ui.main.HistorySyncStatusViewBuilder` baut die kompakte, erweiterbare Statusansicht und deren Accessibility-Aktion.
- Main-Screen-Aktionsbuttons: `ui.main.MainActionButtonBuilder` hält Primär-/Sekundärdarstellung einheitlich und übergibt die jeweilige Aktion zurück an den Screen-Owner.
- Main-Screen-Text und Hintergründe: `ui.main.MainScreenViewFactory` bündelt die geteilten TextView-Stile und gerundeten Kartenhintergründe mit denselben dp-Maßen.
- Header-Gerüst: `ui.main.MainHeaderScaffoldBuilder` baut Backdrop und Brand-Zeile mit Logo; CIRQA-Abfrage und laufende Aktualisierung bleiben bei `MainActivity`.
- Header-Status-/Akku-/Einstellungszonen: `ui.main.MainHeaderStatusViewController` besitzt Touchzonen, Detaildialoge und kompakte Darstellung; `MainActivity` liefert Wear-/Link-Evidenz, rendert Statusänderungen und führt die Settings-Aktion aus.
- Gewichts-Schnelleingabe: `ui.main.QuickWeightDialogBuilder` baut Stepper und Dialog, prüft den Wertbereich und delegiert das Speichern; Präferenzzugriff und Profilaktualisierung bleiben bei `MainActivity`.
- Pinned Header und Downloadzeile: `ui.main.MainHeaderScrollController` bindet Scroll-/Layoutänderungen an Headerdarstellung und Downloadzeilen-Pinning; `MainHeaderScrollPolicy` berechnet die dazugehörigen visuellen Werte.
- Lifecycle, Aufbau der Bildschirmbereiche und App-Koordination: `MainActivity`
- Persönliche Einstellungen: `ui.settings.PersonalSettings`; Android-Berechtigungsaktionen werden über Callbacks an die Activity übergeben.
- FIT-Zeitrekonstruktion: `fit.FitTimestampReconstruction` kapselt die reine Rekonstruktion komprimierter und 16-Bit-Zeitstempel sowie die FIT-Epoch-Umrechnung; Feld-/Byte-Parsing und die Zuordnung zur FIT-Nachricht bleiben im `FitHistoricalObservations`-Decoder.
- FIT-Definitionsnachrichten: `fit.FitDefinitionMessageReader` liest FIT-Definitionen samt Standard-/Entwicklerfeldbeschreibungen und Byteorder; Unbekanntfeldinventar und Werteinterpretation verbleiben im Decoder.
- FIT-Datennachrichten: `fit.FitDataMessageReader` wählt die aktive Definition und ermittelt verlustfreie Feld-Offsets; Zeitrekonstruktion, Inventar und Profilwerte verbleiben im Decoder.
- FIT-Wertleser: `fit.FitFieldValueReader` kapselt typ-/größen-/endiangerechtes Lesen unterstützter FIT-Skalare, Sentinelwerte und Endian-Konvertierung; Profilzuordnung und Record-Struktur bleiben im Decoder.
- FIT-Review-Kandidatenprojektion: `fit.FitReviewCandidateProjector` entscheidet über Profil-/Statussemantik und bildet zulässige Kandidaten auf kanonische Beobachtungen ab; Byte-Decodierung und Kandidatenerzeugung bleiben im Decoder.
- FIT-Review-Kandidatenfelder: `fit.FitReviewCandidateFieldRegistry` hält die expliziten Profilfelddefinitionen für SpO₂- und Stress-Kandidaten; ihre wertbasierte Dekodierung und die Review-only-Ergebnisbildung bleiben im `FitHistoricalObservations`-Decoder.
- Backup-JSONL-Schreiben: `backup.BackupJsonLinesWriter` streamt validierte UTF-8-Datensätze mit Größenlimits und SHA-256 in einen ZIP-Eintrag; Eintragsreihenfolge, Manifest und Restore-Validierung verbleiben in `DatabaseBackup`.
- Backup-JSONL-Lesen: `backup.BackupJsonLinesValidator` streamt Zeilen mit UTF-8-/Anzahl-Limits und delegiert die versions-/eintragsspezifische Typvalidierung über einen Callback an `DatabaseBackup`.
- Backup-Kern-JSONL: `backup.BackupCoreJsonLinesCodec` besitzt die typisierten Ein-/Ausgabeformate der Messwert- und Cursor-Einträge; der Validator und die übrigen FIT-/Metadatenparser bleiben getrennt.
- Backup-Gerätemetadaten-JSONL: `backup.BackupDeviceMetadataCodec` liest und schreibt FIT-, Live- und Raw-Gerätemetadaten; `DatabaseBackup` behält SQL-Abfragen, Inventarvalidierung und ZIP-Orchestrierung.
- FIT-Generationenpflege: `fit.storage.FitGenerationPruner` entfernt veraltete Decoder-Generationen samt abhängigen Feldern und Beobachtungen in einer Transaktion; `CirqaDatabase` behält Synchronisierung und Datenbankzugriff.
- FIT-Gerätemetadaten-Backfill: `database.FitLiveMetadataBackfill` überträgt vorhandene FIT-Version-/Batterie-Metadaten idempotent in die Live-Projektion; das Migrationstiming und die übrige Schema-Verwaltung bleiben bei `CirqaDatabase`.
- Testlabor-Statuszeilen: `ui.testlab.TestLaboratoryStatusViewBuilder` erstellt zugängliche Ergebniszeilen und rendert Verdict, Evidenz, Zeitpunkt und sichere Kurzbeschreibung; Protokollaktionen und Testergebnis-Persistenz bleiben in `CirqaTestLaboratoryActivity`.
- Backup-FIT-Referenzen: `backup.BackupFitReferenceValidator` prüft Source-/Reading-/Provenance-Fremdschlüssel in einer temporären SQLite-Datenbank vor Restore-Bestätigung; temporäre Schemas und Transaktion bleiben in der Validator-Komponente, der Restore-Aufrufer liefert die typisierten Parser.
- Backup-Archivextraktion: `backup.BackupArchiveExtractor` begrenzt Eintragsnamen, Duplikate, Einzel-/Gesamtgröße und Manifestgröße; die versionsabhängige Allowlist bleibt im `DatabaseBackup`-Orchestrator.
- Health-Daten für GeoJSON-Trackexport: `positiontracking.PositionTrackHealthReader` liest nur den Zeitbereich um den ausgewählten Track; `PositionTrackHealthProjector` filtert gültige Werte, dedupliziert und sortiert die Reihen für den Export. Der app-eigene Speicherzugriff bleibt im Reader, UI und Dokumentziel bleiben in `ExportActivity`.
- Science-Reihen: `HistoricalObservationQueryPort.scienceProjection` liefert typisierte Bereichs-/Quellfilter, SQLite-Bucketaggregate, ausgewählte Rollups und begrenzte Status-/Fehlerpunkte; `ScienceSeriesLoader` bildet daraus Analysepunkte, `HistoricalObservationRepository` kapselt SQLite und `ScienceDashboardView` übernimmt nur Refresh-Ergebnis, Fehlerstatus und Darstellung.
- Recorder-Queue-Diagnostik: `BoundedLiveWriteQueue` misst Queue-Tiefe, Auftragsalter, Queue-/Store-/SQLite-BUSY-Wartezeiten, Writer-/Completion-Callback-Laufzeiten und getrennte Rejection-Klassen; der erste Recorder-Fehler der Generation hält einen payloadfreien Snapshot in der bestehenden Warnung fest. Details: [Recorder Queue Diagnostics](RECORDER_QUEUE_DIAGNOSTICS.md).
- Retention-Sicherheit: `AggregationMaintenance` verifiziert vor jeder Rohdatenlöschung alle aktiv aufbewahrten Fein- und Grobaggregate, schützt Aktivitäts-/GPS-/Schlaf-/unbekannte Daten und setzt begrenzte Backfill-Läufe dauerhaft fort. Details: [Retention Safety Contract](RETENTION_SAFETY_CONTRACT.md).
- Band-Aktivität und Handy-GPS: `positiontracking.PositionTrackFollowPolicy` entscheidet, ob ein Track gestartet, nach fehlender Berechtigung gefragt, gestoppt oder unverändert gelassen wird; Berechtigungsdialog und Dienstaufrufe bleiben in `MainActivity`.
- FIT-Feldinventar: `fit.FitUnknownFieldClassifier` kapselt die wertfreie Klassifikation unbekannter oder inkompatibel typisierter Definitionen; die FIT-Byte-Erfassung und die gespeicherten Zähler bleiben im `FitHistoricalObservations`-Decoder.
- FIT-Profilfeld-Registry: `fit.FitProfileFieldRegistry` verwaltet skalare Garmin-Feldnamen, Metrics, skalierungsbehaftete Record-/Monitoring-Zuordnungen und Null-/Statusregeln; FIT-Definitionen, Bytes und Import bleiben im Decoder.
- GATT-Schreibserialisierung: `ble.transport.CirqaDeferredWriteQueue` verwaltet wartende Writes FIFO und gibt den nächsten erst frei, wenn kein Schreibcallback mehr aussteht; Protokolltags, Callbackbehandlung und GATT-Aufruf bleiben in `CirqaMlHandshakeProbe`.
- GATT-Sync-Schreibbeobachtung: `ble.sync.CirqaSyncWriteObserver` verwaltet die Sync-Ledger-/Timing-Übergänge bei angenommenen, abgelehnten und fehlgeschlagenen Callback-Schreibvorgängen; die GATT-Aktion und BLE-Serialisierung bleiben bei `CirqaMlHandshakeProbe`.
- Legacy-Handshake-Bericht: `ble.report.CirqaLegacyHandshakeReportBuilder` formatiert 5007-/5031-Status, bestätigte Bootstrap-Schritte und den begrenzten Diagnoseabschluss; Request-Freigaben, Antwortklassifikation und GATT-Trace bleiben bei `CirqaMlHandshakeProbe`.
- Legacy-Historienbericht: `ble.report.CirqaLegacyHistoryDownloadReportBuilder` formatiert validierte Download-Zähler und die bestehenden Sicherheits-/Limit-Aussagen; Auswahl, CRC-Prüfung, Speicherung und GATT-Ablauf bleiben bei `CirqaMlHandshakeProbe`.
- Echtzeit-Diagnosebericht: `ble.report.CirqaRealtimeSummaryBuilder` formatiert bereits erfasste Herzfrequenz-, Schritt-, Discovery- und GATT-Trace-Werte; Erfassung, Protokollablauf und Transport bleiben bei `CirqaMlHandshakeProbe`.
- Legacy-FIT-Dateispeicherung: `ble.storage.CirqaLegacyFitFileStore` schreibt verifizierte Dateien synchron in eine private Session und verweigert Überschreiben; CRC-Prüfung und nächste GATT-Anforderung bleiben im Probe-Ablauf.

- Separate Aktivitätsdatenbank (#1439): `activities.ActivityDatabase`, `ActivityRepository`, `ActivityMigration`, `ActivityMigrationWork` und `ActivityBackup` speichern Bandaktivitäten, Zeitreihen, Runden, GPS-Spuren, manuelle Metadaten und Migrationsstatus in `pulselibre_activity.db` (Backup v23, Fallback während Migration). Details: [Aktivitätsdatenbank](ACTIVITY_DATABASE.md).

## Verbleibende Grenzen

`MainActivity` besitzt den Android-Lifecycle, setzt die Bildschirmbereiche zusammen und verbindet UI-Callbacks mit App-Aktionen. Die ausgelagerten Builder und Controller halten ihre jeweiligen Darstellungs- und Entscheidungsgrenzen; die Activity führt die Android-Berechtigungsdialoge und langlebigen Serviceaktionen aus.

`CirqaMlHandshakeProbe` bleibt der serialisierte Besitzer einer GATT-Sitzung. Er prüft die Freigabebedingungen der Requests, verarbeitet Callback-Reihenfolgen und steuert Transfer und verifizierten Import. Transport-Queue, Schreibbeobachtung, lokale FIT-Dateispeicherung und Berichtformatierung sind getrennt. Weitere Aufteilungen erfolgen entlang dieser Zustandsübergänge und erhalten deren Reihenfolge.

- [Schematischer Ablauf historischer Gerätedaten](diagrams/README.md)
- [BLE-Verbindungsstack: Synchronisierung, Aktivitätswache und Live-Daten](diagrams/ble-connection-stack.md)
- [Diagramm-Assets](assets/)
- [Datenpersistenz-Vertrag](../protocol/data/COMPLETE_BAND_DATA_PERSISTENCE.md)
- [Datenmodell und lokale Speicherung](../protocol/data-model/CIRQA_SQLITE_STORAGE.md)
- [Datenaggregation und Retention](DATENAGGREGATION.md)
- [Garmin-Gerätegrenze und gemeinsame Tagesaggregationen](GARMIN_DEVICE_BOUNDARY.md)
- [Read-only FIT-Importdiagnose](FIT_IMPORT_DIAGNOSTICS.md)
- [Datenbank-Stabilität: Lock- und Ressourcenmatrix](DATABASE_STABILITY_LOCK_MATRIX.md)

Die Dokumentation dieses Ordners beschreibt Produkt- und Softwarestrukturen.
Forschungsnotizen, Audits und Versuchsbelege werden nicht hier gepflegt.
