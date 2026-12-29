package de.pulselibre

import android.content.Context

/** Stable tile kinds: gauges have readings, cumulative counters only have a day counter, specials own their layout. */
internal enum class DashboardTileKind { GAUGE, CUMULATIVE, SLEEP, NIGHT_OXYGEN, HRV, INFORMATIONAL }

/**
 * N5: options that need the FIT band/monitoring history semantics and therefore are not offered in the explicit
 * canonical-device mode, which reads only that device's unified canonical observations (no separate band series,
 * no FIT monitoring activity-type/rank pairing for the active-calorie day total). Default options that are hidden
 * here never render empty rows in that mode.
 */
internal val CANONICAL_DEVICE_UNSUPPORTED_FEATURES: Set<DashboardTileFeature> = setOf(
    DashboardTileFeature.BAND_HISTORY,
    DashboardTileFeature.BAND_DAY_TOTAL,
)

/**
 * Optional per-tile display elements. The current value and the day course are intentionally absent: they are
 * mandatory on every visible tile and therefore have no switch (ticket #1418).
 */
internal enum class DashboardTileFeature(val key: String) {
    TODAY_MIN("today_min"),
    TODAY_AVG("today_avg"),
    TODAY_MAX("today_max"),
    SCALE("scale"),
    WEEK_MIN("week_min"),
    WEEK_AVG("week_avg"),
    WEEK_MAX("week_max"),
    MONTH_MIN("month_min"),
    MONTH_AVG("month_avg"),
    MONTH_MAX("month_max"),
    PREVIOUS_PERIOD("previous_period"),
    TREND("trend"),
    LAST_UPDATED("last_updated"),
    VALUE_COUNT("value_count"),
    COVERAGE("coverage"),
    SOURCES("sources"),
    GOAL("goal"),
    GOAL_PROGRESS("goal_progress"),
    WEEK_SAME_TIME("week_same_time"),
    BAND_HISTORY("band_history"),
    BAND_DAY_TOTAL("band_day_total"),
    SPO2_BANDS("spo2_bands"),
    SLEEP_STAGES("sleep_stages"),
    SLEEP_ASSESSMENT("sleep_assessment"),
    NIGHT_HOURS("night_hours"),
    NIGHT_COVERAGE("night_coverage"),
    NIGHT_T90("night_t90"),
    NIGHT_ODI("night_odi"),
    HRV_LAST_NIGHT("hrv_last_night"),
    HRV_WEEKLY("hrv_weekly"),
    HRV_BALANCED("hrv_balanced"),
    HRV_STATUS("hrv_status");

    companion object {
        private val byKey = entries.associateBy { it.key }
        fun byKeyOrNull(key: String): DashboardTileFeature? = byKey[key]
    }
}

/** Presets from the customization dialog; compact/standard/detail only use features supported by the tile. */
internal enum class DashboardTilePreset { COMPACT, STANDARD, DETAIL, ALL, OPTIONAL_HIDDEN }

internal data class DashboardTileDescriptor(
    val id: String,
    val measurement: DashboardMeasurement?,
    val kind: DashboardTileKind,
    val supportedFeatures: Set<DashboardTileFeature>,
    val defaultFeatures: Set<DashboardTileFeature>,
) {
    fun sanitize(features: Set<DashboardTileFeature>): Set<DashboardTileFeature> =
        supportedFeatures.intersect(features)
}

/** Stable identifiers, feature support matrix, presets and tolerant encoding for per-tile configuration. */
internal object DashboardTileCatalog {
    const val PREFIX_METRIC = "metric_"
    const val HEART = "metric_pulse"
    const val SPO2 = "metric_oxygen"
    const val SLEEP = "special_sleep"
    const val NIGHT = "special_night_oxygen"
    const val HRV = "special_hrv"
    const val STEPS = "metric_steps"
    const val GROUND_RULES = "special_ground_rules"

    private const val RECORD = '\u001f'
    private const val FIELD = '\u001e'
    private const val MAX_CONFIG_LENGTH = 16_384

