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
internal class CirqaDashboardReader(
    private val context: Context,
    private val summaryReadPort: DashboardSummaryReadPort = DatabaseDashboardSummaryReadPort(context),
    private val selectionProvider: (Context) -> CanonicalDeviceSelection = { MeasurementDeviceSelectionStore.read(it) },
) {
    data class Summary(
        val metrics: List<DashboardMetric>,
        val samples: Int,
        val bytes: Long,
        val activity: StepActivityEstimate,
        val bodyBattery: Int? = null,
        val stress: Int? = null,
        val energyForecast: EnergyLevelForecast.Result? = null,
        val canonicalDeviceId: String? = null,
        val canonicalRejectedCount: Int = 0,
    )

    fun read(now: Instant = Instant.now(), includeTotals: Boolean = true): Summary {
        val selection = selectionProvider(context)
        if (selection is CanonicalDeviceSelection.Device) return readCanonical(selection.deviceId, now, includeTotals)
        val latest = mutableMapOf<Int, Pair<Instant, JSONObject>>()
        val stepObservations = mutableListOf<StepObservation>()
        val zone = ZoneId.systemDefault()
        val settings = ActivityDetectionPreference.read(context)
        val nowLocal = now.atZone(zone)
        val dayStart = nowLocal.toLocalDate().atStartOfDay(zone).toInstant()
        val windowStart = maxOf(dayStart, now.minusSeconds(settings.windowMinutes * 60L))
        val cutoff = now.plusSeconds(60)
        val energySettings = EnergyLevelPreferences.read(context)
        val profile = EnergyLevelPreferences.profile(context, nowLocal.toLocalDate())
        val energyRequest = if (energySettings.enabled && energySettings.goalEnabled &&
            EnergyLevelForecast.bmrKcal(profile) != null
        ) DashboardEnergyReadRequest(
            rangeStartMs = nowLocal.toLocalDate().minusDays(EnergyLevelForecast.CALIBRATION_WINDOW_DAYS.toLong())
                .atStartOfDay(zone).toInstant().toEpochMilli(),
            todayStart = nowLocal.toLocalDate().atStartOfDay(zone).toInstant(),
            now = now
        ) else null
        val snapshot = summaryReadPort.read(
            DashboardSummaryReadRequest(now, cutoff, windowStart, includeTotals, energyRequest)
        )
        val records = snapshot.latestPayloads + snapshot.windowPayloads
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
        val energyForecast = when {
            !energySettings.enabled -> EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null,
                EnergyLevelForecast.Quality.NONE, reason = "display_disabled")
            !energySettings.goalEnabled -> EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null,
                EnergyLevelForecast.Quality.NONE, reason = "goal_disabled")
            EnergyLevelForecast.bmrKcal(profile) == null ->
                EnergyLevelForecast.calculate(profile, energySettings, nowLocal, null, emptyMap())
            else -> {
            val candidates = ArrayList<EnergyLevelForecast.ActiveEnergy>()
            val energyData = snapshot.energy ?: DashboardEnergySnapshot()
            parseLiveActiveEnergy(energyData.livePayloads, now, zone)?.let(candidates::add)
            val energyRows = energyData.activeCalories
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
        return Summary(result, snapshot.samples, snapshot.bytes, activity, bodyBattery, stress, energyForecast)
    }

    private fun readCanonical(deviceId: String, now: Instant, includeTotals: Boolean): Summary {
        val zone = ZoneId.systemDefault()
        val nowLocal = now.atZone(zone)
        val todayStart = nowLocal.toLocalDate().atStartOfDay(zone).toInstant()
        val cutoff = now.plusSeconds(60)
        val energySettings = EnergyLevelPreferences.read(context)
        val profile = EnergyLevelPreferences.profile(context, nowLocal.toLocalDate())
        val energyRequest = if (energySettings.enabled && energySettings.goalEnabled &&
            EnergyLevelForecast.bmrKcal(profile) != null
        ) DashboardEnergyReadRequest(
            rangeStartMs = nowLocal.toLocalDate().minusDays(EnergyLevelForecast.CALIBRATION_WINDOW_DAYS.toLong())
                .atStartOfDay(zone).toInstant().toEpochMilli(),
            todayStart = todayStart,
            now = now
        ) else null
        val windowStart = maxOf(todayStart, now.minusSeconds(ActivityDetectionPreference.read(context).windowMinutes * 60L))
        val snapshot = summaryReadPort.read(
            DashboardSummaryReadRequest(
                now, cutoff, windowStart, includeTotals, energyRequest,
                selectedDeviceId = deviceId, dayStart = todayStart,
            )
        )
        val byMetric = snapshot.canonicalLatest.associateBy { it.metric }
        fun key(measurement: DashboardMeasurement): String = when (measurement) {
            DashboardMeasurement.PULSE -> "heart_rate"
            DashboardMeasurement.RESTING_PULSE -> "resting_heart_rate"
            DashboardMeasurement.STEPS -> "steps"
            DashboardMeasurement.GOAL -> "step_goal"
            DashboardMeasurement.OXYGEN -> "spo2"
            DashboardMeasurement.RR -> "rr_ms"
            DashboardMeasurement.STRESS -> "stress"
            DashboardMeasurement.BODY_BATTERY -> "body_battery"
            DashboardMeasurement.RESPIRATION -> "respiration"
            DashboardMeasurement.CALORIES_TOTAL -> "calories_total"
            DashboardMeasurement.CALORIES_ACTIVE -> "active_calories"
            DashboardMeasurement.MODERATE -> "moderate_activity_minutes"
            DashboardMeasurement.VIGOROUS -> "vigorous_activity_minutes"
        }
        val metricRows = DashboardMeasurement.entries.map { measurement ->
            val reading = byMetric[key(measurement)]
            val unit = when (measurement) {
                DashboardMeasurement.STRESS, DashboardMeasurement.BODY_BATTERY -> "/ 100"
                DashboardMeasurement.RESPIRATION -> "/ min"
                else -> measurement.unit
            }
            if (reading != null) {
                DashboardMetric(
                    title = measurement.title,
                    value = "${canonicalValueText(reading.normalizedValue)} $unit".trim(),
                    note = "Quelle: ${canonicalOriginLabel(reading.origin)} · Gerät: $deviceId · Qualität: ${reading.quality.name}",
                    receivedAt = reading.receivedAtMs?.let(Instant::ofEpochMilli),
                )
            } else {
                DashboardMetric(
                    measurement.title, "Keine Messdaten", "Nicht gemessen oder ungültig · Gerät: $deviceId"
                )
            }
        } + listOf(
            DashboardMetric("Schlaf", "Keine Messdaten", "Schlafkarte nutzt ausgewähltes Gerät: $deviceId"),
            DashboardMetric(
                "Ground Rules", "Quellen & Grenzen",
                "Quelle: kanonisches Gerät $deviceId · keine Vermischung mit CIRQA-Services" +
                    if (snapshot.canonicalRejectedCount > 0) " · ${snapshot.canonicalRejectedCount} ungültige Werte ausgeschlossen" else ""
            )
        )
        val bodyBattery = byMetric["body_battery"]?.normalizedValue?.toInt()
        val stress = byMetric["stress"]?.normalizedValue?.toInt()
        val energyForecast = when {
            !energySettings.enabled -> EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null,
                EnergyLevelForecast.Quality.NONE, reason = "display_disabled")
            !energySettings.goalEnabled -> EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null,
                EnergyLevelForecast.Quality.NONE, reason = "goal_disabled")
            EnergyLevelForecast.bmrKcal(profile) == null ->
                EnergyLevelForecast.calculate(profile, energySettings, nowLocal, null, emptyMap())
            else -> {
                val energyReadings = snapshot.canonicalEnergy.filter { it.metric == "active_calories" }
                val samples = energyReadings.map {
                    MonitoringDailyTotals.Sample(it.measuredAtMs, CANONICAL_ENERGY_ACTIVITY_TYPE, it.normalizedValue)
                }
                val totals = MonitoringDailyTotals.totals(samples, zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
                val prior = totals.filterKeys { it.isBefore(nowLocal.toLocalDate()) }
                    .filterValues { it.monotonic }.mapValues { it.value.total }
                val todaySamples = samples.filter {
                    MonitoringDailyTotals.dayOf(it.timeMs, zone) == nowLocal.toLocalDate()
                }
                val todayTotal = totals[nowLocal.toLocalDate()]?.takeIf { it.monotonic }
                val latestReading = energyReadings.maxByOrNull { it.measuredAtMs }
                val active = if (todayTotal != null && todaySamples.isNotEmpty() && latestReading != null) {
                    val lastMs = todaySamples.maxOf { it.timeMs }
                    EnergyLevelForecast.ActiveEnergy(
                        todayTotal.total,
                        Instant.ofEpochMilli(lastMs).atZone(zone),
                        "kanonisch (${canonicalOriginLabel(latestReading.origin)} · $deviceId)",
                    )
                } else null
                EnergyLevelForecast.calculate(profile, energySettings, nowLocal, active, prior)
            }
        }
        return Summary(
            metricRows, snapshot.samples, snapshot.bytes, StepActivityEstimate.UNKNOWN,
            bodyBattery, stress, energyForecast, deviceId, snapshot.canonicalRejectedCount,
        )
    }

    private fun canonicalOriginLabel(source: HistoricalObservationSource): String = when (source) {
        HistoricalObservationSource.FIT -> "FIT"
        HistoricalObservationSource.UNATTRIBUTED -> "IMPORT (unprovenanziert)"
    }

    private fun canonicalValueText(value: Double): String {
        if (!value.isFinite()) return "Ungültig"
        return if (value == Math.floor(value) && Math.abs(value) <= 9_000_000_000_000_000.0) {
            value.toLong().toString()
        } else String.format(java.util.Locale.ROOT, "%.2f", value)
    }

    companion object {
        private const val CANONICAL_ENERGY_ACTIVITY_TYPE = 0

        /**
         * Service 8 is a daily counter too; accept it only when today's valid observations stay monotonic.
         * [payloads] are the stored reading payloads already selected for today's dashboard window in id order.
         */
        internal fun parseLiveActiveEnergy(
            payloads: List<String>,
            now: Instant,
            zone: ZoneId,
        ): EnergyLevelForecast.ActiveEnergy? {
            val rows = ArrayList<Pair<Instant, Double>>()
            for (payload in payloads) {
                val json = try { JSONObject(payload) } catch (_: Exception) { continue }
                if (json.optString("type") != "reading" || json.optInt("schema") != 1) continue
                val at = try { Instant.parse(json.getString("received_at_utc")) } catch (_: Exception) { continue }
                if (at.isAfter(now) || at.atZone(zone).toLocalDate() != now.atZone(zone).toLocalDate()) continue
                val active = DashboardMeasurement.CALORIES_ACTIVE.value(json)?.toDouble() ?: continue
                rows += at to active
            }
            val ordered = rows.distinct().sortedBy { it.first }
            if (ordered.isEmpty() || ordered.zipWithNext().any { (a, b) -> b.second < a.second }) return null
            val (at, kcal) = ordered.last()
            return EnergyLevelForecast.ActiveEnergy(kcal, at.atZone(zone), "live")
        }
    }
}
