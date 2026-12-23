# S3: Konsistente Snapshots über Seiten — technische Entscheidungsvorlage (Welle 12)

Status: **nur Vorlage, keine Transaktions-/Snapshot-/Schemaänderung**. Heutiger Vertrag:
`HistoricalObservationPage.snapshotVersion=null` → `FINAL_UNPINNED`; Mehrseiten-Reads sind best-effort über
gleichzeitige Importe/Retention/Löschungen (`SNAPSHOT_AND_QUALITY_CONTRACTS.md`). Keine künstliche Version;
keine Änderung von SQLite-Transaktionsgrenzen.

## Tatsächlicher Code
- `HistoricalObservationRepository.read/latest/count` öffnen je Aufruf einen `CirqaDatabase`-Helper und führen
  `ensureHistoricalStoreCopied()` + Query aus; `HistoricalObservationRepository.readHistoricalObservationPage` nutzt
  eine einzelne Query mit Keyset-Cursor und Limit+1.
- SQLite-Helper sind WAL-fähig; eine einzelne Query sieht einen konsistenten SQLite-Lese-Snapshot, **mehrere**
  Seitenaufrufe mit jeweils neuem Helper/Read sehen dagegen unterschiedliche Commits (Import/Retention).
- `UnifiedMeasurements.refreshForRead()` läuft in eigener Transaktion; `DatabaseHistoryReadPort`/`FitHistoryReadPort`
  nutzen einen Helper/eine Session, aber seitenübergreifend nur `render`-Queries; `HistoricalObservationPagination`
  ergit keine Version.
- `HistoricalObservationRepositoryTest`/`HistoricalObservationPagingTest` verifizieren Keyset-Cursor, gleiche
  Zeitstempel, Limit/Truncation und `snapshotVersion=null`, nicht einen gepinnten Mehrseiten-Snapshot.

## Varianten
- **A FINAL_UNPINNED beibehalten (Status quo, freigegeben):** best-effort Mehrseitenlesen; Aufrufer kennen
  `FINAL_UNPINNED` und dürfen keine Konsistenz behaupten. Keine Ressourcen-/Transaktionsänderung. Nachteil:
  gleichzeitige Retention/Importe können zwischen Seiten sichtbar werden.
- **B Expliziter Read-Snapshot-Handle (ohne künstliche Version):** `SnapshotReadHandle` hält einen Helper/Read-
  Session, beginnt eine read-only Transaktion (bzw. nutzt SQLite-Snapshot-Isolation via WAL), führt alle Seiten/
  Metriken darüber aus, Cancellation/Close gibt Verbindung frei. Stabile Sicht auf **eine** Sitzung; kein
  Schemafeld, keine fiktive `snapshotVersion`; API muss Handle-Lifecycle/Timeouts/Cancellation definieren (Risiko:
  langlebige Lesetransaktion hält WAL-Snapshot/Platz, darf nicht UI-Thread/Writer blockieren). Testbar mit zwei
  parallelen Writern/Retention zwischen Seiten. Benötigt Owner-Freigabe für Transaktions-/Resource-Semantik.
- **C Storage-Version/Manifest (Schema):** explizite monotonische Commit-Version/Manifest-Tabelle, Query filtert
  Version; echte `FINAL_PINNED`-Zusage über Helper hinweg, aber Schema-/Migrations-/Backup-/Writer-Kosten und
  Konflikt mit „keine künstliche Version“; nicht empfohlen ohne Produkt-/Owner-Bedarf.

## Empfehlung
A beibehalten, solange keine konkrete UI/Analyse-Anforderung einen konsistenten Mehrseiten-Scan über gleichzeitige
Schreibvorgänge benötigt. Falls Bedarf: B als expliziter Handle mit engem Scope/Cancellation statt globaler
Transaktion; C nur mit gesonderter Schemafreigabe. Keine Implementierung ohne Owner-Entscheidung; Paging-Guards aus
Welle 12 verhindern derweil Endlosschleifen/Teilfortschritt bei fehlerhaften Adaptern.
