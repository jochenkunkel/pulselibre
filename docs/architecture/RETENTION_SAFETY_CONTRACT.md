# Retention safety and aggregation contract (#1440, #1441)

This document records the verified default/retention behavior and the fail-closed rules before raw data are removed.

## Scope

Retention is configured in `AggregationPreferences` (`rollup_raw_days`, `rollup_5m_*`, `rollup_15m_*`, `rollup_1h_*`,
`rollup_3h_*`, `rollup_day_*`, `sleep_diagram_retention_days`). Raw-days and tier limits are **local calendar days**
(`RetentionPolicy.calendarCutoffMs`), not rolling 24-hour intervals; DST boundaries are covered by the calendar-day
calculation. Zero means unlimited; a disabled tier is preserved and blocks raw deletion when legacy rows exist.

## Trigger and commit order

1. FIT import commits `observations` / `fit_observation_provenance` / generation rows in one transaction. A successful
   sync then calls `AggregationMaintenance.scheduleAfterSync`; app start runs the maintenance stages in `MainActivity`.
2. `FineObservationRollups.refreshRecent` refreshes only the latest two days; bounded `backfillOneDay` advances one
   complete local day per checkpoint transaction (FIT and live separately). The checkpoint and dirty triggers live in
   SQLite, so a restart resumes from the last committed day. If the bounded pass (`maxDays=16`) is not finished,
   `AggregationMaintenanceWork` appends a durable follow-up until all days are processed.
3. `ObservationRollups.update` / `LiveRollups.update` compute only enabled coarse tiers. Fine backfill builds only
   enabled 5m/15m tiers, never replaying before the proven raw cutoff and preserving richer existing buckets.
4. Only after aggregation is verified does `AggregationMaintenance.applySelectiveRetentionWithReport` (FIT) or
   `applyLiveRetentionWithReport` / `LiveRollups.thinWithReport` (live) remove raw rows. A failure aborts before the
   deletion stage; a missing, stale, extra or unverified bucket blocks the affected day/series.
5. A protected live activity/GPS/sleep/status day can place the safe cutoff before the first live day. That range is
   empty, not an error: verification returns no findings, the safe prefix cutoff advances only up to the protected day,
   the report and diagnostics expose `activity-window` (with the protected-window count) and no raw row is deleted.
   When the temporary protection is gone, a later retry (including after a process restart) verifies exact fine/coarse
   coverage across local-day and DST boundaries before deleting only rows older than the retention cutoff; yesterday
   and all protected intervals remain raw.

## Protection matrix

| Data class | Storage | Retention path | Required proof before deletion | Protected / never automatically deleted |
|---|---|---|---|---|
| FIT all-day monitoring and dedicated resting-pulse values | `observations` + `fit_*` provenance/generations | `FitSelectiveRetention.compactDay` via `applySelectiveRetentionWithReport` | Verified FIT file-id type 15/28/32, exact source/provenance/quality, a complete daily certificate for every enabled retained tier (5m/15m/1h/3h/day), permanent unlimited day tier, no activity overlap | Activity FIT files (type 4), sleep files, GPS, unknown/unclassified FIT fields, partial provenance, historical coverage uncertainty, active or overlapping activities |
| Live readings (`events.kind='reading'` / `unified_measurements` `origin='live'`) | `events` + live projection | `LiveRollups.thinWithReport` via `applyLiveRetentionWithReport` | Projection cursor past cutoff, all enabled retained coarse tiers complete and exact, all enabled retained fine tiers complete and exact (`FineObservationRollups.verifyActive`), day tier enabled and unlimited, every raw event losslessly representable as rollups | GPS sessions, FIT `activity_duration` intervals, current or historical `band_activity` status intervals, malformed/unrepresentable payloads, any activity/GPS local day and all adjacent protected windows |
| Fine 5m/15m aggregates | `observation_fine_rollups`, `live_fine_rollups` | `FineObservationRollups.pruneExpired` | Exact raw source or longer-lived parent proof (`RollupRetentionProof`) | Disabled/expired tiers without proof; HRV live-derived rows until independently verified |
| Coarse 1h/3h aggregates | `observation_rollups`, `live_rollups` | `ObservationRollups.pruneExpired` | Exact raw coverage or complete longer-lived child/parent proof; permanent day certificate is never pruned | Day tier; rows whose parent coverage is incomplete; disabled tiers with legacy rows |
| FIT originals / raw decoder fields | `fit_generation_*`, `verified_fit/` | `FitStorageSettings.applyAutomatic` / explicit UI delete only | User storage setting or explicit delete action; not tied to measurement retention | Retained by default; activity deletion retains its own fail-closed proof |
| Sleep phases | `observations` `sleep_level` | `SleepPhaseRetention.apply` | Explicit sleep-retention setting, local-day cutoff | Unlimited by default; activity and other protected classes untouched |
| Activity tracks / activity records | `position_tracks.db` and activity observations | No automatic raw retention; see #1439 activity archive | Manual deletion only with source provenance proof (`ActivityDataDeletion`) | Phone tracks, saved/locked/ambiguous activities, overlapping/unknown ownership |

## Four-day late import scenario

If live raw retention is one local calendar day and four days pass without a historical download, the historical FIT
import is committed completely first. The maintenance pass writes all required fine and coarse aggregates for the four
days (including yesterday, which is still inside the one-day boundary), verifies them, and only then compacts the days
strictly before the boundary. If the bounded pass stops early, uncovered days stay raw and unledgered; the durable
follow-up continues from the SQLite checkpoint. Re-running the import is idempotent and already compacted days are not
re-created from stale source rows. Data no longer present on the band cannot be reconstructed; the import only exposes
what was actually delivered.

## Diagnostics

`AggregationMaintenanceDiagnostics` records the bounded pass, failure stage/type (no values), selective/live deletion
counts, blockers (`activity-window`, `projection-pending`, `missing-rollup`, `fine-rollup-coverage`,
`no-permanent-tier`, `rollup-verification`, `unrepresentable-reading`) and whether historical backfill is still pending.
The settings screen shows these states; failure paths are fail-closed and leave raw rows intact.

## Tests

- `RetentionSafetyInstrumentedTest`: four-day late FIT import after one-day retention; bounded backfill blocking
  uncovered days and resuming on follow-up; failed aggregation leaving raw rows without a ledger; live fine-coverage
  blocking and releasing deletion; explicit 24-hour vs. calendar-day distinction across DST; disabled/expired
  configured tiers not invented or required while retained stages still prove deletion; crash/restart after failed
  aggregation retaining raw rows until a successful retry; idempotent full-source replay and a late new source on a
  frozen day keeping raw rows without double-counted rollups; GPS-activity-window and default sleep-data protection
  with release of the protected FIT day after explicit track deletion; concurrent live reading events persisted during a late-import compaction without being counted as FIT retention sources or blocking the certified old-day cleanup; backup/restore after compaction preserves ledger, rollups and compacted/raw day boundaries without resurrecting old raw rows or duplicating ledger entries on the next maintenance pass; missing/stale 5m, 15m or 1h tiers block only their affected expired day with visible blockers until repaired, and a partial backfill failure preserves the committed checkpoint and resumes after a process-style restart; late import across the Europe/Berlin DST transition compacts the 23-hour local day only after all retained tiers exist and keeps the boundary day raw under calendar-day retention.
- `ObservationThinningTest`, `FineObservationRollupsTest`, `LiveThinningTest`, `ObservationRollupsJobTest`,
  `LiveRetentionProtectionTest`: existing compaction, replay, restore, protection and rollup verification contracts.
- Existing full-suite regression and targeted API-35 checks remain the integration gate.
