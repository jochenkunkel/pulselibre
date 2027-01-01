# PulseLibre installieren und das CIRQA-Armband verbinden

> **Vorabversion (Pre-release):** PulseLibre befindet sich in Entwicklung. Die hier beschriebenen Builds sind
> Vorabversionen zum Testen, kein freigegebenes Endprodukt und kein App-Store-Release. Es gibt derzeit keinen
> öffentlichen Release-Kanal.

> Diese Anleitung entstand beim Umzug eines Armbands auf ein neues Android-Telefon (Samsung Galaxy, Android 15).
> Bezeichnungen und Menüs können je nach Hersteller und Android-Version leicht abweichen. Die Bildschirmfotos
> zeigen keine echten Gesundheitsdaten. Bildschirme der Hersteller-App sowie herstellerabhängige Android-Systemdialoge
> werden nur beschrieben, nicht abgebildet. English version: [INSTALLATION.en.md](INSTALLATION.en.md).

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

```mermaid
flowchart TD
    A[Armband mit Garmin Connect koppeln] --> B["„Gerät verknüpfen“: Überspringen"]
    B --> C[Garmin Connect stoppen und archivieren]
    C --> D[PulseLibre installieren]
    D --> E[Berechtigungen erlauben]
    E --> F[Gerät → CIRQA-Sammlung starten → Starten]
    F --> G{Daten vom alten Telefon?}
    G -- ja --> H[Backup wiederherstellen]
    G -- nein --> I[Fertig]
    H --> I
```

## Voraussetzungen

- Android-Telefon mit Bluetooth (Android 8 oder neuer; empfohlen Android 13+).
- Das Garmin-CIRQA-Armband, geladen.
- Die PulseLibre-APK als **Vorabversion (Pre-release)**, siehe „Woher bekomme ich die APK?“ unten und
  [APK-Signatur und Updates](../release/APK_SIGNING_AND_UPDATES.md).
- Beim Umzug: ein aktuelles PulseLibre-Backup vom alten Telefon (**Gerät → Daten und Sicherung öffnen → Backup erstellen**).

## Woher bekomme ich die APK?

Es gibt derzeit **keinen öffentlichen Release-Kanal, kein App-Store-Release und keine stabile Version**. Die
folgenden Wege liefern ausschließlich Vorabversionen zum Testen:

