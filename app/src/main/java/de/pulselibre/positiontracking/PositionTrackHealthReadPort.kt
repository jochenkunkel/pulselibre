package de.pulselibre.positiontracking

import android.content.Context
import de.pulselibre.CirqaDatabase
import de.pulselibre.UnifiedMeasurements

/** Explicitly bounded read used only when exporting a position track with nearby health samples. */
internal data class PositionTrackHealthReadRequest(val startInclusiveMs: Long, val endExclusiveMs: Long)

internal data class PositionTrackHealthSample(val metric: String, val measuredAtMs: Long, val value: Double)

internal fun interface PositionTrackHealthReadPort {
    fun read(request: PositionTrackHealthReadRequest): List<PositionTrackHealthSample>
}

/** Storage adapter for the existing unified projection plus the raw observation fallback rows. */
internal class DatabasePositionTrackHealthReadPort(
    context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : PositionTrackHealthReadPort {
    private val contextRef = context

    override fun read(request: PositionTrackHealthReadRequest): List<PositionTrackHealthSample> =
        helperFactory(contextRef).use { db ->
            val unified = UnifiedMeasurements(db.writableDatabase)
            unified.refresh()
            val metrics = setOf("bpm", "heart_rate", "spo2_percent", "spo2")
            val projected = unified.seriesRows(metrics, request.startInclusiveMs, request.endExclusiveMs)
                .map { PositionTrackHealthSample(it.first, it.second, it.third) }
            val observations = try {
                val out = ArrayList<PositionTrackHealthSample>()
                db.readableDatabase.rawQuery(
                    "SELECT metric, measured_at_ms, value FROM observations WHERE metric IN ('heart_rate','spo2') AND measured_at_ms >= ? AND measured_at_ms < ?",
                    arrayOf(request.startInclusiveMs.toString(), request.endExclusiveMs.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        out.add(PositionTrackHealthSample(cursor.getString(0), cursor.getLong(1), cursor.getDouble(2)))
                    }
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
            projected + observations
        }
}
