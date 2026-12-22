package de.pulselibre

import android.content.Context
import java.time.Instant

/** Inputs for the locally stored device overview; timestamps retain the existing column semantics. */
internal data class DeviceStatsReadRequest(
    val services: List<Int>,
    val hourStart: Instant,
    val todayStart: Instant
)

/** Raw database facts used by the device overview, before source/UI mapping. */
internal data class DeviceStatsReadResult(
    val lastByService: Map<Int, Instant?>,
    val readingsLastHour: Int,
    val sessionsToday: Int,
    val reconnectsToday: Int,
    val totalEvents: Long,
    val databaseBytes: Long,
    val firstReading: Instant?
)

internal fun interface DeviceStatsReadPort {
    fun read(request: DeviceStatsReadRequest): DeviceStatsReadResult
}

/** Reads the device overview in five statements instead of one query per source plus four summaries. */
internal class DatabaseDeviceStatsReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val queryObserver: () -> Unit = {}
) : DeviceStatsReadPort {
    override fun read(request: DeviceStatsReadRequest): DeviceStatsReadResult {
        require(request.services.distinct().size == request.services.size) { "services must be unique" }
        val lastByService = LinkedHashMap<Int, Instant?>()
        request.services.forEach { lastByService[it] = null }
        var readingsLastHour = 0
        var sessionsToday = 0
        var reconnectsToday = 0
        var totalEvents = 0L
        var firstReading: Instant? = null

        helperFactory(context).use { helper ->
            val db = helper.readableDatabase
            if (request.services.isNotEmpty()) {
                val placeholders = request.services.joinToString(",") { "?" }
                queryObserver()
                db.rawQuery(
                    "SELECT service, MAX(dashboard_time) FROM events INDEXED BY events_dashboard_time " +
                        "WHERE kind = 'reading' AND service IN ($placeholders) GROUP BY service",
                    request.services.map(Int::toString).toTypedArray()
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.isNull(0) || cursor.isNull(1)) continue
                        val service = cursor.getInt(0)
                        lastByService[service] = runCatching { Instant.parse(cursor.getString(1)) }.getOrNull()
                    }
                }
            }
            queryObserver()
            db.rawQuery(
                "SELECT COUNT(*) FROM events WHERE kind = 'reading' AND dashboard_time >= ?",
                arrayOf(CirqaDatabase.timeKey(request.hourStart))
            ).use { if (it.moveToFirst()) readingsLastHour = it.getInt(0) }

            queryObserver()
            db.rawQuery(
                "SELECT kind, COUNT(*) FROM events WHERE kind IN ('session_start','reconnect_scheduled') AND received_at_utc >= ? GROUP BY kind",
                arrayOf(request.todayStart.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) when (cursor.getString(0)) {
                    "session_start" -> sessionsToday = cursor.getInt(1)
                    "reconnect_scheduled" -> reconnectsToday = cursor.getInt(1)
                }
            }

            queryObserver()
            db.rawQuery("SELECT COUNT(*) FROM events", null).use { if (it.moveToFirst()) totalEvents = it.getLong(0) }

            queryObserver()
            db.rawQuery("SELECT MIN(received_at_utc) FROM events WHERE kind = 'reading'", null).use {
                if (it.moveToFirst() && !it.isNull(0)) firstReading = runCatching { Instant.parse(it.getString(0)) }.getOrNull()
            }
        }
        return DeviceStatsReadResult(
            lastByService = lastByService,
            readingsLastHour = readingsLastHour,
            sessionsToday = sessionsToday,
            reconnectsToday = reconnectsToday,
            totalEvents = totalEvents,
            databaseBytes = context.getDatabasePath("cirqa_measurements.db").length(),
            firstReading = firstReading
        )
    }
}
