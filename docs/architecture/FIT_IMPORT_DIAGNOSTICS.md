# Read-only FIT import diagnostics

The local diagnostics view (`DiagnosticsCollector` / `DiagnosticsFormat`) and the explicit, user-triggered
diagnostic export include aggregate counts for the durable FIT import journal and its correspondence with local
verified FIT originals and SQLite FIT outcome rows. The diagnostic is strictly read-only: it never opens the
journal through `FitImportQueue` (which would create lock files or directories), never starts or retries an import
worker, never runs reconciliation, restoration or downloads, and never changes journal or database contents.

## Contents

- Snapshot capture time and `quick_check` plus the existing fixed-whitelist table counts.
- Journal summary for readable `.job` files: counts for `PENDING`, `RUNNING`, `RETRY`, `FAILED`, `COMPLETE` and
  `INVALID`, total and maximum attempts, jobs with at least one attempt, and counts of corrupt/unreadable or unsafe
  job entries. Legacy journal entries are interpreted using the existing queue rules.
- Fixed, redacted error categories (for example missing/unsafe original, invalid file size, invalid FIT, I/O,
  SQLite, state/consistency, import error and a catch-all category). Raw error codes are never exported.
- Retry aggregates: due retries with the oldest overdue age, scheduled retries with the next remaining delay, and
  retries without a persisted retry time.
- Aggregate correspondence only: journal jobs with/without a local FIT original, originals without a journal job,
  `COMPLETE` jobs with/without a database FIT source, non-complete jobs whose source is already in the database,
  database FIT sources with/without an original or journal job, FIT provenance row count, and the count of
  provenance rows whose observation or source reference is missing.

## Unknown values and limits

Missing or unreadable journal/directories, failed SQLite reads and inconsistent schemas are displayed as
`unbekannt` instead of being reported as zero. If individual `.job` entries are corrupt or unreadable, their count
is shown and the remaining summaries describe only the readable jobs. FIT source hashes, sample IDs, filenames,
measurement values, device identifiers and account data are used only in memory for aggregate comparisons and are
never included in the UI or export.

The diagnostic describes the current local state only. It cannot prove that a displayed history counter such as
`240/241` means missing measurements, cannot reconstruct deleted or corrupt journal history, and cannot establish
complete device history. Hardware/device validation of these counters remains a separate step.
