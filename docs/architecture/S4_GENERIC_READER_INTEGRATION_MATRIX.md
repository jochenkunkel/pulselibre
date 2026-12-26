# S4: Generische kanonische Daten in produktiven Readern — Integrationsmatrix (Welle 12)

> **Dokumenttyp: Historischer Integrations-Snapshot (Welle 12–15B.1) mit späteren Korrekturhinweisen; keine aktuelle
> Abnahme.** Historische Aussagen unten bleiben als damaliger Nachweis erhalten; **Statusunterscheidung (Stand 16F.4):**
> implementiert (Code/Verträge vorhanden), produktiv verwendet (über produktive Einstiegspunkte erreichbar), isoliert
> getestet (Test-/Virtuelladapter, Emulator, synthetische DBs), nur spezifiziert (Plan/Vertrag/Modelltest) und nicht
> freigegeben (Owner-/Hardware-/Release-Gate). **Aktueller Nachfolger für Reader-Verträge:** `WAVE16F_READER_CONTRACT_MATRIX.md`
> (Welle 16F.4 Q8.2); aktueller Gesamtstand: `WAVE16F_HANDOFF_16G.md`, `AP_ACCEPTANCE_MATRIX.md`.
> **Architekturstufen A–C erreicht** (A Verträge, B produktiver Einstieg, C virtuelle Adapter nur als Test-Fixtures);
> **D–E für reale CIRQA-Messwerte nicht erreicht** (D reale CIRQA-Messwerte kanonisch erzeugt: nein; E reale kanonische
> Persistenz: nein/0 Zeilen). Die Welle-15B-Ergänzung (Produktivverdrahtung/Store, Geräteauswahl-UI, Schlaf-Herkunft)
> und die Welle-15B.1-Grenze (produktive CIRQA-konische Zeilen 0) bleiben gültig; der historische Welle-15A-Zwischenstand
> war durch Welle 15B/15B.1 abgelöst. Keine neue Produktivumschaltung ohne Owner-Freigabe.

Status: **Vorlage + isolierte Testnachweise; keine produktive Umschaltung ohne Owner-Freigabe**. Generische
Alpha/Beta-Daten liegen als `observations` ohne Provenienz vor; `UnifiedMeasurements` projiziert sie als `import`.
Eine Umdeklaration zu FIT/BAND/LIVE ist verboten. Bestehende CIRQA-Ergebnisse müssen bei identischen Eingangsdaten
erhalten bleiben.

