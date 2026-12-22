# Beobachtungs-Metadaten und Verfügbarkeit (AP07.03/AP07.07, Welle 7)

Stand: Welle 7, vertragsseitig in `wearable-core` (`HistoricalObservationQueryPort.kt`). Keine Schema-,
SQL- oder Produktionsdatenbankänderung; es werden keine zusätzlichen Abfragen ausgeführt.

## Zweck und Trennung

`ProjectionPoint` bleibt der schlanke Projektionspunkt (Messzeit, Wert, Einheit) für numerische/visuelle
Pfade. Herkunft, Gerät, Sample-ID, Provenienz und Qualität werden nicht nachträglich in dieses DTO
gepresst. Für diese Felder bleibt `HistoricalObservation` der separate typisierte Beobachtungsvertrag:

| Feld | Vertrag | Zustände / Bedeutung |
|---|---|---|
| Messgrößenidentität | `metric` (gespeicherter Schlüssel) + `metricIdentity: String?` | kanonischer Katalogschlüssel (`heart_rate`, `speed`, `steps`, …) nur bei bekanntem Schlüssel; `metricIdentityAvailability` = `PROVEN` (erkannt), `UNKNOWN` (Schlüssel nicht im Katalog), `UNAVAILABLE` (leerer Schlüssel) |
| Datenquelle | `provenance != null` → `FIT`, sonst `UNATTRIBUTED` | `UNATTRIBUTED` ist kein erfundener Live- oder FIT-Ursprung; `provenanceAvailability` unterscheidet vorhandene/fehlende Provenienz |
| Geräteidentität | `deviceId` | `deviceIdAvailability` = `PROVEN` oder `UNAVAILABLE` bei leerem Wert |
| Messzeit vs. Empfangszeit | `measuredAt` + `timeBasis`; `receivedAt` | `measuredAt` ist Vertragswert; `timestampBasisAvailability` = `PROVEN`/`UNKNOWN`/`UNAVAILABLE`; `receivedAtAvailability` nur `PROVEN` wenn vorhanden, sonst `UNAVAILABLE` – kein Empfangszeitpunkt wird erfunden |
| Sample-ID | `sampleId`, `sampleIdOrNull` | leere ID → `sampleIdOrNull = null`, `sampleIdAvailability = UNAVAILABLE` |
| Provenienz | `Provenance` (Datei-SHA, Record-Ordinal, globale Nachricht, Feld, Decoder-Version, Zeitursprung) | vorhanden/nicht vorhanden explizit; unbekannte Qualitäts-/Zeitursprungscodes bleiben `UNKNOWN` |
| Qualitätsstatus | `qualityKind` + `qualityAvailability` | `PROVEN` bei bekanntem `PROFILE_VALID`/`MISSING_TIMESTAMP`/`OUTSIDE_DISPLAY_RANGE`; `UNKNOWN` bei unbekanntem gespeicherten Qualitätscode; `UNAVAILABLE` ohne Provenienz |

## Regeln

- `PROVEN` bedeutet, dass genau diese Beobachtung das Feld ausdrücklich und erkannt trägt.
- `UNKNOWN` bedeutet, dass der Vertrag das Feld tragen könnte, der gespeicherte Code/Wert aber nicht erkannt
  wird (z. B. zukünftiger Qualitätsname). Es wird nichts umgedeutet.
- `UNAVAILABLE` bedeutet, dass der Vertrag das Feld für diese Beobachtung nicht liefern kann (z. B. keine
  Provenienzzeile, leere Sample-ID). Fehlende Werte werden nicht als 0, `PROFILE_VALID` oder bekannte Quelle
  ausgegeben.
- Eine `MetricCatalog`-Qualitätsklassifikation (z. B. `SPO2` = `UNVERIFIED` als Metrikklasse) wird **nicht**
  pauschal auf einzelne Beobachtungen übertragen; der einzelne `qualityKind` bleibt maßgeblich.
- Die Regeln sind reine Vertragsberechnungen und benötigen keine Android-, SQLite-, CIRQA-/Garmin- oder
  Hardware-Abhängigkeit. Golden-Tests liegen in
  `wearable-core/src/test/kotlin/de/pulselibre/HistoricalObservationContractTest.kt`.
