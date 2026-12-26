package de.pulselibre.gamification

/**
 * Explicit, lossless structural migration of persisted gamification rules and frozen snapshots.
 *
 * Version 1 had no per-activity minimum fields and always had numeric silver/gold thresholds. Version 2 added
 * per-activity minimums and nullable medal tiers. Some rules that were valid in version 1 or in early version 2
 * (before G8.3) used semantics that the current validated data path can no longer evaluate reliably:
 *  - active-calorie goals with sport filters (the old engine summed session total calories per activity),
 *  - per-activity minimum calories or minimums on daily active calories,
 *  - non-strict legacy medal ratios (silver == 1.0 or gold == silver),
 *  - ignored single-activity-metric fields on other goal kinds.
 *
 * Those rules are preserved field-for-field and marked with [ChallengeRule.unavailableReasons]; they are never
 * evaluated, never produce a medal and never block other stored rules or instances. Truly corrupt rules still fail
 * decoding. Valid older rules are migrated to the current rule schema without changing goals, thresholds or windows.
 */
object ChallengeMigrations {
    const val LEGACY_RULE_VERSION = 1

    private const val LEGACY_NON_STRICT_MEDALS =
        "legacy non-strict medal ratios require legacy evaluation and are not supported"
    private const val LEGACY_MIN_CALORIES =
        "legacy per-activity minimum calories cannot be evaluated from the validated activity source"
    private const val ACTIVE_CALORIES_SPORT_FILTER =
        "active calories use the validated daily counter and cannot filter sports"
    private const val ACTIVE_CALORIES_MINIMUMS =
        "per-activity minimums are not valid for daily active calories"
    private const val SINGLE_METRIC_ON_OTHER_KIND =
        "singleActivityMetric is only valid for SINGLE_ACTIVITY_THRESHOLD"

    fun isLegacyCompatibilityError(message: String): Boolean =
        message.contains(LEGACY_NON_STRICT_MEDALS) ||
            message.contains(LEGACY_MIN_CALORIES) ||
            message.contains(ACTIVE_CALORIES_SPORT_FILTER) ||
            message.contains(ACTIVE_CALORIES_MINIMUMS) ||
            message.contains(SINGLE_METRIC_ON_OTHER_KIND)

    /** Current-validator errors that describe a known legacy limitation instead of corrupt data. */
    fun legacyCompatibilityReasons(rule: ChallengeRule): List<String> {
        val normalized = when (rule.schemaVersion) {
            ChallengeRule.SCHEMA_VERSION -> rule
            LEGACY_RULE_VERSION -> rule.copy(schemaVersion = ChallengeRule.SCHEMA_VERSION)
            else -> return emptyList()
        }
        return ChallengeRuleValidator().validate(normalized).filter(::isLegacyCompatibilityError)
    }

    fun migrateRule(rule: ChallengeRule): ChallengeRule {
        val normalized = when (rule.schemaVersion) {
            ChallengeRule.SCHEMA_VERSION -> rule
            LEGACY_RULE_VERSION -> rule.copy(schemaVersion = ChallengeRule.SCHEMA_VERSION)
            else -> throw IllegalArgumentException("unsupported challenge rule schemaVersion ${rule.schemaVersion}")
        }
        val errors = ChallengeRuleValidator().validate(normalized)
        if (errors.isEmpty()) {
            require(normalized.unavailableReasons.isEmpty()) {
                "stored rule '${normalized.ruleId}' is marked unavailable but is evaluable"
            }
            return normalized.copy(unavailableReasons = emptyList())
        }
        val legacy = errors.filter(::isLegacyCompatibilityError)
        require(legacy.size == errors.size && legacy.isNotEmpty()) {
            "stored rule '${normalized.ruleId}' is invalid: ${errors.joinToString("; ")}"
        }
        val stored = normalized.unavailableReasons
        require(stored.isEmpty() || stored.toSet() == legacy.toSet()) {
            "stored rule '${normalized.ruleId}' has unmatched unavailable markers"
        }
        return normalized.copy(unavailableReasons = legacy)
    }

    fun migrateSnapshot(snapshot: ChallengeSnapshot): ChallengeSnapshot {
        val rule = migrateRule(snapshot.rule)
        return when (snapshot.schemaVersion) {
            ChallengeRule.SCHEMA_VERSION -> snapshot.copy(rule = rule)
            LEGACY_RULE_VERSION -> snapshot.copy(schemaVersion = ChallengeRule.SCHEMA_VERSION, rule = rule)
            else -> throw IllegalArgumentException("unsupported challenge snapshot schemaVersion ${snapshot.schemaVersion}")
        }
    }
}
