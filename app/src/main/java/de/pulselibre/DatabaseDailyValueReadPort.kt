package de.pulselibre

import android.content.Context
import org.json.JSONObject
import java.time.Instant

/** SQLite adapter for the existing daily trend sample contract. */
internal class DatabaseDailyValueReadPort(private val context: Context) : DailyValueReadPort {
    override fun read(
        metric: DashboardMeasurement,
        startInclusive: Instant,
        endExclusive: Instant
    ): List<Pair<Instant, Double>> {
        val rows = ArrayList<Pair<Instant, Double>>()
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = ?
                   AND dashboard_time >= ? AND dashboard_time < ? AND payload_json LIKE ?""",
                arrayOf(metric.service.toString(), CirqaDatabase.timeKey(startInclusive), CirqaDatabase.timeKey(endExclusive),
                    "%\"${metric.key}\"%")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val event = runCatching { JSONObject(cursor.getString(0)) }.getOrNull() ?: continue
                    val time = runCatching { Instant.parse(event.getString("received_at_utc")) }.getOrNull() ?: continue
                    val value = metric.value(event) ?: continue
                    if (time >= startInclusive && time < endExclusive) rows += time to value.toDouble()
                }
            }
        }
        return rows
    }
}
