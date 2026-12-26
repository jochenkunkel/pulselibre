# Welle 16F.4 Q8.3 – Verbindlicher Rollback-/Epochen-Vertrag (Spezifikation und Modelltest, nicht implementiert)

**Status:** Verbindliche Spezifikation/Testvorbereitung aufgrund der Owner-Entscheidung zur Rollback-Sichtbarkeit
(Welle 16F.4, Anschluss an D6). **Keine Produktivimplementierung, keine Schema-/Backup-v22-Änderung, keine
Produktivumschaltung, keine Welle-17-Ausführung, kein Release, keine Hardware-/Lease-Aktion.** Der Vertrag ist
verpflichtender Bestandteil des späteren Cutover-Abnahmevertrags. Architekturstufen A–C erreicht; **D–E für reale
CIRQA-Messwerte bleiben nicht erreicht** (D reale Erzeugung nein, E reale kanonische Persistenz nein/0 Zeilen).
D1–D8 bleiben offen, soweit nicht ausdrücklich entschieden; die D6-Sichtbarkeitsanforderung ist entschieden, die
Implementierung nicht freigegeben. Verwandte Dokumente: `WAVE17_R1_CANONICAL_MIGRATION_PLAN.md`,
`WAVE16F_READER_CONTRACT_MATRIX.md`, `WAVE16F_HANDOFF_16G.md`.

## 1. Owner-Entscheidung und Geltung

Der Owner hat entschieden: **Kanonische Daten müssen nach einem späteren Rollback für den Nutzer sichtbar und
verständlich auffindbar bleiben.** Eine **`CanonicalEpochReadView`** oder eine nachweislich funktional gleichwertige
Lösung ist **verpflichtender Bestandteil des späteren Cutover-Abnahmevertrags**. Die physische Existenz von
SQLite-Zeilen allein genügt **nicht**. Rollback-Verfügbarkeit ist damit kein optionaler Komfort, sondern eine
Abnahmebedingung; ein Cutover ohne diese Sichtbarkeit darf nicht abgenommen werden.

## 2. Begriffe

- **Kanonische Epoche:** Zeitraum, in dem ein Writer kanonische Beobachtungen (`observations` +
  `generic_observation_provenance`/Herkunft) schreibt. Jede Epoche hat eine eindeutige, monoton neue `epochId`.
- **R1-Epoche/Alt-Events:** bestehende `events`/R1-Lesepfad-Daten; sie bleiben unabhängig von kanonischen Epochen.
- **`CanonicalEpochReadView`:** read-only Sicht auf kanonische Beobachtungen einer oder mehrerer beendeter/aktueller
  Epochen, unabhängig davon, ob der aktive Writer-Modus gerade `CANONICAL_OBSERVATIONS` oder `R1_EVENTS` ist.
  Sie liefert pro Eintrag Geräte-, Quellen-/Herkunfts- und Epochenkennzeichnung sowie eine verständliche Anzeige
  der Bedeutung (Metrik/Wert/Einheit soweit vorhanden, ohne erfundene Werte).
- **Rollback:** Wechsel des Writer-Modus von `CANONICAL_OBSERVATIONS` zurück auf `R1_EVENTS` (inklusive Quieszenz,
  atomarem Modus-/Epochenwechsel und Read-back). Ein Rollback löscht keine Daten und schreibt keine kanonischen
  Zeilen in `events` um.
- **Wiederholter Cutover:** späterer erneuter Wechsel auf `CANONICAL_OBSERVATIONS` mit einer neuen Epoche; alte
  Epochen bleiben erhalten und lesbar.

## 3. Verbindliche Anforderungen

### R1 – Kennzeichnung (Gerät/Quelle/Epoche)
Jeder Eintrag der Rollback-Sicht trägt eine nicht-leere **Gerätekennung**, eine **Quellen-/Herkunftskennzeichnung**
(z. B. FIT/GENERIC/LIVE/HISTORY inklusive vorhandener Provenienz) und eine **Epochenkennung** (`epochId`). Die
Anzeige kennzeichnet die Daten für den Nutzer verständlich als kanonische Beobachtung der jeweiligen Epoche (z. B.
„Kanonische Epoche E1 · Gerät X · Quelle … “). Fehlende/ambige Zuordnungen werden ausdrücklich als solche angezeigt
(„wiederhergestellt, Epoche nicht bestätigt“), niemals stillschweigend weggelassen oder als R1/FIT ausgegeben.

