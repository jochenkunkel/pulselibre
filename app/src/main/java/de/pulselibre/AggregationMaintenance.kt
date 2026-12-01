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

    fun runAfterImport(
        context: Context,
        db: SQLiteDatabase,
        zone: ZoneId,
        nowMs: Long = System.currentTimeMillis()
    ): Result {
        val settings = AggregationPreferences.read(context)
        val written = FineObservationRollups.refreshRecent(db, zone, nowMs, settings)
        return Result(fineBucketsWritten = written)
    }
}
