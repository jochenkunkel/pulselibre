# Datenaggregation

`datenaggregation` is the Android-free calculation module for FIT and live
measurement rollups. It owns typed resolutions and raw/per-tier retention policies
(`null` means unlimited),
local-calendar bucket boundaries (including daylight-saving transitions),
weighted gauge statistics, cumulative-counter snapshots, exact replacement
coverage checks, replacement-tier selection, and the core retention proof.
It also owns the source-specific FIT/live metric allowlists and gauge/counter
classification; unknown metrics remain excluded by default.
SQLite coverage queries and prune transactions remain in `app` adapters; the
adapter delegates its pure longer-lived-tier choice to the module.

## Maintenance flow

1. FIT import schedules the restore-aware maintenance worker after the import
   batch commits. The worker refreshes recent fine buckets, advances one
   resumable historical day at a time, and recomputes enabled coarse tiers.
2. Selective raw retention examines a bounded number of completed local days.
   With the project lead's explicit approval, production maintenance enables it
   only for explicitly owned global-message-55 monitoring fields: heart rate
   27, active calories 19, active time 4, moderate minutes 33, vigorous minutes
   34, and the two dedicated resting-pulse fields 211/0 and 211/1. Immutable
   source/generation/provenance joins are required. Counter rollups are
   preserved and exported by their last value. FIT activity records (message
   20), sleep, GPS, unknown, unproven, live, and unsupported metrics remain
   retained.
3. Before deleting, the adapter proves that all source rows are uniquely
   accounted for and that every enabled, still-retained tier matches the
   exact source statistics. A permanent daily bucket and an independent
   coverage certificate are required. The certificate is stored with
   tombstones and checked against backup data and again during restore.
4. Tombstones are committed in the same SQLite transaction as raw-row removal.
   They keep source/sample identities and output digests so an exact FIT
   re-import, including a newer decoder generation, cannot silently restore
   compacted rows. Selective retention never advances the legacy global raw
   cutoff.
5. Scheduled startup and post-sync passes store local diagnostics: timestamps,
   deleted/checked/skipped FIT series-days, proof blockers and failure types.
   Exception messages and measurement values are not stored in this status.
6. Expired fine and coarse aggregates can also be pruned after raw compaction,
   but only as a complete child partition whose statistics exactly reproduce an
   enabled, longer-lived parent tier. The daily FIT coverage certificate is
   retained; absent parents, incomplete siblings, and expired parents block the
   prune. Live HRV remains protected until its own provenance proof exists.

## Current limit

The legacy broad FIT and live raw-deletion paths remain fail-closed. The
selective FIT path retains only the explicit monitoring fields listed above or
the dedicated resting-pulse fields; activity-file records are not eligible.
SpO₂, sleep, GPS, HRV, activity-specific counters, and codes remain protected
until source ownership or counter semantics can be proven for their data path.
Live measurements do not yet have an equivalent ownership, backup, and replay
certificate contract, so their raw rows are not removed by this module. The FIT
adapter also skips any source/day that cannot be proven from the available
database state; a later maintenance pass can retry after backfill or restore
repair.
