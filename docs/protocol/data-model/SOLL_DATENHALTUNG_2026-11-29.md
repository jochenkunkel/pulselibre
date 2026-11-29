# #144 – SOLL-Datenhaltung (Stand 29.11.2026)

Ergänzt [IST_SCHEMA_V12_2026-11-27.md](IST_SCHEMA_V12_2026-11-27.md). Beschreibt die getroffenen Entscheidungen und ihren Umsetzungsstand; kein Schema-Umbau auf Vorrat.

## Entscheidungen (Owner, 29.11.2026)

| Thema | Entscheidung | Umsetzung |
|---|---|---|
| Eine oder mehrere Datenbanken | **Eine kanonische Datenbank** `cirqa_measurements.db` (WAL) für Messwerte, FIT-Herkunft, Live-Ereignisse, Metadaten. **Eigene** `position_tracks.db` für Standortdaten (Datenschutz: getrennt löschbar/exportierbar). | WAL seit #794 |
| `pulselibre_readings.db` (Altspeicher) | **darf entfallen** | Stilllegung nach geprüfter Übernahme, Datei 30 Tage aufbewahrt (#805) |
| FIT-Originale | **behalten** – einzige echte Quelle, ~9 MB, erlaubt jederzeit Neu-Dekodierung | `downloaded_files`, `verified_fit/` |
| Decoder-Generationen | **nur die aktive** je Quelle; ältere sind aus den Originalen rekonstruierbar | Aufräumen nach jedem Backfill, VACUUM nur bei gestoppter Aufzeichnung (#804) |
| Rohfelder (`fit_generation_fields`) | für die aktive Generation behalten (enthält die unbekannten Felder); bekannte Felder nicht zusätzlich ausdünnen (Prüfsummen der Generation, Nutzen 46 MB) | – |
| Backup | Version 13 enthält zusätzlich Positionsspuren und manuelle Aktivitätstypen | #804 |

## Wirkung (S10, 29.11.2026, Backup vorher/nachher)

| | vorher | nachher |
|---|---:|---:|
| Decoder-Generationen | 456 (153 aktiv) | 155 (alle aktiv) |
| Rohfelder | 670 MB | 140 MB |
| Generationsmesswerte | 192 MB | 41 MB |
| Messwerte `observations` | 98 695 | 99 029 (vollständig, neue hinzugekommen) |
| Backup-ZIP | 52 MB | 23 MB |

## SOLL-Übersicht

```mermaid
erDiagram
    downloaded_files ||--o{ downloaded_file_references : "Original + Bandreferenz"
    fit_sources ||--|| fit_active_generations : "genau eine aktive"
    fit_decoder_generations ||--o{ fit_generation_observations : ""
    fit_decoder_generations ||--o{ fit_generation_fields : "Rohfelder"
    fit_active_generations }o--|| fit_decoder_generations : ""
    fit_sources ||--o{ fit_unmapped_fields : "unbekannte Felder"
    observations ||--o{ fit_observation_provenance : ""
    events {
        TEXT kind "Live-Ereignisse der Aufzeichnung"
    }
    unified_measurements {
        TEXT origin "abgeleitet, jederzeit neu aufbaubar"
    }
    position_sessions_db {
        TEXT datei "position_tracks.db, getrennt"
    }
```

## Regeln

1. Abgeleitete Daten (`unified_measurements`, nicht aktive Generationen) dürfen gelöscht werden, wenn ihre Quelle (FIT-Original bzw. aktive Generation) erhalten bleibt.
2. Primärdaten (FIT-Originale, Live-Ereignisse, Spuren, manuelle Angaben) werden nie automatisch gelöscht.
3. Jede Löschaktion läuft nach geprüftem Backup und mit Zählungsvergleich; VACUUM nur ohne gleichzeitigen Schreiber.
