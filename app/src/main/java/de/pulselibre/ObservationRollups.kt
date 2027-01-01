package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import java.time.Instant
import java.time.ZoneId
import de.pulselibre.datenaggregation.AggregationEngine
import de.pulselibre.datenaggregation.AggregationMetricPolicy
import de.pulselibre.datenaggregation.Bucket
import de.pulselibre.datenaggregation.MetricKind
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.DisplayCandidate
import de.pulselibre.datenaggregation.ResolutionSelector
import de.pulselibre.datenaggregation.Sample

/**
 * #810 step 3 (owner approval 29.11.2026): rollups of the measurement values in 1 h, 3 h and 1 day buckets, additive only –
 * nothing is deleted here. Buckets follow the local clock (a 3 h bucket is 00–03, 03–06 … local time; DST days have 23 or
 * 25 hours, no artificial 24 h day). Only completed buckets are written. The job is idempotent and recomputes a local day
 * whenever a value of that day arrived after the day's rollups were computed (late FIT import, re-import, correction).
 *
 * Aggregation contract: per device, metric, unit and bucket count, sum, min, max, first/last time and last value.
 * Mean = sum / count (never a mean of means). Counter metrics (cumulative within the band's day, e.g. distance) are only
 * meaningful through their last value; codes/events (sleep stages, activity codes, profile codes) are not rolled up.
 * Rules: docs/protocol/data-model/OBSERVATION_ROLLUPS.md
 */
object ObservationRollups {
    const val AGGREGATION_VERSION = 2 // 2: last value with a deterministic tie-break (29.11.2026)
    const val TABLE = "observation_rollups"
    val TIERS_HOURS = listOf(1, 3, 24)

    enum class Kind { GAUGE, COUNTER }

    /** Metrics that are rolled up; everything else (codes, events, activity summaries) stays raw only. */
    val KINDS: Map<String, Kind> = AggregationMetricPolicy.fit.mapValues { (_, kind) ->
        when (kind) {
            MetricKind.GAUGE -> Kind.GAUGE
            MetricKind.COUNTER -> Kind.COUNTER
        }
    }

    /** Start of the local bucket of [tierHours] that contains [ms]. */
    fun bucketStart(ms: Long, tierHours: Int, zone: ZoneId): Long {
        return AggregationEngine.bounds(Instant.ofEpochMilli(ms), resolution(tierHours), zone).first.toEpochMilli()
    }

    /** End (exclusive) of the bucket starting at [startMs]; follows the local clock across DST changes. */
    fun bucketEnd(startMs: Long, tierHours: Int, zone: ZoneId): Long {
        return AggregationEngine.bounds(Instant.ofEpochMilli(startMs), resolution(tierHours), zone).second.toEpochMilli()
    }

    private fun resolution(hours: Int) = when (hours) {
        1 -> Resolution.HOUR
        3 -> Resolution.THREE_HOURS
        24 -> Resolution.DAY
        else -> error("Unknown rollup tier: $hours")
    }

    /** [sampleId] breaks ties: the band reports some counters several times per timestamp (one per activity type). */
    data class Value(val ms: Long, val value: Double, val sampleId: String = "")

    data class Rollup(val deviceId: String, val metric: String, val unit: String, val tierHours: Int, val startMs: Long, val endMs: Long,
                      val count: Long, val sum: Double, val min: Double, val max: Double, val firstMs: Long, val lastMs: Long, val lastValue: Double,
                      val resolutionMinutes: Int = tierHours * 60) {
        val mean get() = sum / count
        fun statistics() = Bucket(Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(endMs), count,
            sum, min, max, Instant.ofEpochMilli(lastMs), lastValue, Instant.ofEpochMilli(firstMs))
    }

    /** Pure aggregation of one series into the buckets of one tier; only buckets ending at or before [completeBeforeMs]. */
    fun aggregate(deviceId: String, metric: String, unit: String, values: List<Value>, tierHours: Int, zone: ZoneId, completeBeforeMs: Long): List<Rollup> {
        val tier = resolution(tierHours)
        return AggregationEngine.aggregate(
            values.asSequence().filter { it.value.isFinite() }
                .map { Sample(Instant.ofEpochMilli(it.ms), it.value, it.sampleId) }.toList(),
            tier, zone, Instant.ofEpochMilli(completeBeforeMs)
        ).map { bucket ->
            val start = bucket.start.toEpochMilli()
            val end = bucket.end.toEpochMilli()
            Rollup(deviceId, metric, unit, tierHours, start, end, bucket.count, bucket.sum,
                bucket.minimum, bucket.maximum, bucket.firstTime.toEpochMilli(), bucket.lastTime.toEpochMilli(), bucket.lastValue)
        }
    }

