# Welle 16D Quest 5: Typisierte Zeitbasis und Sample-Identität (Prototypen, nicht produktiv)

**Status:** reine, Android-freie Prototypen/Tests in `wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaTimeAndSampleIdentity.kt`;
**keine produktive Aktivierung**, kein Anschluss an den CIRQA-R1-Schreibpfad, keine Änderung an Schema/Backup/Recorder.
Endgültige Entscheidungen D1/D2/D4 bleiben beim Owner.

## Zeitbasisvertrag (P3-16C-10 behoben)

`CirqaObservationTimeEvidence` trennt drei Zeitfelder explizit:

- `receivedAtEpochMillis`: Empfangszeit (immer vorhanden, nicht-negativ). Zugriff nur als
  `receptionTimeEpochMillis`.
- `processedAtEpochMillis`: Verarbeitungszeit (optional, getrennt als `processingTimeEpochMillis`).
- `deviceMeasuredEpochMillis` + `deviceClockEvidence`: Geräte-Messzeit nur dann als bestätigt
  (`DEVICE_CLOCK_CONFIRMED`), wenn **typisierte** Evidenz vorliegt.

Der frühere freie String `deviceClockBasis` ist entfernt. Evidenz ist jetzt ein sealed Interface
`CirqaDeviceClockEvidence` mit `CirqaConfirmedProtocolTimestamp(protocol, field)`; die Protokoll-/Feldwerte sind
Enums (`FIT_DEVICE_TIME`, `FIT_FILE_CREATION_TIME`, `FIT_RECORD_TIMESTAMP`). Ein beliebiger String kann keine
bestätigte Gerätezeit mehr erzeugen. Für CIRQA Realtime existiert derzeit kein dekodierter Gerätezeitstempel; dort
bleibt die Gerätezeit `null`/`UNKNOWN`, Empfangs- und Verarbeitungszeit werden nie als Messzeit ausgegeben.
`canonicalMeasuredAtEpochMillisOrNull()` liefert nur bei `DEVICE_CLOCK_CONFIRMED` einen Wert.

## Sample-Identität: Garantien und technische Grenzen

| Kandidat | Same-ms | Mehrere Metriken | Identische Werte | Reconnect | Retransmission | Prozessneustart | Uhrzeitkorrektur | Gerätewechsel | FIT-Namespace |
|---|---|---|---|---|---|---|---|---|---|
| Geräte-Event-ID | eindeutig, falls geliefert | getrennt über Metrik-PK | eindeutig | stabil, falls Gerät stabil | dedupe möglich | stabil | stabil | nur mit Device-Scope | Namespace prüfen |
| Session-Nonce + Ordinal (`CirqaSessionSequencePrototype`) | eindeutig innerhalb Session | Event-ID + Metrik-PK | unterscheidet echte Events | neue Nonce nötig | **ohne Geräte-Event-ID nicht erkennbar** | neue Nonce → keine Kollision, aber kein Dedupe | unabhängig (kein Uhrzeitbezug) | Device-ID-scoped | FIT-Überlappung prüfen |
| Empfangs-ms + Service + Metrik | kollidiert | getrennt | kollidiert bei gleicher ms | je nach Empfangszeit | nicht stabil | neue Empfangszeit | ändert ID | getrennt | prüfen |
| Content-Fingerprint | kollidiert | getrennt | **kollabiert echte gleiche Werte** | ggf. dedupe | verwechselt Retransmission mit echtem Event | stabil | stabil | getrennt | prüfen |

`CirqaSessionSequencePrototype` implementiert eine isolierte, uhrzeitunabhängige monotone Sequenz pro
`(deviceId, sessionNonce)`: same-ms und identische Werte erhalten verschiedene IDs; parallele Sessions/Prozessneustarts
haben unterschiedliche Nonces; `MAX_SESSION_ORDINAL` ist die letzte gültige Ordnungszahl, danach `null` ohne Überlauf.
**Nicht erreichbar ohne echte Geräte-Event-ID:** stabile Deduplizierung von Retransmissionen über Prozessneustarts oder
Reconnects, sowie Unterscheidung einer Retransmission von einem echten wiederholten Messwert. Diese Grenzen sind
explizit im Code/Test dokumentiert; keine dieser Alternativen ist produktiv aktiviert.

## Tests

`CirqaTimeAndSampleIdentityTest` (JVM, `wearable-cirqa`) belegt: Empfangs-/Verarbeitungszeit nie als Gerätezeit;
freier String nicht mehr möglich; untypisierte Gerätezeit bleibt `UNKNOWN`; bestätigte FIT-Evidenz liefert getrennten
Messzeitwert; same-ms/identische Werte/Parallelsession/Reconnect/Neustart/Clock-Rücksprung/Gerätewechsel/Overflow/
FIT-Überlappung. Kein Android-/Hardware-/Produktionsdatenbezug.
