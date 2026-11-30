# BLE-Verbindungsstack

Diese Übersicht beschreibt drei getrennte BLE-Aufgaben: den Abgleich gespeicherter
Banddaten, die Aktivitätswache im Hintergrund und die Echtzeitdienste bei
sichtbarer Geräteübersicht. Verfügbare Dateitypen, Messwerte und BLE-Funktionen
hängen vom Band und der Verbindungssitzung ab.

## Datenfluss

```mermaid
flowchart TD
    App[PulseLibre] <-->|BLE-Verbindung| Band[CIRQA-Band]

    subgraph Sync["1. Synchronisierung gespeicherter Daten"]
      Band -->|Dateiliste mit Flags| List[Dateiliste abgleichen]
      List --> Missing{Fehlen lokale FIT-Dateien<br/>oder Werte?}
      Missing -->|Ja| Fetch[Fehlende Dateien und<br/>Werte übertragen]
      Fetch --> Verify[Lokale Speicherung prüfen]
      Verify -->|nur nach verifiziertem Import| Mark[Eigene Datei-Flag am Band setzen]
      Mark --> Delta[Nächstes Mal nur<br/>ausstehendes Delta abrufen]
      Missing -->|Nein| Synced[Abgleich abgeschlossen]
      Mark --> Synced
    end

    subgraph Watch["2. Hintergrund-Aktivitätswache"]
      Setting["Einstellung: „Aktion am Handy erkennen,<br/>auch wenn die App nicht im Fokus ist?“<br/>Standard: Ja"]
      Setting -->|Ja, Übersicht nicht sichtbar| Watcher[GFDI / Smart 30<br/>Aktivitätswache]
      Watcher -->|Statusänderung| Activity[Neue oder laufende<br/>Bandaktivität erkennen]
      Activity --> GPS[GPS-Aufzeichnung starten<br/>oder fortsetzen]
      Setting -->|Nein| Off[Keine neue Aktivität<br/>im Hintergrund erkennen]
    end

    subgraph Live["3. Echtzeit bei sichtbarer Geräteübersicht"]
      Overview[Sichtbare Geräteübersicht] --> Register[Connect-ähnliche<br/>Echtzeitdienste anmelden]
      Register --> Services["Dienste: 6, 7, 29, 10,<br/>8, 21, 20, 22"]
      Services --> Stream[Laufende Messwerte empfangen]
      Stream --> LiveData[Live-Daten anzeigen<br/>und speichern]
    end

    Synced -. unabhängig vom Live-Modus .-> Overview
    Activity -->|während die App läuft| GPS
```

## Verhalten der drei Aufgaben

- **Delta-Synchronisierung:** Beim Verbindungsabgleich wird die Band-Dateiliste
  geprüft. Fehlende FIT-Dateien und weitere verfügbare Werte werden übertragen
  und lokal gespeichert. Eine FIT-Datei wird erst nach verifiziertem Import mit
  PulseLibres eigenem Kennzeichen am Band markiert. Der nächste Abgleich kann
  dadurch bereits übertragene Dateien auslassen und noch fehlende Daten
  nachladen.
- **Hintergrund-Aktivitätswache:** Die konfigurierbare Einstellung ist
  standardmäßig eingeschaltet. Wenn PulseLibre nicht im Vordergrund ist, hält
  die Wache die Aktivitätserkennung aufrecht. Wird eine neue oder laufende
  Bandaktivität erkannt, startet beziehungsweise setzt die Positionsaufzeichnung
  ihren GPS-Pfad fort.
- **Sichtbare Echtzeitdienste:** Auf der sichtbaren Geräteübersicht werden die
  Connect-ähnlichen Echtzeitdienste angemeldet, um laufende Messwerte zu
  empfangen. Dieser Modus ist vom Datei-Abgleich getrennt. Die Hintergrundwache
  dient der Aktivitätserkennung und ersetzt keinen vollständigen
  Echtzeit-Messdatenstrom.
- **Einstellung aus:** Ist die Hintergrund-Erkennung ausgeschaltet, startet die
  Wache keine neue Aktivitätserkennung im Hintergrund. Ein bereits gestarteter
  Aufzeichnungspfad ist davon getrennt und wird durch diese Einstellung nicht
  rückwirkend gelöscht.

Die Grafik ist ein Softwareablauf, keine Aussage darüber, dass jedes Band in
jeder Sitzung alle genannten Daten oder Dienste bereitstellt.
