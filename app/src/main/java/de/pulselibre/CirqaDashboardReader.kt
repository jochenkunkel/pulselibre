package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime

import android.content.Context
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * Read-only view of the canonical CIRQA SQLite database. Never modifies the running
 * collection or invents missing readings. Reads stored SQLite events only.
 */
internal class CirqaDashboardReader(private val context: Context) {
    data class Sample(val value: String, val receivedAt: Instant)
    data class Summary(
        val metrics: List<DashboardMetric>,
        val samples: Int,
        val bytes: Long,
        val activity: StepActivityEstimate,
        val bodyBattery: Int? = null,
        val stress: Int? = null,
        val energyForecast: EnergyLevelForecast.Result? = null,
    )

    fun read(now: Instant = Instant.now(), includeTotals: Boolean = true): Summary {
        val latest = mutableMapOf<Int, Pair<Instant, JSONObject>>()
        val stepObservations = mutableListOf<StepObservation>()
        val zone = ZoneId.systemDefault()
        val settings = ActivityDetectionPreference.read(context)
        val services = GarminRealtime.SUPPORTED_SERVICES.joinToString(",")
        val dayStart = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
        val windowStart = maxOf(dayStart, now.minusSeconds(settings.windowMinutes * 60L))
        val cutoff = now.plusSeconds(60)
        val records = mutableListOf<String>()
        val totals = CirqaDatabase(context).use { db ->
            val sql = db.readableDatabase
            val eligible = "kind = 'reading' AND service IN ($services) AND dashboard_time <= ?"
            for (service in GarminRealtime.SUPPORTED_SERVICES) {
                val query = """SELECT payload_json FROM events WHERE service = ? AND kind = 'reading'
                    AND dashboard_time <= ? ORDER BY dashboard_time DESC, id ASC LIMIT 1"""
                sql.rawQuery(query, arrayOf(service.toString(), CirqaDatabase.timeKey(cutoff))).use { cursor ->
                    if (cursor.moveToFirst()) records.add(cursor.getString(0))
                }
            }
            sql.rawQuery("""SELECT payload_json FROM events WHERE service = 7 AND kind = 'reading'
                AND dashboard_time BETWEEN ? AND ? ORDER BY id""",
                arrayOf(CirqaDatabase.timeKey(windowStart), CirqaDatabase.timeKey(now))).use { cursor ->
                while (cursor.moveToNext()) records.add(cursor.getString(0))
            }
            if (!includeTotals) return@use 0 to 0L
            val count = sql.rawQuery("SELECT COUNT(*) FROM events WHERE $eligible", arrayOf(CirqaDatabase.timeKey(cutoff))).use {
                it.moveToFirst()
                it.getInt(0)
            }
            count to db.eventBytes()
        }
        records.distinct().forEach { line ->
            val item = try { JSONObject(line) } catch (_: Exception) { return@forEach }
            if (item.optString("type") != "reading" || item.optInt("schema") != 1) return@forEach
            val time = try { Instant.parse(item.getString("received_at_utc")) } catch (_: Exception) { return@forEach }
            if (time.isAfter(now.plusSeconds(60))) return@forEach
            val service = item.optInt("service", -1)
            if (service !in GarminRealtime.SUPPORTED_SERVICES) return@forEach
            if (service == 7 && time.atZone(ZoneId.systemDefault()).toLocalDate() != now.atZone(ZoneId.systemDefault()).toLocalDate()) return@forEach
            if (service == 7 && !time.isAfter(now)) {
                val steps = item.optLong("steps", Long.MIN_VALUE)
                if (steps in 0L..0xFFFF_FFFFL) stepObservations += StepObservation(time.toEpochMilli(), steps)
            }
            if (latest[service]?.first?.isBefore(time) != false) latest[service] = time to item
        }
        val result = DashboardMeasurement.entries.map { measurement ->
            val pair = latest[measurement.service]
            val good = pair?.second?.let(measurement::value)
            val receivedAt = pair?.takeIf { !it.second.isNull(measurement.key) }?.first
            val unit = when (measurement) {
                DashboardMeasurement.STRESS, DashboardMeasurement.BODY_BATTERY -> "/ 100"
                DashboardMeasurement.RESPIRATION -> "/ min"
                else -> measurement.unit
            }
            DashboardMetric(measurement.title, good?.let { "$it $unit".trim() } ?: "Keine Messdaten",
                if (good == null) "Nicht gemessen oder ungültig" else "Quelle: CIRQA-Service ${measurement.service}",
                receivedAt)
        } + listOf(
            DashboardMetric("Schlaf", "Keine Messdaten", "Schlafphasen/-dauer erfordern validierte FIT-Historie"),
            DashboardMetric("Ground Rules", "Quellen & Grenzen", "Keine Diagnosen; keine geschätzten Werte; kein RR→RMSSD ohne Zeitreihe")
        )
        val activity = estimateStepActivity(stepObservations, now, zone, settings)
        val bodyBattery = latest[DashboardMeasurement.BODY_BATTERY.service]?.second
            ?.let(DashboardMeasurement.BODY_BATTERY::value)?.toInt()
        val stress = latest[DashboardMeasurement.STRESS.service]?.second
            ?.let(DashboardMeasurement.STRESS::value)?.toInt()
        val energySettings = EnergyLevelPreferences.read(context)
        val nowLocal = now.atZone(zone)
        val profile = EnergyLevelPreferences.profile(context, nowLocal.toLocalDate())
        val energyForecast = when {
            !energySettings.enabled -> EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null,
                EnergyLevelForecast.Quality.NONE, reason = "display_disabled")
            !energySettings.goalEnabled -> EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null,
                EnergyLevelForecast.Quality.NONE, reason = "goal_disabled")
            EnergyLevelForecast.bmrKcal(profile) == null ->
                EnergyLevelForecast.calculate(profile, energySettings, nowLocal, null, emptyMap())
            else -> {
            val candidates = ArrayList<EnergyLevelForecast.ActiveEnergy>()
            val rangeStart = nowLocal.toLocalDate().minusDays(EnergyLevelForecast.CALIBRATION_WINDOW_DAYS.toLong())
                .atStartOfDay(zone).toInstant().toEpochMilli()
            val todayStart = nowLocal.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
            val energyData = try {
                CirqaDatabase(context).use { db ->
                    val sql = db.readableDatabase
                    val rows = MonitoringDailyTotals.readActiveCalories(sql, rangeStart, now.toEpochMilli())
                    val live = readLiveActiveEnergy(sql, todayStart, now, zone)
                    rows to live
                }
            } catch (_: Exception) { emptyList<MonitoringDailyTotals.Sample>() to null }
            val energyRows = energyData.first
            energyData.second?.let(candidates::add)
            val totalsByDay = MonitoringDailyTotals.totals(energyRows, zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
            val daily = totalsByDay.filterKeys { it.isBefore(nowLocal.toLocalDate()) }
                .filter { (day, total) ->
                    total.monotonic && energyRows.asSequence().filter { MonitoringDailyTotals.dayOf(it.timeMs, zone) == day }
                        .maxOfOrNull { it.timeMs }?.let { closingMs ->
                            val closing = java.time.Instant.ofEpochMilli(closingMs).atZone(zone)
                            closing.toLocalDate() == day.plusDays(1) && closing.toLocalTime() == java.time.LocalTime.MIDNIGHT
                        } == true
                }.mapValues { it.value.total }
            val todaySamples = energyRows.filter { MonitoringDailyTotals.dayOf(it.timeMs, zone) == nowLocal.toLocalDate() }
            val fitToday = totalsByDay[nowLocal.toLocalDate()]?.takeIf { it.monotonic }
            val fitAt = todaySamples.maxOfOrNull { it.timeMs }
            if (fitToday != null && fitAt != null) candidates += EnergyLevelForecast.ActiveEnergy(
                fitToday.total, java.time.Instant.ofEpochMilli(fitAt).atZone(zone), "Band-Historie")
            val chosen = candidates.maxByOrNull { it.measuredAt.toInstant() }
            EnergyLevelForecast.calculate(profile, energySettings, nowLocal, chosen, daily)
            }
        }
        return Summary(result, totals.first, totals.second, activity, bodyBattery, stress, energyForecast)
    }

    /** Service 8 is a daily counter too; accept it only when today's valid observations stay monotonic. */
    internal fun readLiveActiveEnergy(
        db: android.database.sqlite.SQLiteDatabase,
        dayStartMs: Long,
        now: Instant,
        zone: ZoneId,
    ): EnergyLevelForecast.ActiveEnergy? {
        val rows = ArrayList<Pair<Instant, Double>>()
        db.rawQuery("""SELECT payload_json FROM events WHERE service = 8 AND kind = 'reading'
            AND dashboard_time BETWEEN ? AND ? ORDER BY id""",
            arrayOf(CirqaDatabase.timeKey(Instant.ofEpochMilli(dayStartMs)), CirqaDatabase.timeKey(now))).use { cursor ->
            while (cursor.moveToNext()) {
                val json = try { JSONObject(cursor.getString(0)) } catch (_: Exception) { continue }
                if (json.optString("type") != "reading" || json.optInt("schema") != 1) continue
                val at = try { Instant.parse(json.getString("received_at_utc")) } catch (_: Exception) { continue }
                if (at.isAfter(now) || at.atZone(zone).toLocalDate() != now.atZone(zone).toLocalDate()) continue
                val active = DashboardMeasurement.CALORIES_ACTIVE.value(json)?.toDouble() ?: continue
                rows += at to active
            }
        }
        val ordered = rows.distinct().sortedBy { it.first }
        if (ordered.isEmpty() || ordered.zipWithNext().any { (a, b) -> b.second < a.second }) return null
        val (at, kcal) = ordered.last()
        return EnergyLevelForecast.ActiveEnergy(kcal, at.atZone(zone), "live")
    }
}
