# Ausnahme: Internet nur für die Karte im Reiter „Aktivitäten“

**Owner-Entscheidung vom 28.11.2026 (#792).** PulseLibre bleibt offline-first. Die einzige Ausnahme sind Kartenkacheln für die Aktivitätskarte.

## Was erlaubt ist
- Berechtigungen `INTERNET` und `ACCESS_NETWORK_STATE` im Manifest, ausschließlich für den Kartenrenderer **MapLibre Native** (`org.maplibre.gl:android-sdk`, BSD-2-Clause).
- Kartenquelle: **OpenFreeMap** (`https://tiles.openfreemap.org`, OpenStreetMap-Daten unter ODbL, ohne Konto/API-Schlüssel). Hell: Stil `positron`, Dunkel: Stil `dark`. Die OSM-Attribution blendet der Renderer sichtbar ein.
- Netzwerkzugriff entsteht nur, solange eine Aktivität im Reiter „Aktivitäten“ aufgeklappt ist. Beim Zuklappen oder Verlassen des Reiters wird die Karte freigegeben.

## Was ausgeschlossen bleibt
- Keine GPS-Spur, keine Gesundheitswerte, keine Gerätekennung verlässt das Handy. Die Spur wird dem Renderer als **lokale** GeoJSON-Quelle übergeben.
- Kein anderer Netzwerkcode in der App (kein HTTP-Client, keine Sockets, keine WebView), kein Cloud-Sync, keine Telemetrie, keine Analytics.
- Hinweis Datenschutz: Kachelabrufe verraten dem Kartenanbieter die ungefähre Region der angezeigten Spur (welche Kacheln geladen werden) und die IP-Adresse.

## Offline-Fallback
Ohne Internet oder wenn der Anbieter nicht erreichbar ist, zeigt die App die Spur auf neutralem Hintergrund (`TrackView`), weiterhin nach Geschwindigkeit eingefärbt.

## Technische Absicherung
- `app/src/test/java/de/pulselibre/NetworkUseGuardTest.kt`: Build schlägt fehl, wenn Netzwerk-APIs irgendwo im App-Code auftauchen oder MapLibre/Kachel-URLs außerhalb von `activities/MapTrackView.kt` verwendet werden.
- `LaunchTest.internetPermissionOnlyForTheMapException` (Instrumentation) ersetzt den früheren Test „keine INTERNET-Berechtigung“.
- Anbieterwechsel: nur die Stil-URLs in `MapTrackView` ändern und diese Datei aktualisieren. Eine weitere Netzwerknutzung braucht eine neue Owner-Entscheidung.

## Nutzungsbedingungen
OpenFreeMap: freie Nutzung ohne Schlüssel, Attribution von OpenStreetMap erforderlich (https://openfreemap.org/). Öffentliche OSM-Tile-Server (tile.openstreetmap.org) werden nicht verwendet.

## Zweite Ausnahme: Ortsname einer Aktivität (Owner-Entscheidung 29.11.2026)
- Dienst: **Nominatim** von OpenStreetMap (`https://nominatim.openstreetmap.org/reverse`), offen, ohne Konto/Schlüssel. Nutzungsregeln: höchstens 1 Anfrage/s, eigene App-Kennung im User-Agent, Attribution „© OpenStreetMap“ (im Teilen-Bild eingeblendet).
- **Standardmäßig aus.** Schalter in der Konfiguration („Ort einer Aktivität benennen (Internet)“).
- Abfrage nur beim Aufklappen oder Teilen einer Aktivität, nie im Hintergrund. Je Aktivität höchstens fünf Positionen (Start, ¼, Mitte, ¾, Ende), auf 5 Nachkommastellen gerundet; danach wird das Ergebnis lokal gespeichert (`activity_places`) und nicht erneut gefragt.
- Datenschutz: Diese drei Koordinaten und die IP-Adresse erreichen den OSM-Server. Keine Gesundheitswerte, keine Zeiten, keine Gerätekennung.
- Ergebnis: „Gehen im Forstenrieder Park“ (gleiches Gebiet an ≥ 2 Punkten), „Gehen zwischen Neuried und Forstenried“ (Start und Ende in verschiedenen Orten), sonst „Gehen in Neuried“.
- Code nur in `activities/PlaceNameLookup.kt`; `NetworkUseGuardTest` erzwingt das und den Standard „aus“.
