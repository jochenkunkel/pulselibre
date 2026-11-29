# FIT-Daten vom Band: speichern, verwerfen, löschen (Owner-Entscheidung 29.11.2026)

Konfiguration → „FIT-Daten vom Band“. Zwei Bereiche, getrennt einstellbar, jeweils mit aktueller Größe:

| Bereich | Inhalt | Speichern (Standard) | Verwerfen | Alle löschen |
|---|---|---|---|---|
| Decodierte Rohfelder | `fit_generation_fields` (alle Felder inkl. unbekannter, Rohbytes) | bleiben | nach jedem Import in der App-Wartung entfernt | sofort entfernt |
| FIT-Originaldateien | `files/verified_fit/<sha>.fit` und Archivkopie in `downloaded_files` | bleiben | nach jedem Import entfernt | sofort entfernt |

**Nie betroffen:** Messwerte (`observations`, `fit_generation_observations`), Herkunft, Quellen, Inventur unbekannter Felder (`fit_unmapped_fields`), GPS-Spuren.

## Konsistenz
- Rohfelder: Die Generation behält ihre Identität; `decoded_field_count = 0` und `output_digest` = Digest nur über die Beobachtungen. Backup-Prüfung, Wiederherstellung und erneuter Import derselben Datei akzeptieren das (`FitObservationCommitter`: Felder bleiben verworfen).
- Originale: Es bleibt eine Markierung `<sha>.fit.discarded` mit der Dateigröße. Der Download behandelt die Datei damit als vorhanden und lädt sie nicht erneut. Ein Datenbank-Reset entfernt auch die Markierungen.
- Danach ist keine Neuauswertung mit einem neueren Decoder mehr möglich (nur durch neuen Download, solange das Band die Datei noch hat).

## Tests
`FitStorageDiscardTest` (Instrumentation): Rohfelder verwerfen → Werte bleiben, erneuter Import ok, Backup/Restore ok; Original verwerfen → Markierung, Werte bleiben.
