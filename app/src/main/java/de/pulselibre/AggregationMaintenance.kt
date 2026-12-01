package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.time.ZoneId

/**
 * #859 entry point for scheduled FIT aggregation maintenance.
 *
 * The caller must acquire the same exclusive writer gate as FIT import and
 * backup/restore before invoking this operation. This adapter does not perform
 * raw deletion; it is safe to use while #844 revises restore orchestration.
 */
object AggregationMaintenance {
    data class Result(val fineBucketsWritten: Int, val rawRowsDeleted: Int = 0)

    /**
     * Non-destructive preflight for raw retention. A successful coarse
     * aggregate alone is not permission to delete source FIT observations:
     * their activity/sleep ownership and generation provenance must also be
     * preserved. This reports the pending work without advancing cutoffs.
     */
    data class RawRetentionPreflight(
        val cutoffMs: Long,
        val candidateRows: Long,
        val missingDayCoverage: Long,
        val fitProvenanceRows: Long = 0,
        val generationRows: Long = 0,
        val verifiedDayCoverage: Boolean = false,
        val protectedCandidateRows: Long = 0,
        val unprotectedCandidateRows: Long = 0,
        val uncoveredUnprotectedRows: Long = 0,
        val canDelete: Boolean = false
    )

    fun inspectRawRetention(db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
                            rawDays: Int): RawRetentionPreflight {
        require(rawDays >= 0)
        ObservationRollups.ensureSchema(db)
        if (rawDays == 0) return RawRetentionPreflight(0L, 0L, 0L)
        // Retention is measured in local calendar days. Subtracting fixed
        // 24-hour durations moves the boundary by one hour across DST and
        // can incorrectly include a day that is not yet due for retention.
        val cutoff = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
            .toLocalDate().minusDays(rawDays.toLong())
            .atStartOfDay(zone).toInstant().toEpochMilli()
        val currentCutoff = ObservationRollups.rawCutoff(db)
        if (cutoff <= currentCutoff) {
            return RawRetentionPreflight(cutoff, 0L, 0L)
        }
        val rangeArgs = arrayOf(currentCutoff.toString(), cutoff.toString())
        val metrics = ObservationRollups.KINDS.keys.joinToString(",") { "'$it'" }
        val candidates = db.rawQuery(
            "SELECT COUNT(*) FROM observations WHERE metric IN ($metrics) AND measured_at_ms >= ? AND measured_at_ms < ?",
            rangeArgs).use { it.moveToFirst(); it.getLong(0) }
        val missing = db.rawQuery("""SELECT COUNT(*) FROM observations o
            WHERE o.metric IN ($metrics) AND o.measured_at_ms >= ? AND o.measured_at_ms < ?
            AND NOT EXISTS (SELECT 1 FROM ${ObservationRollups.TABLE} r
                WHERE r.tier_hours = 24 AND r.device_id = o.device_id
                AND r.metric = o.metric AND r.unit = o.unit
                AND o.measured_at_ms >= r.bucket_start_ms
                AND o.measured_at_ms < r.bucket_end_ms)""",
            rangeArgs).use { it.moveToFirst(); it.getLong(0) }
        // FIT provenance and decoder generations are not disposable caches:
        // these counts expose how many source records need protection.
        val provenance = db.rawQuery("""SELECT COUNT(*) FROM fit_observation_provenance
            WHERE metric IN ($metrics) AND measured_at_ms >= ? AND measured_at_ms < ?""",
            rangeArgs).use { it.moveToFirst(); it.getLong(0) }
        val generations = db.rawQuery("""SELECT COUNT(*) FROM fit_generation_observations
            WHERE metric IN ($metrics) AND measured_at_ms >= ? AND measured_at_ms < ?""",
            rangeArgs).use { it.moveToFirst(); it.getLong(0) }
        // A row referenced by FIT provenance or decoder generations must not
        // be treated as an ordinary disposable measurement. Count unique
        // protected candidates, rather than adding the two source counts
        // (which would double-count measurements represented in both).
        val protected = db.rawQuery("""SELECT COUNT(*) FROM observations o
            WHERE o.metric IN ($metrics)
              AND o.measured_at_ms >= ? AND o.measured_at_ms < ?
              AND (EXISTS (SELECT 1 FROM fit_observation_provenance p
                  WHERE p.device_id = o.device_id AND p.metric = o.metric
                    AND p.measured_at_ms = o.measured_at_ms AND p.sample_id = o.sample_id)
                OR EXISTS (SELECT 1 FROM fit_generation_observations g
                  WHERE g.device_id = o.device_id AND g.metric = o.metric
                    AND g.measured_at_ms = o.measured_at_ms AND g.sample_id = o.sample_id))""",
            rangeArgs).use { it.moveToFirst(); it.getLong(0) }
        // Coverage must be checked for the exact non-provenance candidates,
        // not inferred from a global bucket count. This remains diagnostic:
        // non-FIT readings can still belong to an activity or sleep interval.
        val uncoveredUnprotected = db.rawQuery("""SELECT COUNT(*) FROM observations o
            WHERE o.metric IN ($metrics)
              AND o.measured_at_ms >= ? AND o.measured_at_ms < ?
              AND NOT EXISTS (SELECT 1 FROM fit_observation_provenance p
                  WHERE p.device_id = o.device_id AND p.metric = o.metric
                    AND p.measured_at_ms = o.measured_at_ms AND p.sample_id = o.sample_id)
              AND NOT EXISTS (SELECT 1 FROM fit_generation_observations g
                  WHERE g.device_id = o.device_id AND g.metric = o.metric
                    AND g.measured_at_ms = o.measured_at_ms AND g.sample_id = o.sample_id)
              AND NOT EXISTS (SELECT 1 FROM ${ObservationRollups.TABLE} r
                  WHERE r.tier_hours = 24 AND r.device_id = o.device_id
                    AND r.metric = o.metric AND r.unit = o.unit
                    AND o.measured_at_ms >= r.bucket_start_ms
                    AND o.measured_at_ms < r.bucket_end_ms)""",
            rangeArgs).use { it.moveToFirst(); it.getLong(0) }
        // Fail closed until activity/sleep ownership and FIT provenance can
        // be verified for every candidate, not merely aggregate coverage.
        // Verify all relevant completed daily buckets, including aggregates
        // before the proposed cutoff. Existing partial/legacy thinned periods
        // are excluded by the current raw cutoff.
        val verified = missing == 0L &&
            ObservationRollups.verify(
                db, zone, fromMs = currentCutoff, toMs = cutoff
            ).isEmpty()
        return RawRetentionPreflight(
            cutoff, candidates, missing, provenance, generations,
            verifiedDayCoverage = verified,
            protectedCandidateRows = protected,
            unprotectedCandidateRows = candidates - protected,
            uncoveredUnprotectedRows = uncoveredUnprotected
        )
    }

