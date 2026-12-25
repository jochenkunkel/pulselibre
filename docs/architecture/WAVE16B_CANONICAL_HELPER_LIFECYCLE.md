# Welle 16B Quest 1: Lifecycle-eigener Helper für DatabaseCanonicalObservationStore

**Status:** umgesetzt im freigegebenen kanonischen Komponentenbereich; keine Änderung am produktiven CIRQA-R1-Recorder,
keine neue Lease-/Recovery-Semantik, keine Schema-/Backup-Änderung, kein Release/Hardware-Einsatz.

## Design

`DatabaseCanonicalObservationStore` besitzt eine private `CanonicalObservationStoreLifecycle` mit **einem** lazy
erzeugten `CirqaDatabase`-Helper pro Store-Instanz (kein Singleton, kein Cache über Stores). `WearableCanonicalRecorder`
erzeugt getrennte Live-/History-Store-Instanzen; jede besitzt ihren eigenen Helper, keine unkontrollierte gemeinsame
Nutzung. Live und History werden über `CanonicalObservationLiveWritePort.appendOne` (Einzel-Autocommit) und
`CanonicalObservationHistoryWritePort.appendAtomic` (eine atomare Transaktion) bedient; die typisierten Outcomes
inklusive `StorageFailure`, `RolledBack`, `PersistenceUncertain` bleiben unverändert.

### Zustandsautomat

| Zustand | Erlaubte Übergänge | Verhalten |
|---|---|---|
| `OPEN` | erster gültiger Write → Helper lazy erzeugt; `close()` → `CLOSING`; Commit-Fehler-Retire → Helper physisch zu, bleibt `OPEN` mit `helper=null` | Writes halten den Lifecycle-Lock über WriteGate + SQLite; ungültige/sofort gecancelte Writes öffnen keinen Helper |
| `CLOSING` | physischer Close erfolgreich → `CLOSED`; Fehler → `FAILED` | neue Writes werden sofort mit `StorageFailure`/`RolledBack` (`operation="closed"`) abgelehnt, kein SQLite-Zugriff; weitere Closer warten auf `closeDone` |
| `CLOSED` | idempotentes `close()` | physischer Close höchstens einmal; keine Writes; `closeCount` zählt nur erfolgreiche physische Closes |
| `FAILED` | Folge-`close()` wirft denselben Close-Fehler; keine Writes | fail-closed nach physischem Close-Fehler; `closeFailureCount`/`failure` bleibt erhalten |

- **Lazy & eindeutiger Eigentümer:** Der Helper wird erst beim ersten gültigen Write innerhalb von
  `withOpenStore`/`use` erzeugt. `helperOpenCount` und `helperCloseCount` sind intern für Tests/Benchmarks sichtbar.
- **Close-Races:** Writes halten den Lifecycle-Lock über die gesamte Transaktion; `close()` wartet auf einen
  laufenden Write, setzt dann `CLOSING`, löst den Lock vor dem physischen Close und schließt genau einmal. Zwei
  gleichzeitige Closer warten über `Condition`, der zweite löst keinen zweiten physischen Close aus.
- **Keine Writes nach Close:** Nach `CLOSING/CLOSED/FAILED` werden `appendOne`/`appendAtomic` typisiert abgelehnt
  (`StorageFailure(0,"closed")` bzw. `rolledBackReport(..., failedOperation="closed")`), ohne Helper-Open/Mutation.
- **Commit-/Rollback-Fehler:** Bei echtem oder mehrdeutigem COMMIT-/Rollback-Fehler wird der laufende Helper sofort
  physisch geschlossen (Retire) und die nächste Verifikation/der nächste Write öffnet lazy einen frischen Helper;
  so bleibt die SQLite-Transaktions-/WAL-Verifikation ehrlich und kein beschädigter Connection-State wird wiederverwendet.
- **Lock-Reihenfolge (16A-Erkenntnisse):** Lifecycle-Lock (Store-Owner) → fairer `CirqaSqliteWriteGate` →
  Helper-/DB-Monitor → SQLite. `close()` hält den Lifecycle-Lock nicht während des physischen Helper-Close; es gibt
  keinen Pfad, der WriteGate hält und auf denselben Lifecycle-Lock wartet. Live/History haben getrennte Owner-Locks.
- **Session-Lebensdauer:** `WearableCanonicalRecorder` ist `Closeable`, führt aktive Sessions referenzgezählt und
  schließt beide (ggf. identischen) Store-Ports einmal, sobald die letzte aktive Session `close()/closeWhenQuiescent()`
  durchläuft (nach Adapter-Close); damit bleiben keine lazy Helper nach Sitzungsende offen. Ein wiederverwendeter
  Recorder legt für eine spätere Session neue Default-Stores an (geschlossene Store-Instanzen bleiben dauerhaft
  geschlossen; ein Close-Fehler bleibt fail-closed und verhindert stilles Wiederöffnen). Synthetische Tests ohne
  Session-Close sind isolierte Tests.

## Tests

`Wave16bCanonicalStoreLifecycleInstrumentedTest` (API-35, isolierte synthetische DBs):
- Lazy-Open/Reuse pro Owner, getrennte Live/History-Helper, kein globaler Singleton, keine Öffnung bei Invalid/Cancel.
- Close ohne Open, paralleler Close-Race (physischer Close genau einmal), Writes nach Close/FAILED, Close-Fehler fail-closed.
- Close wartet auf laufende Transaktion (Commit nicht unter dem Write abgebrochen).
- Echter Deferred-FK-COMMIT-Fehler: Helper-Retire, Verifikation, nächster Write mit frischem Helper.
- Retention/Backup/Restore/Reset-Konsistenz mit geschlossenem/neuem Owner.
- Bestehende `CanonicalObservationStoreInstrumentedTest`/`WearableCanonicalIntegrationInstrumentedTest` prüfen
  Live-Autocommit, atomare History, Konflikte, Cancel, `PersistenceUncertain` und Provenienz unverändert.

`Wave16bCanonicalStoreBenchmarkInstrumentedTest` misst 1k/10k/50k synthetische Beobachtungen (100er History-Chunks,
alter Helper-pro-Aufruf vs. neuer Owner-Helper) sowie 1k Live-Einzelwrites: Helper-Open-/Close-Anzahl, Durchsatz,
P50/P95/P99/max, Heap/GC, CPU/PSS/AvailMem/API, DB-/WAL-Größen, WriteGate-Haltedauer (äußerer
reentranter `CirqaSqliteWriteGate.withWrite`-Messrahmen um jeden Append; Hold-Zeit, nicht Wartezeit) sowie
10k-Diagnose-Record-/Flush-Kosten. Die konkreten
Messwerte stehen im Abschlussbericht/Research #31 (keine Hardware-/Energiebehauptung).
