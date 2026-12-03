# Eigenes Profilbild (Android)

Das native Avatar-Modul wird über **Konfiguration → Profil → Eigenes Profilbild auswählen oder bearbeiten** geöffnet.

## Modul

| Komponente | Aufgabe |
| --- | --- |
| `avatar/AvatarEditorActivity.kt` | Android-Systembildauswahl, Konfigurationsdialog, Aktionen |
| `avatar/AvatarCropView.kt` | Runder Bildausschnitt, Gesten, Verschieben, Drehen, Zoom |
| `avatar/AvatarImageProcessor.kt` | Format-/Größenprüfung, EXIF-Ausrichtung, Skalierung, Zuschnitt |
| `avatar/AvatarStore.kt` | Atomarer lokaler WebP-Speicher, Laden, Entfernen |
| `BodyProfileAvatarView.kt` | Darstellung des eigenen Bildes oder des bisherigen Standard-Avatars |

Es gibt keine externe Cropper-Bibliothek, keinen Backend-Endpunkt und keine neuen Android-Speicherberechtigungen. Der Android-Dokumentpicker erteilt lediglich temporären Lesezugriff auf das ausdrücklich ausgewählte Bild. Die App sendet das Bild nicht an einen Server.

## Verhalten

1. Bild aus dem System-Picker wählen (JPG, PNG, WebP; maximal 10 MB). Das Bild wird zur Laufzeit mit begrenzter Auflösung eingelesen und entsprechend der EXIF-Ausrichtung gedreht.
2. Im Editor den runden Ausschnitt mit Finger/Maus verschieben, per Pinch/Mausrad/Slider vergrößern oder verkleinern; 90° drehen bzw. zurücksetzen.
3. Der Vorschaubutton zeigt den resultierenden runden Avatar. Beim Speichern wird **ein quadratischer WebP-Zuschnitt von 512 × 512 Pixeln** in die private App-Sandbox geschrieben; die UI setzt darüber eine runde Maske.
4. Die Profilkarte lädt die Bilddatei bei der Rückkehr zur App neu. Der bestehende animierte Body-Battery-Ring wird über die Darstellung gelegt und nicht verändert.
5. Mit »Profilbild entfernen« oder dem Löschdialog für das gesamte persönliche Profil kehrt die Standardillustration zurück.

Ein Abbruch verändert das gespeicherte Bild nicht. Beim erneuten Speichern ersetzt eine Dateiumbenennung das alte Bild erst nach erfolgreicher Komprimierung.

## Schnittstellen

- `AvatarStore.read(context): Bitmap?` – Bild aus dem privaten App-Verzeichnis laden.
- `AvatarStore.save(context, bitmap): Boolean` – 512 × 512 Pixel groß speichern (nicht auf dem UI-Thread aufrufen).
- `AvatarStore.remove(context): Boolean` – eigenes Profilbild löschen.
- `BodyProfileAvatarView.reloadAvatar()` – Anzeige ohne regelmäßige Dateizugriffe aktualisieren.
- `AvatarImageProcessor.export(...)` – interaktiven Ausschnitt in quadratisches Bitmap umwandeln.

Die Komponente ist bereits in `PersonalSettings`, `MainActivity` und dem Android-Manifest angeschlossen. Es sind **keine zusätzlichen Gradle-Abhängigkeiten** erforderlich.

## Prüfung

- Instrumentierung: `app/src/androidTest/java/de/pulselibre/avatar/AvatarModuleTest.kt` (synthetische Bilddaten, keine privaten Profilbilder).
- Vor dem Merge: Kompilierung, relevante QUICK-/Dependency-Gates und Tests im Android-Emulator; nicht auf einem produktiv genutzten Gerät.
- Visuell prüfen: 320–412 dp Breite, große Schrift, Querformat, helles/dunkles Thema, Android 26 und aktuelle Versionen, Maus-/Touch-Gesten und TalkBack.
- Sicherstellen, dass nach Abbrechen die alte Datei erhalten bleibt, der Body-Battery-Ring nicht übermalt wird und beim Löschen das Standardbild zurückkehrt.
