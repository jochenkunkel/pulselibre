# Dashboard-Implementierung

Das Dashboard besteht aus einer datenbindenden Activity-Schicht und
wiederverwendbaren Darstellungsbausteinen. Beim Ändern der Anzeige sind
Datenermittlung, Darstellung und Formatierung getrennt zu halten.

## Codebereiche

- `DashboardOverview.kt`: zustandslose Aufbereitung von Dashboard-Daten.
- `DashboardOverviewView.kt`: Aufbau der Dashboard-Ansicht.
- `CirqaDashboardReader.kt`: Lesen lokaler Dashboard-Daten.
- `MainActivity.kt`: Einbindung und Aktualisierung der Ansicht.

Die genauen Dateipfade können sich ändern; Suche nach den Klassennamen und
prüfe aktuelle Aufrufer und Tests.

## Verhalten

- Fehlende Daten als nicht verfügbar darstellen; keine Beispielwerte als
  reale Messwerte ausgeben.
- Kumulative Zähler nicht als voneinander unabhängige Ereignisse addieren.
- Kennzahlen visuell nicht als medizinische Risikoklassen codieren.
- Texte bei kleinen Displays und vergrößerter Schrift ohne Abschneiden
  darstellen.
- Formatierung und Gruppierung durch Tests abdecken; Datenzugriff nicht in
  reine Darstellungsmodelle verlagern.

Die konkrete Reihenfolge und Verfügbarkeit der Karten richtet sich nach dem
aktuellen Code. Forschungs- und Messwertvalidierungsunterlagen sind nicht Teil
dieser Implementierungsdokumentation.
