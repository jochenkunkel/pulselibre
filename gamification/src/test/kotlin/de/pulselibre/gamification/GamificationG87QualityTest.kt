package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** G8.7 final QA: binding catalogue/sharing invariants plus streak integrity edge cases. */
class GamificationG87QualityTest {
    private val today = LocalDate.of(2026, 12, 26)
    private val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(30))

    private fun complete(day: LocalDate, value: Double, device: String = "band", record: String = "r-$day") =
        StreakObservation(day, value, DayCompleteness.COMPLETE, device, record)

    @Test
    fun bindingCatalogueCoversAll120TemplatesWithExpectedCapabilityAndMedalDeviations() {
        val templates = ChallengeCatalog.TEMPLATES
        assertEquals(120, templates.size)
        assertEquals((1..120).toList(), templates.map { it.catalogNumber })
        assertEquals(120, templates.map { it.category to it.title }.toSet().size)
        assertEquals(108, ChallengeCatalog.supported().size)
        val disabled = (51..59).toSet() + setOf(89, 93, 97)
        assertEquals(disabled, ChallengeCatalog.unsupported().map { it.catalogNumber }.toSet())
        assertEquals(
            setOf(11, 21, 31, 41, 81, 92, 100, 101),
            templates.filter { it.rule.medals.goldRatio == 2.0 }.map { it.catalogNumber }.toSet(),
        )
        assertEquals(setOf(88), templates.filter { it.rule.medals.goldRatio == null && it.rule.medals.silverRatio != null }
            .map { it.catalogNumber }.toSet())
        assertEquals(disabled + 104, templates.filter { it.rule.medals.silverRatio == null }.map { it.catalogNumber }.toSet())
        for (template in templates) {
            val windowDays = ChallengeFeasibility.windowDays(template.rule.period)
            val report = ChallengeFeasibility.check(template.rule, windowDays)
            assertTrue("${template.catalogNumber} infeasible: ${report.thresholdIssues}", report.thresholdIssues.isEmpty())
            assertEquals(template.title, ChallengeCatalogLocalization.title(template.catalogNumber, CatalogLanguage.DE))
            assertTrue(ChallengeCatalogLocalization.description(template.catalogNumber, CatalogLanguage.DE)!!.isNotBlank())
            for (language in listOf(CatalogLanguage.EN, CatalogLanguage.ES, CatalogLanguage.FR)) {
                val localizedTitle = ChallengeCatalogLocalization.title(template.catalogNumber, language)!!
                val localizedDescription = ChallengeCatalogLocalization.description(template.catalogNumber, language)!!
                assertFalse(localizedTitle == template.title)
                assertTrue(localizedDescription.startsWith("$localizedTitle ("))
            }
        }
    }

    @Test
    fun dynamicGeneratorProducesOnlyNewValidVariantsAcrossSeeds() {
        val catalogFingerprints = ChallengeCatalog.TEMPLATES.map { ChallengeGenerator.fingerprint(it.rule) }.toSet()
        val all = ArrayList<ChallengeRule>()
        for (seed in 1L..20L) {
            all += ChallengeGenerator().generate(
                GeneratorRequest(
                    seed = seed,
                    count = 10,
                    existingFingerprints = catalogFingerprints + all.map { ChallengeGenerator.fingerprint(it) }.toSet(),
                    existingRuleIds = all.map { it.ruleId }.toSet(),
                )
            )
        }
        assertEquals(200, all.size)
        assertEquals(200, all.map { ChallengeGenerator.fingerprint(it) }.toSet().size)
        assertTrue(all.none { ChallengeGenerator.fingerprint(it) in catalogFingerprints })
        for (rule in all) {
            assertTrue(rule.ruleId.startsWith("generated-"))
            assertTrue(ChallengeRuleValidator().validate(rule).isEmpty())
            assertTrue(ChallengeRuleValidator().capability(rule).supported)
            val windowDays = ChallengeFeasibility.minimumWindowDays(rule.period.kind) ?: 30
            assertTrue(ChallengeFeasibility.check(rule, windowDays).thresholdIssues.isEmpty())
        }
    }

    @Test
    fun trailingRecoveryPauseDoesNotExtendRunEndDateOrBreakCurrentRunConsistency() {
        val start = today.minusDays(4)
        val observations = (0..2).map { complete(start.plusDays(it.toLong()), 12_000.0) } // start..start+2 reached
        val paused = start.plusDays(3)
        val result = StreakEngine.evaluate(history, StreakData(observations), today, pauseDates = setOf(paused))
        assertEquals(3, result.currentStreak)
        assertEquals(3, result.longestStreak)
        assertEquals(paused, result.days.first { it.day == paused }.day)
        assertEquals(DayState.PAUSED, result.days.first { it.day == paused }.state)
        val run = result.runs.single()
        assertTrue(run.containsPause)
        assertEquals(listOf(paused), run.pausedDays)
        assertEquals(start, run.start)
        assertEquals(start.plusDays(2), run.endInclusive)
        val current = result.currentRun!!
        assertEquals(run.start, current.start)
        assertEquals(run.endInclusive, current.endInclusive)
        assertEquals(run.length, current.length)
        // A paused day is never counted as a successful day for share/record wording.
        val plan = GamificationSharePlanner.planStreak(result, history)
        assertTrue(plan.containsPause)
        assertFalse(plan.unbrokenFixedGoal)
        assertEquals(start.plusDays(2), plan.runEnd)
    }

    @Test
    fun sameSourceRecordIdReusedOnDifferentDaysStaysSeparateButSameDayDuplicateCollapses() {
        val day1 = today.minusDays(2)
        val day2 = today.minusDays(1)
        // A device may reuse a per-day record identifier ("daily-summary"); it identifies one record within a day.
        val data = StreakData(
            listOf(
                complete(day1, 12_000.0, device = "band", record = "daily-summary"),
                complete(day2, 12_000.0, device = "band", record = "daily-summary"),
                complete(day2, 12_000.0, device = "band", record = "daily-summary"),
                complete(day2, 12_000.0, device = "phone", record = "daily-summary"),
            )
        )
        val result = StreakEngine.evaluate(history, data, today)
        assertEquals(DayState.REACHED, result.days.first { it.day == day1 }.state)
        assertEquals(DayState.REACHED, result.days.first { it.day == day2 }.state)
        // Different devices with identical complete values count once, but never collapse across days.
        assertEquals(2, result.totalSuccessfulDays)
        assertEquals(2, result.currentStreak)
        assertEquals(2, result.runs.single().length)
    }

    @Test
    fun profileGoalHistoryMigrationNeverBackfillsOldDaysAndClearStaysForwardOnly() {
        val profile = ProfileStepGoalHistory.EMPTY
            .withChange(today.minusDays(3), 12_500)
            .withChange(today.minusDays(1), null)
        assertNull(profile.resolve(today.minusDays(4)))
        assertEquals(12_500, profile.resolve(today.minusDays(3)))
        assertEquals(12_500, profile.resolve(today.minusDays(2)))
        assertNull(profile.resolve(today.minusDays(1)))
        assertNull(profile.resolve(today))
        val decoded = ProfileStepGoalHistory.decode(profile.encode())
        assertEquals(profile, decoded)
    }
}
