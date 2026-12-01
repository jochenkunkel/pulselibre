# Backup, restore and reset storage inventory

This inventory documents the persistence boundaries used by `DatabaseBackup` and
`CirqaDatabase.replaceAllStoredRows`. Keep it in sync when a table or backup
format version is added. Schema definitions live in `CirqaDatabase`,
`LocalReadingStore`, `DownloadedFileArchive`, `ObservationRollups`,
`LiveRollups` and `positiontracking/PositionTrackStore`.

## Storage areas

| Store | Tables / files | Role and replacement behavior |
| --- | --- | --- |
| `cirqa_measurements.db` (main) | `events`, `observations`, `observation_quality`, `sync_cursors`, `fit_sources`, `fit_observation_provenance`, `fit_device_metadata`, `raw_device_metadata`, `fit_unmapped_fields`, `fit_decoder_generations`, `fit_generation_observations`, `fit_generation_fields`, `fit_active_generations`, `fit_review_candidates`, `live_device_metadata`, `quality_status_catalog`, `measurement_modes`, `import_runs`, `import_errors`, `observation_status_events`, `downloaded_files`, `downloaded_file_references`, `unified_measurements`, `unified_state`, `observation_rollups`, `observation_thinning`, `observation_rollup_state`, `live_rollups`, `storage_migrations` | Primary observations, source/audit metadata, downloaded-file inventory and derived views/rollups. A1 replaces snapshot-owned SQL rows and rollups transactionally; catalog rows remain schema-owned. A2 wraps multi-store restore in a durable before-image and recovery marker. Derived views are restored or invalidated/rebuilt according to their backup version. |
| `cirqa_measurements.db` (attached legacy store) | `readings`, `sync_cursors`, `fit_sources`, `fit_observation_provenance`, `fit_review_candidates` | Older observation/source projection retained for compatibility. Replaced with the main snapshot. |
| `position_tracks.db` | `sessions`, `points` | Separate GPS/activity database. Full data restore replaces it when a v13+ backup contains the entry; settings-only leaves it untouched. A complete data reset also clears it, per Owner decision and #844 A5. |
| App-private original directories | `verified_fit`, `verified_raw`, `downloaded_originals_pending`, `cirqa_fit_history` | Physical downloaded originals and transfer inventory. Reset removes their contents without following symlinks. Restore does not synthesize physical originals from the database backup. |
| SharedPreferences | Profile, appearance, language, activity detection, auto-start, layout and other user settings | Exported/restored separately from SQL data. Settings-only changes this area only; data-only leaves it unchanged. |

## Foreign-key dependencies

The order below is required when replacing rows. `RESTRICT` edges must be
removed before their referenced parent is deleted; inserts run in the reverse
direction after source rows are present.

| Child row | Parent row | Constraint |
| --- | --- | --- |
| `observation_quality` | `observations` | composite key, `ON DELETE CASCADE` |
| `observation_quality` | `quality_status_catalog`, `measurement_modes` | `ON DELETE RESTRICT` |
| `observation_status_events` | `quality_status_catalog`, `measurement_modes`, `fit_sources` | `ON DELETE RESTRICT` |
| `import_errors` | `import_runs` | `ON DELETE RESTRICT` |
| `fit_observation_provenance` | `fit_sources` | `ON DELETE RESTRICT` |
| `fit_observation_provenance` | `observations` | composite key, `ON DELETE CASCADE` |
| `fit_device_metadata`, `fit_unmapped_fields`, `fit_review_candidates` | `fit_sources` | `ON DELETE RESTRICT` |
| `fit_decoder_generations` | `fit_sources` | `ON DELETE RESTRICT` |
| `fit_generation_observations`, `fit_generation_fields` | `fit_decoder_generations` | `ON DELETE RESTRICT` |
| `fit_active_generations` | `fit_sources`, `fit_decoder_generations` | `ON DELETE RESTRICT` |
| `downloaded_file_references` | `downloaded_files` | `ON DELETE RESTRICT` |
| legacy `fit_observation_provenance`, `fit_review_candidates` | legacy `fit_sources` | `ON DELETE RESTRICT` |

