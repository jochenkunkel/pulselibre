# #496 — Modularity readiness audit (preparation only)

**Reviewed:** 2026-12-03, `main` at branch creation. **Status:** PARKED / NOT AUTHORIZED TO IMPLEMENT. This is a targeted source review, **not** a complete dependency graph or a verified device test. No code, BLE actions, database migrations or user data were modified.

## Current baseline and evidence

| Area | Source evidence | What exists | Unresolved boundary |
|---|---|---|---|
| Build modules | `settings.gradle.kts`, `app/build.gradle.kts`, `datenaggregation/build.gradle.kts` | `:app` depends on Android-free JVM `:datenaggregation` | No generalized module/architecture dependency gates |
| Aggregation | `datenaggregation/src/main/kotlin/de/pulselibre/datenaggregation/AggregationEngine.kt`, `docs/architecture/DATENAGGREGATION.md` | Deterministic calculation API, time zones, rollups | Verify real production wiring, safety proofs, retention/rollback; `datenaggregation/README.md` describes a more preliminary state |
| Main UI | `MainActivity.kt` (~95 k characters), `ui/main/MainTabController.kt`, `docs/architecture/README.md` | Tab, views, connection and history helpers extracted | Activity still imports Android Bluetooth and coordinates BLE/permissions/lifecycle; tab controller itself depends on Android Views and SharedPreferences |
| BLE orchestrator | `CirqaMlHandshakeProbe.kt` (~225 k characters) | Delegates some sync, report, storage, transport details | Still directly depends on BluetoothAdapter, Context and Android Handler/Looper; session/protocol/transport responsibilities not separated by a vendor-neutral port |
| BLE scanning | `ble/scan/CirqaPassiveScanController.kt` | Scan lifecycle encapsulated | Direct Android Bluetooth API and app-specific state; platform adapter not isolated from domain-level discovery |
| BLE queue | `ble/transport/CirqaDeferredWriteQueue.kt` | Small generic FIFO, Android-free | No verified generic transport interface; queue is not an adapter boundary |
| BLE sync | `ble/sync/CirqaSyncWriteObserver.kt` | Separate write callback state logic | Imports root-package CIRQA sync ledger/timing/continuation types; package separation is not module independence |
| FIT file persistence | `ble/storage/CirqaLegacyFitFileStore.kt` and corresponding test | Private session directory, temporary file, avoids overwriting existing target | Internal implementation; no generic device/file-store port; test suite not executed in this audit |
| BLE exclusion | `CirqaBleSessionGate.kt`, `HistorySyncExclusion.kt`, `HistorySyncRetryPolicy.kt`, `docs/protocol/ACTIVE_BLE_PATHS.md` | Existing session/exclusion/retry policies | Cross-component invariants need deterministic concurrency/regression tests |
| Persistence | `CirqaDatabase.kt` (~151 k characters), `HistoricalObservationRepository.kt` | SQLite centralization; observation model includes provenance and cursor | Database has broad migration/data ownership; repository still requires Android Context |
| Documentation | `docs/architecture/README.md`, `docs/architecture/DATENAGGREGATION.md`, `docs/protocol/ACTIVE_BLE_PATHS.md` | Existing architectural entry points | Formerly referenced `docs/architecture/MODULARITY_AUDIT_CHATGPT.md` was missing; this document supplies the analysis index |

Sizes are approximate character counts of the reviewed file versions, **not** line counts. Presence of tests or documentation is not proof of passing tests or full behavior.

## Target architecture — proposal, not an implementation decision

```text
:app (Android UI + lifecycle/composition)
   -> application use cases / orchestration (ports, no platform-specific BLE)
      -> domain contracts (device capabilities, observations, quality, provenance)
      -> storage ports (history, FIT originals, settings, retention)
      -> device ports (discovery, connection, sessions, sync, event stream)
   <- Android transport adapters (BLE/GATT; Classic/RFCOMM as applicable)
   <- Garmin CIRQA protocol adapter (vendor-specific framing/decoding)
   <- SQLite/FIT storage adapters
   -> :datenaggregation (pure JVM computations)
```

**Dependency rules to validate before splitting:** domain must not import `android.*`, `de.pulselibre.ble.*` or vendor CIRQA classes; protocol adapter must not own Android UI or SQLite migrations; transport adapter must not interpret FIT health metrics; UI must not send raw proprietary protocol frames. Preserve byte-level provenance, source identity, timestamp origins and decoder version. Make the direction of interfaces explicit: application owns ports, platform/vendor components implement them.

