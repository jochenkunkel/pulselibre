package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.datenaggregation.AggregationEngine
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.Retention
import de.pulselibre.datenaggregation.Sample
import java.time.Instant
import java.time.ZoneId

/**
 * #859 additive 5m/15m FIT aggregation adapter.
 *
 * Never deletes source observations. The new table is separate from the #810
 * 1h/3h/day table and its backup format, so legacy restore is unaffected.
 * Only metrics explicitly allowed by ObservationRollups are aggregated.
 * Recomputes a completed local day atomically for late/reimported samples.
 */
object FineObservationRollups {
    const val TABLE = "observation_fine_rollups"
    const val LIVE_TABLE = "live_fine_rollups"
    private const val VERSION = 1

    fun ensureSchema(db: SQLiteDatabase, live: Boolean = false) {
        if (!live) FitRetentionLedger.ensureSchema(db)
        val TABLE = if (live) LIVE_TABLE else FineObservationRollups.TABLE
        if (db.hasUserTable(TABLE) && db.hasUserIndex("${TABLE}_time")) return
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                tier_minutes INTEGER NOT NULL CHECK(tier_minutes IN (5, 15)),
                bucket_start_ms INTEGER NOT NULL, bucket_end_ms INTEGER NOT NULL,
                value_count INTEGER NOT NULL CHECK(value_count > 0),
                value_sum REAL NOT NULL, value_min REAL NOT NULL, value_max REAL NOT NULL,
                last_ms INTEGER NOT NULL, last_value REAL NOT NULL,
                aggregation_version INTEGER NOT NULL,
                PRIMARY KEY(device_id, metric, unit, tier_minutes, bucket_start_ms)
            )""")
            db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_time ON $TABLE(tier_minutes, bucket_start_ms)")
        }
    }

    /**
     * Incrementally refresh the completed portion of the current local day
     * and recent days to incorporate delayed FIT imports.
     *
     * Safe for legacy databases: this only creates/updates the fine table.
     * Raw thinning remains deliberately outside this operation.
     */
    fun refreshRecent(db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
                      settings: AggregationPreferences.Settings, live: Boolean = false): Int {
        val tiers = settings.tiers.filter { (tier, rule) ->
            rule.enabled && (tier == Resolution.FIVE_MINUTES || tier == Resolution.FIFTEEN_MINUTES)
        }.keys
        if (tiers.isEmpty()) {
            // A disabled tier is retained, not silently deleted.
            return 0
        }
        // Recompute only the latest two local days on routine syncs. A
        // 30-day scan on every FIT commit is quadratic over a long import
        // session and can block the exclusive database writer for minutes.
        // Historical backfill must be a separate bounded, resumable job.
        // Retention settings do not imply that every import replays the
        // entire retention horizon.
        val days = 2L
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val from = today.minusDays(days).atStartOfDay(zone).toInstant().toEpochMilli()
        // Never rebuild a period whose raw source has already been thinned.
        // Otherwise DELETE + replay would silently erase its only fine copy.
        val rawCutoff = if (live) LiveRollups.liveCutoff(db) else ObservationRollups.rawCutoff(db)
        // The replay checks each tier's actual local boundaries separately.
        val safeFrom = maxOf(from, rawCutoff)
        if (safeFrom >= nowMs) return 0
        val updated = recompute(db, zone, safeFrom, nowMs, nowMs, tiers, live)
        // Do not expire the only surviving copy of a thinned period. Until
        // all coarse tiers and restore paths have been independently audited,
        // automatic fine-tier deletion is fail-closed as well.
        return updated
    }

    /**
     * Bounded historical backfill: processes exactly one complete local
     * calendar day per invocation, never an unbounded history scan.
     *
     * The caller persists [nextDayStartMs] as its checkpoint only after this
     * call succeeds, and invokes the next day under the database writer gate.
     * Raw source older than the legacy thinning cutoff is deliberately skipped.
     * This operation is additive and never deletes source observations.
     */
    data class BackfillDayResult(
        val bucketsWritten: Int,
        val nextDayStartMs: Long,
        val finished: Boolean
    )

    fun backfillDay(db: SQLiteDatabase, zone: ZoneId, dayStartMs: Long,
                    throughMs: Long, tiers: Set<Resolution> = setOf(
                        Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES
                    ), live: Boolean = false): BackfillDayResult {
        require(dayStartMs >= 0L && throughMs >= dayStartMs)
        require(tiers.all {
            it == Resolution.FIVE_MINUTES || it == Resolution.FIFTEEN_MINUTES
        })
        val day = Instant.ofEpochMilli(dayStartMs).atZone(zone).toLocalDate()
        val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
        require(start == dayStartMs) {
            "Backfill checkpoint must be a local calendar-day boundary"
        }
        val next = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        if (next > throughMs) {
            return BackfillDayResult(0, dayStartMs, true)
        }
        // Skip incomplete buckets, not the entire partially thinned day.
        val cutoff = if (live) LiveRollups.liveCutoff(db) else ObservationRollups.rawCutoff(db)
        val safeStart = maxOf(start, cutoff)
        val written = if (safeStart >= next || tiers.isEmpty()) 0 else
            recompute(db, zone, safeStart, next, next, tiers, live)
        return BackfillDayResult(written, next, next >= throughMs)
    }

    /**
     * Read persisted fine buckets for chart/export consumers. The caller must
     * interpret cumulative counters via lastValue rather than mean.
     */
    data class StoredBucket(
        val deviceId: String, val metric: String, val unit: String,
        val resolutionMinutes: Int, val startMs: Long, val endMs: Long,
        val count: Long, val sum: Double, val minimum: Double,
        val maximum: Double, val lastMs: Long, val lastValue: Double
    )

    fun read(db: SQLiteDatabase, fromMs: Long, toMs: Long,
             resolution: Resolution, live: Boolean = false): List<StoredBucket> {
        require(resolution == Resolution.FIVE_MINUTES || resolution == Resolution.FIFTEEN_MINUTES)
        require(toMs >= fromMs)
        ensureSchema(db, live)
        val TABLE = if (live) LIVE_TABLE else FineObservationRollups.TABLE
        val rows = mutableListOf<StoredBucket>()
        db.rawQuery("""SELECT device_id,metric,unit,tier_minutes,bucket_start_ms,
            bucket_end_ms,value_count,value_sum,value_min,value_max,last_ms,last_value
            FROM $TABLE WHERE tier_minutes = ? AND bucket_start_ms >= ?
            AND bucket_start_ms < ? ORDER BY bucket_start_ms,device_id,metric,unit""",
            arrayOf(resolution.minutes.toString(), fromMs.toString(), toMs.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                rows += StoredBucket(
                    cursor.getString(0), cursor.getString(1), cursor.getString(2),
                    cursor.getInt(3), cursor.getLong(4), cursor.getLong(5),
                    cursor.getLong(6), cursor.getDouble(7), cursor.getDouble(8),
                    cursor.getDouble(9), cursor.getLong(10), cursor.getDouble(11))
            }
        }
        return rows
    }

    /** Convert the persisted fine tier to the common chart/export representation. */
    internal fun displayRows(db: SQLiteDatabase, fromMs: Long, toMs: Long,
                             live: Boolean = false, cancellation: android.os.CancellationSignal? = null): List<ObservationRollups.Rollup> {
        cancellation?.throwIfCanceled()
        ensureSchema(db, live)
        return readDisplayRows(db, fromMs, toMs, live, cancellation)
    }

    /** Read from an already initialized schema. */
    internal fun readDisplayRows(db: SQLiteDatabase, fromMs: Long, toMs: Long,
                                 live: Boolean, cancellation: android.os.CancellationSignal?): List<ObservationRollups.Rollup> {
        val source = if (live) LIVE_TABLE else TABLE
        return db.rawQuery("""SELECT device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
            value_count,value_sum,value_min,value_max,last_ms,last_value FROM $source
            WHERE bucket_end_ms>? AND bucket_start_ms<?""", arrayOf(fromMs.toString(), toMs.toString()), cancellation).use { c ->
            buildList { while (c.moveToNext()) { cancellation?.throwIfCanceled(); add(ObservationRollups.Rollup(
                c.getString(0), c.getString(1), c.getString(2), 0, c.getLong(4), c.getLong(5),
                c.getLong(6), c.getDouble(7), c.getDouble(8), c.getDouble(9), c.getLong(4),
                c.getLong(10), c.getDouble(11), c.getInt(3))) } }
        }.also { cancellation?.throwIfCanceled() }
    }

    /**
     * Remove expired fine aggregates independently of other tiers.
     * Disabled tiers are not generated by the scheduler; their existing data
     * is preserved until the user explicitly confirms a destructive cleanup.
     * This method never touches original observations or activity records.
     */
    fun pruneExpired(db: SQLiteDatabase, nowMs: Long,
                     retention: Map<Resolution, de.pulselibre.datenaggregation.Retention>, live: Boolean = false): Int {
        ensureSchema(db, live)
        val source = if (live) "unified_measurements" else "observations"
        val target = if (live) LIVE_TABLE else TABLE
        // A fine bucket may be pruned from raw verification, or from a fully
        // verified longer-lived parent tier after its raw source was compacted.
        val hasRawTable = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(source))
            .use { it.moveToFirst() }
        if (!hasRawTable) return 0
        var removed = 0
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
        db.beginTransaction()
        try {
            val rawCutoff = if (live) LiveRollups.liveCutoff(db) else ObservationRollups.rawCutoff(db)
            for ((tier, rule) in retention) {
                if (!rule.enabled || tier !in setOf(Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES)) continue
                val keep = rule.keepFor ?: continue
                val until = nowMs - keep.toMillis()
                val candidates = read(db, 0, maxOf(0, until), tier, live)
                for (bucket in candidates) {
                    if (bucket.endMs > until) continue
                    // HRV is derived from RR windows rather than raw gauge rows; preserve it
                    // until its window provenance can be verified independently.
                    if (live && bucket.metric !in LiveRollups.KINDS) continue
                    val origin = if (live) " AND origin='live'" else ""
                    val sampleColumn = if (live) ",sample_id" else ""
                    var rawEventsPresent = true
                    val samples = db.rawQuery("""SELECT measured_at_ms,value$sampleColumn FROM $source
                        WHERE device_id=? AND metric=? AND unit=? AND measured_at_ms>=? AND measured_at_ms<?$origin""",
                        arrayOf(bucket.deviceId, bucket.metric, bucket.unit, bucket.startMs.toString(), bucket.endMs.toString()))
                        .use { c -> buildList { while (c.moveToNext()) {
                            val value = c.getDouble(1)
                            if (value.isFinite()) {
                                if (live && !LiveRollups.hasRawEvent(db, bucket.metric, bucket.unit, c.getLong(0), value, c.getString(2)))
                                    rawEventsPresent = false
                                add(Sample(Instant.ofEpochMilli(c.getLong(0)), value))
                            }
                        } } }
                    val rawVerified = rawEventsPresent && samples.size.toLong() == bucket.count && samples.isNotEmpty() && run {
                        val last = samples.maxWith(compareBy<Sample> { it.time }.thenBy { it.value })
                        samples.sumOf { it.value } == bucket.sum && samples.minOf { it.value } == bucket.minimum &&
                            samples.maxOf { it.value } == bucket.maximum && last.time.toEpochMilli() == bucket.lastMs &&
                            last.value == bucket.lastValue
                    }
                    if (rawVerified) {
                        removed += db.delete(target, "device_id=? AND metric=? AND unit=? AND tier_minutes=? AND bucket_start_ms=?",
                            arrayOf(bucket.deviceId, bucket.metric, bucket.unit, tier.minutes.toString(), bucket.startMs.toString()))
                        continue
                    }

                    // Raw rows were deliberately compacted only when a permanent
                    // FIT certificate or the legacy verified cutoff says so.
                    val sourceCovered = if (live) bucket.endMs <= rawCutoff else
                        bucket.endMs <= rawCutoff || FitRetentionLedger.frozen(
                            db, bucket.deviceId, bucket.metric, bucket.unit, bucket.startMs, bucket.endMs)
                    if (!sourceCovered) continue
                    val replaceable = RollupRetentionProof.expiredChildrenCovered(
                        db, bucket.deviceId, bucket.metric, bucket.unit, tier,
                        RollupRetentionProof.Bucket(bucket.startMs, bucket.endMs, bucket.count, bucket.sum,
                            bucket.minimum, bucket.maximum, bucket.lastMs, bucket.lastValue),
                        nowMs, retention, live
                    )
                    if (replaceable.isNotEmpty()) for (child in replaceable) {
                        removed += db.delete(target, "device_id=? AND metric=? AND unit=? AND tier_minutes=? AND bucket_start_ms=?",
                            arrayOf(bucket.deviceId, bucket.metric, bucket.unit, tier.minutes.toString(), child.start.toString()))
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        }
        if (removed > 0 && !db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        return removed
    }

    private fun loadSamples(db: SQLiteDatabase, fromMs: Long, toMs: Long,
                            live: Boolean): HashMap<Triple<String, String, String>, MutableList<Sample>> {
        val data = HashMap<Triple<String, String, String>, MutableList<Sample>>()
        if (toMs <= fromMs) return data
        // Cumulative counters retain raw statistics for auditability; consumers
        // must use last_value rather than value_sum/value_count for counters.
        if (live) {
            // Use the same live projection and semantic HRV conversion as
            // the coarse adapter; FIT and live series never share a table.
            val rows = LiveRollups.dayRows(db, fromMs, toMs)
            for ((key, values) in LiveRollups.series(rows)) {
                data[Triple(LiveReadingFields.DEVICE_ID, key.first, key.second)] = values
                    .filter { it.value.isFinite() }.map { Sample(Instant.ofEpochMilli(it.ms), it.value, it.sampleId) }.toMutableList()
            }
        } else {
            val metrics = ObservationRollups.KINDS.keys.joinToString(",") { "'$it'" }
            db.rawQuery("""SELECT device_id, metric, unit, measured_at_ms, value, sample_id
                FROM observations WHERE metric IN ($metrics)
                AND measured_at_ms >= ? AND measured_at_ms < ?""",
                arrayOf(fromMs.toString(), toMs.toString())).use { c ->
                while (c.moveToNext()) {
                    val value = c.getDouble(4)
                    if (value.isFinite()) {
                        val key = Triple(c.getString(0), c.getString(1), c.getString(2))
                        data.getOrPut(key) { mutableListOf() } +=
                            Sample(Instant.ofEpochMilli(c.getLong(3)), value, c.getString(5))
                    }
                }
            }
        }
        return data
    }

    /**
     * Read-only proof that every enabled, still-retained fine bucket for the raw range
     * [fromMs, toMs) exists and matches its raw source. Used before raw thinning: a
     * missing, stale or extra bucket blocks the deletion instead of silently losing it.
     */
    fun verifyActive(db: SQLiteDatabase, zone: ZoneId, fromMs: Long, toMs: Long,
                     completeBeforeMs: Long, policy: Map<Resolution, Retention>,
                     nowMs: Long, live: Boolean = false): List<String> {
        require(fromMs >= 0 && toMs >= 0)
        ensureSchema(db, live)
        // A protected safe cutoff can lie before the first live day: the range is empty, nothing to verify.
        if (toMs <= fromMs) return emptyList()
        val table = if (live) LIVE_TABLE else FineObservationRollups.TABLE
        val cutoff = if (live) LiveRollups.liveCutoff(db) else ObservationRollups.rawCutoff(db)
        val bad = mutableListOf<String>()
        var day = ObservationRollups.bucketStart(fromMs, 24, zone)
        while (day < toMs) {
            val dayEnd = ObservationRollups.bucketEnd(day, 24, zone)
            val completeEnd = minOf(dayEnd, completeBeforeMs)
            val earliest = maxOf(day, cutoff)
            val activeTiers = policy.filter { (tier, rule) ->
                val keepFor = rule.keepFor
                (tier == Resolution.FIVE_MINUTES || tier == Resolution.FIFTEEN_MINUTES) &&
                    rule.enabled && (keepFor == null || dayEnd > nowMs - keepFor.toMillis())
            }.keys
            if (activeTiers.isNotEmpty()) {
                val data = if (earliest < completeEnd) loadSamples(db, earliest, completeEnd, live) else emptyMap()
                for (tier in activeTiers) {
                    val expected = LinkedHashMap<Pair<Triple<String, String, String>, Pair<Long, Long>>, de.pulselibre.datenaggregation.Bucket>()
                    val firstCompleteStart = AggregationEngine.bounds(
                        Instant.ofEpochMilli(earliest), tier, zone
                    ).let { (start, end) ->
                        if (start.toEpochMilli() == earliest) earliest else end.toEpochMilli()
                    }
                    for ((key, samples) in data) {
                        for (bucket in AggregationEngine.aggregate(samples, tier, zone, Instant.ofEpochMilli(completeEnd))) {
                            if (bucket.start.toEpochMilli() < firstCompleteStart ||
                                bucket.end.toEpochMilli() > completeEnd) continue
                            expected[Triple(key.first, key.second, key.third) to (bucket.start.toEpochMilli() to bucket.end.toEpochMilli())] = bucket
                        }
                    }
                    val stored = LinkedHashMap<Pair<Triple<String, String, String>, Pair<Long, Long>>, de.pulselibre.datenaggregation.Bucket>()
                    db.rawQuery("""SELECT device_id,metric,unit,bucket_start_ms,bucket_end_ms,
                        value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version
                        FROM $table WHERE tier_minutes=? AND bucket_start_ms>=? AND bucket_start_ms<?
                        ORDER BY device_id,metric,unit,bucket_start_ms""",
                        arrayOf(tier.minutes.toString(), day.toString(), dayEnd.toString())).use { c ->
                        while (c.moveToNext()) {
                            val key = Triple(c.getString(0), c.getString(1), c.getString(2))
                            val start = c.getLong(3); val end = c.getLong(4)
                            if (c.getInt(11) != VERSION) {
                                bad += "${key.second}/${tier.minutes}m@$start:version"
                                continue
                            }
                            stored[key to (start to end)] = de.pulselibre.datenaggregation.Bucket(
                                Instant.ofEpochMilli(start), Instant.ofEpochMilli(end), c.getLong(5),
                                c.getDouble(6), c.getDouble(7), c.getDouble(8),
                                Instant.ofEpochMilli(c.getLong(9)), c.getDouble(10)
                            )
                        }
                    }
                    for ((id, e) in expected) {
                        val s = stored[id]
                        val ok = s != null && s.count == e.count &&
                            s.minimum == e.minimum && s.maximum == e.maximum &&
                            s.lastTime == e.lastTime && s.lastValue == e.lastValue &&
                            kotlin.math.abs(s.sum - e.sum) <= 1e-6 * maxOf(1.0, kotlin.math.abs(e.sum))
                        if (!ok) bad += "${id.first.second}/${tier.minutes}m@${id.second.first}"
                    }
                    for ((id, s) in stored) {
                        if (id !in expected) {
                            bad += "${id.first.second}/${tier.minutes}m@${id.second.first}:orphan"
                        }
                    }
                }
            }
            day = dayEnd
        }
        return bad
    }

    /**
     * Rebuild completed buckets in [fromMs, toMs) using current raw observations.
     * Caller controls scheduling, cancellation, and retention. In particular,
     * this method must not run inside a concurrent restore/reset operation.
     */
    fun recompute(db: SQLiteDatabase, zone: ZoneId, fromMs: Long, toMs: Long,
                  completeBeforeMs: Long, tiers: Set<Resolution> = setOf(
                      Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES), live: Boolean = false): Int {
        require(fromMs >= 0 && toMs >= fromMs)
        require(tiers.all { it == Resolution.FIVE_MINUTES || it == Resolution.FIFTEEN_MINUTES })
        if (tiers.isEmpty()) return 0
        ensureSchema(db, live)
        val TABLE = if (live) LIVE_TABLE else FineObservationRollups.TABLE
        // Never read from before the proven raw boundary. Incomplete first
        // buckets are excluded below, independently for each tier.
        var committedWritten = 0
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
        db.beginTransaction()
        try {
            val earliestBucketStart = maxOf(fromMs, if (live) LiveRollups.liveCutoff(db) else ObservationRollups.rawCutoff(db))
            val data = loadSamples(db, earliestBucketStart, toMs, live)
            var written = 0
            for (tier in tiers) {
                val minutes = tier.minutes
                // Recompute only completed buckets. Keep any previously
                // persisted incomplete edge bucket untouched until it closes.
                val completeEnd = minOf(toMs, completeBeforeMs)
                // The replay may begin inside an older bucket (for example
                // after a raw thinning cutoff). Never delete a bucket unless
                // its entire interval is covered by the available raw range.
                val firstCompleteStart = AggregationEngine.bounds(
                    Instant.ofEpochMilli(earliestBucketStart), tier, zone).let { (start, end) ->
                    if (start.toEpochMilli() == earliestBucketStart) earliestBucketStart else end.toEpochMilli()
                }
                // Never bulk-delete persisted buckets before a replay. Some
                // historical ranges no longer have complete raw observations
                // (legacy thinning, delayed decoder generation, restore).
                // Replacing only buckets reconstructed from present samples
                // preserves their last surviving aggregate. A future
                // provenance-aware rebuild may explicitly retire stale rows.
                val stmt = db.compileStatement("""INSERT OR REPLACE INTO $TABLE
                    (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                    value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""")
                for ((key, samples) in data) {
                    for (bucket in AggregationEngine.aggregate(samples, tier, zone,
                            Instant.ofEpochMilli(minOf(toMs, completeBeforeMs)))) {
                        if (bucket.start.toEpochMilli() < firstCompleteStart ||
                            bucket.end.toEpochMilli() > completeEnd) continue
                        if (!live && FitRetentionLedger.frozen(db,key.first,key.second,key.third,bucket.start.toEpochMilli(),bucket.end.toEpochMilli())) continue
                        // A replay can see only a subset of original raw
                        // observations after legacy thinning or a partial
                        // restore. Never replace a richer persisted bucket
                        // with fewer source samples. Equal-count corrections
                        // and late arrivals with more samples remain valid.
                        // A prior zone or engine version can have incompatible
                        // boundaries. Don't add an overlapping aggregate or replace
                        // the sole historical copy until provenance can prove a rebuild.
                        val incompatible = db.rawQuery("""SELECT 1 FROM $TABLE
                            WHERE device_id=? AND metric=? AND unit=? AND tier_minutes=?
                            AND bucket_start_ms < ? AND bucket_end_ms > ?
                            AND (bucket_start_ms != ? OR bucket_end_ms != ?) LIMIT 1""",
                            arrayOf(key.first, key.second, key.third, minutes.toString(),
                                bucket.end.toEpochMilli().toString(), bucket.start.toEpochMilli().toString(),
                                bucket.start.toEpochMilli().toString(), bucket.end.toEpochMilli().toString()))
                            .use { it.moveToFirst() }
                        if (incompatible) continue
                        val existingCount = db.rawQuery("""SELECT value_count FROM $TABLE
                            WHERE device_id = ? AND metric = ? AND unit = ?
                              AND tier_minutes = ? AND bucket_start_ms = ?""",
                            arrayOf(key.first, key.second, key.third,
                                minutes.toString(), bucket.start.toEpochMilli().toString()))
                            .use { cursor ->
                                if (cursor.moveToFirst()) cursor.getLong(0) else null
                            }
                        if (existingCount != null && bucket.count < existingCount) continue
                        stmt.clearBindings()
                        stmt.bindString(1, key.first)
                        stmt.bindString(2, key.second)
                        stmt.bindString(3, key.third)
                        stmt.bindLong(4, minutes.toLong())
                        stmt.bindLong(5, bucket.start.toEpochMilli())
                        stmt.bindLong(6, bucket.end.toEpochMilli())
                        stmt.bindLong(7, bucket.count)
                        stmt.bindDouble(8, bucket.sum)
                        stmt.bindDouble(9, bucket.minimum)
                        stmt.bindDouble(10, bucket.maximum)
                        stmt.bindLong(11, bucket.lastTime.toEpochMilli())
                        stmt.bindDouble(12, bucket.lastValue)
                        stmt.bindLong(13, VERSION.toLong())
                        stmt.executeInsert()
                        written++
                    }
                }
            }
            db.setTransactionSuccessful()
            committedWritten = written
        } finally {
            db.endTransaction()
        }
        }
        if (committedWritten > 0 && !db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        return committedWritten
    }
}
