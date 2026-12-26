package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** G8.8-F: combined minimum requirements, medal reachability, generator plausibility and immutable snapshots. */
class ChallengeF88RegressionTest {
    private val validator = ChallengeRuleValidator()
    private val zone = ZoneId.of("Europe/Berlin")
    private val anchor = LocalDate.of(2026, 3, 2)

    private fun rule(
        id: String,
        period: PeriodSpec = PeriodSpec.day(),
        vararg goals: GoalSpec,
        medals: MedalSpec = MedalSpec(1.0, null, null),
    ) = ChallengeRule(
        ruleId = id, category = "Test", title = "F88 $id", description = "test",
        period = period, goals = goals.toList(), medals = medals,
    )

    @Test fun countAndMinimumDurationAreCheckedJointlyWithWindow() {
        // 3 activities of 5 h each fit individually into one day (24h capacity, 3 <= 3 activity slots), but
        // together need 15h; 5 activities of 5h exceed both the 4-activity/day minimum-duration cap and 24h.
        val three = rule("three-5h", goals = arrayOf(
            GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 3.0, sports = setOf(SportIds.RUNNING), minActivityDurationSeconds = 5 * 3600.0)
        ))
        assertTrue(ChallengeFeasibility.check(three, 1).thresholdIssues.isEmpty())
        val five = rule("five-5h", goals = arrayOf(
            GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 5.0, sports = setOf(SportIds.RUNNING), minActivityDurationSeconds = 5 * 3600.0)
        ))
        val fiveReport = ChallengeFeasibility.check(five, 1)
        assertFalse(fiveReport.thresholdsFeasible)
        assertTrue(fiveReport.thresholdIssues.any { it.contains("capacity") || it.contains("activity") })
    }

    @Test fun disjointCombinedGoalsAddTheirSharedWindowRequirements() {
        // Each GOAL separately is feasible in one day (3 * 5h = 15h <= 24h, 3 <= floor(24/5)=4),
        // but together runs + rides need 30h > 24h because their sport scopes are disjoint.
        val combined = rule(
            "two-sports-5h",
            goals = arrayOf(
                GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 3.0, sports = setOf(SportIds.RUNNING), minActivityDurationSeconds = 5 * 3600.0),
                GoalSpec("rides", GoalKind.ACTIVITY_COUNT, 3.0, sports = setOf(SportIds.CYCLING), minActivityDurationSeconds = 5 * 3600.0),
            ),
        )
        val report = ChallengeFeasibility.check(combined, 1)
        assertFalse(report.thresholdsFeasible)
        assertTrue(report.thresholdIssues.any { it.contains("combined minimum duration") })
    }

    @Test fun overlappingSportsAreNotSummedSpeculatively() {
        // Same sport could share an activity; the technical check must not reject it as two disjoint workloads.
        val shared = rule(
            "same-sport-shared",
            goals = arrayOf(
                GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 3.0, sports = setOf(SportIds.RUNNING), minActivityDurationSeconds = 5 * 3600.0),
                GoalSpec("distance", GoalKind.TOTAL_DISTANCE_METERS, 20_000.0, sports = setOf(SportIds.RUNNING)),
            ),
        )
        assertTrue(ChallengeFeasibility.check(shared, 1).thresholdIssues.isEmpty())
    }

    @Test fun sportsWithMinimumActivitiesRespectsCombinedMinimumDurationCapacity() {
        val tooMany = rule(
            "sports-each-5h",
            goals = arrayOf(
                GoalSpec("sports", GoalKind.SPORTS_WITH_MIN_ACTIVITIES, 3.0, perSportMinActivities = 2,
                    minActivityDurationSeconds = 5 * 3600.0)
            ),
        )
        val report = ChallengeFeasibility.check(tooMany, 1)
        assertFalse(report.thresholdsFeasible)
        assertTrue(report.thresholdIssues.any { it.contains("combined minimum duration") || it.contains("activities") })
    }

    @Test fun medalPolicyOmitsTiersThatOnlyFailJointly() {
        val goals = listOf(
            GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.RUNNING), minActivityDurationSeconds = 5 * 3600.0),
            GoalSpec("rides", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.CYCLING), minActivityDurationSeconds = 5 * 3600.0),
        )
        // Bronze: 2*5h + 2*5h = 20h <= 24h. Silver 1.25 -> 3*5h + 3*5h = 30h > 24h -> no silver/gold offered.
        val medals = ChallengeMedalPolicy.feasibleMedals(goals, 1)
        assertEquals(MedalSpec(1.0, null, null), medals)
    }

    @Test fun shadowedAndUnreachableMedalTiersAreFlagged() {
        val shadowed = rule(
            "shadowed",
            goals = arrayOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))),
            medals = MedalSpec(1.0, 1.25, 1.5),
        )
        // With target 1, silver already needs ceil(1.25)=2 (=200%), which is at/above gold 1.5.
        val shadowReport = ChallengeFeasibility.check(shadowed, 7, validator = validator)
        assertTrue(shadowReport.thresholdIssues.any { it.contains("shadowed") })
        assertFalse(ChallengeMedalPolicy.feasibleMedals(shadowed.goals, 7).goldRatio == 1.5)
        val unreachable = rule(
            "unreachable-gold",
            goals = arrayOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 60.0, sports = setOf(SportIds.RUNNING))),
            medals = MedalSpec(1.0, 1.25, 1.5),
        )
        assertFalse(ChallengeFeasibility.check(unreachable, 7, validator = validator).thresholdsFeasible)
    }

    @Test fun all120TemplatesRemainFeasibleWithJointChecksAndDisabledStayExplicit() {
        for (template in ChallengeCatalog.TEMPLATES) {
            val windowDays = ChallengeFeasibility.windowDays(template.rule.period)
            val report = ChallengeFeasibility.check(template.rule, windowDays, CapabilityCatalog.PRODUCTION, validator)
            assertTrue("template ${template.catalogNumber}: ${report.thresholdIssues}", report.thresholdIssues.isEmpty())
            if (template.capability(validator).supported) {
                assertTrue("supported template ${template.catalogNumber} needs no capability reason", report.capabilityReasons.isEmpty())
            } else {
                assertTrue("disabled template ${template.catalogNumber} needs capability reason", report.capabilityReasons.isNotEmpty())
            }
        }
        val disabled = (51..59).toSet() + setOf(89, 93, 97)
        assertEquals(disabled, ChallengeCatalog.TEMPLATES.filterNot { it.capability(validator).supported }.map { it.catalogNumber }.toSet())
    }

    @Test fun generatedSuggestionsHavePlausibleTargetsAndStayStructurallyValid() {
        val generator = ChallengeGenerator()
        val rules = (1L..40L).flatMap { seed -> generator.generate(GeneratorRequest(seed = seed, count = 50)) }
        assertTrue(rules.size >= 1000)
        for (rule in rules) {
            assertTrue(validator.validate(rule).isEmpty())
            assertTrue(validator.capability(rule).supported)
            val days = ChallengeFeasibility.minimumWindowDays(rule.period.kind) ?: 30
            assertTrue(ChallengeFeasibility.check(rule, days).thresholdIssues.isEmpty())
            for (g in rule.goals) {
                assertTrue(g.target.isFinite() && g.target > 0.0)
                g.minActivityDurationSeconds?.let { assertTrue("extreme minimum duration $it in ${rule.ruleId}", it in 1.0..(days * 8.0 * 3600.0)) }
                g.minActivityDistanceMeters?.let { assertTrue("extreme minimum distance $it in ${rule.ruleId}", it in 1.0..(days * 100_000.0)) }
                when (g.kind) {
                    GoalKind.STEPS -> assertTrue("extreme steps ${g.target} ${rule.period}", g.target in 5_000.0..1_500_000.0)
                    GoalKind.ACTIVE_CALORIES_KCAL -> assertTrue("extreme kcal ${g.target} ${rule.period}", g.target in 300.0..60_000.0)
                    GoalKind.TOTAL_DURATION_SECONDS -> assertTrue("extreme duration ${g.target} ${rule.period}", g.target in 300.0..(days * 8.0 * 3600.0))
                    GoalKind.TOTAL_DISTANCE_METERS -> assertTrue("extreme distance ${g.target} ${rule.period}", g.target in 1_000.0..(days * 100_000.0))
                    else -> Unit
                }
            }
        }
    }

    @Test fun acceptedSnapshotStaysUnchangedAfterLaterPolicyOrCatalogEvaluation() {
        val rule = ChallengeCatalog.byNumber(91)!!.rule
        val accepted = ChallengeSnapshots.accept(rule, anchor, zone, 1_000L, "f88-snapshot")
        assertTrue(accepted is AcceptanceResult.Accepted)
        val snapshot = (accepted as AcceptanceResult.Accepted).snapshot
        val before = snapshot.copy()
        // Running feasibility/generator/policy again never mutates accepted goals, thresholds, or windows.
        ChallengeFeasibility.check(rule, 30)
        ChallengeMedalPolicy.feasibleMedals(rule.goals, 30)
        ChallengeGenerator().generate(GeneratorRequest(seed = 99L, count = 5))
        assertEquals(before, snapshot)
        assertEquals(rule.goals, snapshot.rule.goals)
        assertEquals(rule.medals, snapshot.rule.medals)
        assertEquals(CalendarWindows.resolve(rule.period, anchor), snapshot.window)
    }

    @Test fun repetitionRestartAndWindowCalculationRemainStable() {
        val repeating = ChallengeCatalog.byNumber(91)!!.rule.copy(
            ruleId = "f88-repeat",
            repetition = RepetitionSpec(enabled = true, interval = PeriodKind.MONTH, maxInstances = 3),
        )
        val series = (ChallengeSnapshots.accept(repeating, anchor, zone, 1_000L, "f88-repeat") as AcceptanceResult.Accepted).series
        assertEquals(3, series.size)
        assertEquals(CalendarWindows.resolve(repeating.period, anchor), series[0].window)
        assertEquals(CalendarWindows.next(repeating.period, series[0].window), series[1].window)
        assertEquals(CalendarWindows.next(repeating.period, series[1].window), series[2].window)
        // Re-accepting from a later anchor produces the same future window definitions without changing old snapshots.
        val later = (ChallengeSnapshots.accept(repeating, anchor.plusDays(10), zone, 2_000L, "f88-repeat") as AcceptanceResult.Accepted).series
        assertEquals(series[0].window, later[0].window)
        assertEquals(series.map { it.rule }, later.map { it.rule })
        assertEquals(LocalDate.of(2026, 4, 1), later[1].window.start)
    }
}
