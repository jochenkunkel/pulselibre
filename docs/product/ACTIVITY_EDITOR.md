# Aktivitätseditor (#1419)

Der grafische Aktivitätseditor erlaubt es, Start und Ende einer abgeschlossenen Aktivität nachträglich
sekundengenau zu korrigieren. Die Bearbeitung ist **nichtdestruktiv**: FIT-Originale, Rohbeobachtungen,
GPS-Punkte, Sessions und Rollups werden nie umgeschrieben.

## Bedienung

- Einstieg über das Bearbeitungssymbol in der Aktionszeile jeder Aktivität (oder „Aktivität bearbeiten“ in den
  Details) in der Aktivitätenübersicht. Laufende Aufzeichnungen ohne Ende und nicht eindeutig identifizierbare
  Einträge werden mit sichtbarem Hinweis abgelehnt.
- Eigene Editoransicht ([ActivityEditorActivity]) mit zwei prominenten, sekundengenauen Zeitfeldern
  (grüner Start, violettes Ende), synchronisierten Diagrammen auf einer gemeinsamen Zeitachse, synchroner
  Streckenvorschau (bestehendes `TrackView`/`MapTrackView`) und Vorher-/Nachher-Vergleich.
- Grüner Start- und violetter Endregler sind direkt auf der Zeitachse verschiebbar (beide Richtungen, sekundengenau);
  Zoom, horizontales Verschieben und die genauen Zeitfelder (`JJJJ-MM-TT HH:MM:SS`) sowie ±1-s-Schaltflächen
  ermöglichen präzise, TalkBack-taugliche Bedienung ohne Drag.
- Der gewählte Bereich ist hervorgehoben, ausgeschlossene Bereiche abgedunkelt; ursprüngliche Grenzen bleiben
  gestrichelt sichtbar. Die Zeitdifferenz zum Original steht direkt unter den Zeitfeldern.
- Messgrößen (Herzfrequenz, Geschwindigkeit, Höhe, Kadenz, Distanz, Atmung, SpO₂, Schritte, Leistung) lassen sich
  einzeln ein-/ausblenden; Lücken zwischen Messwerten > 60 s werden nicht verbunden. Ein Tipp auf die Zeitachse
  zeigt Uhrzeit und die nächstgelegenen vorhandenen Werte (Toleranz 10 s) und hebt bei GPS die nächstgelegene
  Position (Toleranz 15 s) hervor.
- Standardmäßig sind 60 Minuten vor und nach dem Original geladen; „Zeitraum erweitern“ lädt in 60-Minuten-Schritten
  bis höchstens 7 Tage je Seite nach. Außerhalb der geladenen Grenzen ist keine Auswahl möglich; vorhandene Daten
  außerhalb der Originalgrenzen werden einbezogen, fehlende bleiben Lücken.
- Speichern ist nur nach sichtbarer Vorschau möglich; Überlappungen mit anderen Aktivitäten werden vor dem Speichern
  hervorgehoben und beim Speichern bestätigt. Abbrechen verwirft den Entwurf. „Original wiederherstellen“ entfernt
  eine gespeicherte Korrektur und setzt den ursprünglichen Zeitraum.

## Datenmodell und Persistenz

- `ActivityEditWindow` (JSON v1, `ActivityEditStore`) speichert unter dem stabilen Schlüssel der Aktivität
  (`band:v2:…` bzw. `gps:…`) Original-Start/-Ende, gewählten Start/Ende, Zeitpunkt, Revision und optional einen
  Snapshot der neu berechneten Kennzahlen. Der Store liegt im SharedPreferences-Bereich `activity_edits` und ist über
  `AppSettingsBackup` (Backup/Restore, gleiches oder anderes Gerät) portabel.
- Die Identität bleibt stabil: `BandSession.identityStartMs`/`ActivityEntry.originalStartMs` halten Session-/Track-Key
  und Präferenzschlüssel an den Originalwerten, auch wenn die Anzeige einen verschobenen Start nutzt. Erneute
  FIT-Importe/Migrationen oder Gerätewechsel erzeugen keine zweite Korrektur; mehrfache Bearbeitungen erhöhen die
  Revision. Korrupte oder nicht unterstützte Datensätze werden ignoriert und nie geraten.
