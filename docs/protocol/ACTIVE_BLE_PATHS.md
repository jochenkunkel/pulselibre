# Aktive Bluetooth-Pfade der App (Stand 28.11.2026, #2)

Diese Übersicht trennt, was die App **tatsächlich** an das CIRQA sendet, wann das passiert und womit es auf echter Hardware belegt ist. Gerät der Nachweise: Samsung S10 (Testgerät) mit dem CIRQA-Testband; frühere Läufe auf dem S25 sind in `device-tests/` dokumentiert.

| Pfad | Auslöser | Was gesendet wird | Schreibend? | Nachweis |
|---|---|---|---|---|
| Live-Aufzeichnung (`CirqaContinuousRecordingService` → `CirqaMlHandshakeProbe.startContinuousAllMetrics`) | Nutzer startet die Aufzeichnung oder Autostart (Einstellung) | ML-Registrierung (GFDI + Echtzeit-Dienste), danach nur Empfang | nein (nur Registrierung) | S10 laufend, Live-Werte 28.11. |
| Aktivitätszustand in der Aufzeichnung (#791) | automatisch einmal je Verbindung | Smart 30.1 Abo (exakt die Connect-Bytes), Quittungen 5043/5044 | nein (Abo) | S10 Build 2670: Aufzeichnung stabil; Erkennung einer Bandaktivität: Owner-Test ausstehend |
| Historien-Download (`startHistoricalDownload`) | Nutzer („Historie herunterladen“) oder automatisch beim Öffnen (begrenzt) | Sync-Request, Item-Liste, Pulls, Smart 47.3 (Monitoring abschließen), Smart 8.2 (Akku), Smart 30.1 | nein (lesend; 47.3 entspricht Connect) | S10, viele Läufe 27./28.11. |
| **Aktivität beenden** (#737) | **nur** nach Bestätigung durch den Nutzer | Smart 56.17 „anhalten“ (`…10 02`), dann „speichern“ (`…10 03`) | **ja, ändert den Aktivitätszustand am Band** | S10 28.11.: Aktivität beendet und gespeichert, Dateien danach abrufbar |
| Gerätemetadaten (`DeviceMetadataProbe`) | Besuch des Reiters „Gerät“ (höchstens einmal je 10 s) | GATT-Lesen, Garmin-Status-Anfrage | nein | S25 22.11., S10 |
| Testlabor (versteckt, 3 s langes Drücken) | nur manuell | Diagnoseabfragen, alle lesend | nein | S25/S10 |

## Was die App nie sendet

Kein Setzen von Datei-Flags, kein Archivieren, Löschen, Zurücksetzen, Entkoppeln, kein Firmware-Befehl, kein CLOSE_ALL im Produktivpfad. Das Beenden einer Aktivität ist der einzige schreibende Befehl und läuft nur nach ausdrücklicher Bestätigung.

## Auswirkungen auf Garmin Connect

Es gibt nur eine BLE-Sitzung gleichzeitig (`CirqaBleSessionGate`). Solange PulsLibre verbunden ist, kann sich Garmin Connect nicht verbinden. Der Download pausiert die Aufzeichnung und startet sie danach wieder. Die App löscht keine Dateien auf dem Band, sie bleiben für Connect verfügbar.