- **Signiertes CI-Testartefakt:** In der GitHub-Actions-Übersicht des Projekts
  ([Android CI](https://github.com/jochenkunkel/pulselibre/actions/workflows/android.yml)) einen erfolgreichen
  Lauf auswählen und dort das Artefakt `pulselibre-signed-release-update-apk` herunterladen. Es wird nur erzeugt,
  wenn die Signierprüfung erfolgreich war, und ist als CI-Artefakt zeitlich begrenzt (derzeit 7 Tage). Nicht mehr
  verfügbare Artefakte können nicht nachgeladen werden.
- **Eigener Build:** Aus dem Quellcode mit dem dokumentierten Signaturverfahren
  ([APK-Signatur und Updates](../release/APK_SIGNING_AND_UPDATES.md)) einen signierten Release-Build erstellen.
  Zugangsdaten und Signierschlüssel gehören niemals ins Repository.

Debug-Builds aus Pull Requests sind nicht als Update für eine vorhandene Installation geeignet, da ihnen ein
stabiler Signierschlüssel fehlen kann. Für eine Aktualisierung muss die neue APK mit **demselben Zertifikat** wie
die vorhandene Installation signiert sein; andernfalls ist eine Neuinstallation mit vorheriger Sicherung nötig.

## 1. Armband mit Garmin Connect koppeln

1. Garmin Connect installieren und öffnen, Gerät hinzufügen. Die App zeigt **„Verbindung möglich – CIRQA SMART
   BAND“**. Auf **Verbinden** tippen.
2. Die App fragt **„Gerät verknüpfen“** (Berechtigung, das Gerät dauerhaft im Hintergrund zu verwalten).
   **Hier unbedingt „Überspringen“ wählen.** Sonst hält Garmin Connect die Verbindung im Hintergrund und PulseLibre
   empfängt nur unzuverlässig Daten.

3. Garmin Connect zeigt **„Verbinden des Geräts“** und bittet, die **Bluetooth-Kopplungsanfrage** in der
   Android-Mitteilungszentrale zu bestätigen. Benachrichtigungsleiste herunterziehen und die Kopplung annehmen.
   (Die Android-Kopplungsanfrage sieht je nach Hersteller unterschiedlich aus und wird daher nur beschrieben.)
4. Das Armband **vibriert**, die App meldet **„Gerät verbunden“**. Mit **Weiter** abschließen.

## 2. Garmin Connect stoppen und archivieren

Damit nur noch PulseLibre mit dem Armband spricht:

1. **Einstellungen → Apps** öffnen.

   <img src="images/install/02-einstellungen-apps.png" alt="Android-Einstellungen mit dem Eintrag Apps" width="270">

2. **Garmin Connect** auswählen.

3. **Stopp erzwingen**, danach **Archivieren** wählen. Anschließend steht dort **„Nicht installiert“** mit der
   Schaltfläche **Wiederherst.** – die Bluetooth-Kopplung des Armbands bleibt im System erhalten.

> Archivieren entfernt die App, behält aber ihre Daten, sodass sie später mit **Wiederherst.** zurückgeholt werden
> kann (z. B. für Firmware-Updates des Armbands).

## 3. PulseLibre installieren

1. Die APK auf das Telefon kopieren und öffnen.
2. Falls Android fragt: die Installation aus dieser Quelle einmalig erlauben.
3. Bei einem Update über eine vorhandene Installation muss die APK mit **demselben Zertifikat** signiert sein;
   die Daten bleiben dann erhalten.

## 4. PulseLibre starten und die Sammlung starten

1. PulseLibre öffnen und die angeforderten Berechtigungen erlauben (**Geräte in der Nähe**, **Benachrichtigungen**).

   <img src="images/install/06-berechtigung-geraete-in-der-naehe.png" alt="Android-Dialog: PulseLibre den Zugriff auf Geräte in der Nähe erlauben" width="270">

2. Unter **Gerät** die **CIRQA-Sammlung starten**. Der Dialog erklärt, dass PulseLibre sich per Bluetooth mit dem
   Armband verbindet, Messwerte nur lokal speichert und Android eine dauerhafte Benachrichtigung mit Stopp-Taste
   zeigt. Mit **Starten** bestätigen.

   <img src="images/install/05-pulselibre-sammlung-starten.png" alt="PulseLibre: Dialog CIRQA-Sammlung starten" width="270">

3. Unter **Gerät** prüfen, ob das Armband als **verbunden** erscheint und Werte eintreffen. Die Geräteseite ist in
   aufklappbare Bereiche gegliedert; die folgende Aufnahme zeigt ihre Struktur mit Demodaten (Beispiel ohne
   gekoppeltes Band):

   <img src="images/handbuch/07-geraet-uebersicht.png" alt="PulseLibre: Geräteseite mit aufklappbaren Bereichen (Demodaten)" width="270">

## 5. Optional: Daten vom alten Telefon übernehmen

1. Auf dem alten Telefon in PulseLibre **Gerät → Daten und Sicherung öffnen → Backup erstellen** wählen. Die
   ZIP-Datei auf das neue Telefon kopieren.

   <img src="images/install/07-daten-backup-erstellen.png" alt="PulseLibre: Seite Daten mit Backup erstellen" width="270">

2. Auf dem neuen Telefon an derselben Stelle **Backup wiederherstellen** wählen und die ZIP-Datei öffnen.
3. Die App prüft die Datei zuerst. Bei großen Backups dauert das eine Weile. Danach zeigt ein Dialog, was das
   Backup enthält. Mit **Weiter** fortfahren und auswählen, ob nur die Einstellungen oder auch die Gesundheitsdaten
   übernommen werden.

   <img src="images/install/08-backup-wiederherstellen-pruefen.png" alt="PulseLibre: Dialog Datenbank ersetzen mit dem Inhalt eines Demo-Backups" width="270">

   <img src="images/install/09-backup-wiederherstellen-umfang.png" alt="PulseLibre: Auswahl Einstellungen und Gesundheitsdaten, nur Einstellungen oder nur Gesundheitsdaten" width="270">

4. Erfolgreich ist die Übernahme, wenn **„Datenbank aus Backup wiederhergestellt.“** erscheint. Danach kann die
   App noch einige Minuten im Hintergrund rechnen, bis alle Ansichten wieder Daten zeigen.

   <img src="images/install/10-backup-wiederhergestellt.png" alt="PulseLibre: Meldung Datenbank aus Backup wiederhergestellt" width="270">


> **Hinweis aus früheren Versionen:** In älteren Builds konnte eine Wiederherstellung direkt nach einer Installation
> oder einem Update mit „Wartungsarbeiten haben Schreibvorgänge nicht rechtzeitig beendet“ abbrechen. Die
> vorhandenen Daten blieben dabei unverändert, und ein erneuter Versuch half. Seit der Korrektur in #1046 trat der
> Abbruch bei den bisherigen Prüfungen nicht mehr auf. Dass er in allen Fällen ausgeschlossen ist, ist damit nicht
> bewiesen. Falls er auftritt: einen Moment warten und die Wiederherstellung erneut starten.

## Weiter

- [Benutzerhandbuch](BENUTZERHANDBUCH.md) – alle Bildschirme und Funktionen
- [Fehlerbehebung](FEHLERBEHEBUNG.md) – z. B. „keine Daten“ oder „Bluetooth-Berechtigung fehlt“

_Die Bilder der Abschnitte 4 und 5 stammen aus einem Emulator mit Demodaten. Der Nearby-devices-Dialog ist als
Beispiel für einen Android-Berechtigungsdialog abgebildet; weitere Berechtigungs- und Systemdialoge können je nach
Android-Version und Hersteller abweichen und werden im Text beschrieben._
