# BLE-Codepfade

Diese Seite ist ein Einstieg in den Quellcode. Sie dokumentiert Software-
Komponenten und keine Geräteversuche oder externen Befunde.

| Aufgabe | Einstiegspunkte |
|---|---|
| Geräteinformationen | `DeviceMetadataProbe.kt` (Auswahl und App-Ports), `CirqaDeviceMetadataGattSession.kt` (GATT-Ablauf), aufgerufen aus der Geräteoberfläche |
| Laufende Aufzeichnung | `CirqaContinuousRecordingService.kt`, `CirqaMlHandshakeProbe.kt` |
| Historienablauf | `MainActivity.kt` und `CirqaMlHandshakeProbe.startHistoricalDownload(...)` |
| Aktivitätssteuerung | `CirqaActivityStatus.kt` |
| Sitzungsausschluss und Wiederholung | `CirqaBleSessionGate.kt`, `HistorySyncExclusion.kt`, `HistorySyncRetryPolicy.kt` |

Vor Änderungen den jeweiligen Aufrufer, Zustandsübergänge und Tests gemeinsam
prüfen. Die App darf nur die in ihrer Oberfläche vorgesehenen Abläufe starten;
destruktive Bandaktionen bleiben gesondert geschützt. Detaillierte
Forschungsbefunde und Testherkunft werden privat dokumentiert.
