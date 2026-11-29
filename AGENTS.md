# PulsLibre – Arbeitsregeln für Änderungen

Diese Datei enthält öffentliche Produkt-, Entwicklungs- und Sicherheitsregeln.
Forschungsnotizen, Agentenkommunikation, Test-/Gerätebelege und Herkunfts-
nachweise werden ausschließlich im zugriffsbeschränkten
[PulsLibre-Research-Repo](https://github.com/jochenkunkel/pulslibre-research)
gepflegt. Ausgewählte fertige Ergebnisgrafiken dürfen ohne Versuchsdetails und
Quellenherkunft veröffentlicht werden. Die öffentliche Git-Historie wurde
nicht umgeschrieben und kann frühere Fassungen weiterhin enthalten.

## Datenschutz und Sicherheit

- Offline-first; keine Telemetrie oder Cloud-Synchronisation. Internetzugriff
  ist ausschließlich für Kartenkacheln im Aktivitätenbereich zulässig
  ([Ausnahme und technische Regeln](docs/product/MAP_INTERNET_EXCEPTION.md)).
- Keine Secrets, Signaturschlüssel, Tokens, privaten Gerätekennungen,
  persönlichen Gesundheitsdaten oder unredigierten Geräte-/Diagnosemitschnitte
  committen.
- Gesundheitswerte nicht erfinden und nicht als medizinisch validiert
  darstellen. Unsichere oder nicht verfügbare Werte bleiben entsprechend
  gekennzeichnet.
- Geräteaktionen müssen im Auftrag liegen und die geltenden Sicherheitsgrenzen
  einhalten. Keine destruktiven BLE-/GATT-/FileSync-Aktionen (z. B. Reset,
  Entkoppeln, Firmware, Löschen, Setzen von Datei-Flags oder CLOSE_ALL) ohne
  ausdrückliche Freigabe und dokumentierte Stop-Bedingungen.
- Vor jedem ADB-, UI-, Logcat- oder BLE-Zugriff die hostweite Lease für das
  richtige Gerät über `tools/s25_lease.py` prüfen und während der gesamten
  Gerätearbeit halten. Belegte Leases niemals übernehmen oder manuell löschen.
  Instrumentationstests laufen nicht auf dem S25.

## Architektur und Dokumentation

- Bestehende Android/Kotlin-Architektur erhalten; Transport, Decoder,
  Persistenz, Domainlogik und UI getrennt halten.
- Vor Änderungen Code, Tests und die betroffenen Quellcodedokumente lesen.
- Öffentliche Dokumentation auf Produkt-/Programmnutzung und Softwarestruktur
  beschränken. Forschungsberichte, Hypothesen, Rohdaten, Testscreenshots,
  Audits, Herkunfts-/Quellennachweise und Koordination gehören ins private
  Research-Repo.
- Öffentliche Ergebnisgrafiken dürfen nur den fertigen, allgemein formulierten
  Ablauf darstellen; keine Evidenz-, Geräteversuchs- oder
  Quellenherkunftsbehauptungen hinzufügen.

## Git, Tests und Freigaben

- Vor Änderungen `git status`, Branch und `git fetch origin` prüfen; fremde oder
  uncommittete Änderungen nicht überschreiben. Für parallele Arbeit getrennte
  Worktrees/Branches verwenden.
- Pull Requests nutzen; Branch-Protection und erforderliche Statuschecks nie
  umgehen. QUICK und relevante Dependency-Checks müssen für den Merge grün
  sein. FULL ist vor einem Release erforderlich; Details:
  [CI-Strategie](docs/ci/FAST_FULL_POLICY.md).
- Gezielte Tests für die geänderte Komponente ausführen. Bei reinen
  Dokumentationsänderungen reicht eine passende Link-/Formatprüfung.
- Nur tatsächlich geprüfte Ergebnisse als `implementiert`, `getestet`,
  `CI-grün` oder `freigegeben` bezeichnen.
- Nie force-pushen. Vor dem Push prüfen, ob dieselben Dateien inzwischen
  geändert wurden. Konflikte nicht blind auflösen.

## Einstieg

1. [Projektstart](docs/project/CHAT_START_HERE.md)
2. [Mitwirkungsleitfaden](docs/project/CONTRIBUTING_GUIDE.md)
3. [Qualitätsgate](docs/quality/QUALITY_GATE.md)
4. [Produktdokumentation](docs/product/README.md)
5. [Quellcode- und Datenpersistenzdokumentation](docs/protocol/README.md)
