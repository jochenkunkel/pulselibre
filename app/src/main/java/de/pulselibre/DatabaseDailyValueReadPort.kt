package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.time.Instant

/** SQLite adapter for the existing daily trend sample contract. */
internal class DatabaseDailyValueReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : DailyValueReadPort, DashboardObservationReadPort {
    override fun read(
        metric: DashboardMeasurement,
        startInclusive: Instant,
        endExclusive: Instant
    ): List<Pair<Instant, Double>> = helperFactory(context).use { db ->
        readEvents(db.readableDatabase, metric, startInclusive, endExclusive)
    }

    override fun readObserved(
        metric: DashboardMeasurement,
        startInclusive: Instant,
        endExclusive: Instant,
    ): List<DashboardObservation> = helperFactory(context).use { db ->
        readObservedEvents(db.readableDatabase, metric, startInclusive, endExclusive)
    }

    companion object {
        private inline fun scanPayloads(
            db: SQLiteDatabase,
            metric: DashboardMeasurement,
            startInclusive: Instant,
            endExclusive: Instant,
            consume: (String) -> Unit,
        ) {
            db.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = ?
                   AND dashboard_time >= ? AND dashboard_time < ? AND payload_json LIKE ?""",
                arrayOf(metric.service.toString(), CirqaDatabase.timeKey(startInclusive), CirqaDatabase.timeKey(endExclusive),
                    "%\"${metric.key}\"%")
            ).use { cursor ->
                while (cursor.moveToNext()) consume(cursor.getString(0))
            }
        }

        /** Shared SQL/JSON contract for the typed daily-value reader and batched trend-card adapter. */
        internal fun readEvents(
            db: SQLiteDatabase,
            metric: DashboardMeasurement,
            startInclusive: Instant,
            endExclusive: Instant
        ): List<Pair<Instant, Double>> {
            val rows = ArrayList<Pair<Instant, Double>>()
            scanPayloads(db, metric, startInclusive, endExclusive) { payload ->
                val event = runCatching { JSONObject(payload) }.getOrNull() ?: return@scanPayloads
                val time = runCatching { Instant.parse(event.getString("received_at_utc")) }.getOrNull() ?: return@scanPayloads
                val value = metric.value(event) ?: return@scanPayloads
                if (time >= startInclusive && time < endExclusive) rows += time to value.toDouble()
            }
            return rows
        }

        /** Same event scan, preserving each event's stable payload/line identity (#1418 B6/N14). */
        internal fun readObservedEvents(
            db: SQLiteDatabase,
            metric: DashboardMeasurement,
            startInclusive: Instant,
            endExclusive: Instant,
        ): List<DashboardObservation> {
            val rows = ArrayList<DashboardObservation>()
            scanPayloads(db, metric, startInclusive, endExclusive) { payload ->
                val event = runCatching { JSONObject(payload) }.getOrNull() ?: return@scanPayloads
                val time = runCatching { Instant.parse(event.getString("received_at_utc")) }.getOrNull() ?: return@scanPayloads
                val value = metric.value(event) ?: return@scanPayloads
                if (time >= startInclusive && time < endExclusive) {
                    rows += DashboardObservation(
                        source = DashboardObservationSource.LIVE,
                        time = time,
                        value = value.toDouble(),
                        identity = dashboardPayloadIdentity(payload),
                    )
                }
            }
            return rows
        }

        /** One SQL scan for a complete-day range and a containing range (today-inclusive steps). */
        internal fun readEventsForNestedWindows(
            db: SQLiteDatabase,
            metric: DashboardMeasurement,
            startInclusive: Instant,
            completeDaysEndExclusive: Instant,
            extendedEndExclusive: Instant
        ): Pair<List<Pair<Instant, Double>>, List<Pair<Instant, Double>>> {
            val complete = ArrayList<Pair<Instant, Double>>()
            val extended = ArrayList<Pair<Instant, Double>>()
            val startKey = CirqaDatabase.timeKey(startInclusive)
            val completeEndKey = CirqaDatabase.timeKey(completeDaysEndExclusive)
            db.rawQuery(
                """SELECT payload_json, dashboard_time FROM events WHERE kind = 'reading' AND service = ?
                   AND dashboard_time >= ? AND dashboard_time < ? AND payload_json LIKE ?""",
                arrayOf(metric.service.toString(), startKey, CirqaDatabase.timeKey(extendedEndExclusive), "%\"${metric.key}\"%")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val dashboardTime = cursor.getString(1)
                    val event = runCatching { JSONObject(cursor.getString(0)) }.getOrNull() ?: continue
                    val time = runCatching { Instant.parse(event.getString("received_at_utc")) }.getOrNull() ?: continue
                    val value = metric.value(event) ?: continue
                    if (time < startInclusive || time >= extendedEndExclusive) continue
                    val row = time to value.toDouble()
                    extended += row
                    if (dashboardTime < completeEndKey && time < completeDaysEndExclusive) complete += row
                }
            }
            return complete to extended
        }
    }
}
