# Produkt- und Entwicklungsprinzipien

## Produkt

- Die Anwendung funktioniert lokal und benötigt keine verpflichtende
  Cloud-Synchronisation.
- Funktionen und Datenverfügbarkeit werden verständlich erklärt; nicht
  verfügbare Werte werden nicht durch Demo- oder Schätzwerte ersetzt.
- Die Oberfläche kennzeichnet experimentelle Funktionen und vermeidet
  medizinische Diagnosen oder Therapieempfehlungen.
- Nutzende behalten Kontrolle über Erfassung, Anzeige und Export ihrer Daten.

## Datenschutz und Sicherheit

- Gesundheits- und Gerätedaten bleiben auf dem Gerät; Netzwerkzugriff ist auf
  die dokumentierte Kartendarstellung begrenzt.
- Nur notwendige Profildaten speichern. Keine Telemetrie und kein Upload von
  Gesundheitsdaten, Gerätekennungen oder Diagnosedaten.
- Vor Datenlöschung, Geräteänderungen oder anderen destruktiven Aktionen eine
  ausdrückliche Bestätigung und sichere Stop-Bedingungen vorsehen.
- Secrets, private Kennungen und unredigierte Diagnoseinhalte gehören nicht in
  Quellcode oder öffentliche Dokumentation.

## Softwarequalität

- BLE-Transport, Datenparser, lokale Persistenz, Domainlogik und Oberfläche
  möglichst getrennt halten.
- Daten vollständig und konsistent speichern; Dekodierung darf die sichere
  Aufbewahrung empfangener Originale nicht stillschweigend verhindern.
- Änderungen durch passende Unit-, Parser-, Integrations- oder UI-Tests
 absichern. CI- und Release-Regeln stehen unter
  [Qualität und CI](../quality/README.md).
- Produktdokumentation beschreibt Nutzerabläufe; Quellcodedokumentation
  beschreibt technische Verträge und Softwarestruktur.

Research-Arbeitsstände, Belege und Quellenherkunft werden nicht in diesem
öffentlichen Dokument geführt.
