package de.pulselibre

import android.content.Context
import java.time.Instant

/**
 * #875/#1050: the band's own HRV summary (FIT `hrv_status_summary` 370) for the overview tile. Nothing is computed:
 * the newest summary record within [MAX_AGE_MS] is shown as written by the band. Field names, units and the status
 * enum follow the Garmin FIT SDK profile 21.223.0 (owner decision 09.12.2026).
 */
internal object HrvBandSummary {
    const val LAST_NIGHT = "hrv_last_night_average"
    const val WEEKLY = "hrv_weekly_average"
    const val STATUS = "hrv_status"
    const val BALANCED_LOWER = "hrv_baseline_balanced_lower"
    const val BALANCED_UPPER = "hrv_baseline_balanced_upper"
    val METRICS = setOf(LAST_NIGHT, WEEKLY, STATUS, BALANCED_LOWER, BALANCED_UPPER)
    /** A summary older than this is stale for "last night" and is not shown as current. */
    const val MAX_AGE_MS = 36L * 3_600_000L

    /** Profile enum `hrv_status`; codes outside it stay unnamed. */
    enum class Status(val code: Int) { NONE(0), POOR(1), LOW(2), UNBALANCED(3), BALANCED(4);
        companion object { fun of(code: Int?): Status? = values().firstOrNull { it.code == code } }
    }

    data class Summary(
        val measuredAtMs: Long,
        val lastNightMs: Double?,
        val weeklyMs: Double?,
        val statusCode: Int?,
        val balancedLowerMs: Double?,
        val balancedUpperMs: Double?
    ) {
        val status: Status? get() = Status.of(statusCode)
        /** Both baseline limits present and ordered; otherwise no range is shown. */
        val balancedRange: Pair<Double, Double>? get() =
            if (balancedLowerMs != null && balancedUpperMs != null && balancedLowerMs < balancedUpperMs)
                balancedLowerMs to balancedUpperMs else null
    }

    /**
     * Newest summary record: all values of the newest measurement time of [rows] (metric, time, value). Values of
     * different records are never mixed. Null when nothing is recent enough relative to [nowMs].
     */
    fun newest(rows: List<Triple<String, Long, Double>>, nowMs: Long): Summary? {
        val relevant = rows.filter { it.first in METRICS && it.third.isFinite() && it.second <= nowMs }
        val time = relevant.maxOfOrNull { it.second } ?: return null
        if (nowMs - time > MAX_AGE_MS) return null
        val at = relevant.filter { it.second == time }.associate { it.first to it.third }
        if (at[LAST_NIGHT] == null && at[WEEKLY] == null && at[STATUS] == null) return null
        return Summary(time, at[LAST_NIGHT], at[WEEKLY], at[STATUS]?.toInt(), at[BALANCED_LOWER], at[BALANCED_UPPER])
    }

    fun read(context: Context, nowMs: Long = System.currentTimeMillis()): Summary? {
        val observations = runCatching {
            val page = HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(nowMs - MAX_AGE_MS),
                endExclusive = Instant.ofEpochMilli(nowMs + 1),
                limit = 5_000,
                metrics = METRICS
            ))
            // UnifiedMeasurements.seriesRows has no origin filter. For these HRV summary metrics its historical
            // projection consists of imported observations without FIT provenance plus active FIT generations.
            // The repository's unfiltered historical source is exactly that union; live event fields do not include
            // these summary metrics. Preserve the old complete projection path when the range exceeds one page,
            // because the repository cannot pin a second page to the same projection snapshot.
            if (page.next == null) CrossFileDuplicates.countOnce(page.observations) else null
        }.getOrNull()
        if (observations != null) {
            return newest(observations.map { Triple(it.metric, it.measuredAt.toEpochMilli(), it.value) }, nowMs)
        }
        return CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(db.writableDatabase)
            unified.refreshForRead()
            newest(unified.seriesRows(METRICS, nowMs - MAX_AGE_MS, nowMs + 1), nowMs)
        }
    }
}
