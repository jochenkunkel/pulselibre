package de.pulselibre

import android.content.Context
import org.json.JSONObject
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/** Raw SpO₂ readings (phone live and band FIT) of the last completed clock night (22:00–06:00 local); no sleep intervals involved. */
internal class NightOxygenReader(private val context: Context) {
    data class Night(val start: Instant, val end: Instant, val samples: List<NocturnalOxygen.Sample>)

    fun lastNightWindow(now: Instant, zone: ZoneId): Pair<Instant, Instant> = window(now, zone)

    fun read(now: Instant, zone: ZoneId): Night {
        val (start, end) = lastNightWindow(now, zone)
        val metric = DashboardMeasurement.OXYGEN
        val out = ArrayList<NocturnalOxygen.Sample>()
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = ?
                   AND dashboard_time >= ? AND dashboard_time < ? AND payload_json LIKE ?""",
                arrayOf(metric.service.toString(), CirqaDatabase.timeKey(start), CirqaDatabase.timeKey(end),
                    "%\"${metric.key}\"%")
            ).use { c ->
                while (c.moveToNext()) {
                    val e = runCatching { JSONObject(c.getString(0)) }.getOrNull() ?: continue
                    val t = runCatching { Instant.parse(e.getString("received_at_utc")) }.getOrNull() ?: continue
                    val v = metric.value(e) ?: continue
                    out.add(NocturnalOxygen.Sample(t, v.toInt()))
                }
            }
            // #1032: the band's own night SpO₂ (FIT, band time) counts too; without it the card showed ~1 % coverage
            // whenever the phone was not recording live overnight. Same instant from both origins is kept once.
            runCatching {
                UnifiedMeasurements(db.writableDatabase).points(MeasurementOrigin.BAND, "spo2", start.toEpochMilli(), end.toEpochMilli())
                    .forEach { (ms, value, _) -> out.add(NocturnalOxygen.Sample(Instant.ofEpochMilli(ms), value.toInt())) }
            }
        }
        return Night(start, end, out)
    }

    companion object {
        /** Last completed clock night 22:00–06:00 local time; real elapsed time across daylight-saving changes. */
        fun window(now: Instant, zone: ZoneId): Pair<Instant, Instant> {
            val today = now.atZone(zone).toLocalDate()
            val endDay = if (now.atZone(zone).toLocalTime() >= LocalTime.of(6, 0)) today else today.minusDays(1)
            val end = endDay.atTime(6, 0).atZone(zone).toInstant()
            val start = endDay.minusDays(1).atTime(22, 0).atZone(zone).toInstant()
            return start to end
        }
    }
}
