package de.pulselibre

import android.content.Context
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import java.time.Instant

/** Local-day and calibration windows for the dashboard's optional active-energy forecast read. */
internal data class DashboardEnergyReadRequest(
    val rangeStartMs: Long,
    val todayStart: Instant,
    val now: Instant
)

/** Bounded event windows and optional active-energy read for one main-dashboard summary. */
internal data class DashboardSummaryReadRequest(
    val now: Instant,
    val cutoff: Instant,
    val windowStart: Instant,
    val includeTotals: Boolean,
    val energy: DashboardEnergyReadRequest? = null,
    /** Explicit single canonical device; null keeps the existing CIRQA JSON path unchanged. */
    val selectedDeviceId: String? = null,
    /** Local day start used only for the selected canonical device's daily steps. */
    val dayStart: Instant? = null,
)

internal data class DashboardEnergySnapshot(
    val activeCalories: List<MonitoringDailyTotals.Sample> = emptyList(),
    val livePayloads: List<String> = emptyList()
)

internal data class DashboardSummarySnapshot(
    val latestPayloads: List<String>,
    val windowPayloads: List<String>,
    val samples: Int,
    val bytes: Long,
    val energy: DashboardEnergySnapshot? = null,
    /** Admitted canonical readings for the explicitly selected single device (empty on the CIRQA default path). */
    val canonicalLatest: List<CanonicalReading> = emptyList(),
    /** Admitted canonical active-calorie rows in the energy window for the selected device. */
    val canonicalEnergy: List<CanonicalReading> = emptyList(),
    /** Safe aggregate count of rejected canonical rows; no raw values/timestamps are exposed. */
    val canonicalRejectedCount: Int = 0,
)

internal fun interface DashboardSummaryReadPort {
    fun read(request: DashboardSummaryReadRequest): DashboardSummarySnapshot
}

/**
 * SQLite adapter preserving the dashboard summary's existing queries and ordering: the newest reading per
 * supported service up to the cutoff, today's step-window readings in id order, optional totals, and the optional
 * active-energy reads on the same helper. Energy-read failures retain the caller's empty fallback.
 */
internal class DatabaseDashboardSummaryReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val latestQueryObserver: () -> Unit = {}
) : DashboardSummaryReadPort {
    override fun read(request: DashboardSummaryReadRequest): DashboardSummarySnapshot {
        val selected = request.selectedDeviceId
        if (selected != null) return readCanonical(request, selected)
        return helperFactory(context).use { db ->
            val sql = db.readableDatabase
            val services = GarminRealtime.SUPPORTED_SERVICES
            val latest = ArrayList<String>()
            if (services.isNotEmpty()) {
                latestQueryObserver()
                sql.rawQuery(
                    latestPayloadQuery(services),
                    arrayOf(CirqaDatabase.timeKey(request.cutoff))
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        if (!cursor.isNull(1)) latest.add(cursor.getString(1))
                    }
                }
            }
            val window = ArrayList<String>()
            sql.rawQuery("""SELECT payload_json FROM events WHERE service = 7 AND kind = 'reading'
                AND dashboard_time BETWEEN ? AND ? ORDER BY id""",
                arrayOf(CirqaDatabase.timeKey(request.windowStart), CirqaDatabase.timeKey(request.now))).use { cursor ->
                while (cursor.moveToNext()) window.add(cursor.getString(0))
            }
            val samples: Int
            val bytes: Long
            if (request.includeTotals) {
                val eligible = "kind = 'reading' AND service IN (${services.joinToString(",")}) AND dashboard_time <= ?"
                samples = sql.rawQuery("SELECT COUNT(*) FROM events WHERE $eligible", arrayOf(CirqaDatabase.timeKey(request.cutoff))).use {
                    it.moveToFirst()
                    it.getInt(0)
                }
                bytes = db.eventBytes()
            } else {
                samples = 0
                bytes = 0L
            }
            val energy = request.energy?.let { energyRequest ->
                try {
                    val active = MonitoringDailyTotals.readActiveCalories(
                        sql, energyRequest.rangeStartMs, energyRequest.now.toEpochMilli()
                    )
                    val live = ArrayList<String>()
                    sql.rawQuery("""SELECT payload_json FROM events WHERE service = 8 AND kind = 'reading'
                        AND dashboard_time BETWEEN ? AND ? ORDER BY id""",
                        arrayOf(CirqaDatabase.timeKey(energyRequest.todayStart), CirqaDatabase.timeKey(energyRequest.now))).use { cursor ->
                        while (cursor.moveToNext()) live.add(cursor.getString(0))
                    }
                    DashboardEnergySnapshot(active, live)
                } catch (_: Exception) { DashboardEnergySnapshot() }
            }
            DashboardSummarySnapshot(latest, window, samples, bytes, energy)
        }
    }

    private fun readCanonical(request: DashboardSummaryReadRequest, deviceId: String): DashboardSummarySnapshot =
        helperFactory(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.readableDatabase
            var rejected = 0
            val reader = CanonicalDeviceObservationReader(context, rejectionObserver = { list ->
                rejected += list.sumOf { it.count }
            })
            val cutoffMs = request.cutoff.toEpochMilli()
            val dayStartMs = (request.dayStart ?: request.windowStart).toEpochMilli()
            val latest = ArrayList<CanonicalReading>()
            val metrics = listOf(
                "heart_rate", "resting_heart_rate", "steps", "spo2", "respiration", "stress", "body_battery",
                "calories_total", "active_calories", "moderate_activity_minutes", "vigorous_activity_minutes", "step_goal",
                "rr_ms",
            )
            for (metric in metrics) {
                val reading = if (metric == "steps" || metric == "step_goal") {
                    reader.readRange(db, deviceId, metric, dayStartMs, cutoffMs).lastOrNull()
                } else {
                    reader.latest(db, deviceId, metric, beforeEpochMillisExclusive = cutoffMs)
                }
                if (reading != null) latest += reading
            }
            val energyStart = request.energy?.rangeStartMs ?: (dayStartMs - 14L * 86_400_000L).coerceAtLeast(0L)
            val energyEnd = (request.energy?.now?.toEpochMilli() ?: request.now.toEpochMilli()) + 1L
            val energyRows = if (energyStart < energyEnd) {
                reader.readRange(db, deviceId, "active_calories", energyStart, energyEnd)
            } else emptyList()
            DashboardSummarySnapshot(
                latestPayloads = emptyList(), windowPayloads = emptyList(), samples = 0, bytes = 0L,
                energy = null, canonicalLatest = latest, canonicalEnergy = energyRows,
                canonicalRejectedCount = rejected,
            )
        }

    companion object {
        /**
         * One statement replacing the per-service loop while keeping its exact per-service predicate, ordering and
         * tie-breaker (`dashboard_time DESC, id ASC LIMIT 1`). Services with no matching reading yield NULL and are
         * skipped; outer order preserves the supported-service order.
         */
        internal fun latestPayloadQuery(services: List<Int>): String {
            val values = services.mapIndexed { index, service -> "($service, $index)" }.joinToString(",")
            return """WITH services(service, ord) AS (VALUES $values)
                SELECT s.service,
                       (SELECT e.payload_json FROM events e
                        WHERE e.service = s.service AND e.kind = 'reading' AND e.dashboard_time <= ?
                        ORDER BY e.dashboard_time DESC, e.id ASC LIMIT 1) AS payload_json
                FROM services s ORDER BY s.ord"""
        }
    }
}
