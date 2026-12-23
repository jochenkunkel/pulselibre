# Hardware-Abnahmeplan AP06.03 R1 / AP06.07 (Welle 10, gesperrt bis Owner-Freigabe + Geräte-Lease)

**Status:** Plan only. Keine Hardware-/Geräte-/Produktionsdatenbank-Aktion; AP06.07 bleibt offen. Ausführung nur nach
ausdrücklicher Owner-Freigabe und exklusivem Geräte-Lease. Keine Release-Erstellung.

## Ziel
Vergleich der freigegebenen R1-Implementierung (service-eigener langlebiger `CirqaDatabaseEventLineStore`) gegen die
vorherige Helper-pro-Append-Implementierung auf identischer Hardware, Aufzeichnungsdauer, Gerätekonfiguration und
Transportbedingungen. Messwerte sind reale Gerätebeobachtungen, keine Hochrechnung aus Emulator/JVM.

## Aufbau und Kontrolle
- Zwei vergleichbare Gerätekonfigurationen (gleiches Modell, Firmware, Band, Kopplung, Energiespar-/Display-/Netzwerkeinstellungen)
  oder ABBA-Reihenfolge auf demselben Gerät mit identischem Kaltstart und vollständigem Daten-Reset zwischen Läufen.
- Identische Aufzeichnungsdauer je Lauf: mindestens 2 × 60 min Dauerlast plus 2 × 20 min Wechsel-/Mischlast; insgesamt
  mindestens 4 Wiederholungen je Variante (ABBA), nach Möglichkeit über zwei Tageszeiten/Temperaturlagen.
- Display-Zustand protokollieren (aus/gedimmt/an), Benachrichtigungen/andere Apps kontrolliert, Flugmodus-Netzwerkzustand
  dokumentieren; sonstige Smartphone-Nutzung und Hintergrundlast als Störfaktor erfassen, nicht PulseLibre zurechnen.
- BLE-Bedingungen: gleicher Abstand/Position, gleiche Verbindungsqualität/RSSI, keine parallelen BLE-Apps; kontrollierte
  Verbindungsabbrüche (z. B. Band außer Reichweite) und Wiederverbindungen gemäß Skript.
- Keine Produktivdatenbank; ausschließlich isolierte Test-/Geräte-Datenbank im Testprofil oder klar gekennzeichneter
  Geräte-Testbestand mit anschließender Löschung gemäß Lease-Regeln.

## Messgrößen je Lauf
- Empfangene vs. bestätigte vs. persistierte Events, Fehler/Retries/Rejects, Queue-Tiefe/-Drain, Helper-Open/Close,
  Service-Start/Stop/Restart.
- CPU-Zeit, Speicherbedarf/PSS, WAL-Größe und Hauptdatenbankgröße über Zeit, Schreibstalls, SQLite-Busy-Retries.
- Akkuverbrauch/Messmethode (z. B. Batterystats/Perfetto-Segmente), Temperatur, Laufzeit; Trennung von Bildschirm,
  Netzwerk, Systemdiensten und sonstigen Apps. PulseLibre-Anteil separat ausweisen; keine Kausalbehauptung ohne Kontrolle.
- Wiederverbindungszeit, Drain-Dauer, Restore-/Reset-Sicherheit (Backup vor/nach Lauf, kein offener alter Helper nach
  Restore/Reset, Lease-Reihenfolge).

## Ablauf
1. Vorbedingungen/Freigabe dokumentieren, Geräte-Lease sichern, Ausgangs-Main/SHA und Build-Artefakt festhalten.
2. Baseline- und R1-Build getrennt installieren; identische Fixture-/Band-Konfiguration verifizieren.
3. ABBA-Läufe mit Dauerlast, Wechsel-/Mischlast, Verbindungsabbruch/Wiederverbindung, Start/Stop-Zyklen und einem
   kontrollierten Restore/Reset-Durchlauf.
4. Je Lauf Kennzahlen, Störungen und Ausschlüsse protokollieren; keine nachträgliche Beschönigung.
5. Auswertung als Median/Streuung je Variante, absolute und relative Differenzen, mit Konfidenz-/Störfaktorhinweis.
6. Abbruchkriterien: Eventverlust, Duplikate, falsche Bestätigung, offener Helper nach Stop/Quieszenz, Lease-Freigabe vor
   Close, Restore-/Reset-Integritätsverletzung → sofortiger Stopp und DECISION_REQUEST.

## Ergebnisgrenzen
Erst nach realer Geräteabnahme darf „Hardwareperformance/Energieeffizienz validiert“ berichtet werden. Bis dahin bleiben
AP06.07 und die Hardware-/Energieaussagen offen; synthetische API-35-/JVM-Werte sind ausschließlich Software-Evidenz.

## Welle-12-Status (23.12.2026) — weiterhin gesperrt
R1-Close-Härtung (#1319) und Welle-11-Fehlerprüfung sind software-/emulatorisch belegt (`R1_CLOSE_FAILURE_REVIEW.md`,
`S7_R1_CLOSE_RECOVERY_DECISION.md`); das ändert den Hardwareplan nicht: ABBA-Dauer-/Mischlast, Reconnect/Disconnect,
Restore/Reset und Akku-/PSS-/WAL-Messung bleiben auf realer Hardware erforderlich. **Keine Geräteverbindung, keine
Produktionsdatenbank, keine Release-Erstellung**; Ausführung ausschließlich nach Owner-Freigabe und exklusiver
Geräte-Lease. Offene Owner-Punkte S7 (Close-Fehler-Diagnose) und S1/S3 (Store-/Transaktionssemantik) sind vor einer
Hardwareabnahme zu klären, falls sie Messläufe beeinflussen.