### R2 – Keine stille Unsichtbarkeit
Nach einem Rollback bleiben alle neuen kanonischen Beobachtungen über die `CanonicalEpochReadView` auffindbar
(Filter nach Gerät/Metrik/Zeitfenster mindestens so leistungsfähig wie die bestehende Gerätesicht), **auch wenn**
der aktive Writer-Modus `R1_EVENTS` ist. Ein bloßes Vorhandensein in SQLite ohne erreichbare, gekennzeichnete
Sichtbarkeit erfüllt die Abnahme **nicht**. Der R1-Default zeigt weiterhin ausschließlich `events` und keine
erfundenen kanonischen Werte; das Fehlen in der R1-Standardansicht ist nur zulässig, wenn die kanonische Epoche
über die explizite Sicht sichtbar und verständlich auffindbar ist.

### R3 – Keine Löschung kanonischer oder alter Daten
Rollback, Moduswechsel, Retention/Compaction und Fehlerpfade dürfen weder kanonische Zeilen noch ihre Provenienz
noch alte R1-`events` löschen oder überschreiben. Vor einer späteren Retention-Löschung muss eine Sicherung/
Exportmöglichkeit bestehen (bestehende Regeln bleiben unverändert); im Rollback-Vertrag ist keine neue Löschregel
erlaubt. Ein fehlgeschlagener/abgebrochener Rollback lässt Daten unberührt.

### R4 – Keine unkontrollierte Zusammenführung und keine Doppelzählung
R1-Alt-Events und kanonische Epochen bleiben getrennte Datenmengen mit getrennter Herkunft. Eine Ansicht darf
Quellen nur ausdrücklich gekennzeichnet zusammenführen; es gibt kein stilles Deduplizieren/Überschreiben gleicher
Zeit-/Wert-Paare über Quellen hinweg, keinen Alias und keine automatische Rückkonvertierung. Dieselbe Beobachtung
erscheint in der Sichtbarkeits-/Exportzählung genau einmal; verschiedene Quellen/Ereignisse werden nicht
zusammengeführt. Zeitliche Überschneidung von R1- und kanonischen Daten ist zulässig und sichtbar getrennt.

### R5 – Rollback-Ablauf und Fail-Closed
Der Wechsel `CANONICAL_OBSERVATIONS → R1_EVENTS` erfolgt erst nach Quieszenz (Admission-Stopp, Queue-Drain,
History-Ende, physischer Store-Close, Lease-/Writer-Freigabe), atomar persistiert mit Read-back und monotoner
Revision; die vorherige kanonische Epoche bleibt als beendete Epoche auditierbar. Bei Commit-/Read-back-Fehler,
unlesbarem/korruptem Modus-/Epochenzustand oder widersprüchlichem Intent startet **kein** Writer automatisch
(FAIL_CLOSED). Die Rollback-Sichtbarkeit ist read-only und darf von einem Schreibfehler nicht abhängen.

### R6 – Wiederholter Cutover
Jeder erneute Cutover erzeugt eine neue `epochId`; alte Epochen werden weder reaktiviert noch überschrieben noch in
neue Epochen umetikettiert. Nach mehreren Cutover-/Rollback-Zyklen sind alle kanonischen Epochen über die Sicht
lesbar, jede Zeile genau einer Epoche zugeordnet, und R1-Events aller R1-Zeiträume bleiben erhalten. Es gibt
höchstens einen aktiven Writer; keine doppelte Zählung beim Zusammenführen der Epochenansicht.

### R7 – Crash-Zustände
Crash vor/nach Quieszenz, während Drain/History, vor/nach atomarem Modus-Commit, bei Read-back-Mismatch oder
Korruption: entweder bleibt der alte Modus/die alte Epoche intakt oder der neue Zustand ist verifiziert persistiert;
bei unklarem Intent/Commit ist der Start FAIL_CLOSED ohne Auto-Writer. Bereits persistierte kanonische Zeilen
bleiben erhalten und über die Epochen-Sicht findbar (auch im FAIL_CLOSED-Lesezustand, sofern die Datenbank lesbar
ist). Es gibt keine Teil-Epoche/keine halbe Zuordnung und keine automatische Reparatur/Löschung.

