package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import de.pulselibre.activities.BandSession
import de.pulselibre.activities.DatabaseActivitiesReadPort

/** Bounded day window for the sleep-stage and activity strips of the day timeline. */
internal data class DayTimelineStripRequest(
    val dayStartMs: Long,
    val dayEndMs: Long
)

internal data class DayTimelineStripSnapshot(
    val sleep: List<SleepStages.Segment> = emptyList(),
    val activities: List<BandSession> = emptyList()
)

/** Typed boundary for the day timeline's reported sleep and activity intervals. */
internal fun interface DayTimelineStripsReadPort {
    fun read(request: DayTimelineStripRequest): DayTimelineStripSnapshot
}

/** Preserves the dialog's best-effort behavior: an unavailable strip read leaves both strips empty. */
internal fun readDayTimelineStrips(
    port: DayTimelineStripsReadPort,
    request: DayTimelineStripRequest
): DayTimelineStripSnapshot = try {
    port.read(request)
} catch (_: Exception) { DayTimelineStripSnapshot() }

/**
 * SQLite adapter retaining the dialog's combined read: one helper, one projection refresh, the existing
 * sleep-stage window and the reported activity sessions overlapping the local day.
 */
internal class DatabaseDayTimelineStripsReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val refreshProjection: (UnifiedMeasurements) -> Unit = { it.refreshForRead() },
    private val readSessions: (SQLiteDatabase) -> List<BandSession> = DatabaseActivitiesReadPort::readBandSessions
) : DayTimelineStripsReadPort {
    override fun read(request: DayTimelineStripRequest): DayTimelineStripSnapshot = helperFactory(context).use { db ->
        val unified = UnifiedMeasurements(db.writableDatabase)
        refreshProjection(unified)
        val night = SleepStages.of(
            unified.points(
                MeasurementOrigin.BAND,
                SleepStages.METRIC,
                request.dayStartMs - SleepStages.WINDOW_MS,
                request.dayEndMs + 1
            )
        )
        DayTimelineStripSnapshot(
            sleep = SleepStages.segments(night.events)
                .filter { it.endMs > request.dayStartMs && it.startMs < request.dayEndMs },
            activities = (de.pulselibre.activities.ActivityRepository.bandSessions(context)
                ?: de.pulselibre.activities.ActivityEditApplication.applyToBands(context, readSessions(db.readableDatabase)))
                .filter { it.endMs > request.dayStartMs && it.startMs < request.dayEndMs }
        )
    }
}
