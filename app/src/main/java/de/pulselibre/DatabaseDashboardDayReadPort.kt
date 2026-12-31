package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.time.Instant

/** SQLite adapter for the typed dashboard-day read contract. One database handle serves raw and rollup reads. */
internal class DatabaseDashboardDayReadPort(context: Context) : DashboardDayReadPort {
    // Keep the supplied context: isolated ContextWrappers override the database path in tests.
    private val databaseContext = context

    override fun <T> read(
        metric: DashboardMeasurement,
        day: DashboardDay,
        now: Instant,
        block: DashboardDayReadSession.() -> T
    ): T = CirqaDatabase(databaseContext).use { helper ->
        session(helper.readableDatabase, metric, day, now, block)
    }

    companion object {
        /** Executes one day read on an already-open database session (used by the overview tile batch reader). */
        internal fun <T> session(
            db: SQLiteDatabase,
            metric: DashboardMeasurement,
            day: DashboardDay,
            now: Instant,
            block: DashboardDayReadSession.() -> T
        ): T {
            val session = object : DashboardDayReadSession {
                override fun forEachEventPayload(consume: (String) -> Unit) {
                    val query = """SELECT payload_json FROM events WHERE kind = 'reading' AND service = ?
                        AND dashboard_time >= ? AND dashboard_time < ? AND dashboard_time <= ?
                        ORDER BY dashboard_time, id"""
                    db.rawQuery(query, arrayOf(metric.service.toString(),
                        CirqaDatabase.timeKey(day.start), CirqaDatabase.timeKey(day.end),
                        CirqaDatabase.timeKey(now))).use { cursor ->
                        while (cursor.moveToNext()) consume(cursor.getString(0))
                    }
                }

                override fun rollupsIfCompacted(): List<ObservationRollups.Rollup>? {
                    if (day.end.toEpochMilli() > LiveRollups.liveCutoff(db)) return null
                    return LiveRollups.forDisplay(db, day.start.toEpochMilli(), day.end.toEpochMilli())
                }
            }
            return session.block()
        }
    }
}

/** Read port bound to a caller-owned SQLite session so a tile batch shares one database helper. */
internal class SessionDashboardDayReadPort(private val db: SQLiteDatabase) : DashboardDayReadPort {
    override fun <T> read(
        metric: DashboardMeasurement,
        day: DashboardDay,
        now: Instant,
        block: DashboardDayReadSession.() -> T
    ): T = DatabaseDashboardDayReadPort.session(db, metric, day, now, block)
}
