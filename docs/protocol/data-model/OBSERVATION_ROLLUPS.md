# Messwert-Verdichtung (#810, Schritt 3 – additiv)

Owner-Freigabe 29.11.2026 für Schritt 3 und 4. **Schritt 3 löscht nichts.** Löschen (Schritt 4) erst nach Vorlage und Freigabe des konkreten Löschplans.

## Tabelle `observation_rollups` (in `cirqa_events.db`, keine dritte Datenbank)
Je Gerät, Metrik, Einheit, Stufe (1 h / 3 h / 24 h) und Bucket: Anzahl, Summe, Min, Max, erster/letzter Zeitpunkt, letzter Wert, Aggregationsversion, Berechnungszeit. Mittelwert = Summe / Anzahl (nie Mittel von Mitteln).

## Buckets
Lokale Uhrzeit (Zeitzone des Telefons): 1 h = volle Stunden, 3 h = 00–03, 03–06 … 21–24, Tag = Kalendertag. Sommerzeit: der Tag hat 23 bzw. 25 h, der 3-h-Bucket über die Umstellung 2 bzw. 4 h. Nur abgeschlossene Buckets werden geschrieben.

## Metriken
- **Messgrößen (GAUGE):** Puls, SpO₂, Atmung, Stress, HRV, Ruhepuls, Geschwindigkeit, Hauttemperatur-Abweichung – Min/Max/Mittel/Anzahl.
- **Zähler (COUNTER):** Distanz, aktive Zeit, aktive Kalorien, Zyklen, Intensitätsminuten – vom Band kumulativ je Tag gemeldet; aussagekräftig ist der **letzte Wert** je Bucket (keine Summe von Zählerständen).
- **Nicht verdichtet:** Codes und Ereignisse (Schlafphasen, Aktivitäts-/Intensitätscodes, SpO₂-Modus/Konfidenz, Aktivitätszusammenfassungen) – bleiben roh.

## Job
App-Wartung beim Start (nach dem FIT-Backfill). Ein lokaler Tag wird neu berechnet, wenn er noch keine Rollups hat, ein Wert danach empfangen wurde (verspäteter Import, Re-Import) oder die Aggregationsversion wechselt; heute wird bei jedem Lauf für die abgeschlossenen Stunden aktualisiert. Je Tag eine Transaktion. `ObservationRollups.verify` vergleicht jeden Bucket mit den Rohwerten.

## Noch nicht enthalten
- Live-Ereignisse (`events`) werden noch nicht verdichtet.
- Rollups sind abgeleitet und nicht im Backup; nach einer Wiederherstellung werden sie neu berechnet. Bevor Rohwerte gelöscht werden (Schritt 4), müssen sie ins Backup.
- Anzeige (Verlauf/Export) nutzt die Rollups noch nicht (Schritt 5).

## Befund für Schritt 4
Jeder FIT-Messwert liegt dreifach vor: `observations`, `fit_generation_observations` (Teil des Generations-Digests) und `fit_observation_provenance`. Ein Löschen nur in `observations` würde bei einer Neuprojektion aus den Generationen wieder aufgefüllt. Ein wirksamer Löschplan muss alle drei konsistent behandeln (inkl. Backup-Prüfung) – Entscheidung im Löschplan.

## Schritt 4: Verdichten (Owner-Freigabe 29.11.2026, Fristen konfigurierbar)
Konfiguration → „Langzeit-Verdichtung“: Einzelwerte behalten (unbegrenzt / 7 / 14 / 30 / 90 Tage; **Standard unbegrenzt**, Umstellen nur mit Bestätigungsdialog), Stundenwerte (30 / 90 / 180 Tage / unbegrenzt; Standard 30), 3-Stunden-Werte (1 / 2 Jahre / unbegrenzt; Standard 1 Jahr). Tageswerte bleiben immer.

Ablauf in der App-Wartung (`ObservationRollups.thin`): Grenze = Beginn des lokalen Tages vor der Frist. Gelöscht wird nur, wenn jeder betroffene Tag aktuelle Tages-Rollups hat **und** `verify` für den Zeitraum keine Abweichung findet. Dann in einer Transaktion: Rohwerte der verdichteten Metriken aus `observations` (Herkunft und Qualität folgen per Kaskade) und aus `fit_generation_observations` (Generationen bekommen neue Anzahl und Digest, wie bei verworfenen Rohfeldern); je FIT-Quelle wird die Grenze in `observation_thinning` vermerkt, global in `observation_rollup_state`.

- Re-Import/neue Decodergeneration: Werte vor der Grenze werden beim Import herausgefiltert (kein Wiederauffüllen, kein Konflikt). Verspätet eintreffende Werte für bereits verdichtete Tage werden dadurch ebenfalls verworfen.
- Bereits verdichtete Tage werden vom Rollup-Job nicht neu berechnet.
- Backup v14 enthält `observation_rollups.jsonl` (Rollups, Grenzen je Quelle, globale Grenze); Wiederherstellung ersetzt sie. Ältere Backups (≤ v13) bleiben lesbar.
- Test: `ObservationThinningTest`.
