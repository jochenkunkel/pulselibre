# Datenaggregation (Issue #859)

Independent JVM calculation core for PulseLibre aggregation. No Android or database dependency.

This initial extraction provides a typed retention policy and deterministic gauge bucket
calculation for 5 min, 15 min, 1 h, 3 h, and local-day intervals, including DST day length.
The module is **not yet wired to production storage**. In particular, counter-specific
aggregation, SQL migration, persistence, backfill, verification, thinning, sleep/activity
exclusions, UI settings, and export integration remain required before enabling deletion.
Do not merge as a completed #859 implementation.
