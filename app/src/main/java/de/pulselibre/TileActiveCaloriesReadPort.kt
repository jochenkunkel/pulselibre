package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.time.LocalDate
import java.time.ZoneId

/** Bounded local-day window for the band's active-calorie counter shown on the tile. */
internal data class TileActiveCaloriesReadRequest(
    val dayStartMs: Long,
    val endMs: Long,
    val day: LocalDate,
    val zone: ZoneId
)

internal data class TileActiveCaloriesSnapshot(
    val dayTotal: MonitoringDailyTotals.DayTotal? = null,
    val latestMs: Long? = null
)

internal fun interface TileActiveCaloriesReadPort {
    fun read(request: TileActiveCaloriesReadRequest): TileActiveCaloriesSnapshot
}

/** Preserves the tile's best-effort behavior: an unreadable counter leaves both fields null. */
internal fun readTileActiveCaloriesOrEmpty(
    port: TileActiveCaloriesReadPort,
    request: TileActiveCaloriesReadRequest
): TileActiveCaloriesSnapshot = try {
    port.read(request)
} catch (_: Exception) { TileActiveCaloriesSnapshot() }

/**
 * SQLite adapter retaining the tile's existing read: active generations' monitoring records in
 * `[dayStartMs, endMs]`, local-day attribution, monotonic day total and newest sample time.
 */
internal class DatabaseTileActiveCaloriesReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val readSamples: (SQLiteDatabase, Long, Long) -> List<MonitoringDailyTotals.Sample> =
        { db, startMs, endMs -> MonitoringDailyTotals.readActiveCalories(db, startMs, endMs) },
    private val queryObserver: () -> Unit = {}
) : TileActiveCaloriesReadPort {
    override fun read(request: TileActiveCaloriesReadRequest): TileActiveCaloriesSnapshot =
        helperFactory(context).use { db ->
            queryObserver()
            read(db.readableDatabase, request, readSamples)
        }

    companion object {
        internal fun read(
            db: SQLiteDatabase,
            request: TileActiveCaloriesReadRequest,
            readSamples: (SQLiteDatabase, Long, Long) -> List<MonitoringDailyTotals.Sample> =
                { sqlite, startMs, endMs -> MonitoringDailyTotals.readActiveCalories(sqlite, startMs, endMs) },
        ): TileActiveCaloriesSnapshot {
            val samples = readSamples(db, request.dayStartMs, request.endMs)
                .filter { MonitoringDailyTotals.dayOf(it.timeMs, request.zone) == request.day }
            return TileActiveCaloriesSnapshot(
                dayTotal = MonitoringDailyTotals.totals(samples, request.zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)[request.day]
                    ?.takeIf { it.monotonic },
                latestMs = samples.maxOfOrNull { it.timeMs }
            )
        }
    }
}

/** Active-calories read port bound to a caller-owned database session (batch reader). */
internal class SessionTileActiveCaloriesReadPort(private val db: SQLiteDatabase) : TileActiveCaloriesReadPort {
    override fun read(request: TileActiveCaloriesReadRequest): TileActiveCaloriesSnapshot =
        DatabaseTileActiveCaloriesReadPort.read(db, request)
}