| Reader / Pfad | Heutige Quelle | Minimaler Integrationspfad für kanonische generische Daten | Benötigte Entscheidungen/Risiken | Isolierter Nachweis heute |
|---|---|---|---|---|
| `CirqaDashboardReader` + `DatabaseDashboardSummaryReadPort` (Dashboard-HR/Steps) | `events.payload_json` + Service-IDs 6/7; `DatabaseDailyValueReadPort` JSON | Expliziter gerätebezogener Dashboard-Request (`deviceId`/Auswahl, Capability, Einheit/Qualität über `MeasurementAnalysisContract`); bei fehlenden CIRQA-Live-Events optional `UnifiedMeasurements` `IMPORT` als eigener, klar benannter Quellpartner – keine Umbenennung zu `live` und keine CIRQA-Service-ID | Owner-Entscheidung S4: Sollen unprovenanzierte IMPORT-Werte im Dashboard erscheinen? Quellenpriorität bei gleichzeitigem CIRQA-Live/FIT + IMPORT (keine erfundene Priorität), Dubletten/Zeitbasis, Qualitätsanzeige `UNATTESTED` | `VirtualTrackerUiPathInstrumentedTest` belegt Modell/View mit IMPORT-Modellwerten; CIRQA-JSON-Pfad unverändert |
| `DatabaseDailyValueReadPort` (Resting/Steps-Trends) | JSON `events` Service 6/7 | Geräteauswahl + Metrik/Unit/Qualitätsprüfung; optional IMPORT-Fallback nur nach explizitem Request; getrennte Quelle im Trend-ReadResult | gleiche Origin-/Prioritätsentscheidung S4; bestehende JSON-Zeitstempel/Reset-Regeln nicht ändern; Dubletten zwischen Live und History | `DatabaseTrendCardReadPort`/DailyValue-Tests bestehen; UI-Test belegt Import-Steps über `TrendCardDataLoader` mit Repository-Port (nicht Default-Reader) |
| `DatabaseSleepStageReadPort` (Schlafkarte) | `UnifiedMeasurements.points(BAND, sleep_level)` | `SleepStageReadRequest` um explizite `deviceId`/`sourcePolicy` erweitern; für kanonische Alpha/Nacht `IMPORT` nur nach Entscheidung zulassen; `SleepStages.of` bleibt unverändert (profil_code 0–4) | S4: unprovenanzierte IMPORT-Schlafdaten anzeigen? Keine Vermischung BAND/IMPORT ohne Kennzeichnung; Beta hat keine Schlaf-Capability → leer | `VirtualTrackerUiPathInstrumentedTest` belegt `SleepStages` mit IMPORT Alpha (4 Events/3 Segmente), Beta leer; `DatabaseSleepStageReadPortTest` BAND-Parität |
| `DatabaseTrendCardReadPort` | Rest/Steps JSON + BAND-Stress + `observations` moderate/vigorous | Expliziter Trend-Request mit Geräten/Live-vs-History-Policy; generische Metriken über `HistoricalObservationQueryPort` + `MeasurementAnalysisContract`; Stress/BAND bleibt getrennt, IMPORT nicht als BAND etikettieren | S4 Quellenpriorität/Dubletten/Zeitbasis; bestehende Trend-Ergebnisse bei CIRQA-Daten dürfen sich nicht ändern (Golden-Parität erforderlich) | `VirtualTrackerUiPathInstrumentedTest` belegt `TrendCardDataLoader` mit kanonischem Repository-Port (Alpha Steps/Rest, Beta leer); Default-Reader unverändert |
| `HistoryReadPort` / `CirqaHistoryReader` | `UnifiedMeasurements` `historyChartSeries` (origin-unabhängig) | Bereits offen für `IMPORT`-HR; Geräteauswahl/Provenienzkennzeichnung in Snapshot-Metadaten könnte ergänzt werden, ohne Anzeigewerte zu ändern | Keine neue Sonder-UI; `liveHeartRateCount`/`fitHeartRateCount` bleiben CIRQA-spezifisch; bei Geräteauswahl neue Request-Felder | `VirtualTrackerUiPathInstrumentedTest`: `chartSeries["heart_rate"]` zeigt virtuelle IMPORT-HR |
| `HistoricalObservationRepository` + generischer `HistoricalObservationSportSignalsReadPort` | kanonische `observations`/FIT-Quellen | bereits generisch: explizite Geräteauswahl, Einheiten-/Qualitätsvertrag, Paging-Guards | keine offene Reader-Integration; Qualitäts-Ausschlussregeln bleiben S2/Q1 | Welle 11/12 JVM-/API-35-Tests inkl. Alpha 3 m/s vs. Beta 10,8 km/h |
| `DatabaseFitHistoryReadPort` | FIT/`UnifiedMeasurements` BAND | S6 typisierter `readTyped` geschlossen (bestehende reduced `read` unverändert) | FIT bleibt FIT-spezifisch; keine Vendor-Generalisierung | `FitHistoryTypedContractTest`, `DatabaseFitHistoryReadPortTest`, Backup-Parität |

## Backup-/Restore und Kontext
- Kanonische `observations` (inkl. IMPORT) sind im bestehenden `canonical_observations.jsonl`-Backup; virtuelle
  Alpha/Beta-Parität über frische Instanzen ist belegt (`BackupRestoreParityInstrumentedTest`), echter
  Prozessneustart bleibt nicht behauptet.
- Ein generischer Reader-Integrationsslice muss explizit Device-Auswahl, Capability (Beta: keine Steps/Sleep),
  Einheiten-/Qualitätsprüfung, unbekannte Provenienz (`UNATTESTED`), fehlende Daten (leer, nie 0-gefüllt), Dubletten
  (`display_duplicate` nur BAND) und Quellenpriorität dokumentieren und Golden-Parität für alle bestehenden
  CIRQA-Ausgaben nachweisen. Bis zur S4-Entscheidung keine Änderung an Default-Readern.

