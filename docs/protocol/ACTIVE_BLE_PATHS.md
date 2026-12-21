# BLE-Codepfade

Diese Seite ist ein Einstieg in den Quellcode. Sie dokumentiert Software-
Komponenten und keine Geräteversuche oder externen Befunde.

| Aufgabe | Einstiegspunkte |
|---|---|
| Geräteinformationen | `DeviceMetadataProbe.kt` (Auswahl und App-Ports), `CirqaDeviceMetadataGattSession.kt` (GATT-Ablauf), aufgerufen aus der Geräteoberfläche |
| Laufende Aufzeichnung | `CirqaContinuousRecordingService.kt`, `CirqaMlHandshakeProbe.kt` |
| Historienablauf | `MainActivity.kt` (BLE-Reservierung vor Wartungswartezeit) und `CirqaMlHandshakeProbe.startHistoricalDownload(...)` |
| Einstellungen und Pairing | `BandSettingsDialog.kt`, `CirqaSettingsGattSession.kt`, `MainActivity.kt` (systemisches Bonding ist als `PAIRING` zugelassen und bis Bond-Ende/Timeout reserviert) |
| Read-only Diagnose | `CirqaGattProbe.kt` (Testlabor; gemeinsame BLE-Sperre, generation-gebundene Callbacks) |
| Aktivitätssteuerung | `CirqaActivityStatus.kt` |
| Auftragsreservierung und Sitzungsausschluss | `CirqaBleSessionGate.kt`, `wearable-core/.../WearableContracts.kt`, `HistorySyncExclusion.kt`, `HistorySyncRetryPolicy.kt` |

Angenommene History-Aufträge reservieren die BLE-Auftragszulassung bereits vor
dem Warten auf Datenbankwartung. Bestehende Live-Verbindungen bleiben bis zur
Übergabe aktiv; danach warten Live-/Reconnect-Starts auf die Freigabe. Die
Auftragssteuerung schützt vor konkurrierenden GATT-Starts und konkurrierenden
app-initiierten Bonding-Aufträgen. Pairing-Ownership endet beim terminalen
Bond-Zustand, bei Funk-/Rechteentzug, beim Activity-Ende oder nach einem
begrenzten Timeout; verspätete Timeout-Aufrufe prüfen die Owner-Identität. Sie
ersetzt aber keine geräte- oder prozessübergreifende Sperre. Vor Änderungen den jeweiligen
Aufrufer, Zustandsübergänge und Tests gemeinsam prüfen. Destruktive
Bandaktionen bleiben gesondert geschützt. Detaillierte Forschungsbefunde und
Testherkunft werden privat dokumentiert.
