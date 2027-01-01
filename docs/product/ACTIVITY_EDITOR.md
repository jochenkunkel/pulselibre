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
  ermöglichen präzise, TalkBack-taugliche Bedienung ohne Drag. Die manuelle Eingabe ist streng kalendergeprüft:
  nicht existierende Tage/Zeiten und DST-Frühlingslücken werden abgelehnt; bei der Herbstüberlappung wird
  deterministisch der frühere (Sommer-)Versatz verwendet, was der Dialoghinweis transparent erklärt.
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
  `SessionReadPort`, Tageszeitleiste) wenden die Korrektur additiv auf die Anzeige an. Bereichsabfragen
  (`bandSessions`/`readRange`) laden zusätzlich korrigierte Schlüssel, wenden die Korrektur an und filtern erst
  danach nach effektivem Start, sodass eine über Tagesgrenzen verschobene Aktivität im neuen Bereich erscheint und
  im alten verschwindet (keine Doppelzuordnung in Challenges/Streaks/Tagesleisten). Die Aktivitätenübersicht
  kennzeichnet bearbeitete Einträge als „Bearbeitet“.
- Der Editor-Lesepfad (`ActivityEditDataLoader`) liest aktive FIT-Generationen und optional die bereits
  vorhandene Unified-Projektion ausschließlich lesend; er löst weder `ensureHistoricalStoreCopied` noch
  `UnifiedMeasurements.refreshForRead()` aus. Dadurch verändert das Öffnen/Bearbeiten die Quellsignatur nicht,
  der Archiv-Resync bleibt aus, und eine gelöschte Aktivität wird nicht aus Legacy-Rohdaten wieder eingeblendet.
- Keine Schema-, Index- oder Transaktionsänderung an `ActivityDatabase`, `ActivityBackup` oder `DatabaseBackup`.

## Neuberechnung — belastbar vs. Originalwert

Die Vorschau wird ausschließlich aus vorhandenen, begrenzten Messdaten berechnet (`ActivityEditEngine`):

| Kennzahl | Quelle / Verhalten |
|---|---|
| Dauer | gewählte Grenzen (`Ende − Start`) |
| Distanz | GPS-Segmente (`TrackSpeeds.segments`, präzise Fixes, ≤ 60 s, ≤ 40 m/s); Lücken werden nicht überbrückt |
| Geschwindigkeit/Pace | GPS-Pace (`ActivityProfiles.pace`) oder vorhandene Geschwindigkeitsserie; Maximum aus GPS/Speed |
| Bewegungs-/Pausenzeit | GPS-Pace bzw. Geschwindigkeitsintervalle ≥ 0,5 m/s; Pause nur wenn die Messabdeckung die Grenzen erreicht und keine Innenlücke > 60 s zwischen beobachteten Zeitpunkten liegt (unbeobachtete Lücken werden nie als Pause ausgegeben) |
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

- Kartenansicht: die synchronisierte Offline-Streckenvorschau nutzt die bestehende `TrackView`; die MapLibre-Ansicht
  (`MapTrackView`) wird über „Kartenansicht öffnen“ inline unter der Strecke geöffnet, folgt Regler-/Auswahl- und
  Zeitpunktänderungen live (inkl. ausgewähltem Zeitpunkt nahe GPS), zeichnet ausgeschlossene Segmente grau
  gestrichelt und schließt/entsorgt die Karte beim erneuten Tippen oder Verlassen des Editors.
- Der rohe GeoJSON-Positionsexport (`ExportActivity`) exportiert weiterhin die originalen Trackdaten; die
  Anzeige-/Share-Pfade verwenden die bearbeitete Sicht. Der Editor weist im Bereich der Kartenansicht ausdrücklich
  darauf hin, dass der rohe GeoJSON-Export die ungekürzte Originalstrecke exportiert. Eine Abstimmung mit Agent 2
  (#1460, Export-Picker) für einen exportierten Korrekturstand bzw. eine explizite „Original (nicht gekürzt)“-
  Kennzeichnung im Picker ist offen; `ExportActivity.kt` bleibt wegen der offenen #1460-Kollision unverändert.
- Challenges/Gamification erhalten die bearbeitete Startzeit/Dauer über den bestehenden `SessionReadPort`, behalten
  aber `sourceDeviceId`/`sourceRecordId` zur Deduplizierung. Aktive Challenge-Instanzen werden bei jedem
  Laden/Öffnen aus den Read-Ports neu ausgewertet und sehen deshalb die Korrektur sofort; es gibt keinen
  eingefrorenen Erfolgs-/Medaillen-Cache. Abgebrochene Instanzen bleiben abgebrochen. Keine doppelten Erfolge werden
  erzeugt; gespeicherte Anzeige-Snapshots (`ActivitySavedStore`) werden weiterhin nicht rückwirkend aktualisiert.
- Persistenz: `activity_edits` liegt wie dokumentiert in SharedPreferences und wird über `AppSettingsBackup`
  transportiert, nicht über `ActivityDatabase`/`ActivityBackup`. Die verbindliche Agent-2-Entscheidung zur
  Persistenzform steht aus; eine Schemaänderung ist bis dahin nicht Teil dieses Branches. Der Backup-Validator
  prüft nur Typ/Schlüssel (malformed JSON wird beim Lesen ignoriert, falsch typisierter Overlay-Wert blockiert den
  Export), weil die unveränderten unabhängigen Abnahmetests dieses Verhalten ausdrücklich fixieren; eine strengere
  Validierung wäre eine separate Kompatibilitätsentscheidung.
- Hardware-Abnahme (S10/S25), TalkBack-Geräteprüfung und reale Recorder-Mischlastmessungen stehen aus; alle
  Tests/Screenshots sind synthetisch/API-35. Die sichtbare Datumsformatierung der Zeitfelder bleibt bewusst
  `TT.MM.JJJJ HH:MM:SS`, da die unveränderte Abnahmetestklasse dieses Format erwartet.