- Rohzeilen in `observations`, `fit_observation_provenance`, `activity_series`, `activity_track_points` und
  `position_tracks.db` bleiben unverändert. Lesepfade (`ActivityRepository.load`, `bandSessions`,
  `SessionReadPort`, Tageszeitleiste) wenden die Korrektur additiv auf die Anzeige an. Die Aktivitätenübersicht
  kennzeichnet bearbeitete Einträge als „Bearbeitet“.
- Keine Schema-, Index- oder Transaktionsänderung an `ActivityDatabase`, `ActivityBackup` oder `DatabaseBackup`.

## Neuberechnung — belastbar vs. Originalwert

Die Vorschau wird ausschließlich aus vorhandenen, begrenzten Messdaten berechnet (`ActivityEditEngine`):

| Kennzahl | Quelle / Verhalten |
|---|---|
| Dauer | gewählte Grenzen (`Ende − Start`) |
| Distanz | GPS-Segmente (`TrackSpeeds.segments`, präzise Fixes, ≤ 60 s, ≤ 40 m/s); Lücken werden nicht überbrückt |
| Geschwindigkeit/Pace | GPS-Pace (`ActivityProfiles.pace`) oder vorhandene Geschwindigkeitsserie; Maximum aus GPS/Speed |
| Bewegungs-/Pausenzeit | GPS-Pace bzw. Geschwindigkeitsintervalle ≥ 0,5 m/s; Pause nur wenn Messabdeckung die Grenzen erreicht |
| Herzfrequenz | vorhandene Serie `heart_rate`/`bpm` im Bereich (30–240 bpm), Ø/min/max |
| Höhe | `ActivityProfiles.elevation` (GPS) oder vorhandene Altitude-Serie mit Plausibilitätsfilter, Hysterese 4 m |
| Schritte | Differenz einer monoton steigenden Zählerserie; nicht monoton/fehlend → nicht verfügbar |
| SpO₂/Atmung | vorhandene Serien im Bereich; Ø |
| Kalorien | **nie** neu berechnet/zeitanteilig verteilt; Originalwert wird ausdrücklich als solcher gekennzeichnet |
| Trainingseffekt | Originalwert, nicht neu berechnet |
| Herzfrequenzzonen | Originalwert, nicht neu berechnet |

## Optionale Schnittvorschläge

`ActivityEditEngine.suggestions` schlägt nur anhand vorhandener Geschwindigkeitsdaten ein späteres Ende bei
längerer niedriger Endgeschwindigkeit oder einen späteren Start bei längerer niedriger Anfangsgeschwindigkeit vor.
Vorschläge werden als solche mit Begründung angezeigt, nie automatisch übernommen, nie gespeichert und behaupten
keine Verkehrsmittel- oder Sportarterkennung. Manuelle Bearbeitung funktioniert vollständig ohne Vorschläge.

## Grenzen / offene Punkte

- Kartenansicht: die synchronisierte Streckenvorschau nutzt die bestehende `TrackView`; die MapLibre-Ansicht
  (`MapTrackView`) ist mit Auswahlmarkierung erweiterbar und wird über „Kartenansicht öffnen“ für den gewählten
  Bereich geöffnet.
- Der rohe GeoJSON-Positionsexport (`ExportActivity`) exportiert weiterhin die originalen Trackdaten; die
  Anzeige/Share-Pfade verwenden die bearbeitete Sicht. Eine Abstimmung mit Agent 2 (#1460) für einen exportierten
  Korrekturstand ist offen.
- Challenges/Gamification erhalten die bearbeitete Startzeit/Dauer über den bestehenden `SessionReadPort`, behalten
  aber `sourceDeviceId`/`sourceRecordId` zur Deduplizierung. Keine doppelten Erfolge werden erzeugt; eine
  nachträgliche rückwirkende Neubewertung bereits abgeschlossener Challenges ist bewusst nicht Teil dieses Schritts.
- Hardware-Abnahme (S10/S25) und reale Recorder-Mischlastmessungen stehen aus; alle Tests/Screenshots sind
  synthetisch/API-35.