    /**
     * Resumable historical fine-tier backfill. The checkpoint is stored in
     * the existing aggregation preferences and advanced only after a complete
     * local day has been successfully committed. A single invocation processes
     * at most one day, keeping FIT imports responsive.
     *
     * The caller must hold the database writer gate. This method does not
     * delete raw readings or alter the legacy thinning cutoff.
     */
    fun backfillOneDay(context: Context, db: SQLiteDatabase, zone: ZoneId,
                       nowMs: Long = System.currentTimeMillis()
    ): FineObservationRollups.BackfillDayResult? {
        val settings = AggregationPreferences.read(context)
        val tiers = settings.tiers.filter { (tier, rule) ->
            rule.enabled && (tier == de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES ||
                tier == de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES)
        }.keys
        if (tiers.isEmpty()) return null
        val preferences = context.getSharedPreferences("aggregation_859_backfill", Context.MODE_PRIVATE)
        val cutoff = ObservationRollups.rawCutoff(db)
        val earliest = db.rawQuery(
            "SELECT MIN(measured_at_ms) FROM observations", null
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) return null
            cursor.getLong(0)
        }
        val firstDay = java.time.Instant.ofEpochMilli(maxOf(earliest, cutoff))
            .atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val saved = preferences.getLong("next_day_start_ms", -1L)
        val start = if (saved < firstDay) firstDay else saved
        val end = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
            .toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        if (start >= end) return FineObservationRollups.BackfillDayResult(0, start, true)
        val result = FineObservationRollups.backfillDay(db, zone, start, end, tiers)
        if (!preferences.edit().putLong("next_day_start_ms", result.nextDayStartMs).commit()) {
            throw IllegalStateException("Could not persist aggregation backfill checkpoint")
        }
        return result
    }

    fun runAfterImport(
        context: Context,
        db: SQLiteDatabase,
        zone: ZoneId,
        nowMs: Long = System.currentTimeMillis()
    ): Result {
        val settings = AggregationPreferences.read(context)
        val written = FineObservationRollups.refreshRecent(db, zone, nowMs, settings)
        // Advance the historical backfill by one complete day per successful
        // import. Its checkpoint survives process restarts and prevents a
        // full-history replay on every FIT commit.
        val historical = backfillOneDay(context, db, zone, nowMs)
        return Result(fineBucketsWritten = written + (historical?.bucketsWritten ?: 0))
    }
}
