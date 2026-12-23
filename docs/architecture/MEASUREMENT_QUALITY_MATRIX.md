# Qualitäts- und Analyseübergangsmatrix (Welle 12, 23.12.2026)

Der bestehende `MetricCatalog` definiert die verbindlichen Kontexte (`Use`, `source`, `range`, `unit`,
`statusCodes`, `quality`). `MeasurementAnalysisContract` macht daraus ein explizites Ergebnis; neue fachliche
Ausschlussregeln wurden **nicht** erfunden. Der Vertrag trennt vier Fragen:
1. **Gespeicherter Qualitätsnachweis** (`MeasurementQualityEvidence` aus Provenienzcode),
2. **technische Gültigkeit** (Metrik bekannt, Einheit kompatibel/konvertierbar, Wert endlich, im Kontextbereich,
   kein Statuscode),
3. **kontextabhängige Analysezulässigkeit** (wird in diesem Slice nur über technische Gültigkeit + Kontextregel
   entschieden; Qualität löst derzeit **keinen automatischen Ausschluss** aus),
4. **Anzeige-/Herkunftsstatus** (fehlende Provenienz bleibt `UNATTESTED`; Katalogqualität ist separat).

| Gespeicherter Qualitätscode | `MeasurementQualityEvidence` | technisch gültiger Wert (z. B. HR 72 bpm) | Analyse-Admission heute | Anzeigezulässigkeit | Herkunft/missing provenance |
|---|---|---|---|---|---|
| fehlend/`null`/leer | `UNATTESTED` | ja | **admitted** (wenn Einheit/Wert gültig) | nicht aus Vertrag abgeleitet; keine Qualitätsbehauptung | fehlende Provenienz, nie `PROFILE_VALID` |
| `PROFILE_VALID` | `PROFILE_VALID` | ja | **admitted** | Katalogqualität kann z. B. bei SpO₂ `UNVERIFIED` bleiben | Nachweis vorhanden, nicht mit Katalogklassifikation verwechseln |
| `MISSING_TIMESTAMP` | `MISSING_TIMESTAMP` | nein, wenn Zeit fehlt (Zeit kommt separat aus `measuredAt`); gültiger Wert bleibt technisch prüfbar | **admitted** bei gültigem Wert – **keine neue Ausschlussregel** | nicht aus Vertrag abgeleitet | Nachweis vorhanden, aber kein `PROFILE_VALID` |
| `OUTSIDE_DISPLAY_RANGE` | `OUTSIDE_DISPLAY_RANGE` | Kontextbereich entscheidet (z. B. SpO₂ 49% HISTORY `OUT_OF_RANGE`, SCIENCE `admitted`) | **admitted**, wenn Kontextregel Wert akzeptiert | Anzeigebereich nicht automatisch Analysebereich | Nachweis vorhanden, kein `PROFILE_VALID` |
| unbekannter Code | `UNRECOGNIZED` | ja/nein rein technisch | **admitted** bei gültigem Wert – kein stilles Upgrade | nicht als nachgewiesen behandelt | unbekannter Nachweis bleibt sichtbar |

**Technische Ablehnungen** (`UNKNOWN_METRIC`, `UNKNOWN_UNIT`, `INCOMPATIBLE_UNIT`, `NON_FINITE`, `OUT_OF_RANGE`,
`STATUS_CODE`) hängen **nicht** vom Qualitätscode ab: auch `PROFILE_VALID` wird bei NaN/0 bpm/falscher Einheit
abgelehnt. `UNATTESTED` ist **nicht** dasselbe wie ungültig; unbekannte Qualität wird nicht pauschal verworfen, aber
auch nie in `PROFILE_VALID` umgedeutet.

## Ausstehende fachliche Entscheidung (DECISION_REQUEST Q1)
Sollen `MISSING_TIMESTAMP`, `OUTSIDE_DISPLAY_RANGE` oder `UNRECOGNIZED` künftig für bestimmte Analyse- oder
Anzeigekontexte **zusätzlich ausgeschlossen** werden? Das wäre eine neue fachliche Ausschlussregel (nicht im
`MetricCatalog` definiert) und ist nicht eigenmächtig umgesetzt. Bestehende Golden-Tests: `MeasurementAnalysisContractTest`
(inkl. neuer Matrix-Test) und `HistoricalObservationContractTest`.

## Welle 13B — Q1 produktive Integration (Owner-Freigabe 23.12.2026)
- `MeasurementAnalysisContract.assessObservation` prüft zusätzlich die Messzeit: fehlende/negative Zeit ist
  `INVALID_TIME` (technisch ausgeschlossen), Qualitäts-Evidence bleibt separat erhalten. `assess`/Unit-Normalisierung
  bleiben unverändert.
- `HistoricalObservationSportSignalsReadPort` nutzt `assessObservation` für jede Zeile; reguläre `read()`-Aufrufe
  melden sichere Aggregat-Diagnosen (`MeasurementRejectionDiagnostic(metric, rejection, count)`) über optionalen
  `rejectionObserver` – keine Rohwerte/Zeitstempel/Geräte-IDs. `readByDevice().rejectedByDevice` bleibt Detail-Audit.
- `CanonicalDeviceObservationReader` (neuer produktiver UI-Gateway für S4) nutzt `assessObservation` identisch und
  akzeptiert nur admitted normalisierte Werte; abgelehnte Zeilen werden gezählt/ausgeschlossen, niemals als Null oder
  Patientenwert gespeichert. `UNATTESTED`/`UNRECOGNIZED` bleiben admitted (sofern technisch gültig) und erscheinen in
  UI-Notizen explizit als Qualität; kein Code wird als `PROFILE_VALID` umgedeutet.
- Q1-Ausschlussregeln für `MISSING_TIMESTAMP`/`OUTSIDE_DISPLAY_RANGE`/`UNRECOGNIZED` bleiben wie oben dokumentiert
  ohne neue medizinische Grenzwerte (nur explizite technische Gültigkeit + bestehende `MetricCatalog`-Kontexte).
- Golden-Tests: `MeasurementAnalysisContractTest.observationTimeIsValidatedSeparatelyFromUnitValueAndQuality`,
  `HistoricalObservationSportSignalsReadPortSafetyTest.regularReadNotifiesSafeRejectionDiagnosticsWithoutRawValues`;
  bestehende CIRQA-/Sport-/Einheiten-Golden-Tests unverändert grün.

## Welle 13C — Review-Nacharbeit `CanonicalDeviceObservationReader.latest()`
- Bestehender fachlicher Vertrag bestätigt und getestet: `latest()` bewertet die tatsächlich neueste Zeile. Ist sie
  ungültig (z. B. unbekannte Einheit/`UNKNOWN_UNIT`), liefert `latest()` `null` und zeigt bewusst keinen älteren Wert
  als aktuell; die sichere Aggregatdiagnose wird gezählt (`count`). Explizite Bereichsleser schließen ungültige Zeilen
  weiterhin aus und liefern gültige ältere Zeilen nur im angefragten Bereich.
- Regressionstest `HistoricalObservationRepositoryTest.canonicalLatestRejectsInvalidNewestAndNeverFallsBackToOlderValidValue`;
  keine Änderung an `latest()`-Semantik, keine neue Qualitätsregel.
