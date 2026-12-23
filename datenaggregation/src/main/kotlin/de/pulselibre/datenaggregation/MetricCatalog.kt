package de.pulselibre.datenaggregation

/** Stored metric namespaces; the same physical quantity can use different keys per origin. */
enum class MetricSource { FIT, LIVE }

enum class MetricAggregationRule { MEAN_MIN_MAX, LAST_VALUE_PER_BUCKET, NONE }

enum class MetricQuality { PROFILE_VALID, UNVERIFIED }

/** Numeric validity range; null bounds are open. Non-finite values are never valid. */
data class MetricRange(
    val min: Double? = null,
    val minInclusive: Boolean = true,
    val max: Double? = null,
    val maxInclusive: Boolean = true
) {
    fun contains(value: Double): Boolean {
        if (!value.isFinite()) return false
        if (min != null && (if (minInclusive) value < min else value <= min)) return false
        if (max != null && (if (maxInclusive) value > max else value >= max)) return false
        return true
    }
}

/**
 * Android-free semantic definition of one supported canonical measurement. Raw source keys stay explicit so
 * storage-origin naming differences are not hidden; the catalog never invents quality scores or missing values.
 */
data class MetricDefinition(
    val key: String,
    val unit: String,
    val displayUnit: String,
    val kind: MetricKind?,
    val aggregation: MetricAggregationRule,
    val sources: Map<MetricSource, Set<String>>,
    val quality: MetricQuality,
    val rawSemantics: String,
    val displaySemantics: String,
    val missingValueRule: String,
    val deviceSpecific: String? = null
) {
    init {
        require(key.isNotBlank()) { "metric key must not be blank" }
        require(sources.isNotEmpty()) { "metric $key must have at least one source" }
        require(sources.values.flatten().all { it.isNotBlank() }) { "source key must not be blank" }
        require(aggregation == MetricAggregationRule.NONE || kind != null) {
            "metric $key needs a kind for aggregation"
        }
    }

    fun sourceKeys(source: MetricSource): Set<String> = sources[source].orEmpty()
}

/**
 * Single pure catalog for the canonical measurements used by aggregation, analysis and display mapping.
 * It intentionally does not change any conversion formula; [AggregationMetricPolicy] derives its allowlists
 * and gauge/counter kinds from this catalog.
 */
object MetricCatalog {
    val HEART_RATE = MetricDefinition(
        key = "heart_rate",
        unit = "bpm",
        displayUnit = "bpm",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("heart_rate"), MetricSource.LIVE to setOf("bpm")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT heart rate (band measurement clock) or live service-6 bpm (phone reception clock).",
        displaySemantics = "One heart-rate chart; band and live origins stay separate time bases and are never interpolated across origins.",
        missingValueRule = "No row or a non-positive value is not a measurement; SQL excludes bpm/resting_bpm/heart_rate <= 0.",
        deviceSpecific = "Live bpm uses reception time, FIT heart_rate uses measurement time."
    )

