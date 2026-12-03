# Messwert-Verdichtung (#810, #859)

Die fachliche Zeit-/Retentionlogik liegt im JVM-Modul `:datenaggregation`;
SQLite und App-Wartung binden es über Adapter an. Siehe auch
[Modulbeschreibung](../../architecture/DATENAGGREGATION.md).

## Auflösungen und Einstellungen

FIT- und Live-Serien bleiben getrennt. Pro Gerät, Metrik, Einheit und Bucket
werden Anzahl, Summe, Minimum, Maximum und letzter Messwert mit Zeitpunkt
gespeichert. Gauges zeigen gewichtete Mittelwerte (`sum / count`). Bei
kumulativen Zählern ist der letzte Stand maßgeblich; Codes und Ereignisse
werden nicht gemittelt.

Die fünf unabhängig konfigurierbaren Stufen sind 5 Minuten, 15 Minuten, 1
Stunde, 3 Stunden und lokaler Kalendertag. Neue Installationen starten mit
Rohdaten 3 Tage, danach 10/15/30/365 Tage für diese Stufen und unbegrenzten
Tageswerten. Vorhandene Installationen behalten ihre bisherige Roh-/Stunden-/
3-Stunden-Entscheidung; neue Stufen werden sicher initialisiert. `0` bei der
Aufbewahrung bedeutet unbegrenzt, ein ausgeschalteter Schalter bedeutet
hingegen deaktivierte Aggregation. Bereits gespeicherte Stufen werden beim
Ausschalten nicht still entfernt.

Buckets folgen der Telefonzeitzone. Ein Tag ist daher 23, 24 oder 25 Stunden;
ein 3-Stunden-Bucket kann bei der Zeitumstellung 2 oder 4 Stunden dauern.
Unvollständige Buckets werden nicht geschrieben. Der gewichtete Tageswert
wird aus den Messwerten, nicht aus einem Mittel der Bucket-Mittel gebildet.

## Historische Berechnung

Die App-Wartung aktualisiert jüngste Buckets und arbeitet historische Tage
inkrementell über einen Datenbankcheckpoint ab. FIT-Import und Wartung teilen
den restore-aware Writer-Lease. Jede Tagesberechnung wird transaktional
gespeichert; verspätete Importe setzen betroffene Checkpoints zurück. Der
Wartungslauf ist begrenzt und beim nächsten Start fortsetzbar.

## Sichere Retention

Rohdaten werden nur für vollständig abgeschlossene lokale Tage betrachtet.
Der aktuelle selektive FIT-Pfad akzeptiert ausschließlich belegte normale
Monitoringreihen aus einer engen Metrik-Allowlist. Er verlangt vollständige
FIT-Quellen-, aktive Generation- und Provenienzzuordnung sowie exakt passende
Aggregate jeder aktiv aufbewahrten Stufe und ein permanentes Tagesaggregat.
Rohmessungen, Generationen und Provenienzprojektionen werden innerhalb einer
Transaktion entfernt; ein unabhängiges Tombstone-Zertifikat bewahrt Quell-
und Sample-Identitäten sowie den Nachweis der Tagesstatistik. Das
Wiederherstellen prüft dieses Zertifikat gegen Backup und Tagesbucket.

Unbekannte oder nicht vollständige Reihen, Tage ohne sichere
Ersatzabdeckung, aktivitätsexklusive Daten und nicht unterstützte Metriken
werden übersprungen. Der selektive FIT-Pfad verschiebt keinen globalen
Thinning-Cutoff. Derselbe FIT-Import wird über Quelle und exakten
Sample-Digest auch bei einer neueren Decoder-Generation nicht unbemerkt
wiederhergestellt. Der frühere pauschale FIT-Löschpfad bleibt geschlossen.

Live-Rohdaten dürfen bei einer ausdrücklich konfigurierten endlichen
Rohdatenfrist nur als zusammenhängender Präfix entfernt werden, wenn jede
Messung vor der Grenze durch geprüfte Live-Rollups vertreten ist, die
Projektion vollständig verarbeitet wurde und alle Tagesabdeckungen stimmen.
Die Grenze stoppt vor jedem lokalen Tag, der eine gespeicherte GPS-Sitzung,
eine aus FIT-Aktivitätsdauer abgeleitete Aktivität oder einen gespeicherten
Band-Aktivitätszeitraum berührt. Fehlende Zeitstempel, unbekannte Felder,
unlesbare Werte oder nicht passende Ereignis- und Projektionszeiten sperren
die Bereinigung. Wird eine Aktivität nachträglich in einem bereits
verdichteten Präfix entdeckt, bleibt die Grenze unverändert.
Der Wartungsstatus speichert getrennt von Messdaten die Zahl entfernter
Live-Ereignisse, erkannte geschützte Zeitfenster und einen typisierten Grund,
wenn eine Bereinigung wartet oder begrenzt ist.

Nach der Verdichtung zeigen Verlauf, Export und Tagesdetails die vorhandenen
Aggregate als Aggregate. Die Tagesdetails nennen Anzahl und Intervallauflösung;
sie erfinden keine Einzelmessungszeitpunkte und weisen verlorene Invalid- und
Duplikatkennzeichnungen aus. Das Backup bewahrt Rollups und den zugehörigen
Cutoff zusammen mit der Datenbank.

Backupformat v18 enthält FIT-Deckungszertifikate sowie den Schlaf-Cutoff und
Kennzeichnungen gelöschter Aktivitäten. Backups der Versionen 14 bis 17
bleiben für ihre damaligen Datensätze lesbar. Ein altes selektives
FIT-Tombstone ohne Zertifikat wird beim Restore ausdrücklich abgelehnt, weil
seine Ersatzdeckung nicht verifiziert werden kann.
