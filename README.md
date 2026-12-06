# PulseLibre

PulseLibre ist eine experimentelle Android-App für lokale Aktivitäts- und
Gerätedaten. Sie ist kein Medizinprodukt; Messwerte und Berechnungen sind nicht
als Diagnose oder Behandlungsempfehlung gedacht.

## Dokumentation

- **Installation:** [PulseLibre installieren und das Armband verbinden](docs/product/user/INSTALLATION.md)
- **Nutzung:** [Benutzerhandbuch](docs/product/user/README.md)
- **Produkt und Einstellungen:** [Produktdokumentation](docs/product/README.md)
- **Mitwirkung und Entwicklung:** [AGENTS.md](AGENTS.md) ·
  [Mitwirkungsleitfaden](docs/project/CONTRIBUTING_GUIDE.md)
- **Qualität und CI:** [Qualitätsgate](docs/quality/QUALITY_GATE.md) ·
  [CI-Strategie](docs/ci/FAST_FULL_POLICY.md)
- **Software- und Datenstruktur:** [Architektur](docs/architecture/README.md) ·
  [Protokoll- und Persistenzdokumentation](docs/protocol/README.md)
- **Dokumentationsindex:** [docs/README.md](docs/README.md)

Die öffentliche Dokumentation konzentriert sich auf Produktnutzung und
Softwarestruktur. Forschungsnotizen, Arbeitsstände, Versuchsdaten, Audits und
Belege werden privat verwaltet. Ausgewählte Ergebnisgrafiken können ohne
Angaben zu Quellen oder Herkunft veröffentlicht werden. Die öffentliche
Git-Historie wurde nicht umgeschrieben und kann frühere Fassungen weiterhin
enthalten.

## Entwicklung

Die App wird mit Android Studio/Gradle gebaut. Der CI-Workflow und die
Testumfänge sind unter [Qualität und CI](docs/quality/README.md) beschrieben.
Vor Änderungen bitte [AGENTS.md](AGENTS.md) und den
[Projektstart](docs/project/CHAT_START_HERE.md) lesen.

## Sicherheit

Gesundheits- und Gerätedaten bleiben lokal. Netzwerkzugriff ist auf
Kartendarstellung beschränkt. Keine Secrets, privaten Gerätekennungen oder
Gesundheitsrohwerte in Issues, Pull Requests oder Git veröffentlichen.