    val SPO2 = MetricDefinition(
        key = "spo2",
        unit = "percent",
        displayUnit = "%",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("spo2"), MetricSource.LIVE to setOf("spo2_percent")),
        quality = MetricQuality.UNVERIFIED,
        rawSemantics = "FIT 269 SpO2 in percent; live service 19 stored as spo2_percent in %.",
        displaySemantics = "Oxygen saturation chart; values remain explicitly unverified/experimental, never a medical claim.",
        missingValueRule = "Absent values are gaps; no interpolation or synthetic saturation values.",
        deviceSpecific = "Stored unit differs by origin: FIT 'percent' vs live '%'; FIT source key 'spo2' vs live 'spo2_percent'."
    )

    val RESPIRATION = MetricDefinition(
        key = "respiration",
        unit = "breaths/min",
        displayUnit = "/min (History) · Atemzüge/min (Dashboard)",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("respiration"), MetricSource.LIVE to setOf("breaths_per_min")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT 297 respiration (breaths/min); live service 21 breaths_per_min (breaths/min).",
        displaySemantics = "Respiration chart/Dashboard value; History display limits to 1–60, science projection allows >0–100.",
        missingValueRule = "Live status codes -100/-200/-300 are excluded; non-positive values are not measurements; no zero-filling.",
        deviceSpecific = "FIT/live metric keys differ; negative codes are device status markers, not breath rates."
    )

    val STRESS = MetricDefinition(
        key = "stress",
        unit = "device_scale",
        displayUnit = "Geräteskala 0–100 (Dashboard) · no unit (History)",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("stress"), MetricSource.LIVE to setOf("stress")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "Proprietary FIT 227 stress level or live service-13 stress on device_scale.",
        displaySemantics = "Stress chart/Dashboard value on a proprietary device scale, not a clinical threshold.",
        missingValueRule = "Negative raw values are excluded; absent values stay gaps.",
        deviceSpecific = "FIT science accepts 1–100 while live accepts 0–100; same stored key 'stress' for both origins; negative status meaning not established."
    )

    val HRV = MetricDefinition(
        key = "hrv",
        unit = "ms",
        displayUnit = "ms",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("hrv")),
        quality = MetricQuality.UNVERIFIED,
        rawSemantics = "FIT 371 hrv_value, one value per 5-minute window from the band (scale 128, ms).",
        displaySemantics = "HRV chart in ms; marked unverified in science series.",
        missingValueRule = "No 5-minute row means missing; non-positive values are invalid, never zero-filled.",
        deviceSpecific = "Different from night-average/weekly average and baseline HRV metrics below."
    )

    val RESTING_HEART_RATE = MetricDefinition(
        key = "resting_heart_rate_7day",
        unit = "bpm",
        displayUnit = "bpm",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("resting_heart_rate")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT 211/0 resting_heart_rate: band 7-day average, not a daily resting value.",
        displaySemantics = "Kept in aggregation policy, but deliberately excluded from RestingPulseDaily day picks.",
        missingValueRule = "Absent daily value is not synthesized from a 7-day average.",
        deviceSpecific = "Naming collision: History spec key 'resting_heart_rate' refers to the daily value definition below, not this stored 211/0 key."
    )

    val RESTING_HEART_RATE_DAY = MetricDefinition(
        key = "resting_heart_rate",
        unit = "bpm",
        displayUnit = "bpm",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(
            MetricSource.FIT to setOf("current_day_resting_heart_rate"),
            MetricSource.LIVE to setOf("resting_bpm")
        ),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT 211/1 current-day resting heart rate; live resting_bpm repeated in heart-rate packets.",
        displaySemantics = "One resting-pulse value per local day: FIT 211/1 wins over the last live value of that day.",
        missingValueRule = "A day without either source is missing; live repetitions are not counted as separate daily values.",
        deviceSpecific = "RestingPulseDaily resolves the one-value-per-day rule; 211/0 is never used."
    )

    val SPEED = MetricDefinition(
        key = "speed",
        unit = "m/s",
        displayUnit = "m/s",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("speed")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT recorded speed in m/s; phone-derived speed is never passed as athlete speed.",
        displaySemantics = "Activity/analysis speed in m/s; sport windows use 0–40 m/s plausibility filter.",
        missingValueRule = "Missing speed is null/absent, never zero-filled.",
        deviceSpecific = "Band FIT speed only; live service data does not provide athlete speed."
    )

    val SKIN_TEMPERATURE_DEVIATION = MetricDefinition(
        key = "skin_temperature_deviation",
        unit = "°C",
        displayUnit = "°C",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("skin_temperature_deviation")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT 398/1 average_deviation relative to the device baseline in °C.",
        displaySemantics = "Night/sleep context deviation; not a core or clinical temperature.",
        missingValueRule = "No value is shown as missing; no baseline is invented.",
        deviceSpecific = "Deviation is device-baseline relative; nightly summary context only."
    )

    val SKIN_TEMPERATURE_7_DAY_DEVIATION = MetricDefinition(
        key = "skin_temperature_7_day_deviation",
        unit = "°C",
        displayUnit = "°C",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.FIT to setOf("skin_temperature_7_day_deviation")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT 398/2 average_7_day_deviation in °C.",
        displaySemantics = "Seven-day skin-temperature deviation context; never mixed with nightly deviation.",
        missingValueRule = "Missing baseline remains missing; no synthetic zero deviation.",
        deviceSpecific = "Device-baseline and seven-day context are distinct keys."
    )

    val DISTANCE = MetricDefinition(
        key = "distance",
        unit = "m",
        displayUnit = "m",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.FIT to setOf("distance")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT record distance in metres, cumulative within an activity.",
        displaySemantics = "Activity distance (verified FIT activity path); never treated as all-day distance.",
        missingValueRule = "A missing counter is absent; zero is valid only when reported.",
        deviceSpecific = "Activity recording counter; rollup uses last value, never sums snapshots."
    )

    val ACTIVE_TIME = MetricDefinition(
        key = "active_time",
        unit = "s",
        displayUnit = "s",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.FIT to setOf("active_time")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT monitoring 55/4 active_time, uint32 scale 1000 seconds.",
        displaySemantics = "Band monitoring activity time; rollups keep last value per bucket.",
        missingValueRule = "Missing counter is absent; no invented active time.",
        deviceSpecific = "Cumulative per activity type; never summed across records."
    )

    val ACTIVE_CALORIES = MetricDefinition(
        key = "active_calories",
        unit = "kcal",
        displayUnit = "kcal (Dashboard display unit is empty)",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.FIT to setOf("active_calories")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT monitoring 55/19 active_calories (uint16 kcal), paired by record rank with monitoring activity type.",
        displaySemantics = "Daily counter per local day; MonitoringDailyTotals sums last value per activity type only while monotonic.",
        missingValueRule = "Records without matching activity type are skipped, never guessed; decreased within day invalidates the day total.",
        deviceSpecific = "A record stamped exactly local midnight closes the previous day; next file resets counters. Live 'active' is a distinct key."
    )

    val MONITORING_CYCLES = MetricDefinition(
        key = "monitoring_cycles",
        unit = "cycles",
        displayUnit = "cycles",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.FIT to setOf("monitoring_cycles")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT monitoring 55/3 monitoring_cycles, raw value normalized by /2.0 in FitRetentionLedger.",
        displaySemantics = "Monitoring cycle counter; no dedicated History chart.",
        missingValueRule = "Missing counter stays absent.",
        deviceSpecific = "Stored normalization by /2.0; counter semantics."
    )

    val MODERATE_ACTIVITY_MINUTES = MetricDefinition(
        key = "moderate_activity_minutes",
        unit = "min",
        displayUnit = "min",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(
            MetricSource.FIT to setOf("moderate_activity_minutes"),
            MetricSource.LIVE to setOf("moderate")
        ),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT monitoring 55/33 moderate_activity_minutes or live service-10 moderate minutes.",
        displaySemantics = "Moderate intensity minutes; separate stored keys by origin.",
        missingValueRule = "Missing counter is absent; no zero-filling.",
        deviceSpecific = "FIT and live are separate counters with different keys; no cross-origin sum is defined."
    )

    val VIGOROUS_ACTIVITY_MINUTES = MetricDefinition(
        key = "vigorous_activity_minutes",
        unit = "min",
        displayUnit = "min",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(
            MetricSource.FIT to setOf("vigorous_activity_minutes"),
            MetricSource.LIVE to setOf("vigorous")
        ),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT monitoring 55/34 vigorous_activity_minutes or live service-10 vigorous minutes.",
        displaySemantics = "Vigorous intensity minutes; separate stored keys by origin.",
        missingValueRule = "Missing counter is absent; no zero-filling.",
        deviceSpecific = "FIT and live are separate counters with different keys; no cross-origin sum is defined."
    )

    val BODY_BATTERY = MetricDefinition(
        key = "body_battery",
        unit = "device_scale",
        displayUnit = "Geräteskala 0–100",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.LIVE to setOf("body_battery")),
        quality = MetricQuality.UNVERIFIED,
        rawSemantics = "Live service-20 body_battery on device_scale.",
        displaySemantics = "Body Battery device scale; Dashboard treats it as experimental.",
        missingValueRule = "Absent value remains gap; no invented recovery score.",
        deviceSpecific = "Proprietary live device scale."
    )

    val RR_INTERVAL = MetricDefinition(
        key = "rr_ms",
        unit = "ms",
        displayUnit = "ms",
        kind = MetricKind.GAUGE,
        aggregation = MetricAggregationRule.MEAN_MIN_MAX,
        sources = mapOf(MetricSource.LIVE to setOf("rr_ms")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "Live service-12 RR interval in ms (not RMSSD).",
        displaySemantics = "RR interval value; never named RMSSD.",
        missingValueRule = "Non-positive values are invalid; gaps stay gaps.",
        deviceSpecific = "Raw interval only, no derived HRV formula changed."
    )

    val GOAL = MetricDefinition(
        key = "step_goal",
        unit = "steps",
        displayUnit = "steps (Dashboard display unit is empty)",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.LIVE to setOf("goal")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "Live service-7 goal value; a daily target, not a cumulative measurement.",
        displaySemantics = "Step goal shown alongside steps; Dashboard plausibility requires > 0.",
        missingValueRule = "Unset goal is absent; zero is not a valid goal.",
        deviceSpecific = "Existing AggregationMetricPolicy classifies this target as COUNTER; catalog preserves that policy mapping explicitly."
    )

    val STEPS = MetricDefinition(
        key = "steps",
        unit = "steps",
        displayUnit = "Schritte (Tageszähler)",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.LIVE to setOf("steps")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "Live service-7 cumulative day step counter.",
        displaySemantics = "Step counter and sport-recognition input; BandStepPatterns derives increments and drops reset jumps.",
        missingValueRule = "No samples/gaps are missing, not zero; a reset starts a new epoch and adds no negative delta.",
        deviceSpecific = "LiveReadingFields stores unit 'steps'; synthetic SportRecognizer fixtures historically use 'count', while the algorithm aligns by time/device and ignores unit text."
    )

    val CALORIES_TOTAL = MetricDefinition(
        key = "calories_total",
        unit = "kcal",
        displayUnit = "kcal (Dashboard display unit is empty)",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.LIVE to setOf("total")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "Live service-8 total calorie counter in kcal.",
        displaySemantics = "Dashboard total device value; distinct from active calories.",
        missingValueRule = "Missing counter absent; no synthetic burn estimate.",
        deviceSpecific = "Live device counter; device-specific energy semantics."
    )

    val CALORIES_ACTIVE_LIVE = MetricDefinition(
        key = "calories_active_live",
        unit = "kcal",
        displayUnit = "kcal (Dashboard display unit is empty)",
        kind = MetricKind.COUNTER,
        aggregation = MetricAggregationRule.LAST_VALUE_PER_BUCKET,
        sources = mapOf(MetricSource.LIVE to setOf("active")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "Live service-8 active calorie counter in kcal.",
        displaySemantics = "Dashboard active calorie device value; not the same key or daily-reset rule as FIT active_calories.",
        missingValueRule = "Missing counter absent; no synthetic energy estimate.",
        deviceSpecific = "Separate from FIT active_calories; MonitoringDailyTotals pairing applies only to FIT monitoring 55 records."
    )

    val SLEEP_LEVEL = MetricDefinition(
        key = "sleep_level",
        unit = "profile_code",
        displayUnit = "sleep stage code",
        kind = null,
        aggregation = MetricAggregationRule.NONE,
        sources = mapOf(MetricSource.FIT to setOf("sleep_level")),
        quality = MetricQuality.PROFILE_VALID,
        rawSemantics = "FIT 275/0 sleep_level profile codes: 0 unmeasurable, 1 awake, 2 light, 3 deep, 4 REM.",
        displaySemantics = "Stage timeline only; no mean/rollup or validated sleep duration; first report opens the night.",
        missingValueRule = "Code 0 stays empty and unknown codes are ignored; no stage is invented from silence.",
        deviceSpecific = "Profile enum codes, not a numeric measurement; SleepStages uses profile_code unit and filters 0–4."
    )

    val HRV_LAST_NIGHT_AVERAGE = MetricDefinition(
        key = "hrv_last_night_average",
        unit = "ms",
        displayUnit = "ms",
        kind = null,
        aggregation = MetricAggregationRule.NONE,
        sources = mapOf(MetricSource.FIT to setOf("hrv_last_night_average")),
        quality = MetricQuality.UNVERIFIED,
        rawSemantics = "FIT 370/1 hrv_last_night_average in ms.",
        displaySemantics = "Night HRV summary used by HrvBandSummary/NightStats; not the 5-minute hrv series.",
        missingValueRule = "Missing night value remains absent.",
        deviceSpecific = "Nightly summary key distinct from 'hrv' and weekly 370/0."
    )

    val HRV_WEEKLY_AVERAGE = MetricDefinition(
        key = "hrv_weekly_average",
        unit = "ms",
        displayUnit = "ms",
        kind = null,
        aggregation = MetricAggregationRule.NONE,
        sources = mapOf(MetricSource.FIT to setOf("hrv_weekly_average")),
        quality = MetricQuality.UNVERIFIED,
        rawSemantics = "FIT 370/0 hrv_weekly_average in ms.",
        displaySemantics = "Weekly HRV summary; not shown as nightly value.",
        missingValueRule = "Missing value absent.",
        deviceSpecific = "Weekly summary key."
    )

    val HRV_LAST_NIGHT_5_MIN_HIGH = MetricDefinition(
        key = "hrv_last_night_5_min_high",
        unit = "ms",
        displayUnit = "ms",
        kind = null,
        aggregation = MetricAggregationRule.NONE,
        sources = mapOf(MetricSource.FIT to setOf("hrv_last_night_5_min_high")),
        quality = MetricQuality.UNVERIFIED,
        rawSemantics = "FIT 370/2 hrv_last_night_5_min_high in ms.",
        displaySemantics = "Night HRV peak summary; not mixed with nightly average.",
        missingValueRule = "Missing value absent.",
        deviceSpecific = "Nightly peak summary key."
    )

    val definitions: List<MetricDefinition> = listOf(
        HEART_RATE,
        SPO2,
        RESPIRATION,
        STRESS,
        HRV,
        RESTING_HEART_RATE,
        RESTING_HEART_RATE_DAY,
        SPEED,
        SKIN_TEMPERATURE_DEVIATION,
        SKIN_TEMPERATURE_7_DAY_DEVIATION,
        DISTANCE,
        ACTIVE_TIME,
        ACTIVE_CALORIES,
        MONITORING_CYCLES,
        MODERATE_ACTIVITY_MINUTES,
        VIGOROUS_ACTIVITY_MINUTES,
        BODY_BATTERY,
        RR_INTERVAL,
        GOAL,
        STEPS,
        CALORIES_TOTAL,
        CALORIES_ACTIVE_LIVE,
        SLEEP_LEVEL,
        HRV_LAST_NIGHT_AVERAGE,
        HRV_WEEKLY_AVERAGE,
        HRV_LAST_NIGHT_5_MIN_HIGH
    )

    enum class Use { RAW_VALIDATION, FIT_HISTORY_DISPLAY, HISTORY_DISPLAY, DASHBOARD_DISPLAY, SCIENCE_ANALYSIS }

    data class ContextKey(val use: Use, val source: MetricSource? = null)

    /**
     * Context-specific rule. There is no global range on [MetricDefinition]: every validation/display/analysis
     * step must select its explicit [Use] (and source where relevant). Use [Use.RAW_VALIDATION] only for raw
     * ingestion/contract validation; display and science rules may deliberately differ (e.g. SpO2 history starts
     * at 50 %, FIT stress at 1 while live stress starts at 0, respiration History ends at 60 while science
     * accepts up to 100).
     */
    data class ContextRule(
        val unit: String? = null,
        val range: MetricRange? = null,
        val quality: MetricQuality? = null,
        val statusCodes: Set<Double> = emptySet(),
        val hardMaximum: Int? = null
    )

    private fun rule(
        unit: String? = null,
        range: MetricRange? = null,
        quality: MetricQuality? = null,
        statusCodes: Set<Double> = emptySet(),
        hardMaximum: Int? = null
    ) = ContextRule(unit, range, quality, statusCodes, hardMaximum)

    private val contexts: Map<String, Map<ContextKey, ContextRule>> = mapOf(
        HEART_RATE.key to mapOf(
            ContextKey(Use.FIT_HISTORY_DISPLAY) to rule("bpm", MetricRange(1.0, max = 240.0), MetricQuality.PROFILE_VALID),
            ContextKey(Use.HISTORY_DISPLAY) to rule("bpm", MetricRange(1.0, max = 240.0), hardMaximum = 240),
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("bpm", MetricRange(1.0, max = 240.0)),
            ContextKey(Use.SCIENCE_ANALYSIS) to rule("bpm", MetricRange(1.0, max = 240.0), MetricQuality.PROFILE_VALID)
        ),
        SPO2.key to mapOf(
            ContextKey(Use.FIT_HISTORY_DISPLAY) to rule("percent", MetricRange(1.0, max = 100.0), MetricQuality.UNVERIFIED),
            ContextKey(Use.HISTORY_DISPLAY) to rule("%", MetricRange(50.0, max = 100.0), hardMaximum = 100),
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("%", MetricRange(1.0, max = 100.0)),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.FIT) to rule("percent", MetricRange(1.0, max = 100.0), MetricQuality.UNVERIFIED),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.LIVE) to rule("%", MetricRange(1.0, max = 100.0), MetricQuality.UNVERIFIED)
        ),
        RESPIRATION.key to mapOf(
            ContextKey(Use.FIT_HISTORY_DISPLAY) to rule("breaths/min", MetricRange(1.0, max = 100.0), MetricQuality.PROFILE_VALID),
            ContextKey(Use.HISTORY_DISPLAY) to rule("/min", MetricRange(1.0, max = 60.0), hardMaximum = 60),
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("Atemzüge/min", MetricRange(1.0, max = 100.0)),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.FIT) to rule(
                "breaths/min", MetricRange(0.0, minInclusive = false, max = 100.0), MetricQuality.PROFILE_VALID
            ),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.LIVE) to rule(
                "breaths/min", MetricRange(1.0, max = 100.0), MetricQuality.PROFILE_VALID,
                statusCodes = setOf(-100.0, -200.0, -300.0)
            )
        ),
        STRESS.key to mapOf(
            ContextKey(Use.FIT_HISTORY_DISPLAY) to rule("device_scale", MetricRange(1.0, max = 100.0), MetricQuality.PROFILE_VALID),
            ContextKey(Use.HISTORY_DISPLAY) to rule("", MetricRange(0.0, max = 100.0), hardMaximum = 100),
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("Geräteskala 0–100", MetricRange(0.0, max = 100.0)),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.FIT) to rule("device_scale", MetricRange(1.0, max = 100.0), MetricQuality.PROFILE_VALID),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.LIVE) to rule("device_scale", MetricRange(0.0, max = 100.0), MetricQuality.PROFILE_VALID)
        ),
        HRV.key to mapOf(
            ContextKey(Use.HISTORY_DISPLAY) to rule("ms", MetricRange(1.0, max = 300.0), hardMaximum = 300),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.FIT) to rule(
                "ms", MetricRange(0.0, minInclusive = false, max = 300.0), MetricQuality.UNVERIFIED
            )
        ),
        RESTING_HEART_RATE_DAY.key to mapOf(
            ContextKey(Use.FIT_HISTORY_DISPLAY) to rule("bpm", MetricRange(1.0, max = 240.0), MetricQuality.PROFILE_VALID),
            ContextKey(Use.HISTORY_DISPLAY) to rule("bpm", MetricRange(1.0, max = 240.0), hardMaximum = 240),
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("bpm", MetricRange(1.0, max = 240.0)),
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.FIT) to rule("bpm", MetricRange(1.0, max = 240.0), MetricQuality.PROFILE_VALID)
        ),
        BODY_BATTERY.key to mapOf(
            ContextKey(Use.HISTORY_DISPLAY) to rule("", MetricRange(0.0, max = 100.0), hardMaximum = 100),
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("Geräteskala 0–100", MetricRange(0.0, max = 100.0))
        ),
        SPEED.key to mapOf(
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.FIT) to rule("m/s", MetricRange(0.0), MetricQuality.PROFILE_VALID)
        ),
        DISTANCE.key to mapOf(
            ContextKey(Use.SCIENCE_ANALYSIS, MetricSource.FIT) to rule("m", MetricRange(0.0), MetricQuality.PROFILE_VALID)
        ),
        STEPS.key to mapOf(
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("", MetricRange(0.0))
        ),
        GOAL.key to mapOf(
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("", MetricRange(0.0, minInclusive = false))
        ),
        RR_INTERVAL.key to mapOf(
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("ms", MetricRange(0.0, minInclusive = false))
        ),
        CALORIES_TOTAL.key to mapOf(
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("", MetricRange(0.0))
        ),
        CALORIES_ACTIVE_LIVE.key to mapOf(
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("", MetricRange(0.0))
        ),
        MODERATE_ACTIVITY_MINUTES.key to mapOf(
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("min", MetricRange(0.0))
        ),
        VIGOROUS_ACTIVITY_MINUTES.key to mapOf(
            ContextKey(Use.DASHBOARD_DISPLAY) to rule("min", MetricRange(0.0))
        )
    )

    /** Explicit raw-validation bounds (previously the global validRange); never used as display/science policy. */
    private val rawValidationRanges: Map<String, MetricRange?> = mapOf(
        HEART_RATE.key to MetricRange(1.0, max = 240.0),
        SPO2.key to MetricRange(1.0, max = 100.0),
        RESPIRATION.key to MetricRange(0.0, minInclusive = false, max = 100.0),
        STRESS.key to MetricRange(0.0, max = 100.0),
        HRV.key to MetricRange(0.0, minInclusive = false, max = 300.0),
        RESTING_HEART_RATE.key to MetricRange(1.0, max = 240.0),
        RESTING_HEART_RATE_DAY.key to MetricRange(1.0, max = 240.0),
        SPEED.key to MetricRange(0.0),
        SKIN_TEMPERATURE_DEVIATION.key to null,
        SKIN_TEMPERATURE_7_DAY_DEVIATION.key to null,
        DISTANCE.key to MetricRange(0.0),
        ACTIVE_TIME.key to MetricRange(0.0),
        ACTIVE_CALORIES.key to MetricRange(0.0),
        MONITORING_CYCLES.key to MetricRange(0.0),
        MODERATE_ACTIVITY_MINUTES.key to MetricRange(0.0),
        VIGOROUS_ACTIVITY_MINUTES.key to MetricRange(0.0),
        BODY_BATTERY.key to MetricRange(0.0, max = 100.0),
        RR_INTERVAL.key to MetricRange(0.0, minInclusive = false),
        GOAL.key to MetricRange(0.0, minInclusive = false),
        STEPS.key to MetricRange(0.0),
        CALORIES_TOTAL.key to MetricRange(0.0),
        CALORIES_ACTIVE_LIVE.key to MetricRange(0.0),
        SLEEP_LEVEL.key to MetricRange(0.0, max = 4.0),
        HRV_LAST_NIGHT_AVERAGE.key to MetricRange(0.0, minInclusive = false, max = 300.0),
        HRV_WEEKLY_AVERAGE.key to MetricRange(0.0, minInclusive = false, max = 300.0),
        HRV_LAST_NIGHT_5_MIN_HIGH.key to MetricRange(0.0, minInclusive = false, max = 300.0)
    )

    fun contextRule(metricKey: String, use: Use, source: MetricSource? = null): ContextRule? {
        if (use == Use.RAW_VALIDATION) {
            return if (metricKey in rawValidationRanges) ContextRule(range = rawValidationRanges[metricKey]) else null
        }
        val rules = contexts[metricKey] ?: return null
        return rules[ContextKey(use, source)] ?: rules[ContextKey(use, null)]
    }

    val byKey: Map<String, MetricDefinition> = definitions.associateBy { it.key }

    private val identityBySourceKey: Map<Pair<MetricSource, String>, String> = buildMap {
        for (definition in definitions) {
            for ((source, keys) in definition.sources) {
                for (sourceKey in keys) {
                    require(put(source to sourceKey, definition.key) == null) {
                        "duplicate $source identity key $sourceKey"
                    }
                }
            }
        }
    }

    init {
        require(byKey.size == definitions.size) { "metric keys must be unique" }
        for ((key, range) in rawValidationRanges) {
            require(key in byKey) { "raw validation range references unknown metric $key" }
            val min = range?.min ?: continue
            val max = range.max ?: continue
            require(min <= max) { "invalid raw validation range for $key" }
        }
        for ((key, rules) in contexts) {
            require(key in byKey) { "context rules reference unknown metric $key" }
            for ((context, rule) in rules) {
                rule.range?.let { range ->
                    val min = range.min
                    val max = range.max
                    require(min == null || max == null || min <= max) { "invalid context range for $key/$context" }
                }
                require(rule.unit != null || rule.range != null || rule.quality != null || rule.statusCodes.isNotEmpty()) {
                    "empty context rule for $key/$context"
                }
            }
        }
    }

    /** Canonical metric identity for a stored source key; null when the metric is outside the catalog. */
    fun identityOf(source: MetricSource, sourceKey: String): String? = identityBySourceKey[source to sourceKey]

    /** Gauge/counter allowlist for one source, preserving the historic AggregationMetricPolicy contract. */
    fun aggregationMap(source: MetricSource): Map<String, MetricKind> = buildMap {
        for (definition in definitions) {
            if (definition.aggregation == MetricAggregationRule.NONE) continue
            val kind = definition.kind ?: continue
            for (sourceKey in definition.sourceKeys(source)) {
                require(put(sourceKey, kind) == null) { "duplicate $source key $sourceKey" }
            }
        }
    }
}
