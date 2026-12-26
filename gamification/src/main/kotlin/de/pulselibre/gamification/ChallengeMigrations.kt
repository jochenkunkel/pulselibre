package de.pulselibre.gamification

/**
 * Explicit, lossless structural migration of persisted gamification rules and frozen snapshots.
 * Version 1 had no per-activity minimum fields and always had numeric silver/gold thresholds.
 * Migration to version 2 keeps every goal, threshold, window and identifier unchanged; only the
 * schema marker is raised and the new optional minimum fields remain null (the v1 semantics).
 */
object ChallengeMigrations {
    const val LEGACY_RULE_VERSION = 1

    fun migrateRule(rule: ChallengeRule): ChallengeRule = when (rule.schemaVersion) {
        ChallengeRule.SCHEMA_VERSION -> rule
        LEGACY_RULE_VERSION -> rule.copy(schemaVersion = ChallengeRule.SCHEMA_VERSION)
        else -> throw IllegalArgumentException("unsupported challenge rule schemaVersion ${rule.schemaVersion}")
    }

    fun migrateSnapshot(snapshot: ChallengeSnapshot): ChallengeSnapshot =
        when (snapshot.schemaVersion) {
            ChallengeRule.SCHEMA_VERSION -> snapshot
            LEGACY_RULE_VERSION -> snapshot.copy(
                schemaVersion = ChallengeRule.SCHEMA_VERSION,
                rule = migrateRule(snapshot.rule),
            )
            else -> throw IllegalArgumentException("unsupported challenge snapshot schemaVersion ${snapshot.schemaVersion}")
        }
}
