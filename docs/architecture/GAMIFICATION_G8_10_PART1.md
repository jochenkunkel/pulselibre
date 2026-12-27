# Gamification G8.10 Teil 1 – Regressionen, Persistenz und Abschlussstand

Stand: 2026-12-27
Arbeitsbasis: G8.8-Integrations-Dokumentationsstand
`ce85210800d5512337622214190f4d910f731d9e`
Arbeitsbranch: `server/gamification-g8-10-q1`

## Umfang und Grenzen

Dieser Teil bearbeitet Q0–Q6 auf dem vollständigen G8.8-Stapel. Er umfasst
deterministische Aktivitätsidentität, dauerhafte Installation-/Reset-Anker,
serialisierte Gamification-/Schrittziel-Schreibpfade, eine kohärente
Einstellungs-Backupaufnahme, Aktivitätsabschlussgrenzen und lokalisierte
Einstellungszahlen.

Keine Änderung an `main`, keine Ticket-Schließung, kein Release, keine
Hardwareaktion und keine Produktivdatenaktion. Übernommene G89-Fixtures sind
synthetische Tests. Emulator-Kompilierung wird nicht als Android-Runtime-Beleg
gewertet.

## Q0 – Basis und unabhängige Regression

- Live-`origin/main` beim Abgleich: `0a50a492368c000d977065384f72f480fb693842`.
- PR #1421 bleibt ein offener Draft auf `ce85210800d5512337622214190f4d910f731d9e`; dessen Emulatorjob war beim Q0-Abgleich `SKIPPED`, Merge-Status `DIRTY`.
- Die freigegebenen unabhängigen G89-Identitätsfälle wurden vor dem Fix reproduziert: 8 Tests, 2 erwartete Fehler.
- Nach der Identitätskorrektur: 12 Tests, 0 Fehler. Der unabhängige Testbestand enthält weiterhin die G89-14-Gegenprobe sowie Konflikt- und Reihenfolgefälle.

## Q1 – Identität und dauerhafte Zielanker

- Aktivitäten ohne vollständige Quellidentität erhalten eine deterministische, quellenbasierte Ersatzidentität. Widersprüchliche Datensätze mit gleicher vollständiger Identität werden getrennt statt zusammengeführt.
- Der Installationsanker wird beim ersten Laden geschrieben und bleibt bei späteren Ladevorgängen stabil. `resetAll()` persistiert den neuen Anker direkt.
- Ein synthetischer Legacy-1970-Anker bleibt erhalten; ein neues Ziel kann vorwärts konfiguriert werden.
- Der Instrumentierungstest prüft Store-/Controller-Neuerstellung und Persistenz. Er startet den Android-Prozess **nicht** tatsächlich neu; ein echter Prozessneustart ist daher nicht belegt.

## Q2 – Race- und Datenintegritätsprüfung

- Alle Controller-Read-Modify-Write-Pfade verwenden den prozessweiten `GamificationStore`-Lock.
- Die Cap-Reconciliation liest den kanonischen Schrittziel-Cap außerhalb des ersten Reads, lädt unter Lock den neuesten Gamification-Zustand erneut und schreibt nur die neu geladene Version zurück.
- `StepGoalSettings` serialisiert Historienmigration, Änderungen, Cap-Migration, Cap-Speicherung, Clear und effektive Zielberechnung mit demselben Lock.
- Einstellungen speichern Cap und Gamification-State in einer gemeinsamen Lock-Sequenz; bei fehlgeschlagenem Gamification-Commit wird der vorherige Cap wiederhergestellt. Ein Fehler auch beim Rollback wird sichtbar zurückgegeben.
- Backup-Export nimmt unter demselben Lock einen Snapshot der portablen Preferences auf; Serialisierung/`emit` laufen danach außerhalb des Locks. Restore hält den Lock über alle Store-Schreibvorgänge.
- Instrumentierungstests prüfen zwei konkurrierende Controller, S1→S2 Cap-Reconciliation sowie Snapshot-/Restore-Verhalten bei parallelen neueren Writes.
- Diese Instrumentierung wurde lokal kompiliert, aber wegen fehlendem lokalem Emulator nicht ausgeführt. Runtime-Beleg steht aus.

## Q3 – Backup-/Restore-Konsistenz

Der Backup-Test setzt einen synthetischen Ausgangszustand, hält den Export nach dessen Snapshot an, schreibt anschließend eine Regel und einen neuen Cap und restauriert den früheren Export in einen separaten Testkontext. Erwartet werden ausschließlich der alte Zustand und der alte Cap. Damit wird die Snapshot-Grenze geprüft, nicht ein echter Betriebssystem-Prozessneustart.

