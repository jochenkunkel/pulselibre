# Welle 16F.3 Q7 – Parser-gebundene Messzeit-Evidenz (Prototyp, nicht produktiv)

**Status:** reiner, Android-freier Prototyp/Test in `wearable-cirqa` (`CirqaTimeAndSampleIdentity.kt`); keine Änderung
am produktiven FIT-Pfad, keine produktive CIRQA-Persistenz, keine Schema-/Backup-Änderung. D1 bleibt offen.

## Typenvertrag
- `CirqaConfirmedProtocolTimestamp(protocol, field)` bleibt nur als deklarative Altform für die Kompatibilität mit dem
  unveränderten 16E-Originaltest erhalten und ist **kein** Parser-Herkunftsnachweis; allein bestätigt es nie Messzeit.
- `CirqaFileCreationTimeEvidence` ist getrennte Dateierstellungs-Metadaten-Evidenz (nur über den Decoder mit
  `FIT_FILE_CREATION_TIME` erzeugbar) und wird nie als Messzeit verwendet.
- `CirqaParsedMeasurementTimeEvidence` wird ausschließlich vom kontrollierten, modulinternen Prototyp-Decoder
  `CirqaDeviceClockTimeDecoder` für die zulässige Kombination `FIT_DEVICE_TIME` + `FIT_RECORD_TIMESTAMP` mit
  nicht-negativem Zeitstempel erzeugt. Die Evidenz trägt den Zeitstempel und gebundene Origin-Metadaten; der
  Konstruktor ist `internal` (für das App-Modul nicht konstruierbar).
- `CirqaObservationTimeEvidence` trennt Empfangszeit, Verarbeitungszeit, Geräte-Messzeit und Evidenz.
  `timeBasisKind == DEVICE_CLOCK_CONFIRMED` und `canonicalMeasuredAtEpochMillisOrNull() != null` gelten ausschließlich
  bei parsergebundener Record-Evidenz, deren eingebetteter Zeitstempel exakt `deviceMeasuredEpochMillis` entspricht.
  `FIT_FILE_CREATION_TIME` (sowohl typisiert als auch Legacy-Paar) führt zu `RECEPTION_CLOCK_ONLY` und liefert nie
  eine kanonische Messzeit; fehlende/unpassende/freie Evidenz oder ein fremder Zeitstempel führen zu `UNKNOWN` und
  liefern `null`; Empfangs-/Verarbeitungszeit werden niemals als Gerätezeit ausgegeben. `withParsedMeasurementTime`
  bindet den Evidenz-Zeitstempel ohne separates Hand-Zeitfeld.

## Garantien / Grenzen
- Garantiert: zulässige Protokoll-/Feld-Kombination, nicht-negative Zeitstempel, Bindung Evidenz↔Zeitstempel,
  getrennte Dateierstellungszeit, getrennte Empfangs-/Verarbeitungszeit, keine künstliche Gerätezeit.
- Nicht garantiert: echte Datei-/FIT-Parser-Validierung außerhalb dieses Prototyps; produktive Gerätezeit für
  CIRQA-Realtime (kein dekodierter Gerätezeitstempel vorhanden, Option A); Retransmission-/Reconnect-/Neustart-Dedupe
  (D2); Produktivaktivierung oder medizinische Bewertung.
- Rückwärts springende Uhr, verspätete Daten, Retransmission, Reconnect und Prozessneustart-Modell erzeugen keine
  erfundene Zeit: gültige Parser-Evidenz bleibt an ihren ursprünglichen Zeitstempel gebunden, eine Wiederverwendung mit
  anderem Zeitstempel wird abgelehnt.

## Tests
`Wave16f3TimeEvidenceContractTest` (JVM) plus aktualisierter `CirqaTimeAndSampleIdentityTest` (Altpaar wird
ausdrücklich nicht mehr als Parserbeweis akzeptiert) und unveränderter 16E-Originaltest
(`fitFileCreationTimeIsNotAcceptedAsMeasurementTime`).
