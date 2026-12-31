package de.pulselibre.activities

import android.content.Context
import de.pulselibre.CirqaDatabase
import de.pulselibre.UnifiedMeasurements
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
        try {
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                val db = helper.writableDatabase
                UnifiedMeasurements(db).refreshForRead()
                val placeholders = DB_METRICS.joinToString(",") { "?" }
                val args = (listOf(deviceId) + DB_METRICS + listOf(windowStartMs.toString(), windowEndMs.toString())).toTypedArray()
                db.rawQuery(
                    """SELECT metric, measured_at_ms, value FROM unified_measurements
                       WHERE origin = 'band' AND display_duplicate = 0 AND device_id = ?
                         AND metric IN ($placeholders)
                         AND measured_at_ms >= ? AND measured_at_ms <= ?
                       ORDER BY measured_at_ms, metric""",
                    args,
                ).use { c ->
                    while (c.moveToNext()) add(c.getString(0), c.getLong(1), c.getDouble(2), false)
                }
            }
        } catch (_: Exception) {
            // Keep the archived activity series; the editor still works without extended unified rows.
        }
    }
}