    fun ensureSchema(db: SQLiteDatabase) {
        FitRetentionLedger.ensureSchema(db)
        if (db.hasUserTable(TABLE) && db.hasUserIndex("${TABLE}_by_time") &&
            db.hasUserTable(THINNING_TABLE) && db.hasUserTable(STATE_TABLE)) return
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                tier_hours INTEGER NOT NULL CHECK(tier_hours IN (1, 3, 24)),
                bucket_start_ms INTEGER NOT NULL, bucket_end_ms INTEGER NOT NULL CHECK(bucket_end_ms > bucket_start_ms),
                value_count INTEGER NOT NULL CHECK(value_count > 0), value_sum REAL NOT NULL,
                value_min REAL NOT NULL, value_max REAL NOT NULL CHECK(value_max >= value_min),
                first_ms INTEGER NOT NULL, last_ms INTEGER NOT NULL, last_value REAL NOT NULL,
                aggregation_version INTEGER NOT NULL, computed_at_ms INTEGER NOT NULL,
                PRIMARY KEY(device_id, metric, unit, tier_hours, bucket_start_ms)
            )""")
            db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_by_time ON $TABLE(tier_hours, bucket_start_ms)")
            // #810 step 4: per FIT source, values of rolled-up metrics before this time were thinned (re-imports respect it)
            db.execSQL("""CREATE TABLE IF NOT EXISTS $THINNING_TABLE (
                source_sha256 TEXT PRIMARY KEY NOT NULL CHECK(length(source_sha256) = 64),
                before_ms INTEGER NOT NULL CHECK(before_ms >= 0))""")
            // own state table: unified_state belongs to the derived history table and is cleared when that is rebuilt
            db.execSQL("CREATE TABLE IF NOT EXISTS $STATE_TABLE(key TEXT PRIMARY KEY NOT NULL, value INTEGER NOT NULL)")
        }
    }

    const val THINNING_TABLE = "observation_thinning"
    private const val CUTOFF_KEY = "raw_cutoff_ms"
    const val STATE_TABLE = "observation_rollup_state"

    /** Everything before this time is held only as rollups (0 = nothing thinned yet). */
    fun rawCutoff(db: SQLiteDatabase, cancellation: android.os.CancellationSignal? = null): Long = try {
        cancellation?.throwIfCanceled()
        db.rawQuery("SELECT value FROM $STATE_TABLE WHERE key = ?", arrayOf(CUTOFF_KEY), cancellation).use { if (it.moveToFirst()) it.getLong(0) else 0L }
    } catch (e: android.os.OperationCanceledException) { throw e } catch (_: Exception) { 0L }

    /** Thinning time of one FIT source (0 = not thinned); used by the importer so a re-import does not refill. */
    fun sourceCutoff(db: SQLiteDatabase, sourceSha256: String): Long = try {
        db.rawQuery("SELECT before_ms FROM $THINNING_TABLE WHERE source_sha256 = ?", arrayOf(sourceSha256)).use { if (it.moveToFirst()) it.getLong(0) else 0L }
    } catch (cancelled: android.os.OperationCanceledException) { throw cancelled } catch (_: Exception) { 0L }

    /** Removes rollups, thinning times and the cutoff (database reset, restore of a backup without them). */
    fun clearAll(db: SQLiteDatabase) {
        AggregationMaintenance.resetCheckpoint(db)
        FitRetentionLedger.clear(db)
        LiveRollups.clearAll(db) // #810 L3: live rollups and their cutoff belong to the same restore/reset state
        FineObservationRollups.ensureSchema(db)
        db.execSQL("DELETE FROM ${FineObservationRollups.TABLE}")
        ensureSchema(db)
        db.execSQL("DELETE FROM $TABLE"); db.execSQL("DELETE FROM $THINNING_TABLE"); db.execSQL("DELETE FROM $STATE_TABLE")
        SleepPhaseRetention.clear(db)
        ActivityDataDeletion.clear(db)
    }

    /** Retention in days (owner 29.11.2026: configurable; 0 = keep without limit). */
    data class Retention(val rawDays: Int, val hourDays: Int, val threeHourDays: Int)

    /**
     * #810 step 4: removes raw values of rolled-up metrics older than [Retention.rawDays] (start of that local day) from
     * observations (provenance/quality follow by cascade) and from the FIT generations (digest and count are updated, as
     * for discarded raw fields), and fine rollups older than their retention. Runs only when every affected day has
     * up-to-date rollups that match the raw values; otherwise nothing is deleted. Returns the number of removed raw rows.
     */
    fun thin(db: SQLiteDatabase, zone: ZoneId, nowMs: Long, retention: Retention): Long {
        ensureSchema(db)
        var removed = 0L
        // #859 fail-closed: the legacy raw deletion targets all rows of
        // rolled-up metrics, including readings recorded during activities.
        // Without a proven activity/sleep exclusion and lossless restore
        // contract, do not allow that destructive path to run.
        // Fine and coarse aggregate expiry remains independent below.
        val allowLegacyRawDeletion = false
        if (allowLegacyRawDeletion && retention.rawDays > 0) {
            val cutoff = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
                .toLocalDate().minusDays(retention.rawDays.toLong())
                .atStartOfDay(zone).toInstant().toEpochMilli()
            val previous = rawCutoff(db)
            if (cutoff > previous) {
                update(db, zone, nowMs)
                val bad = verify(db, zone, fromMs = previous, toMs = cutoff)
                val missing = db.rawQuery("""SELECT COUNT(*) FROM observations o WHERE o.metric IN (${metricList()}) AND o.measured_at_ms >= ? AND o.measured_at_ms < ?
                        AND NOT EXISTS (SELECT 1 FROM $TABLE r WHERE r.tier_hours = 24 AND r.device_id = o.device_id AND r.metric = o.metric
                                        AND r.unit = o.unit AND o.measured_at_ms >= r.bucket_start_ms AND o.measured_at_ms < r.bucket_end_ms)""",
                    arrayOf(previous.toString(), cutoff.toString())).use { it.moveToFirst(); it.getLong(0) }
                if (bad.isEmpty() && missing == 0L) removed = deleteRaw(db, cutoff)
            }
        }
        // The old expiry based only on the global cutoff could delete the
        // only surviving aggregate after a partial restore. The policy-aware
        // maintenance path verifies replacement data instead.
        return removed
    }

    private fun metricList() = KINDS.keys.joinToString(",") { "'$it'" }

    private fun deleteRaw(db: SQLiteDatabase, cutoff: Long): Long {
        val metrics = metricList()
        val sources = db.rawQuery("""SELECT DISTINCT source_sha256 FROM fit_observation_provenance WHERE metric IN ($metrics) AND measured_at_ms < ?""",
            arrayOf(cutoff.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
        db.beginTransaction()
        try {
            val generations = db.rawQuery("""SELECT DISTINCT generation_id FROM fit_generation_observations WHERE metric IN ($metrics) AND measured_at_ms < ?""",
                arrayOf(cutoff.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            db.execSQL("DELETE FROM fit_generation_observations WHERE metric IN ($metrics) AND measured_at_ms < ?", arrayOf<Any>(cutoff))
            for (g in generations) rehashGeneration(db, g)
            val removed = db.compileStatement("SELECT COUNT(*) FROM observations WHERE metric IN ($metrics) AND measured_at_ms < ?")
                .apply { bindLong(1, cutoff) }.simpleQueryForLong()
            db.execSQL("DELETE FROM observations WHERE metric IN ($metrics) AND measured_at_ms < ?", arrayOf<Any>(cutoff))
            for (s in sources) db.execSQL("INSERT OR REPLACE INTO $THINNING_TABLE(source_sha256, before_ms) VALUES(?, ?)", arrayOf<Any>(s, cutoff))
            db.execSQL("INSERT OR REPLACE INTO $STATE_TABLE(key, value) VALUES(?, ?)", arrayOf<Any>(CUTOFF_KEY, cutoff))
            db.setTransactionSuccessful()
            if (removed > 0) DashboardTileStatisticsCache.invalidate()
            return removed
        } finally { db.endTransaction() }
        }
    }

    /** New count and digest over what the generation still holds (observations + any kept raw fields). */
    internal fun rehashGeneration(db: SQLiteDatabase, generationId: String) {
        val rows = db.rawQuery("""SELECT generation_id, sample_id, device_id, metric, measured_at_ms, value, unit, received_at_ms,
                record_ordinal, global_message_number, field_number, quality, timestamp_origin
                FROM fit_generation_observations WHERE generation_id = ?""", arrayOf(generationId)).use { c ->
            buildList { while (c.moveToNext()) add(StoredFitGenerationObservation(c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                c.getLong(4), c.getDouble(5), c.getString(6), if (c.isNull(7)) null else c.getLong(7), c.getInt(8), c.getInt(9), c.getInt(10),
                c.getString(11), c.getString(12))) } }
        val fields = db.rawQuery("""SELECT generation_id, record_ordinal, global_message_number, field_kind, field_number, base_type_code, field_size,
                developer_data_index, big_endian, raw_bytes, measured_at_ms, timestamp_origin FROM fit_generation_fields WHERE generation_id = ?""",
            arrayOf(generationId)).use { c ->
            buildList { while (c.moveToNext()) add(StoredFitGenerationField(c.getString(0), c.getInt(1), c.getInt(2), c.getString(3), c.getInt(4),
                if (c.isNull(5)) null else c.getInt(5), c.getInt(6), c.getInt(7).takeIf { it >= 0 }, c.getInt(8) != 0, c.getBlob(9),
                if (c.isNull(10)) null else c.getLong(10), c.getString(11))) } }
        db.execSQL("UPDATE fit_decoder_generations SET output_count = ?, decoded_field_count = ?, output_digest = ? WHERE generation_id = ?",
            arrayOf<Any>(rows.size, fields.size, FitDecoderGeneration.outputDigest(rows, fields), generationId))
    }

    /**
     * Brings the rollups up to date. A local day is (re)computed when it is complete for at least one tier and either has
     * no rollups yet, or a value of it was received after its rollups were computed, or the aggregation version changed.
     * Returns the number of recomputed days. Runs in one transaction per day; a crash leaves whole days consistent.
     */
    fun update(db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
               tiers: Set<Int> = TIERS_HOURS.toSet(), keepMs: Map<Int, Long?> = emptyMap(),
               cancelled: () -> Boolean = { false }): Int {
        ensureSchema(db)
        require(tiers.all { it in TIERS_HOURS })
        if (tiers.isEmpty()) return 0
        val metrics = KINDS.keys.joinToString(",") { "'$it'" }
        // newest reception per local day (values without reception time count as received at their measurement)
        val dayReceived = HashMap<Long, Long>()
        db.rawQuery("SELECT measured_at_ms, COALESCE(received_at_ms, measured_at_ms) FROM observations WHERE metric IN ($metrics)", null).use { c ->
            while (c.moveToNext()) {
                val day = bucketStart(c.getLong(0), 24, zone)
                dayReceived[day] = maxOf(dayReceived[day] ?: 0L, c.getLong(1))
            }
        }
        val dayComputed = HashMap<Pair<Long, Int>, Pair<Long, Int>>()
        db.rawQuery("SELECT bucket_start_ms, tier_hours, computed_at_ms, aggregation_version FROM $TABLE", null).use { c ->
            while (c.moveToNext()) {
                val key = bucketStart(c.getLong(0), 24, zone) to c.getInt(1)
                val previous = dayComputed[key]
                dayComputed[key] = minOf(previous?.first ?: Long.MAX_VALUE, c.getLong(2)) to minOf(previous?.second ?: Int.MAX_VALUE, c.getInt(3))
            }
        }
        val today = bucketStart(nowMs, 24, zone)
        var done = 0
        for ((day, received) in dayReceived.entries.sortedBy { it.key }) {
            if (cancelled()) break
            val eligible = tiers.filter { tier -> keepMs[tier]?.let { bucketEnd(day, 24, zone) > nowMs - it } ?: true }
            val stale = eligible.filter { tier ->
                val computed = dayComputed[day to tier]
                day == today || computed == null || computed.first < received || computed.second != AGGREGATION_VERSION
            }.toSet()
            if (stale.isEmpty()) continue
            if (day < rawCutoff(db)) continue // thinned: only the rollups hold this day now
            recomputeDay(db, day, zone, nowMs, stale); done++
            if (!db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        }
        // Fine-tier maintenance is intentionally invoked through
        // AggregationMaintenance.runAfterImport(context, ...) where the
        // user's persisted retention and enablement choices are available.
        return done
    }

    private fun recomputeDay(db: SQLiteDatabase, dayStart: Long, zone: ZoneId, nowMs: Long, tiers: Set<Int>) {
        val dayEnd = bucketEnd(dayStart, 24, zone)
        val metrics = KINDS.keys.joinToString(",") { "'$it'" }
        val series = HashMap<Triple<String, String, String>, MutableList<Value>>()
        db.rawQuery("SELECT device_id, metric, unit, measured_at_ms, value, sample_id FROM observations WHERE metric IN ($metrics) AND measured_at_ms >= ? AND measured_at_ms < ?",
            arrayOf(dayStart.toString(), dayEnd.toString())).use { c ->
            while (c.moveToNext()) series.getOrPut(Triple(c.getString(0), c.getString(1), c.getString(2))) { mutableListOf() } += Value(c.getLong(3), c.getDouble(4), c.getString(5))
        }
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
        db.beginTransaction()
        try {
            // Disabled tiers are retained. Never erase a historical bucket on
            // a partial replay (only replace rebuilt statistics).
            val insert = db.compileStatement("""INSERT OR REPLACE INTO $TABLE (device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms,
                value_count, value_sum, value_min, value_max, first_ms, last_ms, last_value, aggregation_version, computed_at_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
            for ((key, values) in series) for (tier in tiers) {
                for (r in aggregate(key.first, key.second, key.third, values, tier, zone, nowMs)) {
                    if (!mayReplace(db, TABLE, r)) continue
                    insert.clearBindings()
                    insert.bindString(1, r.deviceId); insert.bindString(2, r.metric); insert.bindString(3, r.unit)
                    insert.bindLong(4, r.tierHours.toLong()); insert.bindLong(5, r.startMs); insert.bindLong(6, r.endMs)
                    insert.bindLong(7, r.count); insert.bindDouble(8, r.sum); insert.bindDouble(9, r.min); insert.bindDouble(10, r.max)
                    insert.bindLong(11, r.firstMs); insert.bindLong(12, r.lastMs); insert.bindDouble(13, r.lastValue)
                    insert.bindLong(14, AGGREGATION_VERSION.toLong()); insert.bindLong(15, nowMs)
                    insert.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        }
    }

    /** Reads the stored overlapping rows; the decision itself lives in the aggregation module (#859). */
    internal fun mayReplace(db: SQLiteDatabase, table: String, r: Rollup): Boolean {
        val stored = db.rawQuery("""SELECT bucket_start_ms, bucket_end_ms, value_count FROM $table WHERE device_id=? AND metric=? AND unit=?
            AND tier_hours=? AND bucket_start_ms<? AND bucket_end_ms>?""",
            arrayOf(r.deviceId, r.metric, r.unit, r.tierHours.toString(), r.endMs.toString(), r.startMs.toString())).use { c ->
            buildList { while (c.moveToNext()) add(de.pulselibre.datenaggregation.StoredRollup(c.getLong(0), c.getLong(1), c.getLong(2))) } }
        val frozen = table == TABLE && FitRetentionLedger.frozen(db, r.deviceId, r.metric, r.unit, r.startMs, r.endMs)
        return de.pulselibre.datenaggregation.RollupOverwrite.mayReplace(frozen, r.startMs, r.endMs, r.count, stored)
    }

    /** Expire a coarse cache only if exact replacement raw rows still exist. */
    fun pruneExpired(db: SQLiteDatabase, nowMs: Long, settings: AggregationPreferences.Settings, live: Boolean = false): Int {
        val target = if (live) LiveRollups.TABLE else TABLE
        val source = if (live) "unified_measurements" else "observations"
        val origin = if (live) " AND origin='live'" else ""
        val cutoff = if (live) LiveRollups.liveCutoff(db) else rawCutoff(db)
        var removed = 0
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
        db.beginTransaction()
        try {
            for (tier in settings.enabledCoarseHours()) {
                val keep = settings.coarseKeepMs()[tier] ?: continue
                val until = nowMs - keep
                val rows = db.rawQuery("""SELECT device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,
                    value_count,value_sum,value_min,value_max,first_ms,last_ms,last_value FROM $target
                    WHERE tier_hours=? AND bucket_start_ms>=0 AND bucket_end_ms<=?""",
                    arrayOf(tier.toString(), until.toString())).use { c ->
                    buildList { while (c.moveToNext()) add(Rollup(c.getString(0), c.getString(1), c.getString(2),
                        c.getInt(3), c.getLong(4), c.getLong(5), c.getLong(6), c.getDouble(7), c.getDouble(8),
                        c.getDouble(9), c.getLong(10), c.getLong(11), c.getDouble(12))) }
                }
                for (r in rows) {
                    if (live && r.metric !in LiveRollups.KINDS) continue
                    val values = db.rawQuery("""SELECT measured_at_ms,value,sample_id FROM $source WHERE device_id=? AND metric=?
                        AND unit=? AND measured_at_ms>=? AND measured_at_ms<?$origin ORDER BY measured_at_ms,sample_id""",
                        arrayOf(r.deviceId,r.metric,r.unit,r.startMs.toString(),r.endMs.toString())).use { c ->
                        buildList { while (c.moveToNext()) if (c.getDouble(1).isFinite()) add(Value(c.getLong(0),c.getDouble(1),c.getString(2))) }
                    }
                    val rawVerified = values.size.toLong() == r.count && values.isNotEmpty() &&
                        (!live || values.none { !LiveRollups.hasRawEvent(db, r.metric, r.unit, it.ms, it.value, it.sampleId) }) &&
                        values.sumOf { it.value } == r.sum && values.minOf { it.value } == r.min && values.maxOf { it.value } == r.max &&
                        values.first().ms == r.firstMs && values.last().ms == r.lastMs && values.last().value == r.lastValue
                    if (rawVerified) {
                        removed += db.delete(target, "device_id=? AND metric=? AND unit=? AND tier_hours=? AND bucket_start_ms=?",
                            arrayOf(r.deviceId,r.metric,r.unit,tier.toString(),r.startMs.toString()))
                        continue
                    }
                    val sourceCovered = if (live) r.endMs <= cutoff else r.endMs <= cutoff ||
                        FitRetentionLedger.frozen(db,r.deviceId,r.metric,r.unit,r.startMs,r.endMs)
                    if (!sourceCovered) continue
                    val childTier = when (tier) {
                        1 -> de.pulselibre.datenaggregation.Resolution.HOUR
                        3 -> de.pulselibre.datenaggregation.Resolution.THREE_HOURS
                        else -> continue // The permanent daily certificate is retained.
                    }
                    val replaceable = RollupRetentionProof.expiredChildrenCovered(
                        db, r.deviceId, r.metric, r.unit, childTier,
                        RollupRetentionProof.Bucket(r.startMs, r.endMs, r.count, r.sum,
                            r.min, r.max, r.lastMs, r.lastValue), nowMs, settings.tiers, live
                    )
                    if (replaceable.isNotEmpty()) for (child in replaceable) {
                        removed += db.delete(target, "device_id=? AND metric=? AND unit=? AND tier_hours=? AND bucket_start_ms=?",
                            arrayOf(r.deviceId,r.metric,r.unit,tier.toString(),child.start.toString()))
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        }
        if (removed > 0 && !db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        return removed
    }

    /**
     * #810 step 5: what history and export show for the thinned period [startMs, endMs) – for each series the finest stored
     * tier, without overlap (1 h where kept, else 3 h, else the day). Only before the raw cutoff; newer data comes raw.
     */
    fun forDisplay(db: SQLiteDatabase, startMs: Long, endMs: Long, cancellation: android.os.CancellationSignal? = null): List<Rollup> {
        cancellation?.throwIfCanceled()
        ensureSchema(db)
        val cutoff = rawCutoff(db, cancellation)
        val hasSelective = FitRetentionLedger.hasEntries(db, cancellation)
        val until = if (hasSelective) endMs else minOf(endMs,cutoff)
        if (until <= startMs) return emptyList()
        val rows = db.rawQuery("""SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms, value_count, value_sum,
                value_min, value_max, first_ms, last_ms, last_value FROM $TABLE WHERE bucket_end_ms > ? AND bucket_start_ms < ?
                ORDER BY tier_hours, bucket_start_ms""", arrayOf(startMs.toString(), until.toString()), cancellation).use { c ->
            buildList { while (c.moveToNext()) add(Rollup(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4), c.getLong(5),
                c.getLong(6), c.getDouble(7), c.getDouble(8), c.getDouble(9), c.getLong(10), c.getLong(11), c.getDouble(12))) } }
        cancellation?.throwIfCanceled()
        val available = (rows + FineObservationRollups.displayRows(db, startMs, until, cancellation = cancellation)).filter { r ->
            cancellation?.throwIfCanceled()
            r.endMs <= cutoff || (hasSelective && FitRetentionLedger.covered(db,r.deviceId,r.metric,r.unit,r.startMs,r.endMs,cancellation))
        }
        // The selective-retention ledger covers whole days, but only some sources of a day may be compacted; the other
        // raw values stay in `observations`, and the rollup of that bucket contains them too. Showing both counted
        // them twice (S10 06.12.: an analysis card jumped from 10594 to 23764 values). A bucket that still has raw
        // values of its series is therefore never shown as a rollup: fail-safe, a value may be missing, never doubled.
        return selectDisplay(available, startMs, until, Long.MAX_VALUE).filterNot { cancellation?.throwIfCanceled(); hasRawValues(db, it, cancellation) }
    }

    internal fun hasRawValues(db: SQLiteDatabase, r: Rollup, cancellation: android.os.CancellationSignal? = null): Boolean = try {
        cancellation?.throwIfCanceled()
        db.rawQuery("SELECT 1 FROM observations WHERE device_id=? AND metric=? AND unit=? AND measured_at_ms>=? AND measured_at_ms<? LIMIT 1",
            arrayOf(r.deviceId, r.metric, r.unit, r.startMs.toString(), r.endMs.toString()), cancellation).use { it.moveToFirst() }
    } catch (cancelled: android.os.OperationCanceledException) { throw cancelled } catch (_: android.database.sqlite.SQLiteException) { false } // no raw table (rollup-only test databases)

    /** Refine a coarse bucket only if a finer non-overlapping partition proves the same coverage. */
    internal fun selectDisplay(rows: List<Rollup>, from: Long, until: Long, rawCutoff: Long = until): List<Rollup> {
        fun resolution(minutes: Int): Resolution = when (minutes) {
            5 -> Resolution.FIVE_MINUTES
            15 -> Resolution.FIFTEEN_MINUTES
            60 -> Resolution.HOUR
            180 -> Resolution.THREE_HOURS
            1440 -> Resolution.DAY
            else -> error("Unknown rollup resolution: $minutes minutes")
        }
        fun seriesKey(row: Rollup): String = buildString {
            for (part in listOf(row.deviceId, row.metric, row.unit)) append(part.length).append(':').append(part)
        }
        val indexed = rows.mapIndexed { index, row ->
            index.toString() to DisplayCandidate(
                id = index.toString(),
                seriesKey = seriesKey(row),
                resolution = resolution(row.resolutionMinutes),
                bucket = row.statistics()
            )
        }
        val selected = ResolutionSelector.selectFinestComplete(
            candidates = indexed.map { it.second },
            from = Instant.ofEpochMilli(from),
            until = Instant.ofEpochMilli(until),
            rawCutoff = Instant.ofEpochMilli(rawCutoff)
        ).mapTo(HashSet()) { it.id }
        return indexed.filter { it.first in selected }.map { rows[it.first.toInt()] }
            .sortedBy { it.startMs }
    }

    /**
     * #810 step 4 check: recomputes every stored rollup from the raw values and returns the buckets that differ (must be
     * empty before any raw value may be deleted). Count, min, max, last value exact; sum within 1e-6 relative.
     */
    fun verify(db: SQLiteDatabase, zone: ZoneId, fromMs: Long = 0L, toMs: Long = Long.MAX_VALUE): List<String> {
        val bad = mutableListOf<String>()
        val from = maxOf(fromMs, rawCutoff(db)) // thinned buckets have no raw values to compare with
        db.rawQuery("""SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms, value_count, value_sum, value_min, value_max, last_value, last_ms
                       FROM $TABLE WHERE bucket_start_ms >= ? AND bucket_end_ms <= ?""", arrayOf(from.toString(), toMs.toString())).use { c ->
            while (c.moveToNext()) {
                // A zero-row aggregate comparison must never pass through
                // SQLite's NULL-to-zero cursor coercion. Without raw samples
                // there is no evidence that a bucket is safe to thin.
                val raw = db.rawQuery("""SELECT COUNT(*), TOTAL(value), MIN(value), MAX(value),
                        (SELECT value FROM observations WHERE device_id=?1 AND metric=?2 AND unit=?3 AND measured_at_ms>=?4 AND measured_at_ms<?5 ORDER BY measured_at_ms DESC, sample_id DESC LIMIT 1),
                        (SELECT MAX(measured_at_ms) FROM observations WHERE device_id=?1 AND metric=?2 AND unit=?3 AND measured_at_ms>=?4 AND measured_at_ms<?5)
                        FROM observations WHERE device_id=?1 AND metric=?2 AND unit=?3 AND measured_at_ms>=?4 AND measured_at_ms<?5""",
                    arrayOf(c.getString(0), c.getString(1), c.getString(2), c.getLong(4).toString(), c.getLong(5).toString())).use { r ->
                    r.moveToFirst()
                    if (r.getLong(0) == 0L || r.isNull(2) || r.isNull(3) ||
                        r.isNull(4) || r.isNull(5)) {
                        emptyList()
                    } else {
                        listOf(r.getLong(0).toDouble(), r.getDouble(1),
                            r.getDouble(2), r.getDouble(3), r.getDouble(4),
                            r.getLong(5).toDouble())
                    }
                }
                val sum = c.getDouble(7)
                val ok = raw.isNotEmpty() && raw[0] == c.getLong(6).toDouble() && raw[2] == c.getDouble(8) && raw[3] == c.getDouble(9) && raw[4] == c.getDouble(10) && raw[5] == c.getLong(11).toDouble() &&
                    kotlin.math.abs(raw[1] - sum) <= 1e-6 * maxOf(1.0, kotlin.math.abs(sum))
                if (!ok) bad += "${c.getString(1)}/${c.getInt(3)}h@${c.getLong(4)}"
            }
        }
        return bad
    }
}

/**
 * #810 step 4: once single values are thinned, the rollups are the only record of those days – they, the per-source
 * thinning times and the global cutoff are part of the backup (v14). One JSON line per item, kind r / s / c.
 */
object RollupBackup {
    const val ENTRY = "observation_rollups.jsonl"
    private val SHA = Regex("[0-9a-f]{64}")
    private val NAME = Regex("[A-Za-z0-9_./:%°-]{1,64}")

    sealed interface Line
    data class Bucket(val r: ObservationRollups.Rollup, val computedAtMs: Long, val version: Int) : Line
    data class FineBucket(val device: String, val metric: String, val unit: String,
        val tier: Int, val start: Long, val end: Long, val count: Long,
        val sum: Double, val min: Double, val max: Double, val last: Long,
        val lastValue: Double, val version: Int, val live: Boolean = false) : Line
    data class Source(val sha: String, val beforeMs: Long) : Line
    data class Cutoff(val ms: Long) : Line
    /** #810 L3: live rollups and the live cutoff – exported only once live readings were thinned. */
    data class LiveBucket(val r: ObservationRollups.Rollup, val computedAtMs: Long, val version: Int) : Line
    data class LiveCutoff(val ms: Long) : Line
    data class SleepCutoff(val ms: Long) : Line
    data class DeletedActivitySource(val sha: String) : Line
    internal data class Tombstone(val entry: FitRetentionLedger.Entry) : Line

    fun export(db: SQLiteDatabase, emit: (String) -> Unit) {
        ObservationRollups.ensureSchema(db)
        FitRetentionLedger.entries(db).forEach { emit(it.json().toString()) }
        db.rawQuery("""SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms, value_count, value_sum, value_min, value_max,
                       first_ms, last_ms, last_value, aggregation_version, computed_at_ms FROM ${ObservationRollups.TABLE}
                       ORDER BY tier_hours, bucket_start_ms, device_id, metric, unit""", null).use { c ->
            while (c.moveToNext()) emit(org.json.JSONObject().put("k", "r").put("device", c.getString(0)).put("metric", c.getString(1))
                .put("unit", c.getString(2)).put("tier", c.getInt(3)).put("start", c.getLong(4)).put("end", c.getLong(5)).put("n", c.getLong(6))
                .put("sum", c.getDouble(7)).put("min", c.getDouble(8)).put("max", c.getDouble(9)).put("first", c.getLong(10))
                .put("last", c.getLong(11)).put("lastValue", c.getDouble(12)).put("v", c.getInt(13)).put("at", c.getLong(14)).toString())
        }
        for (liveFine in listOf(false, true)) {
        FineObservationRollups.ensureSchema(db, liveFine)
        val fineTable = if (liveFine) FineObservationRollups.LIVE_TABLE else FineObservationRollups.TABLE
        db.rawQuery("""SELECT device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
            value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version
            FROM $fineTable ORDER BY tier_minutes,bucket_start_ms,device_id,metric,unit""", null).use { c ->
            while (c.moveToNext()) emit(org.json.JSONObject()
                .put("k", if (liveFine) "lf" else "f").put("device", c.getString(0)).put("metric", c.getString(1))
                .put("unit", c.getString(2)).put("tier", c.getInt(3))
                .put("start", c.getLong(4)).put("end", c.getLong(5))
                .put("n", c.getLong(6)).put("sum", c.getDouble(7))
                .put("min", c.getDouble(8)).put("max", c.getDouble(9))
                .put("last", c.getLong(10)).put("lastValue", c.getDouble(11))
                .put("v", c.getInt(12)).toString())
        }
        }
        db.rawQuery("SELECT source_sha256, before_ms FROM ${ObservationRollups.THINNING_TABLE} ORDER BY source_sha256", null).use { c ->
            while (c.moveToNext()) emit(org.json.JSONObject().put("k", "s").put("sha", c.getString(0)).put("before", c.getLong(1)).toString())
        }
        val cutoff = ObservationRollups.rawCutoff(db)
        if (cutoff > 0) emit(org.json.JSONObject().put("k", "c").put("ms", cutoff).toString())
        val live = LiveRollups.liveCutoff(db)
        if (live > 0) {
            db.rawQuery("""SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms, value_count, value_sum, value_min, value_max,
                           first_ms, last_ms, last_value, aggregation_version, computed_at_ms FROM ${LiveRollups.TABLE}
                           ORDER BY tier_hours, bucket_start_ms, metric, unit""", null).use { c ->
                while (c.moveToNext()) emit(org.json.JSONObject().put("k", "l").put("device", c.getString(0)).put("metric", c.getString(1))
                    .put("unit", c.getString(2)).put("tier", c.getInt(3)).put("start", c.getLong(4)).put("end", c.getLong(5)).put("n", c.getLong(6))
                    .put("sum", c.getDouble(7)).put("min", c.getDouble(8)).put("max", c.getDouble(9)).put("first", c.getLong(10))
                    .put("last", c.getLong(11)).put("lastValue", c.getDouble(12)).put("v", c.getInt(13)).put("at", c.getLong(14)).toString())
            }
            emit(org.json.JSONObject().put("k", "lc").put("ms", live).toString())
        }
        val sleepCutoff = SleepPhaseRetention.cutoff(db)
        if (sleepCutoff > 0) emit(org.json.JSONObject().put("k", "sc").put("ms", sleepCutoff).toString())
        ActivityDataDeletion.sources(db).forEach { emit(org.json.JSONObject().put("k", "ad").put("sha", it).toString()) }
    }

    fun parse(line: String): Line {
        val o = org.json.JSONObject(line)
        return when (val k = o.getString("k")) {
            "r", "l" -> {
                val r = ObservationRollups.Rollup(o.getString("device"), o.getString("metric"), o.getString("unit"), o.getInt("tier"),
                    o.getLong("start"), o.getLong("end"), o.getLong("n"), o.getDouble("sum"), o.getDouble("min"), o.getDouble("max"),
                    o.getLong("first"), o.getLong("last"), o.getDouble("lastValue"))
                require(NAME.matches(r.deviceId) && NAME.matches(r.metric) && NAME.matches(r.unit) && r.tierHours in ObservationRollups.TIERS_HOURS &&
                    r.endMs > r.startMs && r.count > 0 && r.max >= r.min && listOf(r.sum, r.min, r.max, r.lastValue).all { it.isFinite() } &&
                    r.firstMs in r.startMs until r.endMs && r.lastMs in r.firstMs until r.endMs) { "Ungültige Zusammenfassung im Backup" }
                if (k == "r") Bucket(r, o.getLong("at"), o.getInt("v")) else LiveBucket(r, o.getLong("at"), o.getInt("v"))
            }
            "f", "lf" -> FineBucket(o.getString("device"), o.getString("metric"), o.getString("unit"),
                o.getInt("tier"), o.getLong("start"), o.getLong("end"), o.getLong("n"),
                o.getDouble("sum"), o.getDouble("min"), o.getDouble("max"),
                o.getLong("last"), o.getDouble("lastValue"), o.getInt("v"), k == "lf").also { r ->
                require(NAME.matches(r.device) && NAME.matches(r.metric) && NAME.matches(r.unit) &&
                    r.tier in listOf(5, 15) && r.start >= 0 && r.end > r.start && r.count > 0 &&
                    r.min <= r.max && r.last in r.start until r.end &&
                    r.version > 0 && listOf(r.sum, r.min, r.max, r.lastValue).all { it.isFinite() }) {
                    "Ungültiges Feinaggregat im Backup"
                }
            }
            "s" -> Source(o.getString("sha").also { require(SHA.matches(it)) { "Ungültige Verdichtungsquelle im Backup" } },
                o.getLong("before").also { require(it >= 0) { "Ungültige Verdichtungszeit im Backup" } })
            "c" -> Cutoff(o.getLong("ms").also { require(it >= 0) { "Ungültige Verdichtungsgrenze im Backup" } })
            "lc" -> LiveCutoff(o.getLong("ms").also { require(it >= 0) { "Ungültige Verdichtungsgrenze im Backup" } })
            "sc" -> SleepCutoff(o.getLong("ms").also { require(it >= 0) { "Ungültige Schlafdaten-Aufbewahrung im Backup" } })
            "ad" -> DeletedActivitySource(o.getString("sha").also { require(SHA.matches(it)) { "Ungültige Aktivitätslöschung im Backup" } })
            "t" -> Tombstone(FitRetentionLedger.parse(o))
            else -> throw IllegalArgumentException("Unbekannter Verdichtungseintrag im Backup")
        }
    }

    fun validateAll(lines: Sequence<String>): List<Line> = lines.map(::parse).toList().also { all ->
        val tombstones = all.filterIsInstance<Tombstone>().map { it.entry }
        require(tombstones.map { it.generation to it.sample }.toSet().size == tombstones.size) { "Duplicate compacted FIT identities" }
        for ((key, entries) in tombstones.groupBy { listOf(it.device,it.metric,it.unit,it.start.toString(),it.end.toString()) }) {
            val bucket = all.filterIsInstance<Bucket>().singleOrNull { it.r.tierHours==24 &&
                listOf(it.r.deviceId,it.r.metric,it.r.unit,it.r.startMs.toString(),it.r.endMs.toString())==key }
            val certificate = entries.first().coverage
            require(entries.map { it.sample }.toSet().size==entries.size && entries.all { it.coverage == certificate } &&
                entries.size.toLong()==certificate.count &&
                FitRetentionLedger.identityDigest(entries)==certificate.identityDigest) { "Invalid compacted FIT coverage certificate" }
            require(bucket != null && bucket.r.count==certificate.count && bucket.r.sum==certificate.sum &&
                bucket.r.min==certificate.minimum && bucket.r.max==certificate.maximum &&
                bucket.r.lastMs==certificate.lastMs && bucket.r.lastValue==certificate.lastValue) {
                "Missing or changed permanent compacted FIT coverage"
            }
        }
        require(all.filterIsInstance<Bucket>().map { Triple(it.r.deviceId + "|" + it.r.metric + "|" + it.r.unit, it.r.tierHours, it.r.startMs) }.toSet().size ==
            all.count { it is Bucket }) { "Doppelte Zusammenfassung im Backup" }
        require(all.filterIsInstance<FineBucket>().map {
            listOf(it.device, it.metric, it.unit, it.tier.toString(), it.start.toString(), it.live.toString())
        }.toSet().size == all.count { it is FineBucket }) { "Doppelte Feinaggregate im Backup" }
        require(all.count { it is Cutoff } <= 1 && all.count { it is LiveCutoff } <= 1 &&
            all.count { it is SleepCutoff } <= 1) { "Mehrere Verdichtungsgrenzen im Backup" }
        require(all.filterIsInstance<DeletedActivitySource>().map { it.sha }.distinct().size ==
            all.count { it is DeletedActivitySource }) { "Duplicate deleted activity source in backup" }
        require(all.filterIsInstance<LiveBucket>().map { Triple(it.r.metric + "|" + it.r.unit, it.r.tierHours, it.r.startMs) }.toSet().size ==
            all.count { it is LiveBucket }) { "Doppelte Zusammenfassung im Backup" }
    }

    /** Replaces rollups, thinning times and cutoff with the backup's (called after the data rows were restored). */
    fun restore(db: SQLiteDatabase, lines: List<Line>) {
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
        db.beginTransaction()
        try {
            replaceWithinTransaction(db, lines.asSequence())
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        }
    }

    /** Replaces derived rows inside the caller's data replacement transaction. */
    internal fun replaceWithinTransaction(db: SQLiteDatabase, lines: Sequence<Line>) {
        AggregationMaintenance.resetCheckpoint(db)
        FitRetentionLedger.clear(db)
        ObservationRollups.ensureSchema(db)
        FineObservationRollups.ensureSchema(db)
        db.execSQL("DELETE FROM ${FineObservationRollups.TABLE}")
        db.execSQL("DELETE FROM ${ObservationRollups.TABLE}"); db.execSQL("DELETE FROM ${ObservationRollups.THINNING_TABLE}")
        db.execSQL("DELETE FROM ${ObservationRollups.STATE_TABLE} WHERE key = 'raw_cutoff_ms'")
        SleepPhaseRetention.clear(db)
        ActivityDataDeletion.clear(db)
        LiveRollups.clearAll(db) // a backup without live lines: live rollups are recomputed from its events
        for (l in lines) when (l) {
                is Bucket -> db.execSQL("""INSERT INTO ${ObservationRollups.TABLE} (device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms,
                    value_count, value_sum, value_min, value_max, first_ms, last_ms, last_value, aggregation_version, computed_at_ms)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", arrayOf<Any>(l.r.deviceId, l.r.metric, l.r.unit, l.r.tierHours, l.r.startMs,
                    l.r.endMs, l.r.count, l.r.sum, l.r.min, l.r.max, l.r.firstMs, l.r.lastMs, l.r.lastValue, l.version, l.computedAtMs))
                is FineBucket -> db.execSQL("""INSERT INTO ${if (l.live) FineObservationRollups.LIVE_TABLE else FineObservationRollups.TABLE}
                    (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,value_count,
                     value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any>(
                    l.device,l.metric,l.unit,l.tier,l.start,l.end,l.count,l.sum,l.min,l.max,
                    l.last,l.lastValue,l.version))
                is Tombstone -> FitRetentionLedger.insert(db,l.entry)
                is Source -> db.execSQL("INSERT OR REPLACE INTO ${ObservationRollups.THINNING_TABLE}(source_sha256, before_ms) VALUES(?, ?)", arrayOf<Any>(l.sha, l.beforeMs))
                is Cutoff -> db.execSQL("INSERT OR REPLACE INTO ${ObservationRollups.STATE_TABLE}(key, value) VALUES('raw_cutoff_ms', ?)", arrayOf<Any>(l.ms))
                is LiveBucket -> db.execSQL("""INSERT OR REPLACE INTO ${LiveRollups.TABLE} (device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms,
                    value_count, value_sum, value_min, value_max, first_ms, last_ms, last_value, aggregation_version, computed_at_ms)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", arrayOf<Any>(l.r.deviceId, l.r.metric, l.r.unit, l.r.tierHours, l.r.startMs,
                    l.r.endMs, l.r.count, l.r.sum, l.r.min, l.r.max, l.r.firstMs, l.r.lastMs, l.r.lastValue, l.version, l.computedAtMs))
                is LiveCutoff -> LiveRollups.setCutoff(db, l.ms)
                is SleepCutoff -> SleepPhaseRetention.restoreCutoff(db, l.ms)
                is DeletedActivitySource -> ActivityDataDeletion.restore(db, l.sha)
            }
        FitRetentionLedger.verifyRestored(db)
    }
}