    private val gaugeCommon = setOf(
        DashboardTileFeature.TODAY_MIN, DashboardTileFeature.TODAY_AVG, DashboardTileFeature.TODAY_MAX,
        DashboardTileFeature.WEEK_MIN, DashboardTileFeature.WEEK_AVG, DashboardTileFeature.WEEK_MAX,
        DashboardTileFeature.MONTH_MIN, DashboardTileFeature.MONTH_AVG, DashboardTileFeature.MONTH_MAX,
        DashboardTileFeature.PREVIOUS_PERIOD, DashboardTileFeature.TREND,
        DashboardTileFeature.LAST_UPDATED, DashboardTileFeature.VALUE_COUNT, DashboardTileFeature.COVERAGE,
        DashboardTileFeature.SOURCES, DashboardTileFeature.WEEK_SAME_TIME,
    )
    private val gaugeDefaults = setOf(
        DashboardTileFeature.TODAY_MIN, DashboardTileFeature.TODAY_AVG, DashboardTileFeature.TODAY_MAX,
        DashboardTileFeature.SCALE, DashboardTileFeature.WEEK_SAME_TIME,
        DashboardTileFeature.BAND_HISTORY,
    )
    private val cumulativeCommon = setOf(
        DashboardTileFeature.WEEK_MIN, DashboardTileFeature.WEEK_AVG, DashboardTileFeature.WEEK_MAX,
        DashboardTileFeature.MONTH_MIN, DashboardTileFeature.MONTH_AVG, DashboardTileFeature.MONTH_MAX,
        DashboardTileFeature.PREVIOUS_PERIOD, DashboardTileFeature.TREND,
        DashboardTileFeature.LAST_UPDATED, DashboardTileFeature.VALUE_COUNT, DashboardTileFeature.COVERAGE,
        DashboardTileFeature.SOURCES, DashboardTileFeature.WEEK_SAME_TIME,
    )
    private val cumulativeDefaults = setOf(
        DashboardTileFeature.WEEK_SAME_TIME,
    )

