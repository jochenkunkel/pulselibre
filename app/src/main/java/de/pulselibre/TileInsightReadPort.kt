package de.pulselibre

import android.content.Context
import java.time.Instant

/** Time-of-day windows for the previous local days, all measured against stored dashboard timestamps. */
internal data class TileWeekTimeReadRequest(
    val metric: DashboardMeasurement,
    val cumulative: Boolean,
    val windows: List<Pair<Instant, Instant>>
)

/** One result per non-empty window, in request order; cumulative metrics use the latest row in that window. */
internal fun interface TileWeekTimeReadPort {
    fun read(request: TileWeekTimeReadRequest): List<Double>
}

/** Reads the enclosing interval once, then applies the existing per-window cumulative/gauge semantics. */
internal class DatabaseTileWeekTimeReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val queryObserver: () -> Unit = {}
) : TileWeekTimeReadPort {
    override fun read(request: TileWeekTimeReadRequest): List<Double> {
        if (request.windows.isEmpty()) return emptyList()
        val (sql, arguments) = query(request)
        return helperFactory(context).use { helper ->
            val perWindow = request.windows.map { ArrayList<Double>() }
            val latestCumulative = arrayOfNulls<Double>(request.windows.size)
            queryObserver()
            helper.readableDatabase.rawQuery(sql, arguments).use { cursor ->
                while (cursor.moveToNext()) {
                    val windowId = cursor.getInt(0)
                    val payload = runCatching { org.json.JSONObject(cursor.getString(2)) }.getOrNull() ?: continue
                    val value = request.metric.value(payload)?.toDouble() ?: continue
                    if (request.cumulative) {
                        // Keep cumulative values inside the same ±30 minute time-of-day window: rows arrive newest
                        // first, matching the previous ORDER BY dashboard_time DESC LIMIT 1 contract.
                        if (latestCumulative[windowId] == null) latestCumulative[windowId] = value
                    } else {
                        perWindow[windowId] += value
                    }
                }
            }
            request.windows.indices.mapNotNull { index ->
                if (request.cumulative) latestCumulative[index]
                else perWindow[index].takeIf { it.isNotEmpty() }?.average()
            }
        }
    }

    companion object {
        internal fun query(request: TileWeekTimeReadRequest): Pair<String, Array<String>> {
            val windowValues = request.windows.indices.joinToString(",") { "($it, ?, ?)" }
            val arguments = request.windows.flatMap { (from, to) ->
                listOf(CirqaDatabase.timeKey(from), CirqaDatabase.timeKey(to))
            } + listOf(request.metric.service.toString(), "%\"${request.metric.key}\"%")
            return """WITH windows(window_id, start_time, end_time) AS (VALUES $windowValues)
                      SELECT windows.window_id, events.dashboard_time, events.payload_json
                      FROM windows JOIN events ON events.kind = 'reading' AND events.service = ?
                        AND events.dashboard_time >= windows.start_time AND events.dashboard_time <= windows.end_time
                      WHERE events.payload_json LIKE ?
                      ORDER BY windows.window_id, events.dashboard_time DESC""" to arguments.toTypedArray()
        }
    }
}