Der Test ist kompiliert, aber lokal nicht auf einem Emulator ausgeführt.

## Q4 – Lokalisierte Einstellungen

- Zahlenfelder zeigen und parsen Zahlen anhand des App-Locales, unabhängig vom Prozess-Default. Der Parser akzeptiert auch lokalisierte Gruppierungs-Leerzeichen und weist nicht endliche bzw. nicht vollständig konsumierte Eingaben zurück.
- Schrittziele und Cap verwenden lokalisierte Ganzzahlformatierung; Kalorien- und Minutenfelder verwenden lokalisierte Dezimalformatierung.
- Die beiden Dezimalfelder fordern nun außerdem explizit Dezimaleingabe über den Android-Input-Type an.
- Der synthetische Android-Test öffnet, speichert und öffnet die Einstellungen erneut für DE/EN/ES/FR; er prüft angezeigte Zahlen, Dezimaltastatur-Flags und persistierte Werte. Der Test wurde lokal kompiliert; Emulator-Runtime-Beleg steht aus.

## Q5 – Aktivitätsabschluss

Aktivitätszählung akzeptiert einen Datensatz nur, wenn sein Start nicht in der Zukunft liegt und eine bekannte positive Dauer vollständig vergangen ist. Sind sowohl Bewegungs- als auch Gesamtdauer verfügbar, gilt die spätere bekannte Grenze; fehlt die Bewegungsdauer, kann die bekannte Gesamtdauer die Grenze liefern. Fehlen beide Dauern, wird die Aktivität nicht als abgeschlossen gezählt.

Tests decken Startzeitpunkt, Dauergrenzen, künftige Datensätze, unbekannte Dauer und die resultierenden Status-/Medaillenwerte ab. Zwei bestehende Assertions, die positive Dauer bereits am exakten Startzeitpunkt als abgeschlossen behandelten, wurden auf die Abschlussregel angepasst. Die Gamification-JVM-Suite bestand mit 158/0/0/0.

## Lokale Prüfungen

| Prüfung | Ergebnis | Aussagegrenze |
|---|---:|---|
| `:gamification:test` | 158 Tests, 0 Fehler, 0 Errors, 0 Skips | JVM-Tests |
| `:app:testDebugUnitTest` | 1539 Tests, 0 Fehler, 0 Errors, 0 Skips | JVM-Tests; Temp-Dateien außerhalb des knappen `/tmp` |
| `:app:compileDebugAndroidTestKotlin` | erfolgreich | Kompilierung, keine Runtime |
| Python-Regressionssuite | früher 183 OK; letzter Lauf: 183 Tests, 1 Fehler | Fehler in `test_s25_lease.DeviceLeaseTests.test_eta_is_not_a_timeout_and_stale_json_does_not_claim_lock`: zuerst Status-Subprozess-Timeout während des parallelen Lint-Laufs, isolierte Wiederholung danach erwartete Rückgabecode 1, erhielt 0; keine Änderung an Produktdateien |

Der frühere App-Unit-Lauf mit `Disk quota exceeded` wurde nach Umleitung des Java-Tempverzeichnisses erfolgreich wiederholt. Die nachfolgende UI-Input-Type-Korrektur wurde danach nochmals mit App-Unit-Suite und AndroidTest-Kompilierung gebaut; Gamification blieb up-to-date. Der letzte Python-Lauf ist wegen des oben beschriebenen, nicht thematischen Lease-Testfehlers nicht grün und bleibt offen.

## Q6 – Integration und offene Nachweise

Produktcommits auf der G8.8-Basis:

- `94af7f12` – Identität unvollständiger Aktivitäten
- `7bbc3aef` – dauerhafter Erstinstallationsanker
- `63f2cc61` – Cap-/Backup-Schreibserialisierung und Race-Tests
- `e039a285` – Aktivitätszählung erst nach Abschluss
- `b3b04c5c` – Backup-Snapshot-Konkurrenztest
- `fc822fb0` – lokalisierte Einstellungen und Dezimaleingabe

Der kumulative Draft-PR auf dem G8.8-Stapel sowie CLOUD-QUICK/FULL und Emulator-Runtime-Prüfungen sind noch nicht als erfolgreich belegt. Bis diese Nachweise vorliegen, ist Teil 1 **lokal implementiert und JVM-/Kompilierungs-getestet, aber nicht runtime-abgenommen**. Die tatsächliche Prozessneustart-Prüfung bleibt ebenfalls offen.
