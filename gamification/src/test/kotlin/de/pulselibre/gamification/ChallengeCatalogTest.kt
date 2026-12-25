package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ChallengeCatalogTest {
    private val validator = ChallengeRuleValidator()
    private val zone = ZoneId.of("Europe/Berlin")
    private val anchor = LocalDate.of(2026, 3, 2)

    @Test
    fun catalogHasAll120StructuredTemplatesWithStableIds() {
        val templates = ChallengeCatalog.TEMPLATES
        assertEquals(120, templates.size)
        assertEquals((1..120).toList(), templates.map { it.catalogNumber })
        assertEquals(120, templates.map { it.templateId }.toSet().size)
        assertEquals(120, templates.map { it.rule.ruleId }.toSet().size)
        assertEquals(120, templates.map { ChallengeGenerator.fingerprint(it.rule) }.toSet().size)
        assertEquals(12, templates.map { it.category }.toSet().size)
        templates.forEach { t ->
            assertEquals("catalog-%03d".format(t.catalogNumber), t.templateId)
            assertEquals(t.catalogNumber, t.rule.catalogNumber)
            assertEquals(t.templateId, t.rule.templateId)
            assertEquals(ChallengeRule.SCHEMA_VERSION, t.rule.schemaVersion)
            assertTrue("title blank for ${t.catalogNumber}", t.title.isNotBlank())
            assertTrue("description blank for ${t.catalogNumber}", t.description.isNotBlank())
            assertTrue(t.rule.goals.isNotEmpty())
        }
    }

    @Test
    fun everyTemplateIsStructurallyValid() {
        for (template in ChallengeCatalog.TEMPLATES) {
            val errors = validator.validate(template.rule)
            assertTrue("template ${template.catalogNumber} invalid: $errors", errors.isEmpty())
        }
    }

    @Test
    fun unsupportedTemplatesAreExplicitlyCapabilityGated() {
        val unsupportedNumbers = ChallengeCatalog.unsupported(validator).map { it.catalogNumber }.toSet()
        val expectedUnsupported = (51..59).toSet() + setOf(89, 93, 97)
        assertEquals(expectedUnsupported, unsupportedNumbers)
        assertEquals(108, ChallengeCatalog.supported(validator).size)
        for (number in expectedUnsupported) {
            val template = ChallengeCatalog.byNumber(number)!!
            val status = template.capability(validator)
            assertFalse("template $number must be unsupported", status.supported)
            assertTrue("template $number needs a concrete reason", status.reasons.isNotEmpty())
            assertTrue("reasons must name the missing mapping",
                status.reasons.any { it.contains("sport group") || it.contains("STRENGTH") || it.contains("GYMNASTICS") || it.contains("YOGA") })
            val acceptance = ChallengeSnapshots.accept(template.rule, anchor, zone, 1L, "test-$number")
            assertTrue(acceptance is AcceptanceResult.Rejected)
        }
    }

    @Test
    fun everySupportedTemplateAcceptsAndReachesWithSyntheticData() {
        val supported = ChallengeCatalog.supported(validator)
        assertEquals(108, supported.size)
        for (template in supported) {
            val accepted = ChallengeSnapshots.accept(template.rule, anchor, zone, 1_000L, "eval-${template.catalogNumber}")
            assertTrue("template ${template.catalogNumber} must accept: $accepted", accepted is AcceptanceResult.Accepted)
            val snapshot = (accepted as AcceptanceResult.Accepted).snapshot
            val data = satisfyingData(snapshot)
            val evaluation = ChallengeEngine.evaluate(snapshot, data, snapshot.startEpochMs + 1_000L)
            assertTrue(
                "template ${template.catalogNumber} (${template.title}) goals not reached: " +
                    evaluation.goals.joinToString { "${it.goalId}=${it.current}/${it.target} unknown=${it.hasUnknownData}" },
                evaluation.goals.all { it.satisfied },
            )
            assertEquals(ChallengeStatus.REACHED, evaluation.status)
            assertTrue(evaluation.medal != MedalTier.NONE)
            assertFalse("template ${template.catalogNumber} has unexpected unknown data", evaluation.hasUnknownData)
        }
    }

    @Test
    fun supportedTemplateWithMissingDataNeverReportsSuccess() {
        for (template in ChallengeCatalog.supported(validator)) {
            val snapshot = (ChallengeSnapshots.accept(template.rule, anchor, zone, 1_000L, "empty-${template.catalogNumber}") as AcceptanceResult.Accepted).snapshot
            val evaluation = ChallengeEngine.evaluate(snapshot, ChallengeData.EMPTY, snapshot.startEpochMs + 1_000L)
            assertFalse("template ${template.catalogNumber} must not be reached without data", evaluation.goals.all { it.satisfied })
            assertEquals(MedalTier.NONE, evaluation.medal)
        }
    }

    @Test
    fun sampleCombinationTemplate91HasBothRequiredGoals() {
        val template = ChallengeCatalog.byNumber(91)!!
        assertEquals("2 Läufe + 3 Wanderungen/Monat", template.title)
        assertEquals(PeriodKind.MONTH, template.rule.period.kind)
        assertEquals(2, template.rule.goals.size)
        assertEquals(GoalKind.ACTIVITY_COUNT, template.rule.goals[0].kind)
        assertEquals(GoalKind.ACTIVITY_COUNT, template.rule.goals[1].kind)
        assertTrue(template.rule.goals[0].sports.contains(SportIds.RUNNING))
        assertTrue(template.rule.goals[1].sports.contains(SportIds.HIKING))
    }

    @Test
    fun catalogTemplatesStayDeclarativeAndReusableByNewCombinations() {
        val custom = ChallengeRule(
            ruleId = "custom-combo",
            category = "Kombinationen",
            title = "Eigene Kombination",
            description = "2 Rudern + 15 km E-Bike/Monat",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec("rows", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.ROWING)),
                GoalSpec("bike", GoalKind.TOTAL_DISTANCE_METERS, 15_000.0, sports = setOf(SportIds.E_BIKING)),
            ),
        )
        assertTrue(validator.validate(custom).isEmpty())
        assertTrue(validator.capability(custom).supported)
        val snapshot = (ChallengeSnapshots.accept(custom, anchor, zone, 1L) as AcceptanceResult.Accepted).snapshot
        val rowing = (0..1).map { offset ->
            val day = anchor.plusDays(offset.toLong())
            ActivityRecord("d", "row-$offset", SportIds.ROWING, day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli(), 1800.0)
        }
        val eBike = ActivityRecord("d", "bike-1", SportIds.E_BIKING,
            anchor.plusDays(3).atTime(9, 0).atZone(zone).toInstant().toEpochMilli(), 3600.0, distanceMeters = 15_000.0)
        val evaluation = ChallengeEngine.evaluate(snapshot, ChallengeData(rowing + eBike), snapshot.startEpochMs + 1L)
        assertEquals(ChallengeStatus.REACHED, evaluation.status)
    }

    /**
     * Builds synthetic data that satisfies every goal of a supported snapshot. Each activity has a unique start so
     * nothing is deduplicated accidentally.
     */
    private fun satisfyingData(snapshot: ChallengeSnapshot): ChallengeData {
        val goals = snapshot.rule.goals
        val activities = ArrayList<ActivityRecord>()
        val dailySteps = HashMap<LocalDate, DailyStepRecord>()
        var unique = 0L
        val window = snapshot.window
        val zone = ZoneId.of(snapshot.zoneId)

        fun sportFor(goal: GoalSpec, index: Int): Int {
            val allowed = when (val group = goal.sportGroup) {
                null -> if (goal.sports.isNotEmpty()) goal.sports.sorted() else SportGroups.endurance.sorted()
                else -> SportGroups.sportsOf(group).sorted()
            }
            return allowed[index % allowed.size]
        }

        fun add(dayOffset: Int, sport: Int, distance: Double? = null, duration: Double = 1800.0, kcal: Double? = null) {
            val day = window.start.plusDays((dayOffset % window.days.toInt()).toLong())
            val millis = day.atStartOfDay(zone).toInstant().toEpochMilli() + 60_000L + (unique++ * 1_000L)
            activities += ActivityRecord(
                sourceDeviceId = "synthetic",
                sourceRecordId = "rec-$unique",
                sportId = sport,
                startedAtMs = millis,
                durationSeconds = duration,
                distanceMeters = distance,
                activeCaloriesKcal = kcal,
            )
        }

        for (goal in goals) {
            when (goal.kind) {
                GoalKind.ACTIVITY_COUNT -> {
                    val needed = Math.ceil(goal.target).toInt()
                    for (i in 0 until needed) add(i * 2, sportFor(goal, 0))
                }
                GoalKind.TOTAL_DISTANCE_METERS -> add(0, sportFor(goal, 0), distance = goal.target)
                GoalKind.TOTAL_DURATION_SECONDS -> add(0, sportFor(goal, 0), duration = goal.target)
                GoalKind.ACTIVE_CALORIES_KCAL -> add(0, SportIds.RUNNING, kcal = goal.target)
                GoalKind.STEPS -> {
                    val days = window.days.toInt()
                    val perDay = Math.ceil(goal.target / days).toLong()
                    for (i in 0 until days) {
                        val day = window.start.plusDays(i.toLong())
                        dailySteps[day] = DailyStepRecord(day, perDay)
                    }
                }
                GoalKind.DISTINCT_SPORTS -> {
                    val needed = Math.ceil(goal.target).toInt()
                    for (i in 0 until needed) add(i, sportFor(goal, i))
                }
                GoalKind.DISTINCT_ACTIVE_DAYS -> {
                    val needed = Math.ceil(goal.target).toInt()
                    for (i in 0 until needed) add(i, sportFor(goal, 0))
                }
                GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> {
                    val sports = Math.ceil(goal.target).toInt()
                    val each = goal.perSportMinActivities ?: 1
                    val allowed = when (val group = goal.sportGroup) {
                        null -> if (goal.sports.isNotEmpty()) goal.sports.sorted() else SportGroups.endurance.sorted()
                        else -> SportGroups.sportsOf(group).sorted()
                    }
                    for (s in 0 until sports) for (i in 0 until each) add(s, allowed[s % allowed.size])
                }
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> {
                    val sport = sportFor(goal, 0)
                    when (goal.singleActivityMetric) {
                        SingleActivityMetric.DISTANCE_METERS -> add(0, sport, distance = goal.target)
                        else -> add(0, sport, duration = goal.target)
                    }
                }
            }
        }
        return ChallengeData(activities, dailySteps)
    }
}
