# CIRQA local SQLite storage (current schema and target)

Stand: 2026-11-20. For the complete code-backed table/index/constraint inventory,
IST ERD, target ERD and migration assessment, see the
This page describes the local SQLite storage implementation. Current schema and
migrations in source code are authoritative.
`CirqaDatabase` uses Android `SQLiteOpenHelper`; no cloud or `INTERNET`
permission is involved.

## Current persisted stores

There are currently two physical databases; the target architecture is not yet
migrated:

- `cirqa_measurements.db`, schema version 6:
  `events(id, line_sha256 UNIQUE, received_at_utc, dashboard_time, kind,
  service, payload_json)` plus normalized `observations`, `sync_cursors`,
  `fit_sources`, `fit_observation_provenance`, `fit_device_metadata`,
  `raw_device_metadata`, and `fit_unmapped_fields`; it also has the
  `storage_migrations` copy marker.
  Indexes cover event service/time, kind/time, dashboard-time, observation time,
  FIT provenance, and metadata time. The metadata table contains only
  whitelisted FIT `device_info` fields; serial numbers and device indexes are
  excluded. `raw_device_metadata` indexes only verified Device XML by content
  hash and stores a local verification time, parser version, software-version
  text, mass-storage boolean and transfer-direction count. It excludes paths,
  filenames, XML identifiers and all opaque protobuf payloads.
  Raw observed event details remain JSON by design.
- `__PULSELIBRE_COMPAT_0__`, schema version 2:
  `readings(device_id, metric, measured_at_ms, value, unit, sample_id,
  received_at_ms)` with composite primary key
  `(device_id, metric, measured_at_ms, sample_id)`, plus
  `sync_cursors(device_id, last_committed_ms)`, `fit_sources`, and
  `fit_observation_provenance`. The provenance table has foreign keys to the
  source hash and exact readings composite key. The v1→v2 upgrade only creates
  tables/indexes; existing v1 readings and cursors remain unchanged.

The stores, observed source-file relationship, proposed normalized schema, and
additive no-delete migration stages are described in the
The storage layout and migration behavior are defined by the current database
implementation and migration tests.

## Writers, readers and retained legacy data

`CirqaLocalLog.append()/reading()` write realtime events to `events`. Dashboard,
statistics and JSONL/CSV exports read the canonical event database. CSV export
also includes canonical FIT history and imports rows from
`__PULSELIBRE_COMPAT_0__` as `legacy_record`; the legacy database is retained.
The reusable offline `CirqaFitBackfill` writes validated observations,
whitelisted FIT `device_info` fields, source SHA/file metadata, provenance, and
cursor atomically to the canonical database after the historical-copy check.
FIT codes are stored as codes, not asserted as a verified CIRQA identity or
current live state.

`HistoricalObservationRepository` is the schema-independent read API for
normalized historical rows. It accepts a half-open time window, optional metric
and device filters, and a bounded keyset page; records may include nullable
FIT-field provenance (legacy rows have no provenance). It first runs/verifies
the idempotent historical copy and does not delete or mutate source rows.
The science dashboard reads verified FIT series through this API and reads
band/live display series through its typed bounded projection query. The
projection query keeps numeric validity limits and status codes typed, performs
bucket COUNT/SUM/MIN/MAX in SQLite, and returns only bounded chart buckets and
flagged rows. The storage adapter adds the already selected gauge rollups by
their real count and sum; `ScienceSeriesLoader` applies source quality/time
labels and the dashboard view renders the result. This query does not claim one
durable snapshot across separate metric queries.

The former private `cirqa_overnight.jsonl` is removed on database open according
to the earlier explicit user decision. This is separate from the health-data
SQLite databases and user-triggered JSONL exports.

Verified FIT/raw files remain separate app-private originals, content-addressed
by SHA-256 and published atomically after integrity/size checks. The DB stores
FIT-source metadata keyed by hash, but original FIT/raw bytes are not included
in database backup archives.

## Backup, tests and limitations

Database backup format v6 serializes events, historical and canonical
observations/cursors, FIT-source metadata, field-level provenance, and canonical
FIT and whitelisted XML device metadata plus the unmapped FIT-field inventory
into checksummed JSONL entries. Restore accepts v1–v5 archives; older versions
omit later-added entries. The archive is not encrypted and excludes FIT/raw
original bytes. Restore validates checksums, record schemas and cross-references
before confirmation. Do not
manually copy a live SQLite main file without its journal.

GitHub full CI run 44417266709 passed the canonical write/backup v3 change.
After schema-v4 FIT metadata and paginated repository work, full GitHub CI run
44473008816 passed for PR #170 (`f40b20d`), including build/JVM/Python/lint,
instrumentation APK, and API-35 emulator tests. Local verification also passed
629/629 JVM, 68/68 API-35 emulator and 19/19 Python tests after adding the
paginated repository contract and schema-v5 raw-metadata coverage.

PR #178 (`1d057f1`) added schema v5 and backup v5 for the whitelisted raw XML
metadata. Full CI run [44479097091](https://github.com/jochenkunkel/pulselibre/actions/runs/44479097091)
passed, including API-35 emulator instrumentation; local build, lint, 629 JVM,
68 emulator and 19 Python tests also passed.

Schema-v6 `ensureHistoricalStoreCopied()` copies and verifies the old history
without deleting it. New FIT backfill writes target the canonical DB after this
copy; schema-v4 FIT metadata, schema-v5 raw XML metadata, and schema-v6 unmapped
FIT-field inventory are additive. Backup v6 includes both databases and
metadata/inventory entries and restores older v1–v5 archives. The copy marker's
fast path compares counts, not a content fingerprint; see the audit for this
same-count-change limitation. Remaining: physical retirement of the old DB after a verified
transition, dashboard consumer integration with `HistoricalObservationRepository`,
broader migration/restore fixtures, provenance recovery for old FIT rows, and
original-file backup/retention policy.