    private val descriptors: List<DashboardTileDescriptor> = buildList {
        // Gauge measurements. The scale option is only offered where the existing reference profile exists.
        for (m in DashboardMeasurement.entries) {
            if (m == DashboardMeasurement.STEPS || m == DashboardMeasurement.GOAL) continue
            if (m in TileInsightCalc.CUMULATIVE) continue
            val supportsScale = MetricReferenceProfile.forMetric(DashboardMetric(m.title, "", "")) != null
            val band = BandSeries.of(m) != null
            val supported = buildSet {
                addAll(gaugeCommon)
                if (supportsScale) add(DashboardTileFeature.SCALE)
                if (band) add(DashboardTileFeature.BAND_HISTORY)
                if (m == DashboardMeasurement.OXYGEN) add(DashboardTileFeature.SPO2_BANDS)
            }
            val defaults = buildSet {
                addAll(gaugeDefaults)
                if (!supportsScale) remove(DashboardTileFeature.SCALE)
                if (!band) remove(DashboardTileFeature.BAND_HISTORY)
                // #1418 B8: the SpO₂ bands existed before this PR and stay visible by default.
                if (m == DashboardMeasurement.OXYGEN) add(DashboardTileFeature.SPO2_BANDS)
            }
            add(DashboardTileDescriptor(idFor(m), m, DashboardTileKind.GAUGE, supported, supported.intersect(defaults)))
        }

        // Cumulative daily counters: min/avg/max of raw counter readings are not a daily consumption statistic.
        for (m in listOf(
            DashboardMeasurement.STEPS, DashboardMeasurement.CALORIES_TOTAL, DashboardMeasurement.CALORIES_ACTIVE,
            DashboardMeasurement.MODERATE, DashboardMeasurement.VIGOROUS,
        )) {
            val supported = buildSet {
                addAll(cumulativeCommon)
                if (m == DashboardMeasurement.STEPS) {
                    add(DashboardTileFeature.SCALE)
                    add(DashboardTileFeature.GOAL)
                    add(DashboardTileFeature.GOAL_PROGRESS)
                }
                if (m == DashboardMeasurement.CALORIES_ACTIVE) add(DashboardTileFeature.BAND_DAY_TOTAL)
            }
            val defaults = buildSet {
                addAll(cumulativeDefaults)
                if (m == DashboardMeasurement.STEPS) {
                    add(DashboardTileFeature.SCALE)
                    add(DashboardTileFeature.GOAL)
                    add(DashboardTileFeature.GOAL_PROGRESS)
                }
                if (m == DashboardMeasurement.CALORIES_ACTIVE) add(DashboardTileFeature.BAND_DAY_TOTAL)
            }
            add(DashboardTileDescriptor(idFor(m), m, DashboardTileKind.CUMULATIVE, supported, supported.intersect(defaults)))
        }

        // Special cards keep their own domain-specific values (stages, duration, score, nightly statistics) instead of
        // receiving nonsense Min/Ø/Max rows. Their existing additional contents are individually configurable (#1418
        // B9); mandatory provenance/quality notes and the main value stay outside configuration.
        val sleepFeatures = setOf(DashboardTileFeature.SLEEP_STAGES, DashboardTileFeature.SLEEP_ASSESSMENT)
        add(DashboardTileDescriptor(SLEEP, null, DashboardTileKind.SLEEP, sleepFeatures, sleepFeatures))
        val nightFeatures = setOf(
            DashboardTileFeature.NIGHT_HOURS, DashboardTileFeature.NIGHT_COVERAGE,
            DashboardTileFeature.NIGHT_T90, DashboardTileFeature.NIGHT_ODI,
        )
        add(DashboardTileDescriptor(NIGHT, null, DashboardTileKind.NIGHT_OXYGEN, nightFeatures, nightFeatures))
        val hrvFeatures = setOf(
            DashboardTileFeature.HRV_LAST_NIGHT, DashboardTileFeature.HRV_WEEKLY,
            DashboardTileFeature.HRV_BALANCED, DashboardTileFeature.HRV_STATUS,
        )
        add(DashboardTileDescriptor(HRV, null, DashboardTileKind.HRV, hrvFeatures, hrvFeatures))
        // Ground Rules only contains its static explanatory headline; no optional data rows exist to switch (B9 inventory).
        add(DashboardTileDescriptor(GROUND_RULES, null, DashboardTileKind.INFORMATIONAL, emptySet(), emptySet()))
    }

    private val byId: Map<String, DashboardTileDescriptor> = descriptors.associateBy { it.id }

    /** Legacy dashboard titles used by layout_v1 before stable IDs were introduced. */
    private val legacyKeys: Map<String, String> = buildMap {
        for (m in DashboardMeasurement.entries) put(m.title, idFor(m))
        put("Schritte heute", idFor(DashboardMeasurement.STEPS))
        put("Schlaf", SLEEP)
        put("Nacht-Insights", NIGHT)
        put("HRV", HRV)
        put("Ground Rules", GROUND_RULES)
    }

    fun descriptors(): List<DashboardTileDescriptor> = descriptors
    fun descriptor(id: String): DashboardTileDescriptor? = byId[id]
    fun idFor(measurement: DashboardMeasurement): String = PREFIX_METRIC + measurement.name.lowercase()

    /** Migrates a legacy title/layout key to its stable ID; unknown keys are kept for tolerant forward compatibility. */
    fun stableTileId(key: String): String = legacyKeys[key] ?: key

    fun stableEntry(entry: DashboardLayout.Entry): DashboardLayout.Entry = entry.copy(key = stableTileId(entry.key))

    fun measurementForId(id: String): DashboardMeasurement? = byId[id]?.measurement

    fun idForTitle(title: String): String? = legacyKeys[title]

    fun supportedFeatures(id: String): Set<DashboardTileFeature> = byId[id]?.supportedFeatures ?: emptySet()
    fun defaultFeatures(id: String): Set<DashboardTileFeature> = byId[id]?.defaultFeatures ?: emptySet()