`position_tracks.db` currently has no declared SQL foreign key from `points` to
`sessions`; deleting/replacing sessions must therefore delete points explicitly.
Rollup and unified-measurement tables are derived read models, not independent
source observations.

## Restore commit and recovery boundaries

Before a restore changes app data, `DatabaseRestoreJournal` writes a complete,
validated v14 before-image under the app-private files directory and publishes
an atomic pending marker. Main and legacy SQL rows, audit rows, and rollups are
replaced together in one attached-database transaction. GPS tracks are then
replaced in their own database transaction, followed by personal settings.
Only after all requested phases succeed is the marker removed. A caught error
replays the before-image immediately; if that replay also fails, the marker is
kept and the next application startup retries it before services start.

The requested modes remain bounded: settings-only writes only SharedPreferences,
and data-only keeps this phone's SharedPreferences. GPS is part of data restore;
older archives without a GPS entry preserve the existing GPS store. Any partial
phase failure restores the before-image across all stores.

## Physical original-file behavior

The database backup stores downloaded-file metadata and identifiers, not the
original FIT/raw file bytes. A restore therefore leaves all physical originals
already present on this phone untouched, even when they were not represented in
the backup. The normal startup inventory can import those retained files again;
the restored database is not guaranteed to remain unchanged after that scan.

A full data reset attempts to remove entries from each app-private original
directory after the database and GPS stores have been cleared. It never follows
symbolic links and only accepts fixed child-directory names. The operation
counts removed files and reports deletion failures and unreadable/unremovable
directories separately. The UI shows full success only when no originals
remain; on partial deletion it reports the counts and warns that remaining
originals may be imported again. File names are never included in the report.

## Settings backup limits

Settings export and import share a maximum of 100,000 values and 64 MiB of
UTF-8 JSONL data. Individual string values remain capped at 16 KiB. Export
rejects unsupported or invalid preference values and reports the reason to the
user; it never silently skips values. Import rejects an over-limit archive
before restore begins. The complete uncompressed backup size check includes
every entry, including rollups, and remains bounded by the global 2 GiB limit.

Before a data restore or reset, the UI reserves `RestoreQuiescenceGate`, which
rejects new recorder, GPS, and maintenance writer leases. The recorder is
stopped and waited through its GATT callback fence and ordered log-writer queue.
The GPS service flushes its best pending point, ends the session, and closes its
database on its handler thread before releasing its lease. FIT maintenance holds
a lease for its complete task; the operation waits for both maintenance idle
and all writer leases to drain. It then acquires `CirqaBleSessionGate` before
changing data. If a service drain or maintenance times out, restore/reset
aborts before the first database write. A prior recorder mode is restarted
after the barrier is released. GPS sessions are closed and never resumed by
reusing their old session id; a fresh band activity report can start a new
session.

## Backup format history

The manifest's exact entry set is versioned in `DatabaseBackup`:

| Version | Added data |
| --- | --- |
| 1 | Band events, legacy readings and sync cursors |
| 2 | Legacy FIT sources and provenance |
| 3 | Canonical observations, cursors, sources and provenance |
| 4 | Canonical FIT device metadata |
| 5 | Raw device metadata |
| 6 | Unmapped FIT fields |
| 7 | FIT decoder generations, generated observations and active-generation links |
| 8 | FIT review candidates and live-device metadata |
| 9 | Downloaded-file archive/reference inventory |
| 10 | Decoded FIT generation fields |
| 11 | Import runs, import errors and observation-status events |
| 12 | App settings |
| 13 | GPS position tracks |
| 14 | Observation rollups and thinning state |

For versions below 11, audit entries are absent by format. A data restore treats
that absence as an empty audit snapshot and clears current audit rows. For
versions below 13, the GPS entry is absent; the documented compatibility policy
is that restore preserves the current GPS store, while a complete reset removes
it. Settings-only never changes either SQL data or GPS tracks. These boundaries must
remain explicit in restore UI copy and tests.