### R8 – Downgrade-Grenzen
Ein Downgrade auf ältere Builds, die kanonische Tabellen/`CanonicalEpochReadView` nicht kennen, kann neue kanonische
Zeilen nicht anzeigen und v22-Backups nicht lesen; der neue Build kann ein solches Downgrade technisch nicht
verhindern. Ein alter Build darf durch sein Verhalten keine kanonischen/alten Daten still löschen oder
überschreiben; nach Rückkehr auf den aktuellen Build müssen die Daten über die Sicht wieder auffindbar sein. Die
Grenze ist zu dokumentieren und durch Owner-/Release-Policy zu untersagen, nicht als technisch verhindert zu
behaupten.

### R9 – Backup-v22-Grenzen
Backup v22 sichert bestehende `events` sowie kanonische `observations`/`generic_observation_provenance` und
portable Konfiguration, **enthält aber derzeit keinen Writer-Modus-/Epochen-Datensatz** (eine spätere v23 wäre
D7-Änderung und ist nicht freigegeben). Nach Restore in eine frische Instanz gilt: (a) Zeilen/Provenienz werden
unverändert wiederhergestellt; (b) der Writer startet FAIL_CLOSED, bis Modus/Epoche ausdrücklich bestätigt sind;
(c) bis zu dieser Bestätigung sind wiederhergestellte kanonische Zeilen über eine explizite, gekennzeichnete
Restore-/Epochen-Sicht („Epoche nicht bestätigt“) auffindbar und dürfen weder still verschwinden noch gelöscht
werden; (d) alte Builds lehnen v22 ab; (e) eine automatische Epochenzuordnung oder ein stilles Merging mit R1-Events
ist unzulässig. Die konkrete spätere Modus-/Epochen-Sicherung ist Teil von D5/D7 und nicht in 16F.4 implementiert.

### R10 – Verständliche Auffindbarkeit
Die Sicht muss für Nutzer verständlich sein: Gerät, Quelle/Provenienz, Epoche und Metrik/Wert/Einheit werden
soweit gespeichert angezeigt; fehlende Werte werden als fehlend, nicht als 0 dargestellt; keine medizinische
Diagnose/Therapiebehauptung und keine Erfindung von Gerätezeit/Sample-IDs. Rohe Zeitstempel/Werte werden durch die
Sicht nicht verändert.

## 4. Abnahmekriterien für späteren Cutover

Ein späterer Cutover darf nur abgenommen werden, wenn:
1. eine implementierte `CanonicalEpochReadView` oder nachweislich gleichwertige read-only Sicht existiert und
   unabhängig mit isolierten/realen Fehlerfällen getestet ist;
2. jede kanonische Zeile nach Rollback über diese Sicht mit Geräte-/Quellen-/Epochenkennzeichnung auffindbar ist
   (0 unsichtbare/verlorene Zeilen, 0 erfundene/doppelte Zeilen);
3. alte Events und kanonische Zeilen nachweislich unverändert erhalten bleiben (inkl. Retention-/Crash-/Backup-
   Roundtrip);
4. wiederholter Cutover, Crash-Zustände, Downgrade-Grenze und Backup-v22-Grenze gemäß R6–R9 getestet und
   dokumentiert sind;
5. physische Zeilenzahl allein nicht als Nachweis akzeptiert wird.

## 5. Isolierter Modelltest (nur Spezifikation, keine Produktionsimplementierung)

`app/src/test/java/de/pulselibre/Wave16f4RollbackEpochModelTest.kt` modelliert ausschließlich die Vertragslogik
(synthetische In-Memory-Modelle, keine Produktionsspeicher-/Schema-/Recorder-Klassen) und deckt ab:
Geräte-/Quellen-/Epochenkennzeichnung, Pflicht einer auffindbaren read-only Sicht trotz physischer Zeilen, keine
Löschung kanonischer/alter Daten, keine unkontrollierte Zusammenführung/Doppelzählung, wiederholten Cutover mit
neuer Epoche, Crash-Zustände inkl. FAIL_CLOSED, Downgrade-Grenze und Backup-v22-Grenze (Zeilen erhalten, Modus/
Epoche fehlen, explizite Restore-Kennzeichnung, fail-closed Writer).

**Nicht Bestandteil dieses Tests/PRs:** produktive `CanonicalEpochReadView`-Implementierung, Schema-/Backup-/
Recorder-/Reader-Änderung, UI-Implementierung, Welle-17-Cutover, Produktivdaten/Hardware/Lease/Release. Alle
produktiven Änderungen bleiben ausdrücklich nicht freigegeben; D1–D8 (außer der D6-Sichtbarkeitsanforderung)
bleiben offen.
