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