    fun sanitize(id: String, features: Set<DashboardTileFeature>): Set<DashboardTileFeature> =
        byId[id]?.sanitize(features) ?: emptySet()

    fun preset(preset: DashboardTilePreset, id: String): Set<DashboardTileFeature> {
        val descriptor = byId[id] ?: return emptySet()
        val all = descriptor.supportedFeatures
        return when (preset) {
            DashboardTilePreset.COMPACT -> when (descriptor.kind) {
                DashboardTileKind.GAUGE -> descriptor.sanitize(setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.TREND))
                DashboardTileKind.CUMULATIVE -> descriptor.sanitize(setOf(DashboardTileFeature.TREND))
                else -> descriptor.defaultFeatures
            }
            DashboardTilePreset.STANDARD -> descriptor.defaultFeatures
            DashboardTilePreset.DETAIL -> all
            DashboardTilePreset.ALL -> all
            DashboardTilePreset.OPTIONAL_HIDDEN -> emptySet()
        }
    }

    /** Copies only the intersection with each target tile's supported features: cumulative tiles never get today min/avg/max. */
    fun copyCompatible(
        sourceId: String,
        sourceFeatures: Set<DashboardTileFeature>,
        targetId: String,
    ): Set<DashboardTileFeature> {
        val target = byId[targetId] ?: return emptySet()
        val source = byId[sourceId] ?: return emptySet()
        return target.sanitize(sourceFeatures.intersect(source.supportedFeatures))
    }

    /**
     * #1418 B10: applies the shared (source ∩ target supported) selection to a target while preserving options that
     * exist only on the target tile (e.g. steps goal/goal progress when copying from pulse).
     */
    fun applyCompatible(
        sourceId: String,
        sourceFeatures: Set<DashboardTileFeature>,
        targetId: String,
        existingTargetFeatures: Set<DashboardTileFeature>,
    ): Set<DashboardTileFeature> {
        val target = byId[targetId] ?: return emptySet()
        val source = byId[sourceId] ?: return emptySet()
        val shared = source.supportedFeatures.intersect(target.supportedFeatures)
        val targetOnly = target.supportedFeatures - source.supportedFeatures
        return target.sanitize(
            (sourceFeatures.intersect(shared)) + (existingTargetFeatures.intersect(targetOnly))
        )
    }

    fun defaultKeys(overview: DashboardOverview): List<String> {
        val detailIds = overview.details.mapNotNull { idForTitle(it.title) }.filter { it != HEART && it != SPO2 && it != STEPS }
        return DashboardLayout.defaultKeys(detailIds)
    }

    fun displayTitle(context: Context, id: String): String {
        val descriptor = byId[id] ?: return id
        descriptor.measurement?.let { m ->
            return when (m) {
                DashboardMeasurement.STEPS -> MetricText.title(context, "Schritte heute")
                DashboardMeasurement.PULSE -> MetricText.title(context, m.title)
                else -> MetricText.shortTitle(context, m.title)
            }
        }
        return when (id) {
            SLEEP -> MetricText.title(context, "Schlaf")
            NIGHT -> context.getString(R.string.ov_night_title)
            HRV -> context.getString(R.string.ov_hrv_title)
            GROUND_RULES -> "Ground Rules"
            else -> id
        }
    }

    fun featureLabel(context: Context, feature: DashboardTileFeature): String = context.getString(
        when (feature) {
            DashboardTileFeature.TODAY_MIN -> R.string.dash_feature_today_min
            DashboardTileFeature.TODAY_AVG -> R.string.dash_feature_today_avg
            DashboardTileFeature.TODAY_MAX -> R.string.dash_feature_today_max
            DashboardTileFeature.SCALE -> R.string.dash_feature_scale
            DashboardTileFeature.WEEK_MIN -> R.string.dash_feature_week_min
            DashboardTileFeature.WEEK_AVG -> R.string.dash_feature_week_avg
            DashboardTileFeature.WEEK_MAX -> R.string.dash_feature_week_max
            DashboardTileFeature.MONTH_MIN -> R.string.dash_feature_month_min
            DashboardTileFeature.MONTH_AVG -> R.string.dash_feature_month_avg
            DashboardTileFeature.MONTH_MAX -> R.string.dash_feature_month_max
            DashboardTileFeature.PREVIOUS_PERIOD -> R.string.dash_feature_previous_period
            DashboardTileFeature.TREND -> R.string.dash_feature_trend
            DashboardTileFeature.LAST_UPDATED -> R.string.dash_feature_last_updated
            DashboardTileFeature.VALUE_COUNT -> R.string.dash_feature_value_count
            DashboardTileFeature.COVERAGE -> R.string.dash_feature_coverage
            DashboardTileFeature.SOURCES -> R.string.dash_feature_sources
            DashboardTileFeature.GOAL -> R.string.dash_feature_goal
            DashboardTileFeature.GOAL_PROGRESS -> R.string.dash_feature_goal_progress
            DashboardTileFeature.WEEK_SAME_TIME -> R.string.dash_feature_week_same_time
            DashboardTileFeature.BAND_HISTORY -> R.string.dash_feature_band_history
            DashboardTileFeature.BAND_DAY_TOTAL -> R.string.dash_feature_band_day_total
            DashboardTileFeature.SPO2_BANDS -> R.string.dash_feature_spo2_bands
            DashboardTileFeature.SLEEP_STAGES -> R.string.dash_feature_sleep_stages
            DashboardTileFeature.SLEEP_ASSESSMENT -> R.string.dash_feature_sleep_assessment
            DashboardTileFeature.NIGHT_HOURS -> R.string.dash_feature_night_hours
            DashboardTileFeature.NIGHT_COVERAGE -> R.string.dash_feature_night_coverage
            DashboardTileFeature.NIGHT_T90 -> R.string.dash_feature_night_t90
            DashboardTileFeature.NIGHT_ODI -> R.string.dash_feature_night_odi
            DashboardTileFeature.HRV_LAST_NIGHT -> R.string.dash_feature_hrv_last_night
            DashboardTileFeature.HRV_WEEKLY -> R.string.dash_feature_hrv_weekly
            DashboardTileFeature.HRV_BALANCED -> R.string.dash_feature_hrv_balanced
            DashboardTileFeature.HRV_STATUS -> R.string.dash_feature_hrv_status
        }
    )

    /** Tolerant text format: malformed records are ignored, unknown features are dropped, duplicate IDs keep the first. */
    fun encodeConfigs(configs: Map<String, Set<DashboardTileFeature>>): String {
        val out = StringBuilder()
        for ((rawId, features) in configs.toSortedMap()) {
            val id = stableTileId(rawId)
            if (!validId(id)) continue
            if (out.isNotEmpty()) out.append(RECORD)
            out.append(id).append(FIELD)
            out.append(features.map { it.key }.distinct().sorted().joinToString(","))
        }
        return out.toString().take(MAX_CONFIG_LENGTH)
    }

    fun decodeConfigs(raw: String?): Map<String, Set<DashboardTileFeature>> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, Set<DashboardTileFeature>>()
        for (part in raw.split(RECORD)) {
            if (part.isEmpty()) continue
            val split = part.split(FIELD, limit = 2)
            if (split.size != 2) continue
            // Accept legacy title keys in the stored format as well as stable IDs; normalize before sanitizing.
            val id = stableTileId(split[0])
            if (!validId(id) || id in out) continue
            val features = split[1].split(',').mapNotNull { token ->
                token.trim().takeIf { it.isNotEmpty() }?.let(DashboardTileFeature::byKeyOrNull)
            }.toSet()
            out[id] = sanitize(id, features)
        }
        return out
    }

    private fun validId(id: String): Boolean = id.length in 1..64 && id.matches(Regex("[A-Za-z0-9_.:-]+"))
}
