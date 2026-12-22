package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricDefinition
import org.json.JSONObject

private fun dashboardRule(definition: MetricDefinition): MetricCatalog.ContextRule =
    requireNotNull(MetricCatalog.contextRule(definition.key, MetricCatalog.Use.DASHBOARD_DISPLAY)) {
        "missing DASHBOARD_DISPLAY rule for ${definition.key}"
    }

/** Fields supported by the local dashboard, with display plausibility bounds from the central metric catalog. */
internal enum class DashboardMeasurement(
    val service: Int,
    val title: String,
    val key: String,
    private val rule: MetricCatalog.ContextRule
) {
    PULSE(6, "Herzfrequenz", "bpm", dashboardRule(MetricCatalog.HEART_RATE)),
    RESTING_PULSE(6, "Ruhepuls", "resting_bpm", dashboardRule(MetricCatalog.RESTING_HEART_RATE_DAY)),
    STEPS(7, "Schritte (Tageszähler)", "steps", dashboardRule(MetricCatalog.STEPS)),
    GOAL(7, "Schrittziel", "goal", dashboardRule(MetricCatalog.GOAL)),
    OXYGEN(19, "Sauerstoffsättigung · SpO₂", "spo2_percent", dashboardRule(MetricCatalog.SPO2)),
    RR(12, "RR-Intervall (kein RMSSD)", "rr_ms", dashboardRule(MetricCatalog.RR_INTERVAL)),
    STRESS(13, "Stress (Geräteskala)", "stress", dashboardRule(MetricCatalog.STRESS)),
    BODY_BATTERY(20, "Body Battery (Geräteskala)", "body_battery", dashboardRule(MetricCatalog.BODY_BATTERY)),
    RESPIRATION(21, "Atemfrequenz", "breaths_per_min", dashboardRule(MetricCatalog.RESPIRATION)),
    CALORIES_TOTAL(8, "Kalorien gesamt (Gerätewert)", "total", dashboardRule(MetricCatalog.CALORIES_TOTAL)),
    CALORIES_ACTIVE(8, "Kalorien aktiv (Gerätewert)", "active", dashboardRule(MetricCatalog.CALORIES_ACTIVE_LIVE)),
    MODERATE(10, "Moderate Intensitätsminuten", "moderate", dashboardRule(MetricCatalog.MODERATE_ACTIVITY_MINUTES)),
    VIGOROUS(10, "Intensive Intensitätsminuten", "vigorous", dashboardRule(MetricCatalog.VIGOROUS_ACTIVITY_MINUTES));

    val unit: String get() = requireNotNull(rule.unit)

    internal fun accepts(value: Long): Boolean {
        if (value == Long.MIN_VALUE) return false
        return requireNotNull(rule.range).contains(value.toDouble())
    }

    fun value(event: JSONObject): Long? =
        event.optLong(key, Long.MIN_VALUE).takeIf(::accepts)
}