## Welle 13B — Codebausteine/isolierte Tests; Korrektur Welle 15A: nicht produktiv verdrahtet
**Korrektur (L3 `8027819033`):** Die folgenden Bausteine sind umgesetzt, aber **nicht produktiv erreichbar**:
`MeasurementDeviceSelectionStore.select/clear` wird nur in `androidTest` aufgerufen (keine produktive Geräteauswahl-UI,
P1-3), der kanonische Store ist nicht produktiv verdrahtet (P1-2), und `DatabaseSleepStageReadPort`/`DashboardOverviewView`
verlieren generische Herkunft/Qualität bzw. zeigen weiter „Schlafstufen vom Band (FIT)“ (P2-2). Die Aussagen unten zu
„produktiven“ Pfaden/UI-Werten sind daher als isolierte Test-/Bausteinnachweise zu lesen; Welle 15B/DECISION_REQUEST.
Historische Welle-13B-Überschrift:
- **Explizite Geräteauswahl:** `MeasurementDeviceSelectionStore` (`measurement_device_selection/device_id`) wählt genau
  ein Gerät; leere Auswahl = `CirqaDefault` (bestehende CIRQA-Pfade/Golden unverändert). Wechsel invalidiert nur
  `TrendCache`/`SleepCardCache`, keine globale Invalidierung, kein Geräte-Merge.
- **Gemeinsamer UI-Gateway:** `CanonicalDeviceObservationReader` liest pro Gerät/Metrik über bestehende
  Repository-Queries, validiert mit `MeasurementAnalysisContract.assessObservation`, behält `FIT` vs.
  `IMPORT (unprovenanziert)` als Origin und wirft bei fehlerhaften Seiten-/Cursorverträgen (keine End-Deduplizierung).
- **Dashboard/Ruhepuls/Energie (nur mit Test-/Direktauswahl erreichbar; kein produktiver UI-Aufrufer):** `CirqaDashboardReader`/`DatabaseDashboardSummaryReadPort` nutzen bei gesetzter Auswahl den
  kanonischen Pfad: neueste Werte (HR/Steps/Ruhepuls/SpO2/Respiration/Stress/BodyBattery/Kalorien/Ziel),
  Herkunft+Qualität in der Metric-Note, `DashboardOverviewView` rendert diese Werte; Energieprognose nutzt nur
  kanonische `active_calories` (eigene Herkunftsbezeichnung `kanonisch (IMPORT · device)`), Fehlen → bestehender
  `active_energy_missing`-Grund (keine erfundene Null). CIRQA-Default bleibt unverändert.
- **Historie:** `CirqaHistoryReader`/`DatabaseHistoryReadPort` lesen bei Auswahl nur dieses Gerät; `chartSeries`/`allData`
  enthalten normalisierte Werte mit Origin `IMPORT`/`BAND` (nie falsch LIVE/BAND für unprovenanzierte Zeilen),
  `HistorySnapshot.selectedDeviceId`/`dataOriginNote` werden in `HistoryOverviewView` sichtbar angezeigt.
- **Schlaf (Korrektur: kein produktiver Pfad/Etikett):** Im aktuellen Stand liest `DatabaseSleepStageReadPort` nur `BAND`
  und die produktive Schlafkarte etikettiert generische Daten als „vom Band (FIT)“ (P2-2); die frühere Aussage einer
  produktiven kanonischen Schlafauswahl ist nicht belegt und bleibt Welle 15B/DECISION_REQUEST.
- **Trends:** `DatabaseTrendCardReadPort` liest bei Auswahl kanonische `resting_heart_rate`, `steps`, `stress`,
  `active_calories`, Minutenmetriken des Geräts; `TrendCardDataLoader`/`TrendCardView.Data.dataOriginNote` transportiert
  Herkunft; Beta (fehlende Fähigkeiten) liefert leere Reihen, keine erfundenen Werte. Default-Reader unverändert.
- **Tests:** neuer API-35-Test `GenericDeviceUiIntegrationInstrumentedTest` (2 Tests; Alpha/Beta Seed über kanonischen
  Store, tatsächlicher `DashboardOverviewView`-Android-Render inkl. Canvas-Gauge-ContentDescription, Gerätewechsel,
  Einheiten `%`/`percent`/`count`, fehlende Capabilities, History/Sleep/Trend-Pfade, IMPORT-Herkunft/Qualität, Rückkehr
  zu `CirqaDefault`) plus Backup/Restore in frische Instanz mit expliziter Geräte-Neuwahl und identischen UI-/Reader-
  Werten. Bestehende Backup-/Restore-Parität für Alpha/Beta (`BackupRestoreParityInstrumentedTest`) bleibt gültig;
  Auswahl ist eine lokale UI-Präferenz, keine zu sichernde Messzeile. Bestehende CIRQA-Golden-Tests bleiben unverändert.
  Targeted API-35 `51441569543`: XML 2/0/0/0.

