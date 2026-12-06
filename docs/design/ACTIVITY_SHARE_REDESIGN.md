# Aktivitäts-Teilen-Export – Vorbereitung (keine Implementierung)

## Ist-Zustand, geprüft am 06.12.2026
- `app/src/main/java/de/pulselibre/activities/ActivityShareImage.kt`: Canvas-basierter JPEG-Export 1080 × 1350 (4:5), mit dynamischem Layout, Karte/Offline-Fallback, fünf Kennzahlen, Tempo-/Höhenprofil, Branding und Attribution.
- `app/src/main/java/de/pulselibre/activities/ActivitiesView.kt`: erzeugt `ActivityShareImage.Content`; Name stammt aus `SpO2DisplaySettings.STORE` / `display_name`. Aktuell kein Profilbild-Feld.
- `ActivityShareImage.header()`: Logo links, Name und Datum rechts; für neues Layout Profilbild optional ergänzen, nicht fiktiv erzeugen.
- `ActivityShareImage.curve()`: bei Wechsel von `stopped` wird `line.moveTo()` statt `line.lineTo()` verwendet; das unterbricht die vertikalen Übergänge zu/von 0 km/h. Bestehende `run`-Grenzen markieren hingegen fehlende Daten und sollen weiterhin getrennt bleiben.
- `MapTrackView.snapshot()` liefert Kartenbitmap samt Projektion. Lizenz-/Attributionszeile in `drawMap()` bewahren.

## Vorgesehene Umsetzung (späterer separater Entwicklungsauftrag)
1. Header symmetrisch: Logo oben mittig; Avatar + Name/Datum in ausgewogener Reihe, darunter mittig der Aktivitätstitel. Grünes Wander-Icon weglassen. Längere Namen und Titel auf Überlauf testen.
2. Optionales echtes Profilbild nur aus einer bereits vorhandenen, ausdrücklich für den Export geeigneten lokalen Profilbildquelle übernehmen. Existenz, Speicherort, Berechtigungen und Einwilligung vorher prüfen; ohne Bild neutrale Initialen oder Name allein. Keine externen Profilbilder und kein fest eingebautes Foto.
3. Geschwindigkeit: innerhalb derselben gültigen `run` beim `stopped`-Wechsel zur Nulllinie verbinden; nicht über echte Messlücken / `run`-Grenzen verbinden. Tests für Bewegung→0, 0→Bewegung, mehrere Stopps und Datenlücken ergänzen.
4. Bewährte Karte, GPS-Track, fünf Werte, Höhenprofil, Date/Locale-Format, optionale Blöcke und vollständige OSM/OpenFreeMap/OpenMapTiles-Attribution erhalten.
5. Dekorative Silhouette optional oben einblenden, ohne echte Orts- oder Höhenangaben vorzutäuschen; bei wenig Platz abschaltbar. Kein Netzabruf für Dekoration.
6. Export auf 1080×1350 prüfen; PNG/JPEG-Golden-Screenshot-Tests und Tests für fehlende Karte/Avatar/Profil, lange Titel, Offline-Fallback und Textüberlauf vorsehen.

## Vorbereitete Assets
- [Dekorative Bergsilhouette (SVG)](./assets/activity-share-mountains.svg): reine Illustration, **kein** Aktivitätsfoto oder geografisch korrekter Bergverlauf. Frei im Projekt verwendbar, keine Fremdquellen.
- [Diese Umsetzungsnotiz](./ACTIVITY_SHARE_REDESIGN.md).

**Hinweis:** Das vom Nutzer freigegebene visuelle Mock-up ist eine Designreferenz, kein realer Screenshot und enthält ein beispielhaftes Profilfoto. Nicht als echtes Nutzerprofilbild ins Repository übernehmen.

**Status:** Nur Vorbereitung. Kein Produktcode geändert.
