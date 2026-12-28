# Gamification G8.10 – Software-Zusammenfassung

Stand: 2026-12-27

Dieses Dokument fasst den Softwareumfang der kumulativen G8.10-Welle zusammen.
Es ist keine Hardware-, Energie-, Release- oder medizinische Freigabe.

## Funktionsumfang

- Gamification-Ziele und Challenge-Zustände bleiben über Installationsanker,
  Reset, Einstellungen und Backup/Restore konsistent.
- Schreibende Controller- und Profileinstellungen sind serialisiert; parallele
  Änderungen sollen angenommene Regeln und Präferenzen erhalten.
- Profil-Schrittziele werden als vorwärts geltende Historie behandelt.
  Lokalisierte Gruppierung wird interpretiert, ohne gespeicherten Rohtext
  umzuschreiben.
- Aktivitätssitzungen werden anhand ihrer verfügbaren Quellidentität und
  Inhalte unterschieden. Fehlende Identitätsfelder dürfen unabhängige
  Sitzungen nicht pauschal zusammenführen.
- Aktivitätsziele zählen eine Sitzung erst nach einer bekannten positiven
  Abschlussdauer. PARTIAL bleibt eine belastbare Untergrenze; UNKNOWN und
  MISSING gelten weder als Nullmessung noch als Erfolg.
- Challenge-Regeln und Medaillenschwellen bleiben für den bestehenden Katalog
  nachvollziehbar. Nicht unterstützte Fähigkeiten bleiben ausdrücklich
  deaktiviert, statt mit erfundenen Daten erfüllt zu werden.
- Lokalisierte Einstellungen, UI-Zustände, Accessibility, Share-Karten und
  PNG-Ansichten sind Teil der Softwareoberfläche.
- Die synthetische Performance-Abdeckung betrifft JVM-Domainberechnungen und
  ist keine Aussage über Android-Geräte, Energieverbrauch oder reale
  Anwendungslast.

## Geltungsgrenzen

Die beschriebenen Verhaltensweisen betreffen Softwareverträge und synthetische
Nutzungsfälle. Sie belegen keine reale Geräteperformance, Akkulaufzeit,
Vollständigkeit von Gesundheitsdaten oder medizinische Eignung. Offene,
unbekannte oder nicht unterstützte Daten bleiben als solche kenntlich.