## Welle 15B — produktive Integration umgesetzt (historische 15A-Korrektur bleibt gültig)
Die in Welle 15A als fehlend markierten Punkte sind in Welle 15B umgesetzt und getestet:
- **Produktive Geräteauswahl-UI:** Der vorhandene `PersonalSettings`-Dialog ruft `MeasurementDeviceSelectionStore.select/clear`
  über die Auswahl „CIRQA-Band (Standard)“ und `MeasurementDeviceDirectory`-Optionen (gespeicherte kanonische Geräte,
  Discovery-Adapter, aktuelle Auswahl, Capabilities/Verfügbarkeit) produktiv auf; Wechsel persistiert und invalidiert
  gezielt `TrendCache`/`SleepCardCache` (Refresh über `onSaved`). Echte Radio-/Dialog-Interaktionen und Wiederöffnen
  testet `PersonalSettingsDialogTest` (Targeted API35 `51646088979`).
- **Produktiver kanonischer Schreibpfad:** `WearableAdapters.openCanonicalSession`/`WearableCanonicalSession` sind in
  `CirqaContinuousRecordingService` (Live) und `MainActivity` (History) verdrahtet; `DatabaseCanonicalObservationStore`
  ist damit produktiv erreichbar (Live-Einzel-`appendOne`, atomarer History-Import, typisierte Outcomes inkl.
  `PersistenceUncertain`). `WearableCanonicalIntegrationInstrumentedTest` (`51649372091`) und Q5-E2E belegen den Pfad.
- **Schlaf-Herkunft/-Qualität:** `ProjectionPoint`/`SleepStages.Event` transportieren optionale Herkunft/Qualität;
  `DatabaseSleepStageReadPort` trennt FIT/Generic/unattributiert; `DashboardOverviewView` zeigt nur für FIT den
  Band-Titel/-Bewertung und für generische/unbekannte Daten ehrliche Herkunft/Qualität, fehlende Sleep-Capability
  transparent. Tests `DatabaseSleepStageReadPortTest` (`51647817275`) und `DashboardOverviewViewTest` (`51647375509`).
- **Default/Golden:** Ohne Auswahl bleibt der CIRQA-Default-Pfad unverändert; Q5-E2E testet Dashboard, History, Sleep,
  Trend und Analyse für Alpha/Beta über dieselbe produktive Schicht inkl. Gerätewechsel während Reads, Capability-Lücken,
  Backup/Restore in frischer isolierter Instanz und kontrolliertem Session-Ende. Keine Hardware-/Release-Behauptung;
  Q0-Kompatibilitätsmigration/Backup-v22 bleiben Owner-DECISION_REQUEST.

## Welle 15B.1 Korrektur (Q6-Produktivprüfung, ehrliche Verfügbarkeit, A2/v22)
- **Auswahl-UI produktiv, aber Datenquelle begrenzt:** Die Geräteauswahl im `PersonalSettings`-Dialog ist produktiv
  erreichbar und in Welle 15B.1 asynchron/nicht-blockierend sowie ehrlich zu Verfügbarkeit/Capabilities/Fehlern
  gehärtet (`MeasurementDeviceDirectory.snapshot`, `PersonalSettingsDialogTest`). **Tatsächlich kanonisch persistierte
  generische Zeilen entstehen produktiv jedoch nicht:** Der einzige produktive Adapter (`CirqaAndroidWearableAdapter`/
  `CirqaWearableSession`) liefert `cirqa.service.*`-Marker (Pair/Integer) und History nur Progress/Status/SessionEnded;
  `WearableCanonicalRecorder` überspringt diese als `UNKNOWN_METRIC`/`unsupported_value`. Kanonische Zeilen sind nur
  über virtuelle/Testadapter belegt (Testfixtures). Bestehende CIRQA-R1-/FIT-Pfade bleiben die produktive Persistenz.
  Keine erfundenen Herstelleradapter, keine CIRQA-Migration ohne Freigabe.
- **Reader-Pfade:** Wenn kanonische Zeilen vorhanden sind (Test-/Virtuelladapter oder künftige Adapter), lesen
  Dashboard/History/Sleep/Trend/Analyse sie bei expliziter Geräteauswahl mit Herkunft/Qualität; der CIRQA-Default
  bleibt unverändert. Die Reader-Integration ist damit korrekt, aber ohne produktive generische Datenquelle derzeit
  im Alltag nicht mit generischen Daten befüllt.
- **Kompatibilität/Backup:** A2-Migration des exakten Welle-13C-Fingerprints, Backup v22 (v20/v21/v22 lesbar; alte
  Builds lehnen v22 ab) und echte Altarchive sind in `WAVE15B_COMPATIBILITY_DECISION_REQUEST.md` nachgewiesen; die
  Auswahl bleibt non-portable, portable Konfiguration/Modell bleiben erhalten.
