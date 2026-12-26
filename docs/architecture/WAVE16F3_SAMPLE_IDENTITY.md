# Welle 16F.3 Q6 – Thread-sichere Session-Sample-ID (Prototyp, nicht produktiv)

**Status:** reiner, Android-freier Prototyp/Test in `wearable-cirqa` (`CirqaSessionSequencePrototype`); **keine
produktive Aktivierung**, kein Anschluss an den CIRQA-R1-Schreibpfad, keine Änderung an Schema/Backup/Recorder.
D1/D2/D4 bleiben Owner-Entscheidungen.

## Umsetzung
Die vollständige Sequenzoperation (Exhaustion-Grenzprüfung, Ordinal-Lesen, Ordinal-Fortschreibung inkl. Sentinel
`MAX_SESSION_ORDINAL + 1 = Long.MAX_VALUE` ohne Overflow) läuft unter einem internen Lock; die ID-Erzeugung erfolgt
danach außerhalb des Locks aus dem bereits reservierten, unveränderlichen lokalen Ordinal (reine Stringformatierung
ohne gemeinsamen Zustand). Es gibt keine ungeschützte `exhausted`-Prüfung mit separatem Zähler-Update.
`exhausted`, `issueSampleId()` und `setNextOrdinalForTest()` sind synchronisiert; am letzten gültigen Ordinal wird
genau einmal `MAX_SESSION_ORDINAL` vergeben, danach liefert jeder parallele Aufruf `null`, ohne Wrap-around/negative
Ordinale. **Linearisierungspunkt ist die Ordinalreservierung/Fortschreibung unter dem Lock**; die Rückgabe-Reihenfolge
der fertigen Strings zwischen Threads ist nicht garantiert, die Eindeutigkeit und Einmalvergabe jedes Ordinals schon.
(Präzisierung Welle 16F.4 Q8.4; keine Verhaltensänderung.)

## Was garantiert wird
- Eindeutigkeit **innerhalb** eines `(deviceId, sessionNonce)`-Scopes über alle parallelen Produzenten: 8 Threads ×
  1.250 Aufrufe × 10 Wiederholungen = 100.000 IDs, je Wiederholung exakt 10.000 eindeutige IDs und lückenlose
  Ordinale 0..9999, 0 unerwartete `null`.
- Atomare parallele Exhaustion an der Obergrenze: bei exakt 1.000 verbleibenden Ordinalen liefern 2.000 parallele
  Aufrufe exakt 1.000 eindeutige IDs und 1.000 `null`; kein Überlauf, kein Wrap, `exhausted` bleibt wahr.
- Geräte-/Session-Trennung über `deviceId` und `sessionNonce`; FIT-Namespace ist getrennt (`cirqa-rt:session:` Prefix,
  FIT-IDs kollidieren nicht; `overlapsFitSampleId` bleibt expliziter Schutz).
- Unabhängigkeit von der Systemuhr: gleiche Millisekunde/identische Payloads erhalten verschiedene IDs, verschiedene
  Payloads in derselben Millisekunde ebenfalls; Rückwärts-Uhrsprünge ändern die Sequenz nicht.

## Was nicht garantiert wird
- Keine geräteseitige Event-Identität: Session-Nonce + Ordinal ist **kein** Nachweis, dass zwei Ereignisse auf dem
  Gerät verschiedene Events sind; es ist keine vollständige Retransmission-Deduplizierung.
- Reconnect: neue Session/Nonce beginnt wieder bei Ordinal 0 und kollidiert nicht mit der alten Session; eine
  Retransmission über Reconnect ist ohne Geräte-Event-ID nicht als solche erkennbar.
- Prozessneustart: neue Nonce verhindert Kollisionen, aber dieselbe Nonce nach Neustart beginnt wieder bei 0 (nur bei
  bewahrter Nonce als Duplikat erkennbar); ohne Geräte-ID kein stabiles Dedupe über Neustarts.
- Retransmission innerhalb einer Session ist von einem echten wiederholten Messwert nicht unterscheidbar; ohne
  Geräte-Event-ID sind stabile Retransmission-Fälle offen.
- Keine Produktivwirkung: IDs werden nicht in kanonische Persistenz geschrieben.

## Offene Entscheidungen vor produktiver Verwendung
D1 (Zeitbasis, Option A Status quo), D2 (Geräte-Event-ID abwarten vs. Session-Nonce+Ordinal-Fallback mit
Retransmission-/Neustartregeln und FIT-Overlap-Prüfung), D4 (Geräteidentität/Mehrgeräte-Defaults). Zusätzlich muss der
Owner die Nonce-Erzeugung/Persistenz über Prozessneustarts, Reconnect-Grenzen und die FIT-Namespace-Prüfung vor jedem
produktiven Write festlegen. Tests: `Wave16f3SampleIdentityConcurrencyTest` (JVM) + unveränderter
`CirqaTimeAndSampleIdentityTest`/16E-Originaltest.
