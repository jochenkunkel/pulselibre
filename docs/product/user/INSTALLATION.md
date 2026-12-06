# PulseLibre installieren und das CIRQA-Armband verbinden

> **Erste Fassung.** Diese Anleitung entstand beim Umzug eines Armbands auf ein neues Android-Telefon
> (Samsung Galaxy, Android 15). Bezeichnungen und Menüs können je nach Hersteller und Android-Version leicht
> abweichen. Die Bildschirmfotos zeigen keine echten Gesundheitsdaten.

## Überblick

PulseLibre arbeitet **lokal und ohne Konto**. Für die erste Kopplung des Armbands mit dem Telefon wird einmalig die
App des Armband-Herstellers (Garmin Connect) gebraucht. Danach wird sie **gestoppt und archiviert**, damit sie
PulseLibre die Bluetooth-Verbindung nicht streitig macht.

| Schritt | Was passiert |
| --- | --- |
| 1 | Armband mit Garmin Connect koppeln (Verknüpfung **überspringen**) |
| 2 | Garmin Connect stoppen und archivieren |
| 3 | PulseLibre installieren |
| 4 | PulseLibre starten und die CIRQA-Sammlung starten |
| 5 | Optional: Daten aus einem Backup eines alten Telefons übernehmen |

## Voraussetzungen

- Android-Telefon mit Bluetooth (Android 8 oder neuer; empfohlen Android 13+).
- Das Garmin-CIRQA-Armband, geladen.
- Die PulseLibre-APK (signierter Release-Build, siehe [APK-Signatur und Updates](../release/APK_SIGNING_AND_UPDATES.md)).
- Beim Umzug: ein aktuelles PulseLibre-Backup vom alten Telefon (**Daten → Backup erstellen**).

## 1. Armband mit Garmin Connect koppeln

1. Garmin Connect installieren und öffnen, Gerät hinzufügen. Die App zeigt **„Verbindung möglich – CIRQA SMART
   BAND“**. Auf **Verbinden** tippen.
2. Die App fragt **„Gerät verknüpfen“** (Berechtigung, das Gerät dauerhaft im Hintergrund zu verwalten).
   **Hier unbedingt „Überspringen“ wählen.** Sonst hält Garmin Connect die Verbindung im Hintergrund und PulseLibre
   empfängt nur unzuverlässig Daten.

   <img src="images/install/01-garmin-verknuepfen-ueberspringen.png" alt="Garmin Connect: Gerät verknüpfen – Überspringen wählen" width="270">

3. Garmin Connect zeigt **„Verbinden des Geräts“** und bittet, die **Bluetooth-Kopplungsanfrage** in der
   Android-Mitteilungszentrale zu bestätigen. Benachrichtigungsleiste herunterziehen und die Kopplung annehmen.
4. Das Armband **vibriert**, die App meldet **„Gerät verbunden“**. Mit **Weiter** abschließen.

## 2. Garmin Connect stoppen und archivieren

Damit nur noch PulseLibre mit dem Armband spricht:

1. **Einstellungen → Apps** öffnen.

   <img src="images/install/02-einstellungen-apps.png" alt="Android-Einstellungen mit dem Eintrag Apps" width="270">

2. **Garmin Connect** auswählen.

   <img src="images/install/03-apps-garmin-connect.png" alt="App-Liste: Garmin Connect" width="270">

3. **Stopp erzwingen**, danach **Archivieren** wählen. Anschließend steht dort **„Nicht installiert“** mit der
   Schaltfläche **Wiederherst.** – die Bluetooth-Kopplung des Armbands bleibt im System erhalten.

   <img src="images/install/04-garmin-connect-archiviert.png" alt="App-Info: Garmin Connect archiviert, nicht installiert" width="270">

> Archivieren entfernt die App, behält aber ihre Daten, sodass sie später mit **Wiederherst.** zurückgeholt werden
> kann (z. B. für Firmware-Updates des Armbands).

## 3. PulseLibre installieren

1. Die APK auf das Telefon kopieren und öffnen.
2. Falls Android fragt: die Installation aus dieser Quelle einmalig erlauben.
3. Bei einem Update über eine vorhandene Installation muss die APK mit **demselben Zertifikat** signiert sein;
   die Daten bleiben dann erhalten.

## 4. PulseLibre starten und die Sammlung starten

1. PulseLibre öffnen und die angeforderten Berechtigungen erlauben (**Geräte in der Nähe**, **Benachrichtigungen**).
2. Unter **Gerät** die **CIRQA-Sammlung starten**. Der Dialog erklärt, dass PulseLibre sich per Bluetooth mit dem
   Armband verbindet, Messwerte nur lokal speichert und Android eine dauerhafte Benachrichtigung mit Stopp-Taste
   zeigt. Mit **Starten** bestätigen.

   <img src="images/install/05-pulselibre-sammlung-starten.png" alt="PulseLibre: Dialog CIRQA-Sammlung starten" width="270">

3. Unter **Gerät** prüfen, ob das Armband als **verbunden** erscheint und Werte eintreffen.

## 5. Optional: Daten vom alten Telefon übernehmen

1. Auf dem alten Telefon in PulseLibre **Daten → Backup erstellen**; die ZIP-Datei auf das neue Telefon kopieren.
2. Auf dem neuen Telefon **Daten → Wiederherstellen** und die ZIP-Datei auswählen.
3. Erfolgreich ist die Übernahme, wenn **„Datenbank aus Backup wiederhergestellt.“** erscheint.

> **Bekannter Hinweis:** Direkt nach einer Installation oder einem Update kann die Wiederherstellung mit
> „Wartungsarbeiten haben Schreibvorgänge nicht rechtzeitig beendet“ abbrechen. Die vorhandenen Daten bleiben dabei
> unverändert. Einen Moment warten und die Wiederherstellung erneut starten.

## Weiter

- [Benutzerhandbuch](BENUTZERHANDBUCH.md) – alle Bildschirme und Funktionen
- [Fehlerbehebung](FEHLERBEHEBUNG.md) – z. B. „keine Daten“ oder „Bluetooth-Berechtigung fehlt“
