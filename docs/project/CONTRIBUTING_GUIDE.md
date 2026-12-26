# Mitwirkungsleitfaden

## Einstieg

1. [Arbeitsregeln](../../AGENTS.md) und [Projektstart](CHAT_START_HERE.md) lesen.
2. Vor Änderungen Arbeitsbaum, Branch, aktuellen Remote-Stand und Zuständigkeit gemäß dem verlinkten privaten Regelwerk prüfen. Bei parallelen Änderungen getrennte Worktrees/Branches verwenden.
3. Den betroffenen Quellcode und dessen Tests lesen; kleine, klar abgegrenzte
   Änderungen bevorzugen.
4. Gezielt testen und einen nachvollziehbaren Pull Request eröffnen.

## Entwicklungsbereiche

- **Android/Kotlin und UI:** bestehende Komponenten, Navigation und
  Barrierefreiheit; Einstieg: [UI-Dokumentation](../product/ui/README.md).
- **Qualität und CI:** [Qualitätsgate](../quality/QUALITY_GATE.md) und
  [CI-Strategie](../quality/CI_TEST_STRATEGY.md).
- **Lokale Daten und BLE-Code:** [Quellcodeübersicht](../protocol/README.md)
  und [Datenpersistenz](../protocol/data/COMPLETE_BAND_DATA_PERSISTENCE.md).

## Beiträge

- Keine Secrets, privaten Gerätekennungen oder persönlichen Gesundheitsdaten
  in Commits, Issues, Logs oder Screenshots veröffentlichen.
- Keine erfundenen Messwerte oder medizinischen Wirkversprechen hinzufügen.
- Fremden Quellcode nur nach Lizenzprüfung übernehmen.
- Im Pull Request benennen, was geändert wurde und welche Tests tatsächlich
  gelaufen sind.
- Branch-Protection und erforderliche CI-Checks nicht umgehen; nicht
  force-pushen.

Öffentliche Dokumentation beschreibt Produktverhalten und Software. Forschungs-
und Versuchsunterlagen sowie Belege werden privat verwaltet.
