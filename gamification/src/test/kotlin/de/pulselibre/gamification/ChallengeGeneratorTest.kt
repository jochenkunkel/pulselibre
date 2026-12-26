package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ChallengeGeneratorTest {
    private val validator = ChallengeRuleValidator()
    private val zone = ZoneId.of("Europe/Berlin")

    @Test
    fun generationIsDeterministicForSameSeed() {
        val generator = ChallengeGenerator()
        val request = GeneratorRequest(seed = 42L, count = 20)
        val first = generator.generate(request)
        val second = ChallengeGenerator().generate(request)
        assertEquals(20, first.size)
        assertEquals(first, second)
        assertEquals(first.map { it.ruleId }.toSet().size, first.size)
        assertEquals(first.map { ChallengeGenerator.fingerprint(it) }.toSet().size, first.size)
    }

    @Test
    fun differentSeedsProduceDifferentSuggestions() {
        val generator = ChallengeGenerator()
        val a = generator.generate(GeneratorRequest(seed = 1L, count = 10))
        val b = generator.generate(GeneratorRequest(seed = 2L, count = 10))
        val fingerprintsA = a.map { ChallengeGenerator.fingerprint(it) }.toSet()
        val fingerprintsB = b.map { ChallengeGenerator.fingerprint(it) }.toSet()
        assertTrue((fingerprintsA intersect fingerprintsB).isEmpty())
    }

    @Test
    fun generatedRulesAreValidSupportedAndHaveStableIds() {
        val generator = ChallengeGenerator()
        val rules = generator.generate(GeneratorRequest(seed = 777L, count = 50))
        assertEquals(50, rules.size)
        for (rule in rules) {
            assertEquals(emptyList<String>(), validator.validate(rule))
            assertTrue("rule must be supported: $rule", validator.capability(rule).supported)
            assertTrue(rule.ruleId.startsWith("generated-"))
            assertEquals(ChallengeGenerator.stableId(rule), rule.ruleId)
            assertEquals(rule, rule.copy())
            val accepted = ChallengeSnapshots.accept(rule, LocalDate.of(2026, 3, 2), zone, 1L)
            assertTrue(accepted is AcceptanceResult.Accepted)
        }
        // Every generated rule carries explicit ordered medal thresholds and a period.
        rules.forEach { rule ->
            assertEquals(1.0, rule.medals.bronzeRatio, 0.0)
            val silver = rule.medals.silverRatio
            val gold = rule.medals.goldRatio
            assertTrue(silver == null || silver > 1.0)
            assertTrue(gold == null || (silver != null && gold > silver))
            assertTrue(rule.period.kind != PeriodKind.CUSTOM)
            assertTrue(ChallengeFeasibility.check(rule, ChallengeFeasibility.minimumWindowDays(rule.period.kind) ?: 30).thresholdsFeasible)
        }
    }

    @Test
    fun existingFingerprintsAndRuleIdsAreAvoided() {
        val generator = ChallengeGenerator()
        val initial = generator.generate(GeneratorRequest(seed = 9L, count = 5))
        val existingFingerprints = initial.map { ChallengeGenerator.fingerprint(it) }.toSet()
        val existingIds = initial.map { it.ruleId }.toSet()
        val next = generator.generate(GeneratorRequest(seed = 9L, count = 5, existingFingerprints = existingFingerprints, existingRuleIds = existingIds))
        assertEquals(5, next.size)
        assertTrue(next.none { ChallengeGenerator.fingerprint(it) in existingFingerprints })
        assertTrue(next.none { it.ruleId in existingIds })
    }

    @Test
    fun unsupportedMetricsAreNeverGenerated() {
        val capabilities = CapabilityCatalog(
            supportedSports = setOf(SportIds.RUNNING, SportIds.CYCLING),
            supportedMetrics = setOf(MetricCapability.ACTIVITY_SESSION, MetricCapability.ACTIVITY_DURATION),
        )
        val generator = ChallengeGenerator(capabilities)
        val rules = generator.generate(GeneratorRequest(seed = 123L, count = 30))
        assertTrue(rules.isNotEmpty())
        for (rule in rules) {
            val goals = rule.goals
            assertTrue(goals.none { it.kind == GoalKind.ACTIVE_CALORIES_KCAL })
            assertTrue(goals.none { it.kind == GoalKind.STEPS })
            assertTrue(goals.none { it.kind == GoalKind.TOTAL_DISTANCE_METERS })
            assertTrue(goals.none { it.kind == GoalKind.SINGLE_ACTIVITY_THRESHOLD })
            assertTrue(goals.all { it.sports.all { s -> s in capabilities.supportedSports } })
            assertTrue(goalValidator(capabilities).capability(rule).supported)
        }
    }

    private fun goalValidator(capabilities: CapabilityCatalog) = ChallengeRuleValidator(capabilities)

    @Test
    fun generatorWithoutSupportedSportsReturnsEmptyAndNeverInvents() {
        val capabilities = CapabilityCatalog(emptySet(), setOf(MetricCapability.ACTIVITY_SESSION))
        val rules = ChallengeGenerator(capabilities).generate(GeneratorRequest(seed = 5L, count = 5))
        assertTrue(rules.isEmpty())
    }

    @Test
    fun generatedTargetsAreRealisticAndPositive() {
        val rules = ChallengeGenerator().generate(GeneratorRequest(seed = 2024L, count = 100))
        for (rule in rules) {
            for (goal in rule.goals) {
                assertTrue(goal.target.isFinite() && goal.target > 0.0)
                when (goal.kind) {
                    GoalKind.STEPS -> assertTrue("steps target ${goal.target}", goal.target in 5_000.0..2_000_000.0)
                    GoalKind.ACTIVE_CALORIES_KCAL -> assertTrue("kcal target ${goal.target}", goal.target in 300.0..60_000.0)
                    GoalKind.TOTAL_DURATION_SECONDS -> assertTrue("duration target ${goal.target}", goal.target in 300.0..120_000.0)
                    GoalKind.ACTIVITY_COUNT -> assertTrue("count target ${goal.target}", goal.target in 1.0..365.0)
                    GoalKind.TOTAL_DISTANCE_METERS -> assertTrue("distance target ${goal.target}", goal.target in 1_000.0..10_000_000.0)
                    else -> Unit
                }
            }
            assertFalse(rule.goals.any { it.kind == GoalKind.SPORTS_WITH_MIN_ACTIVITIES && (it.perSportMinActivities ?: 0) < 1 })
        }
    }

    @Test
    fun generatorHonoursRequestedPeriodAndDifficulty() {
        val rules = ChallengeGenerator().generate(GeneratorRequest(seed = 11L, count = 10, period = PeriodKind.WEEK, difficulty = Difficulty.CHALLENGING))
        assertEquals(10, rules.size)
        assertTrue(rules.all { it.period.kind == PeriodKind.WEEK && it.difficulty == Difficulty.CHALLENGING })
    }
}
