# Datenaggregation (Issue #859)

Independent JVM calculation core for PulseLibre aggregation. No Android or database dependency.

## Public core API

- `Resolution` names the 5 min, 15 min, 1 h, 3 h, and local-day intervals.
- `AggregationPolicy` models raw retention and independent tier switches/age limits; `null` means unlimited for raw data or an enabled aggregate tier.
- `AggregationMetricPolicy` owns source-specific FIT/live allowlists and gauge/counter classification; unknown metrics remain excluded.
- `AggregationEngine.bounds` calculates local buckets across DST transitions.
- `AggregationEngine.aggregate` calculates deterministic count, sum, min, max, first/last timestamp, and last value.
- `AggregationEngine.counterSnapshots` keeps the last cumulative-counter reading per bucket.
- `AggregationEngine.coversExactly` checks whether stored child buckets preserve a parent aggregate.
- `RetentionPolicy.longerLivedReplacements` selects enabled coarser tiers whose retention strictly outlives a child tier.
- `ResolutionSelector.selectFinestComplete` chooses the finest persisted resolution per series only when finer buckets exactly preserve the coarser statistics and coverage.
- `RetentionProof.verify` returns either the complete identities eligible for deletion or a fail-closed blocker.
- `ReplacementProof.verifyExpiredChildren` decides whether SQLite-supplied parent/child bucket candidates prove an expired child tier is fully and exactly represented by a longer-lived tier.

## Current app integration

The Android persistence adapters call this module's engine for both existing coarse FIT/live rollups and the additive
5 min/15 min FIT/live tables. History/export display selection also delegates its pure finest-complete-resolution decision to
`ResolutionSelector`; the adapter still owns source-key construction, SQLite reads, retention coverage filtering, and result mapping. `RollupRetentionProof` reads candidate rows from SQLite and passes them to
`ReplacementProof`; the module makes the pure retention decision, while the adapter still owns SQL candidate
selection and the surrounding prune transaction. `ObservationRollups` and `LiveRollups` retain the existing SQLite
schema and backup contract; `FineObservationRollups` owns the separate `tier_minutes` schema and bounded backfill.
UI/settings and diagnostic orchestration remain in the app. Keeping those adapters outside the core avoids Android/database
dependencies and keeps stored formats stable during the staged migration.

This is a partial extraction, not completion of #859. The module owns pure replacement-tier policy, exact
stored-coverage decisions, and finest-complete-resolution selection, while the SQLite adapter supplies candidate rows and performs pruning transactions.
Remaining work includes moving adapter contracts behind a stable module API, schema/version migration and all-tier persistence, safe activity/sleep ownership, complete setting UI and migration, diagnostics, and export/chart coverage.
Raw deletion remains limited to separately verified existing paths; this module does not authorize or trigger it.
