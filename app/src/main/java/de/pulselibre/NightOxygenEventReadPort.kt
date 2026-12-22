package de.pulselibre

import android.content.Context
import org.json.JSONObject
import java.time.Instant

/** An event selected by its persisted dashboard timestamp, retaining its original received timestamp. */
internal data class NightOxygenEventReadRequest(
    val dashboardStartInclusive: Instant,
    val dashboardEndExclusive: Instant
)

internal data class NightOxygenEventSample(val receivedAt: Instant, val value: Double)

internal fun interface NightOxygenEventReadPort {
    fun read(request: NightOxygenEventReadRequest): List<NightOxygenEventSample>
}

/** Reads the live-event side of the night series; FIT observations stay on the historical repository contract. */
internal class DatabaseNightOxygenEventReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val queryObserver: () -> Unit = {}
) : NightOxygenEventReadPort {
    override fun read(request: NightOxygenEventReadRequest): List<NightOxygenEventSample> {
        val metric = DashboardMeasurement.OXYGEN
        return helperFactory(context).use { helper ->
            val result = ArrayList<NightOxygenEventSample>()
            queryObserver()
            helper.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = ?
                   AND dashboard_time >= ? AND dashboard_time < ? AND payload_json LIKE ?""",
                arrayOf(metric.service.toString(), CirqaDatabase.timeKey(request.dashboardStartInclusive),
                    CirqaDatabase.timeKey(request.dashboardEndExclusive), "%\"${metric.key}\"%")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val event = runCatching { JSONObject(cursor.getString(0)) }.getOrNull() ?: continue
                    val receivedAt = runCatching { Instant.parse(event.getString("received_at_utc")) }.getOrNull() ?: continue
                    val value = metric.value(event) ?: continue
                    result += NightOxygenEventSample(receivedAt, value.toDouble())
                }
            }
            result
        }
    }
}
