# Multi-Profil und Höhenprofil einer Aktivität (#809)

Beide Profile werden bei Bedarf aus den gespeicherten Positionen berechnet (`activities/ActivityProfiles.kt`), nichts wird zusätzlich gespeichert. Jedes Profil hat eine eigene Qualitätsprüfung; fällt sie durch, wird der Abschnitt komplett ausgeblendet (auch die Höhenmeter in der Kopfzeile und im Teilen-Bild).

Das Multi-Profil zeigt Geschwindigkeit in km/h (Y-Achse ab 0, höhere Geschwindigkeiten oben), ebenso Durchschnitt, höchste belastbare Geschwindigkeit, Touch-Marker und Teilen-Bild. Der Durchschnitt bezieht sich auf die Bewegungszeit.

## Schwellenwerte
| Prüfung | Wert |
|---|---|
| Fix zählt als genau | Genauigkeit ≤ 50 m (wie Distanz/Kartenfarben) |
| Segment gültig | Abstand ≤ 60 s, Geschwindigkeit ≤ 40 m/s |
| Tempo: Mindestdaten | ≥ 30 genaue Fixes, ≥ 3 min und ≥ 300 m in Bewegung |
| Tempo: Abdeckung | gültige Segmente ≥ 50 % der Dauer, ≤ 10 % verworfene Sprünge |
| Bewegung | geglättete Geschwindigkeit (30-s-Fenster) ≥ 0,5 m/s; langsamer = Stillstand |
| Höhe: Fix | Höhe vorhanden, −450…9000 m, Genauigkeit ≤ 20 m |
| Höhe: Abdeckung | ≥ 30 Höhenwerte, ≥ 70 % der Strecke (Strecke ≥ 500 m) |
| Höhe: Rauschen | Median |roh − gefiltert| ≤ 8 m |
| Höhe: Filter | gleitender Median über 7 Fixes, Auf-/Abstieg mit 4-m-Hysterese |

Owner 29.11.2026: Stillstand erscheint im Multi-Profil als Linie am unteren Rand (nicht weggelassen); GPS-Ausfälle (> 60 s ohne Fix) erscheinen ebenfalls als Nulllinie (ohne erfundenes Tempo). Im Höhenprofil gibt es keine Lücken: ohne Höhenwert (Geschäft, Tunnel) gilt der letzte Wert weiter, bis ein neuer kommt. Lange Aktivitäten werden auf etwa 400 Punkte gemittelt.

## Höhe
Ab Android 14 (z. B. S25) wird die Höhe über dem Meeresspiegel gespeichert: vom Standortdienst, oder auf dem Handy mit dem in Android enthaltenen Geoid-Modell (`AltitudeConverter`, offline) umgerechnet. Darunter (z. B. S10, Android 12) die GPS-Höhe über dem Ellipsoid (in Mitteleuropa etwa 45–50 m höher). Auf- und Abstieg sind davon nicht betroffen. Bis 29.11.2026 wurde die Höhe wegen eines Fehlers gar nicht gespeichert; ältere Spuren zeigen deshalb kein Höhenprofil.

## Tests
`ActivityProfilesTest` deckt die Abnahmefälle aus #809 F ab (gute Spur, ohne GPS, Netzwerkpositionen, ohne Höhe, schwankende Höhe, GPS-Ausfall, Stillstand, lange Aktivität). Die Schwellen sind an realen S10-Spuren nachzuprüfen.


## Multi-Profil (30.11.2026)

Das bisherige Geschwindigkeitsprofil heißt Multi-Profil. Geschwindigkeit (lila), Herzfrequenz (rot) und SpO₂ (türkis) lassen sich einzeln oder kombiniert anzeigen. Alle Kurven teilen die verstrichene Zeit als X-Achse. Bei mehreren Kurven werden die Y-Werte je Messgröße unabhängig auf eine 0–100-Darstellung normalisiert; die Originalwerte bleiben für Touch-Ausgaben erhalten. Bei einer Kurve zeigt die Y-Beschriftung wieder die Originaleinheit. Fehlende Messgrößen bleiben als deaktivierte Schaltflächen sichtbar. Die GPS-Miniatur ist lila umrahmt.

Die Herzfrequenz- und SpO₂-Kurven lesen ausschließlich vorhandene zeitgestempelte FIT-Record-Messungen (global message 20) aus `unified_measurements`, zeitlich begrenzt auf die Aktivität. Tages-Monitoring (global 55), Live-Empfangswerte und Sitzungsaggregate werden nicht als Aktivitätskurve ausgegeben. Datenlücken über 60 Sekunden werden nicht überbrückt. Es werden keine Messwerte ergänzt oder interpoliert.
