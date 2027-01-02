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
    internal fun protectedGpsIntervals(context: Context): List<Pair<Long, Long>> =
        de.pulselibre.positiontracking.PositionTrackStore(context).use { store ->
            store.sessions().map { it.startMs to (it.endMs ?: Long.MAX_VALUE) }
        }

    internal fun protectedLiveActivityIntervals(context: Context, db: SQLiteDatabase,
                                                zone: ZoneId, nowMs: Long): List<Pair<Long, Long>> {
        val intervals = LiveRetentionProtection.fromDatabase(db, protectedGpsIntervals(context), zone).toMutableList()
        val activityPrefs = context.getSharedPreferences(BandActivityStore.PREFS, Context.MODE_PRIVATE)
        if (BandActivityStore.isActiveNow(context, nowMs)) {
            intervals += BandActivityStore.atMs(activityPrefs) to Long.MAX_VALUE
        }
        return intervals
    }
    private const val CHECKPOINT = "aggregation_backfill_state"

    // Keep progress with the database, not with the installation's preferences.
    // Triggers rewind the checkpoint on historical inserts, corrections and deletes.
    private fun ensureCheckpoint(db: SQLiteDatabase, live: Boolean) {
        val CHECKPOINT = if (live) "aggregation_backfill_state_live" else AggregationMaintenance.CHECKPOINT
        val source = if (live) "unified_measurements" else "observations"
        val prefix = if (live) "aggregation_backfill_live" else "aggregation_backfill"
        db.execSQL("CREATE TABLE IF NOT EXISTS $CHECKPOINT (id INTEGER PRIMARY KEY CHECK(id=1), policy TEXT NOT NULL, next_ms INTEGER NOT NULL, dirty_ms INTEGER)")
        for ((event, time) in listOf("INSERT" to "NEW.measured_at_ms", "DELETE" to "OLD.measured_at_ms",
            "UPDATE" to "MIN(OLD.measured_at_ms, NEW.measured_at_ms)")) {
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS ${prefix}_${event.lowercase()}_dirty
                AFTER $event ON $source BEGIN
                UPDATE $CHECKPOINT SET dirty_ms = MIN(COALESCE(dirty_ms, $time), $time)
                WHERE id=1 AND $time < next_ms; END""")
        }
    }

    fun resetCheckpoint(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS aggregation_retention_scan")
        for (event in listOf("insert", "delete", "update")) {
            db.execSQL("DROP TRIGGER IF EXISTS aggregation_backfill_${event}_dirty")
            db.execSQL("DROP TRIGGER IF EXISTS aggregation_backfill_live_${event}_dirty")
        }
        db.execSQL("DROP TABLE IF EXISTS $CHECKPOINT")
        db.execSQL("DROP TABLE IF EXISTS aggregation_backfill_state_live")
    }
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
        val cutoff = de.pulselibre.datenaggregation.RetentionPolicy.calendarCutoffMs(nowMs, rawDays, zone)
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
     * the database and advanced only in the same transaction as a complete
     * local day has been successfully committed. A single invocation processes
     * at most one day, keeping FIT imports responsive.
     *
     * The caller must hold the database writer gate. This method does not
     * delete raw readings or alter the legacy thinning cutoff.
     */
    fun backfillOneDay(context: Context, db: SQLiteDatabase, zone: ZoneId,
                       nowMs: Long = System.currentTimeMillis(), live: Boolean = false
    ): FineObservationRollups.BackfillDayResult? {
        val settings = AggregationPreferences.read(context)
        val tiers = settings.tiers.filter { (tier, rule) ->
            rule.enabled && (tier == de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES ||
                tier == de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES)
        }.keys
        if (tiers.isEmpty()) return null
        val CHECKPOINT = if (live) "aggregation_backfill_state_live" else AggregationMaintenance.CHECKPOINT
        val cutoff = if (live) LiveRollups.liveCutoff(db) else ObservationRollups.rawCutoff(db)
        val earliest = db.rawQuery(
            if (live) "SELECT MIN(measured_at_ms) FROM unified_measurements WHERE origin='live'"
            else "SELECT MIN(measured_at_ms) FROM observations", null
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) return null
            cursor.getLong(0)
        }
        // A finite tier never needs a replay of already expired raw history.
        // Include the boundary day because a bucket can end after the cutoff.
        val horizon = tiers.minOf { tier ->
            settings.tiers.getValue(tier).keepFor?.let { nowMs - it.toMillis() } ?: 0L
        }
        val firstDay = java.time.Instant.ofEpochMilli(maxOf(earliest, cutoff, horizon, 0L))
            .atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val policy = zone.id + ":v3:" + tiers.sortedBy { it.minutes }.joinToString(",") {
            "${it.minutes}:${settings.tiers.getValue(it).keepFor?.toDays() ?: 0L}"
        }
        val end = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
            .toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        var committedResult = FineObservationRollups.BackfillDayResult(0, 0L, false)
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
        db.beginTransaction()
        try {
            ensureCheckpoint(db, live)
            val saved = db.rawQuery("SELECT next_ms, dirty_ms FROM $CHECKPOINT WHERE id=1 AND policy=?", arrayOf(policy)).use { c ->
                if (!c.moveToFirst()) firstDay else if (c.isNull(1)) c.getLong(0) else minOf(c.getLong(0), c.getLong(1))
            }
            val savedDay = java.time.Instant.ofEpochMilli(maxOf(saved, firstDay)).atZone(zone)
                .toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
            val start = maxOf(firstDay, savedDay)
            val nextDay = java.time.Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
                .plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val active = tiers.filter { tier ->
                settings.tiers.getValue(tier).keepFor?.let { nextDay > nowMs - it.toMillis() } ?: true
            }.toSet()
            val result = if (start >= end) FineObservationRollups.BackfillDayResult(0, start, true)
                else FineObservationRollups.backfillDay(db, zone, start, end, active, live)
            db.execSQL("INSERT OR REPLACE INTO $CHECKPOINT(id,policy,next_ms,dirty_ms) VALUES(1,?,?,NULL)",
                arrayOf<Any>(policy, result.nextDayStartMs))
            db.setTransactionSuccessful()
            committedResult = result
        } finally { db.endTransaction() }
        }
        if (committedResult.bucketsWritten > 0 && !db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        return committedResult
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

    /**
     * Bounded, fail-closed raw retention for verified FIT all-day monitoring
     * rows and dedicated resting-pulse summaries. The transaction is enabled
     * by explicit project approval; activity-file, sleep, unknown, and live
     * series remain excluded.
     * Tests also exercise it against isolated databases. The caller must hold
     * the restore-aware writer lease; this never advances a global cutoff.
     */
    fun applySelectiveRetention(db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
                                settings: AggregationPreferences.Settings, maxDays: Int = 4): Int {
        return applySelectiveRetentionWithReport(db, zone, nowMs, settings, maxDays).deleted
    }

    data class SelectiveRetentionReport(
        val deleted: Int,
        val examinedDays: Int,
        val skippedDays: Int,
        val blockers: Map<String, Int>
    )

    /** Same bounded deletion path with non-sensitive counters for the maintenance status UI. */
    fun applySelectiveRetentionWithReport(db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
                                          settings: AggregationPreferences.Settings, maxDays: Int = 4,
                                          protectedIntervals: List<Pair<Long, Long>> = emptyList()): SelectiveRetentionReport {
        require(maxDays in 1..16)
        // Expired fine buckets are not part of the configured replacement set.
        // Prune them through their own raw/parent verification before the stricter
        // whole-day proof checks that every remaining enabled tier is represented.
        FineObservationRollups.pruneExpired(db, nowMs, settings.tiers)
        if (settings.rawDays == 0) return SelectiveRetentionReport(0, 0, 0, emptyMap())
        val cutoff = de.pulselibre.datenaggregation.RetentionPolicy.calendarCutoffMs(nowMs, settings.rawDays, zone)
        val effectiveProtected = try {
            (protectedIntervals + LiveRetentionProtection.fromDatabase(db, protectedIntervals, zone, nowMs)).distinct()
        } catch (_: Exception) {
            protectedIntervals
        }
        val metricSql = FitSelectiveRetention.METRICS.joinToString(",") { "'${it.replace("'", "''")}'" }
        val series = db.rawQuery("SELECT DISTINCT device_id,metric,unit FROM observations WHERE metric IN ($metricSql) ORDER BY device_id,metric,unit", null).use { c ->
            buildList { while (c.moveToNext()) add(FitSelectiveRetention.Series(c.getString(0),c.getString(1),c.getString(2))) }
        }
        // Rotate through series and days, so a permanently protected activity day cannot starve later days.
        db.execSQL("CREATE TABLE IF NOT EXISTS aggregation_retention_scan (id INTEGER PRIMARY KEY CHECK(id=1), series_index INTEGER NOT NULL, next_ms INTEGER NOT NULL)")
        val checkpoint = db.rawQuery("SELECT series_index,next_ms FROM aggregation_retention_scan WHERE id=1", null).use {
            if (it.moveToFirst()) it.getInt(0) to it.getLong(1) else 0 to 0L
        }
        var removed = 0
        var examined = 0
        var skipped = 0
        val blockers = linkedMapOf<String, Int>()
        var index = checkpoint.first.coerceAtLeast(0)
        var next = checkpoint.second.coerceAtLeast(0L)
        if (index >= series.size) { index = 0; next = 0L }
        while (index < series.size && examined < maxDays) {
            val item = series[index]
            while (examined < maxDays) {
                val earliest = db.rawQuery("SELECT MIN(measured_at_ms) FROM observations WHERE device_id=? AND metric=? AND unit=? AND measured_at_ms>=? AND measured_at_ms<?",
                    arrayOf(item.device,item.metric,item.unit,next.toString(),cutoff.toString())).use { c -> if(c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null } ?: break
                val (dayStart,dayEnd) = de.pulselibre.datenaggregation.AggregationEngine.bounds(
                    java.time.Instant.ofEpochMilli(earliest),de.pulselibre.datenaggregation.Resolution.DAY,zone)
                val start=dayStart.toEpochMilli(); val end=dayEnd.toEpochMilli()
                if (end > cutoff) break
                val result = if (effectiveProtected.any { (a,b) -> a < end && b >= start })
                    FitSelectiveRetention.Outcome(0,"protected activity window")
                else FitSelectiveRetention.compactDay(db,item,start,end,nowMs,zone,settings,authorized=true)
                next = end
                if (result.deleted <= 0) {
                    result.blocker?.let { blockers[it] = (blockers[it] ?: 0) + 1 }
                    examined++; skipped++
                    continue
                }
                removed += result.deleted
                examined++
            }
            if (examined < maxDays) { index++; next = 0L }
        }
        if (index >= series.size) { index = 0; next = 0L }
        db.execSQL("INSERT OR REPLACE INTO aggregation_retention_scan(id,series_index,next_ms) VALUES(1,?,?)", arrayOf<Any>(index,next))
        if (removed > 0 && !db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        return SelectiveRetentionReport(removed, examined, skipped, blockers)
    }

    data class SelectiveRetentionBatchReport(val report: SelectiveRetentionReport, val pending: Boolean)

    /**
     * Bounded multi-batch selective retention. Each call keeps the per-run work limit and
     * checkpoint; only deletion progress allows another batch, so permanently protected
     * days cannot create an endless maintenance loop.
     */
    fun applySelectiveRetentionBatch(db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
                                     settings: AggregationPreferences.Settings,
                                     maxDaysPerCall: Int = 8, maxCalls: Int = 4,
                                     protectedIntervals: List<Pair<Long, Long>> = emptyList()): SelectiveRetentionBatchReport {
        require(maxDaysPerCall in 1..16 && maxCalls in 1..16)
        var deleted = 0; var examined = 0; var skipped = 0
        val blockers = linkedMapOf<String, Int>()
        var pending = false
        repeat(maxCalls) { round ->
            val report = applySelectiveRetentionWithReport(db, zone, nowMs, settings, maxDaysPerCall, protectedIntervals)
            deleted += report.deleted
            examined += report.examinedDays
            skipped += report.skippedDays
            report.blockers.forEach { (k, v) -> blockers[k] = (blockers[k] ?: 0) + v }
            if (report.deleted <= 0) return SelectiveRetentionBatchReport(
                SelectiveRetentionReport(deleted, examined, skipped, blockers), false
            )
            if (round == maxCalls - 1) pending = true
        }
        return SelectiveRetentionBatchReport(SelectiveRetentionReport(deleted, examined, skipped, blockers), pending)
    }

    data class BackfillPassResult(val written: Int, val finished: Boolean, val yielded: Boolean = false)

    /** Test-only probe invoked strictly after a day transaction has committed and before the next day starts. */
    @Volatile internal var afterBackfillDayCommitForTest: ((Long) -> Unit)? = null

    /** Bounded startup pass; release the transaction between days so another writer can proceed. */
    fun runHistoricalPassDetailed(context: Context, db: SQLiteDatabase, zone: ZoneId,
                                  nowMs: Long = System.currentTimeMillis(), live: Boolean = false,
                                  maxDays: Int = 16,
                                  yieldRequested: () -> Boolean = { DashboardWorkerWatch.maintenanceShouldYield() },
                                  cancelled: () -> Boolean = { false }): BackfillPassResult {
        require(maxDays in 1..32)
        var written = 0
        repeat(maxDays) {
            if (cancelled()) return BackfillPassResult(written, false)
            if (yieldRequested()) {
                // Only called before a day starts, never inside backfillOneDay's transaction.
                DashboardWorkerWatch.markMaintenanceYielded()
                return BackfillPassResult(written, false, yielded = true)
            }
            val result = backfillOneDay(context, db, zone, nowMs, live)
                ?: return BackfillPassResult(written, true)
            written += result.bucketsWritten
            afterBackfillDayCommitForTest?.invoke(result.nextDayStartMs)
            if (result.finished) return BackfillPassResult(written, true)
        }
        return BackfillPassResult(written, false)
    }

    fun runHistoricalPass(context: Context, db: SQLiteDatabase, zone: ZoneId,
                          nowMs: Long = System.currentTimeMillis(), live: Boolean = false,
                          maxDays: Int = 16, cancelled: () -> Boolean = { false }): Int =
        runHistoricalPassDetailed(context, db, zone, nowMs, live, maxDays, cancelled = cancelled).written

    /** Policy-aware live raw retention: passes the full configured tier contract so fine/coarse gaps block deletion. */
    fun applyLiveRetentionWithReport(context: Context, db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
                                     settings: AggregationPreferences.Settings): LiveRollups.LiveRetentionReport =
        LiveRollups.thinWithReport(db, zone, nowMs,
            ObservationRollups.Retention(settings.rawDays, 0, 0),
            protectedLiveActivityIntervals(context, db, zone, nowMs),
            policy = settings.tiers)

    data class PostSyncOutcome(val pendingBackfill: Boolean, val failed: Boolean)

    /** Blocking body shared by [scheduleAfterSync] and the durable follow-up worker. */
    internal fun runPostSyncMaintenance(context: Context): PostSyncOutcome {
        val app = context.applicationContext
        var pending = false
        var failed = false
        AggregationMaintenanceDiagnostics.start(app)
        DashboardWorkerWatch.maintenanceStage = "post-sync-aggregation"
        try {
            CirqaDatabase(app).use { database ->
                val zone = ZoneId.systemDefault()
                val now = System.currentTimeMillis()
                val settings = AggregationPreferences.read(app)
                val db = database.writableDatabase
                FineObservationRollups.refreshRecent(db, zone, now, settings)
                val fitPass = runHistoricalPassDetailed(app, db, zone, now) {
                    Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                }
                pending = pending || !fitPass.finished
                if (!fitPass.yielded) {
                    if (!RestoreQuiescenceGate.isExclusive())
                        ObservationRollups.update(db, zone, now, settings.enabledCoarseHours(), settings.coarseKeepMs()) {
                            Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                        }
                    if (!RestoreQuiescenceGate.isExclusive()) {
                        val sleepRowsRemoved = SleepPhaseRetention.apply(db, zone, now, settings.sleepDays)
                        if (sleepRowsRemoved > 0) SleepStageInvalidation.invalidate()
                        val protected = protectedLiveActivityIntervals(app, db, zone, now)
                        val batch = applySelectiveRetentionBatch(db, zone, now, settings,
                            protectedIntervals = protected)
                        AggregationMaintenanceDiagnostics.recordSelectiveRetention(app, batch.report)
                        pending = pending || batch.pending
                        if (!RestoreQuiescenceGate.isExclusive()) {
                            // Fresh/restored databases may not have opened the live projection yet.
                            UnifiedMeasurements(db).refresh()
                            FineObservationRollups.refreshRecent(db, zone, now, settings, live = true)
                            val livePass = runHistoricalPassDetailed(app, db, zone, now, live = true) {
                                Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                            }
                            pending = pending || !livePass.finished
                            if (!livePass.yielded) {
                                FineObservationRollups.pruneExpired(db, now, settings.tiers, live = true)
                                LiveRollups.update(db, zone, now, settings.enabledCoarseHours(), settings.coarseKeepMs()) {
                                    Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                                }
                                val liveReport = applyLiveRetentionWithReport(app, db, zone, now, settings)
                                AggregationMaintenanceDiagnostics.recordLiveRetention(app, liveReport)
                                ObservationRollups.pruneExpired(db, now, settings, live = true)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            failed = true
            AggregationMaintenanceDiagnostics.recordFailure(app, "post-sync-aggregation", e)
        } finally {
            AggregationMaintenanceDiagnostics.recordBackfillPending(app, pending)
            AggregationMaintenanceDiagnostics.finish(app)
        }
        return PostSyncOutcome(pending || failed, failed)
    }

    /** Coalesce terminal sync work with the existing restore-aware maintenance worker. */
    internal fun scheduleAfterSync(context: Context) {
        val app = context.applicationContext
        DashboardWorkerWatch.runMaintenanceOnce("after-sync") {
            val outcome = runPostSyncMaintenance(app)
            if (outcome.pendingBackfill && !outcome.failed && !RestoreQuiescenceGate.isExclusive()) {
                AggregationMaintenanceWork.enqueue(app, 2_000L)
            }
        }
    }
}
