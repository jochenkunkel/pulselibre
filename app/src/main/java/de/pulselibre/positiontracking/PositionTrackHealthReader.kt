package de.pulselibre.positiontracking

import android.content.Context
import de.pulselibre.CirqaDatabase
import de.pulselibre.UnifiedMeasurements

/** Reads the nearby health series included in an explicitly exported position track. */
internal class PositionTrackHealthReader(private val context: Context) {
    fun read(session: PositionSession): Map<String, List<Pair<Long, Double>>> = try {
        CirqaDatabase(context).use { db ->
            val unified = UnifiedMeasurements(db.writableDatabase)
            unified.refresh()
            val from = session.startMs - 60_000L
            val to = (session.endMs ?: System.currentTimeMillis()) + 60_000L
            val metrics = setOf("bpm", "heart_rate", "spo2_percent", "spo2")
            val rows = unified.seriesRows(metrics, from, to) + try {
                val out = ArrayList<Triple<String, Long, Double>>()
                db.readableDatabase.rawQuery(
                    "SELECT metric, measured_at_ms, value FROM observations WHERE metric IN ('heart_rate','spo2') AND measured_at_ms >= ? AND measured_at_ms < ?",
                    arrayOf(from.toString(), to.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        out.add(Triple(cursor.getString(0), cursor.getLong(1), cursor.getDouble(2)))
                    }
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
            PositionTrackHealthProjector.project(rows)
        }
    } catch (_: Exception) {
        emptyMap()
    }
}

internal object PositionTrackHealthProjector {
    fun project(rows: List<Triple<String, Long, Double>>): Map<String, List<Pair<Long, Double>>> {
        val uniqueRows = rows.distinctBy {
            Triple(if (it.first.startsWith("spo2")) "s" else "h", it.second, it.third)
        }
        return mapOf(
            "heartRateBpm" to uniqueRows.filter { it.first == "bpm" || it.first == "heart_rate" }
                .filter { it.third in 1.0..240.0 }.map { it.second to it.third },
            "spo2Percent" to uniqueRows.filter { it.first == "spo2_percent" || it.first == "spo2" }
                .filter { it.third in 50.0..100.0 }.map { it.second to it.third }
        ).mapValues { (_, values) -> values.sortedBy { it.first } }.filterValues { it.isNotEmpty() }
    }
}
