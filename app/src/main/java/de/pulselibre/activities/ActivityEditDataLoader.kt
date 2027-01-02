package de.pulselibre.activities

import android.content.Context
import de.pulselibre.CirqaDatabase
import de.pulselibre.positiontracking.PositionPoint
import java.util.TreeMap

/**
 * Loads one bounded editor dataset on a worker thread (#1419 AP3/AP12). Activity-archive series are preferred for
 * this activity; the indexed unified band series of the same device fills measurements before/after the original
 * window and missing metrics. Raw observations, FIT files and stored archive rows are only read.
 */
internal object ActivityEditDataLoader {
    private val DB_METRICS = listOf(
        "heart_rate", "bpm", "spo2", "spo2_percent", "speed", "distance", "altitude", "cadence",
        "cadence_fraction", "power", "respiration", "breaths_per_min", "steps", "rr_ms",
    )

    fun load(
        context: Context,
        entry: ActivityEntry,
        points: List<PositionPoint>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): ActivityEditDataset {
        require(windowEndMs > windowStartMs)
        val maps = LinkedHashMap<String, TreeMap<Long, Double>>()
        fun add(rawMetric: String, timeMs: Long, value: Double, overwrite: Boolean) {
            if (!value.isFinite() || timeMs !in windowStartMs..windowEndMs) return
            val key = canonicalActivityMetric(rawMetric) ?: return
            val map = maps.getOrPut(key) { TreeMap() }
            if (overwrite) map[timeMs] = value else map.putIfAbsent(timeMs, value)
        }

        readArchive(context, entry, ::add)
        val device = entry.band?.sourceDeviceId?.takeIf { it.isNotBlank() }
        if (device != null) readUnified(context, device, windowStartMs, windowEndMs, ::add)

        return ActivityEditDataset(
            activityKey = entry.key,
            originalStartMs = entry.startMs,
            originalEndMs = entry.endMs ?: entry.startMs,
            points = points.sortedBy { it.timeMs },
            series = maps.mapValues { (_, rows) -> rows.map { ActivityEditSample(it.key, it.value) } },
            originalBand = entry.band,
            originalTrack = entry.track,
        )
    }

    private fun readArchive(
        context: Context,
        entry: ActivityEntry,
        add: (String, Long, Double, Boolean) -> Unit,
    ) {
        if (!context.getDatabasePath(ActivityDatabase.NAME).isFile) return
        try {
            ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                val placeholders = DB_METRICS.joinToString(",") { "?" }
                val args = (listOf(entry.key) + DB_METRICS).toTypedArray()
                db.rawQuery(
                    """SELECT metric, measured_at_ms, value FROM ${ActivityDatabase.SERIES}
                       WHERE activity_key = ? AND metric IN ($placeholders)
                       ORDER BY measured_at_ms, metric""",
                    args,
                ).use { c ->
                    while (c.moveToNext()) add(c.getString(0), c.getLong(1), c.getDouble(2), true)
                }
            }
        } catch (_: Exception) {
            // A busy/absent archive leaves the editor with bounded unified data instead of failing the screen.
        }
    }

    private fun readUnified(
        context: Context,
        deviceId: String,
        windowStartMs: Long,
        windowEndMs: Long,
        add: (String, Long, Double, Boolean) -> Unit,
    ) {
        if (!context.getDatabasePath(CirqaDatabase.DATABASE_NAME).isFile) return
        try {
            CirqaDatabase(context).use { helper ->
                // Read the active FIT generations directly instead of refreshing/mutating the derived
                // unified_measurements table from this read path. Opening the editor must not create migration
                // generations or change the activity-archive source signature as a side effect.
                val db = helper.readableDatabase
                val placeholders = DB_METRICS.joinToString(",") { "?" }
                val args = (listOf(deviceId) + DB_METRICS + listOf(windowStartMs.toString(), windowEndMs.toString())).toTypedArray()
                var added = 0
                try {
                    db.rawQuery(
                        """SELECT g.metric, g.measured_at_ms, g.value
                           FROM fit_generation_observations g
                           JOIN fit_active_generations a ON a.generation_id = g.generation_id
                           WHERE g.device_id = ? AND g.metric IN ($placeholders)
                             AND g.measured_at_ms >= ? AND g.measured_at_ms <= ?
                             AND (g.timestamp_origin = 'UNKNOWN' OR NOT EXISTS (
                                 SELECT 1 FROM fit_generation_observations g2
                                 JOIN fit_active_generations a2 ON a2.generation_id = g2.generation_id
                                 WHERE g2.measured_at_ms = g.measured_at_ms AND g2.metric = g.metric
                                   AND g2.device_id = g.device_id AND g2.unit = g.unit AND g2.value = g.value
                                   AND g2.timestamp_origin <> 'UNKNOWN' AND a2.source_sha256 < a.source_sha256))
                           ORDER BY g.measured_at_ms, g.metric, g.sample_id""",
                        args,
                    ).use { c ->
                        while (c.moveToNext()) {
                            add(c.getString(0), c.getLong(1), c.getDouble(2), false)
                            added++
                        }
                    }
                } catch (_: Exception) {
                    // Older/restored stores may not have the generation tables; try the derived table read-only.
                }
                if (added == 0) {
                    // Fallback for a restored/legacy store with a prebuilt derived projection only; read-only.
                    val hasUnified = db.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='unified_measurements'", null,
                    ).use { it.moveToFirst() }
                    if (hasUnified) {
                        val unifiedArgs = (listOf(deviceId) + DB_METRICS + listOf(windowStartMs.toString(), windowEndMs.toString())).toTypedArray()
                        db.rawQuery(
                            """SELECT metric, measured_at_ms, value FROM unified_measurements
                               WHERE origin = 'band' AND display_duplicate = 0 AND device_id = ?
                                 AND metric IN ($placeholders)
                                 AND measured_at_ms >= ? AND measured_at_ms <= ?
                               ORDER BY measured_at_ms, metric""",
                            unifiedArgs,
                        ).use { c ->
                            while (c.moveToNext()) add(c.getString(0), c.getLong(1), c.getDouble(2), false)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Keep the archived activity series; the editor still works without extended unified rows.
        }
    }
}