**Proposed port contracts (design sketch, not source):**
- `DeviceDiscoveryPort`: start/stop scan, discovered identity/capabilities, explicit permission/availability failures, cancellable observation stream.
- `DeviceSessionPort`: acquire/release exclusive lease, connect/disconnect, generation/timeout handling, typed transport failures; no simultaneous incompatible sessions.
- `DeviceSyncPort`: bounded list/pull, progress, cancellation, retry policy and idempotent checkpointing; no implicit destructive device commands.
- `FitOriginalStore`: validated bytes, atomic-or-fail staging, non-overwrite policy, source provenance and duplicate detection.
- `ObservationRepository`: paged query and stable units, quality, provenance; adapter supplies Android/SQLite context externally.
- `AggregationPort`: pure rollup computation and explicit retention proof, separate from deletion authorization.

**Device capabilities:** model optional live recording, history, battery, sensors and transport features as advertised/verified capabilities. A fake device adapter must be able to exercise discovery, connection loss, retry, sync and duplicate import without a physical Garmin device. Do not infer unsupported protocols or health semantics.

## Implementation-ready sequence — BLOCKED until owner explicitly reactivates #496

| Stage | Candidate isolated change | Acceptance gate | Rollback |
|---|---|---|---|
| BT-01 | Complete call/dependency inventory for discovery → transport → protocol → FIT → SQLite → UI/export | Reviewed call graph, class ownership, no missing active BLE paths | Documentation-only revert |
| BT-02 | Add **pure interfaces/data types only** for session/discovery/sync; no behavior change | Contract tests, no Android imports in pure contracts | Revert contract commit |
| BT-03 | Wrap existing Android BLE/GATT (and applicable RFCOMM) in transport adapters | Identical timeouts, permission checks, session exclusion, callback ordering | Revert adapter wiring |
| BT-04 | Extract session coordination behind exclusive lease | Deterministic concurrency, disconnect, cancellation and retry tests | Restore prior wiring |
| BT-05 | Separate CIRQA framing/protocol from platform transport | Golden synthetic/replay fixtures; no new active/proprietary commands | Revert protocol adapter |
| BT-06 | Isolate history download, validated FIT storage and idempotent import | Duplicate, partial file, interrupted sync, CRC and provenance tests | Restore old orchestration |
| BT-07 | Add fake device/replay regression suite and architecture checks | JVM tests, Android QUICK/FULL as applicable; no private FIT/health data in CI | Revert test/config changes |
| BT-08 | Rebind UI to application use cases | Navigation, accessibility, foreground service, permissions and device smoke tests | Revert UI wiring |
| DATA-01 | Extract observation/storage interfaces; keep SQLite schema untouched initially | Existing backup/restore, cursor, migration and provenance tests | Revert adapter wiring |
| DATA-02 | Reconcile `:datenaggregation` docs with actual production callers and retention proofs | Explicit safe-retention matrix, no deletion without proven coverage | Retention remains disabled |
| GUI-01 | Further split `MainActivity` by ownership only after BT ports stabilize | No behavioral/permission changes; UI tests | Revert isolated extraction |

Do not batch multiple stages in one PR. Each stage requires a named owner, baseline SHA, bounded scope, tests, CI evidence, explicit rollback and review. **No implementation stage is authorized by this document.**

## Prerequisites / decisions to request at reactivation

1. Explicit owner approval to remove PARKED and choose first stage (recommend **BT-01 documentation**, then BT-02).
2. Confirm minimum Android/API and supported BLE/Classic device/transport behavior; inventory current authorized real-device test scenarios. No new device action without consent.
3. Identify synthetic/approved replay fixtures; never publish real FIT raw files, health values, keys, or device identifiers.
4. Freeze current behavior with tests for connection/session exclusion, callback sequencing, file CRC and duplicate handling, FIT provenance, database migration, backup/restore and UI.
5. Establish architecture CI checks for forbidden imports, module direction and interface stability; use current workflow baseline, not assumed passing status.
6. Confirm ownership and compatibility policy for migrations and persistence before changing database or retention.

## Review limitations and open verification tasks

- Source sampling only; no exhaustive class/package/import count, full dependency graph, build or CI run.
- Did not inspect every FIT decoder, exporter, backup path, RFCOMM transport, Gradle workflow, or runtime caller.
- Validate `datenaggregation/README.md` versus `docs/architecture/DATENAGGREGATION.md` against current integration.
- Review historical decisions and all active PRs before reactivation; this document intentionally does not assert an unchanged baseline after its creation.
- Verify whether existing tests are comprehensive and green on the chosen implementation baseline.
