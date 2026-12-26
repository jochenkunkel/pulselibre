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
            val evaluation = ChallengeEngine.evaluate(snapshot, data, snapshot.endExclusiveEpochMs + 1_000L)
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
        val evaluation = ChallengeEngine.evaluate(snapshot, ChallengeData(rowing + eBike), snapshot.endExclusiveEpochMs + 1L)
        assertEquals(ChallengeStatus.REACHED, evaluation.status)
    }

    @Test
    fun all120TemplatesHaveFeasibleThresholdsAndEveryOfferedTierIsReachable() {
        val supported = ChallengeCatalog.supported(validator)
        for (template in ChallengeCatalog.TEMPLATES) {
            val windowDays = ChallengeFeasibility.windowDays(template.rule.period)
            val report = ChallengeFeasibility.check(template.rule, windowDays, CapabilityCatalog.PRODUCTION, validator)
            assertTrue(
                "template ${template.catalogNumber} infeasible thresholds: ${report.thresholdIssues}",
                report.thresholdIssues.isEmpty(),
            )
            val capability = template.capability(validator)
            if (capability.supported) {
                assertTrue("supported template ${template.catalogNumber} has capability reasons", report.capabilityReasons.isEmpty())
            } else {
                assertTrue("disabled template ${template.catalogNumber} needs a capability reason", report.capabilityReasons.isNotEmpty())
            }
            val templateSilver = template.rule.medals.silverRatio
            val templateGold = template.rule.medals.goldRatio
            assertTrue("template ${template.catalogNumber} silver ratio", templateSilver == null || templateSilver > 1.0)
            assertTrue("template ${template.catalogNumber} gold ratio", templateGold == null || (templateSilver != null && templateGold > templateSilver))
        }

        for (template in supported) {
            val accepted = ChallengeSnapshots.accept(template.rule, anchor, zone, 1_000L, "tiers-${template.catalogNumber}")
            assertTrue("template ${template.catalogNumber} accepted", accepted is AcceptanceResult.Accepted)
            val snapshot = (accepted as AcceptanceResult.Accepted).snapshot
            val tiers = buildList {
                add(MedalTier.BRONZE to template.rule.medals.bronzeRatio)
                template.rule.medals.silverRatio?.let { add(MedalTier.SILVER to it) }
                template.rule.medals.goldRatio?.let { add(MedalTier.GOLD to it) }
            }
            for ((expectedTier, ratio) in tiers) {
                val evaluation = ChallengeEngine.evaluate(
                    snapshot,
                    satisfyingData(snapshot, ratio),
                    snapshot.endExclusiveEpochMs + 1_000L,
                )
                assertTrue(
                    "template ${template.catalogNumber} tier $expectedTier ratio $ratio goals not reached: " +
                        evaluation.goals.joinToString { "${it.goalId}=${it.current}/${it.target} unknown=${it.hasUnknownData}" },
                    evaluation.goals.all { it.satisfied },
                )
                assertEquals(
                    "template ${template.catalogNumber} (${template.title}) ratio $ratio",
                    expectedTier,
                    evaluation.medal,
                )
            }
        }
    }

    @Test
    fun boundedWindowTemplatesUseReachableMedalThresholdsAndCombinedSportsRemainFeasible() {
        // Both weekend days active: only two days exist -> bronze only.
        val weekendDays = ChallengeCatalog.byNumber(104)!!.rule
        assertEquals(MedalSpec(1.0, null, null), weekendDays.medals)
        // 8 sports/quarter: only 11 validated sports exist, gold would need 12 -> silver only.
        val quarterlySports = ChallengeCatalog.byNumber(88)!!.rule
        assertEquals(1.0, quarterlySports.medals.bronzeRatio, 0.0)
        assertEquals(1.25, quarterlySports.medals.silverRatio!!, 0.0)
        assertEquals(null, quarterlySports.medals.goldRatio)
        // 2 runs/week: 3 runs (ratio 1.5) must award silver, 4 runs gold.
        val twoRuns = ChallengeCatalog.byNumber(11)!!.rule
        assertEquals(1.25, twoRuns.medals.silverRatio!!, 0.0)
        assertEquals(2.0, twoRuns.medals.goldRatio!!, 0.0)
        val twoActiveDays = ChallengeCatalog.byNumber(101)!!.rule
        assertEquals(1.25, twoActiveDays.medals.silverRatio!!, 0.0)
        assertEquals(2.0, twoActiveDays.medals.goldRatio!!, 0.0)
        // Capability-disabled and combined-sport templates stay structurally checked and explicit.
        val disabled = (51..59).toSet() + setOf(89, 93, 97)
        for (number in disabled) {
            val template = ChallengeCatalog.byNumber(number)!!
            assertFalse("template $number must remain disabled", template.capability(validator).supported)
            assertTrue(validator.validate(template.rule).isEmpty())
            val report = ChallengeFeasibility.check(template.rule, ChallengeFeasibility.windowDays(template.rule.period))
            assertTrue("disabled template $number threshold arithmetic", report.thresholdIssues.isEmpty())
            assertTrue("disabled template $number capability reason", report.capabilityReasons.isNotEmpty())
        }
        val combined = listOf(91, 92, 94, 95, 96, 98, 99, 100)
        for (number in combined) {
            val template = ChallengeCatalog.byNumber(number)!!
            assertTrue("combined template $number supported", template.capability(validator).supported)
            assertTrue("combined template $number has multiple goals", template.rule.goals.size >= 2)
            val windowDays = ChallengeFeasibility.windowDays(template.rule.period)
            val report = ChallengeFeasibility.check(template.rule, windowDays)
            assertTrue("combined template $number thresholds: ${report.thresholdIssues}", report.thresholdIssues.isEmpty())
        }
    }

    /**
     * Builds synthetic data that satisfies every goal of a supported snapshot at [multiplier] of each target,
     * splitting continuous totals across elapsed days and respecting all declared per-activity minimums.
     */
    private fun satisfyingData(snapshot: ChallengeSnapshot, multiplier: Double = 1.0): ChallengeData {
        val goals = snapshot.rule.goals
        val activities = ArrayList<ActivityRecord>()
        val dailySteps = HashMap<LocalDate, DailyStepRecord>()
        var unique = 0L
        val window = snapshot.window
        val zone = ZoneId.of(snapshot.zoneId)
        val windowDays = window.days.toInt().coerceAtLeast(1)

        fun allowedSports(goal: GoalSpec): List<Int> = when (val group = goal.sportGroup) {
            null -> if (goal.sports.isNotEmpty()) goal.sports.sorted() else CapabilityCatalog.SUPPORTED_SPORTS.sorted()
            else -> SportGroups.sportsOf(group).sorted()
        }

        fun add(
            dayIndex: Int,
            sport: Int,
            duration: Double = 1800.0,
            distance: Double? = null,
            kcal: Double? = null,
        ) {
            val day = window.start.plusDays((dayIndex % windowDays).toLong())
            val millis = day.atStartOfDay(zone).toInstant().toEpochMilli() + 60_000L + (unique * 1_000L)
            unique++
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
            val allowed = allowedSports(goal)
            check(allowed.isNotEmpty()) { "no supported sport for goal ${goal.id}" }
            val neededAmount = goal.target * multiplier
            val minDuration = goal.minActivityDurationSeconds
            val minDistance = goal.minActivityDistanceMeters
            val minKcal = goal.minActivityCaloriesKcal
            val baseDuration = maxOf(1800.0, minDuration ?: 0.0)

            fun addQualifying(
                dayIndex: Int,
                sport: Int,
                metricDuration: Double? = null,
                metricDistance: Double? = null,
                metricKcal: Double? = null,
            ) {
                add(
                    dayIndex = dayIndex,
                    sport = sport,
                    duration = maxOf(metricDuration ?: baseDuration, baseDuration),
                    distance = metricDistance?.let { maxOf(it, minDistance ?: 0.0) } ?: minDistance,
                    kcal = metricKcal?.let { maxOf(it, minKcal ?: 0.0) } ?: minKcal,
                )
            }

            when (goal.kind) {
                GoalKind.ACTIVITY_COUNT -> {
                    val needed = Math.ceil(neededAmount - 1e-9).toInt()
                    for (i in 0 until needed) addQualifying(i, allowed[i % allowed.size])
                }
                GoalKind.TOTAL_DISTANCE_METERS -> {
                    val chunks = if (minDistance != null) 1 else Math.ceil(
                        neededAmount / ChallengeFeasibility.MAX_DISTANCE_METERS_PER_DAY
                    ).toInt().coerceIn(1, windowDays)
                    val per = neededAmount / chunks
                    for (i in 0 until chunks) {
                        val amount = if (i == chunks - 1) neededAmount - per * (chunks - 1) else per
                        addQualifying(i, allowed[0], metricDistance = amount)
                    }
                }
                GoalKind.TOTAL_DURATION_SECONDS -> {
                    val chunks = if (minDuration != null) 1 else Math.ceil(
                        neededAmount / ChallengeFeasibility.MAX_SECONDS_PER_DAY
                    ).toInt().coerceIn(1, windowDays)
                    val per = neededAmount / chunks
                    for (i in 0 until chunks) {
                        val amount = if (i == chunks - 1) neededAmount - per * (chunks - 1) else per
                        addQualifying(i, allowed[0], metricDuration = amount)
                    }
                }
                GoalKind.ACTIVE_CALORIES_KCAL -> {
                    val chunks = if (minKcal != null) 1 else Math.ceil(
                        neededAmount / ChallengeFeasibility.MAX_ACTIVE_CALORIES_PER_DAY
                    ).toInt().coerceIn(1, windowDays)
                    val per = neededAmount / chunks
                    for (i in 0 until chunks) {
                        val amount = if (i == chunks - 1) neededAmount - per * (chunks - 1) else per
                        addQualifying(i, allowed[0], metricKcal = amount)
                    }
                }
                GoalKind.STEPS -> {
                    val total = Math.ceil(neededAmount - 1e-9).toLong()
                    val base = total / windowDays
                    val remainder = (total % windowDays).toInt()
                    for (i in 0 until windowDays) {
                        val day = window.start.plusDays(i.toLong())
                        dailySteps[day] = DailyStepRecord(day, base + if (i < remainder) 1L else 0L)
                    }
                }
                GoalKind.DISTINCT_SPORTS -> {
                    val needed = Math.ceil(neededAmount - 1e-9).toInt()
                    check(needed <= allowed.size) { "requires $needed sports but only ${allowed.size} available" }
                    for (i in 0 until needed) addQualifying(i, allowed[i])
                }
                GoalKind.DISTINCT_ACTIVE_DAYS -> {
                    val needed = Math.ceil(neededAmount - 1e-9).toInt()
                    check(needed <= windowDays) { "requires $needed active days but window has $windowDays" }
                    for (i in 0 until needed) addQualifying(i, allowed[i % allowed.size])
                }
                GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> {
                    val sports = Math.ceil(neededAmount - 1e-9).toInt()
                    val each = goal.perSportMinActivities ?: 1
                    check(sports <= allowed.size) { "requires $sports sports but only ${allowed.size} available" }
                    check(sports * each <= windowDays * ChallengeFeasibility.MAX_ACTIVITIES_PER_DAY) {
                        "too many required activities"
                    }
                    var index = 0
                    for (s in 0 until sports) for (i in 0 until each) {
                        addQualifying(index, allowed[s])
                        index++
                    }
                }
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> {
                    val sport = allowed[0]
                    when (goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS) {
                        SingleActivityMetric.DISTANCE_METERS -> addQualifying(0, sport, metricDistance = neededAmount)
                        SingleActivityMetric.DURATION_SECONDS -> addQualifying(0, sport, metricDuration = neededAmount)
                    }
                }
            }
        }
        return ChallengeData(activities, dailySteps)
    }
}
