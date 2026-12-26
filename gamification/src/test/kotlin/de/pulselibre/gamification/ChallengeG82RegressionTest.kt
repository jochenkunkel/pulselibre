package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

class ChallengeG82RegressionTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val monday = LocalDate.of(2026, 3, 2)
    private val validator = ChallengeRuleValidator()

    private fun activity(
        day: LocalDate,
        sport: Int,
        hour: Int = 10,
        durationSeconds: Double = 1800.0,
        distanceMeters: Double? = null,
        calories: Double? = null,
        record: String = "$day-$sport-$hour-$durationSeconds-$distanceMeters-$calories",
    ) = ActivityRecord(
        sourceDeviceId = "band",
        sourceRecordId = record,
        sportId = sport,
        startedAtMs = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(),
        durationSeconds = durationSeconds,
        distanceMeters = distanceMeters,
        activeCaloriesKcal = calories,
    )

    private fun nowIn(day: LocalDate, hour: Int = 12) =
        day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    private fun snapshot(rule: ChallengeRule, anchor: LocalDate = monday): ChallengeSnapshot {
        val accepted = ChallengeSnapshots.accept(rule, anchor, zone, 1_000L, rule.ruleId, validator)
        if (accepted is AcceptanceResult.Rejected) fail("rejected: ${accepted.errors}")
        return (accepted as AcceptanceResult.Accepted).snapshot
    }

    @Test
    fun minimumDistancePerActivityRejectsSplitShortRunsAndAcceptsQualifyingOnes() {
        val rule = ChallengeRule(
            ruleId = "three-5k",
            category = "Laufen",
            title = "Dreimal mindestens 5 km laufen",
            description = "je Lauf mindestens 5 km",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec(
                    "runs",
                    GoalKind.ACTIVITY_COUNT,
                    3.0,
                    sports = setOf(SportIds.RUNNING),
                    minActivityDistanceMeters = 5_000.0,
                )
            ),
        )
        assertTrue(validator.validate(rule).isEmpty())
        assertTrue(validator.capability(rule).supported)
        val snap = snapshot(rule)
        val split = listOf(
            activity(monday, SportIds.RUNNING, hour = 7, distanceMeters = 1_000.0),
            activity(monday.plusDays(1), SportIds.RUNNING, hour = 7, distanceMeters = 2_000.0),
            activity(monday.plusDays(2), SportIds.RUNNING, hour = 7, distanceMeters = 12_000.0),
        )
        val splitEval = ChallengeEngine.evaluate(snap, ChallengeData(split), nowIn(monday.plusDays(5)))
        assertEquals(1.0, splitEval.goals.single().current, 0.0)
        assertEquals(1, splitEval.goals.single().qualifyingActivities)
        assertFalse(splitEval.goals.single().satisfied)
        assertEquals(ChallengeStatus.IN_PROGRESS, splitEval.status)
        assertEquals(MedalTier.NONE, splitEval.medal)

        val exactAndAbove = split + listOf(
            activity(monday.plusDays(3), SportIds.RUNNING, hour = 7, distanceMeters = 5_000.0),
            activity(monday.plusDays(4), SportIds.RUNNING, hour = 7, distanceMeters = 5_500.0),
        )
        val reached = ChallengeEngine.evaluate(snap, ChallengeData(exactAndAbove), nowIn(monday.plusDays(6)))
        assertEquals(3.0, reached.goals.single().current, 0.0)
        assertTrue(reached.goals.single().satisfied)
        assertEquals(ChallengeStatus.REACHED, reached.status)
        assertEquals(MedalTier.BRONZE, reached.medal)
    }

    @Test
    fun minimumDurationDistanceAndCaloriesApplyTogetherAndToTotals() {
        val countRule = ChallengeRule(
            ruleId = "combined-min",
            category = "Test",
            title = "2 Einheiten je mind. 30 Min und 5 km",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec(
                    "sessions",
                    GoalKind.ACTIVITY_COUNT,
                    2.0,
                    sports = setOf(SportIds.RUNNING),
                    minActivityDurationSeconds = 1_800.0,
                    minActivityDistanceMeters = 5_000.0,
                    minActivityCaloriesKcal = 300.0,
                )
            ),
        )
        assertTrue(validator.validate(countRule).isEmpty())
        val snap = snapshot(countRule)
        val partial = listOf(
            activity(monday, SportIds.RUNNING, hour = 7, durationSeconds = 1_200.0, distanceMeters = 6_000.0, calories = 500.0),
            activity(monday.plusDays(1), SportIds.RUNNING, hour = 7, durationSeconds = 2_000.0, distanceMeters = 4_000.0, calories = 500.0),
            activity(monday.plusDays(2), SportIds.RUNNING, hour = 7, durationSeconds = 2_000.0, distanceMeters = 6_000.0, calories = 200.0),
            activity(monday.plusDays(3), SportIds.RUNNING, hour = 7, durationSeconds = 1_800.0, distanceMeters = 5_000.0, calories = 300.0),
        )
        val partialEval = ChallengeEngine.evaluate(snap, ChallengeData(partial), nowIn(monday.plusDays(5)))
        assertEquals(1.0, partialEval.goals.single().current, 0.0)
        assertFalse(partialEval.goals.single().satisfied)
        assertTrue(partialEval.goals.single().hasUnknownData.not())
        val secondQualifying = partial + activity(
            monday.plusDays(4), SportIds.RUNNING, hour = 7,
            durationSeconds = 2_700.0, distanceMeters = 7_000.0, calories = 450.0,
        )
        val reached = ChallengeEngine.evaluate(snap, ChallengeData(secondQualifying), nowIn(monday.plusDays(6)))
        assertTrue(reached.goals.single().satisfied)
        assertEquals(ChallengeStatus.REACHED, reached.status)

        val totalDistanceRule = ChallengeRule(
            ruleId = "total-min-distance",
            category = "Test",
            title = "5 km gesamt, je Lauf mindestens 5 km",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec(
                    "distance",
                    GoalKind.TOTAL_DISTANCE_METERS,
                    5_000.0,
                    sports = setOf(SportIds.RUNNING),
                    minActivityDistanceMeters = 5_000.0,
                )
            ),
        )
        val totalSnap = snapshot(totalDistanceRule)
        val splitTotal = listOf(
            activity(monday, SportIds.RUNNING, hour = 7, distanceMeters = 1_000.0),
            activity(monday.plusDays(1), SportIds.RUNNING, hour = 7, distanceMeters = 4_000.0),
        )
        val totalSplit = ChallengeEngine.evaluate(totalSnap, ChallengeData(splitTotal), nowIn(monday.plusDays(3)))
        assertEquals(0.0, totalSplit.goals.single().current, 0.0)
        assertFalse(totalSplit.goals.single().satisfied)
        val totalQualified = ChallengeEngine.evaluate(
            totalSnap,
            ChallengeData(splitTotal + activity(monday.plusDays(2), SportIds.RUNNING, hour = 7, distanceMeters = 5_000.0)),
            nowIn(monday.plusDays(3)),
        )
        assertTrue(totalQualified.goals.single().satisfied)
        assertEquals(5_000.0, totalQualified.goals.single().current, 0.0)
    }

    @Test
    fun missingMinimumMetricIsUnknownAndNotSilentlyCounted() {
        val rule = ChallengeRule(
            ruleId = "missing-min-data",
            category = "Test",
            title = "1 Lauf mind. 5 km",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec(
                    "runs",
                    GoalKind.ACTIVITY_COUNT,
                    1.0,
                    sports = setOf(SportIds.RUNNING),
                    minActivityDistanceMeters = 5_000.0,
                )
            ),
        )
        val snap = snapshot(rule)
        val unknownDistance = activity(monday, SportIds.RUNNING, hour = 7, distanceMeters = null)
        val unknownEval = ChallengeEngine.evaluate(snap, ChallengeData(listOf(unknownDistance)), nowIn(monday.plusDays(2)))
        assertEquals(0.0, unknownEval.goals.single().current, 0.0)
        assertTrue(unknownEval.goals.single().hasUnknownData)
        assertFalse(unknownEval.goals.single().satisfied)
        assertNull(unknownEval.medal.takeIf { it != MedalTier.NONE })
    }

    @Test
    fun minimumRequirementsAreRejectedForStepsAndGatedByMetricCapability() {
        val invalidSteps = ChallengeRule(
            ruleId = "invalid-steps-min",
            category = "Test",
            title = "Schritte mit Mindestdistanz",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("steps", GoalKind.STEPS, 10_000.0, minActivityDistanceMeters = 1_000.0)),
        )
        assertTrue(validator.validate(invalidSteps).any { it.contains("minimum requirements") || it.contains("STEPS") })

        val limited = CapabilityCatalog(
            supportedSports = setOf(SportIds.RUNNING),
            supportedMetrics = setOf(MetricCapability.ACTIVITY_SESSION),
        )
        val distanceMinimum = ChallengeRule(
            ruleId = "capability-min",
            category = "Test",
            title = "Mindestdistanz ohne Distanzmessung",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec(
                    "runs",
                    GoalKind.ACTIVITY_COUNT,
                    1.0,
                    sports = setOf(SportIds.RUNNING),
                    minActivityDistanceMeters = 5_000.0,
                )
            ),
        )
        val capability = ChallengeRuleValidator(limited).capability(distanceMinimum)
        assertFalse(capability.supported)
        assertTrue(capability.reasons.any { it.contains("ACTIVITY_DISTANCE") })
    }

    @Test
    fun futureActivitiesStepsAndNotStartedWindowsNeverProduceSuccess() {
        val twoRuns = ChallengeRule(
            ruleId = "two-runs",
            category = "Test",
            title = "2 Läufe/Woche",
            description = "test",
            period = PeriodSpec.week(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.RUNNING))),
        )
        val snap = snapshot(twoRuns)
        val past = activity(monday, SportIds.RUNNING, hour = 8, record = "past")
        val future = activity(monday.plusDays(1), SportIds.RUNNING, hour = 8, record = "future")
        val nowMondayNoon = nowIn(monday, 12)
        val before = ChallengeEngine.evaluate(snap, ChallengeData(listOf(past, future)), nowMondayNoon)
        assertEquals(1.0, before.goals.single().current, 0.0)
        assertFalse(before.goals.single().satisfied)
        assertEquals(ChallengeStatus.IN_PROGRESS, before.status)
        assertEquals(MedalTier.NONE, before.medal)
        assertEquals(1, before.countedActivities)

        val exactNow = activity(monday, SportIds.RUNNING, hour = 12, record = "now")
        val atNow = ChallengeEngine.evaluate(snap, ChallengeData(listOf(past, exactNow)), nowMondayNoon)
        assertEquals(2.0, atNow.goals.single().current, 0.0)
        assertEquals(ChallengeStatus.REACHED, atNow.status)

        val afterFuture = ChallengeEngine.evaluate(snap, ChallengeData(listOf(past, future)), nowIn(monday.plusDays(1), 9))
        assertEquals(2.0, afterFuture.goals.single().current, 0.0)
        assertEquals(ChallengeStatus.REACHED, afterFuture.status)

        val stepsRule = ChallengeRule(
            ruleId = "weekly-steps",
            category = "Test",
            title = "70.000 Schritte/Woche",
            description = "test",
            period = PeriodSpec.week(),
            goals = listOf(GoalSpec("steps", GoalKind.STEPS, 70_000.0)),
        )
        val stepsSnap = snapshot(stepsRule)
        val allWeekPrefilled = (0..6).associate { offset ->
            val day = monday.plusDays(offset.toLong())
            day to DailyStepRecord(day, 10_000L)
        }
        val thursdayNoon = nowIn(monday.plusDays(3), 12)
        val midWeek = ChallengeEngine.evaluate(stepsSnap, ChallengeData(dailySteps = allWeekPrefilled), thursdayNoon)
        assertEquals(40_000.0, midWeek.goals.single().current, 0.0)
        assertFalse(midWeek.goals.single().satisfied)
        assertFalse(midWeek.goals.single().hasUnknownData)
        val endOfWindow = ChallengeEngine.evaluate(stepsSnap, ChallengeData(dailySteps = allWeekPrefilled), stepsSnap.endExclusiveEpochMs)
        assertEquals(70_000.0, endOfWindow.goals.single().current, 0.0)
        assertEquals(ChallengeStatus.REACHED, endOfWindow.status)
        assertTrue(endOfWindow.remainingMs == 0L)

        val futureMonthRule = twoRuns.copy(
            ruleId = "future-month",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))),
            repetition = RepetitionSpec(enabled = true, interval = PeriodKind.MONTH, maxInstances = 2),
        )
        val series = (ChallengeSnapshots.accept(futureMonthRule, monday, zone, 1_000L, "future-series", validator) as AcceptanceResult.Accepted).series
        assertEquals(2, series.size)
        val futureSnapshot = series[1]
        val futureWindowRun = activity(futureSnapshot.window.start.plusDays(1), SportIds.RUNNING, hour = 8, record = "in-future-window")
        val notStarted = ChallengeEngine.evaluate(
            futureSnapshot,
            ChallengeData(listOf(futureWindowRun)),
            nowIn(monday, 12),
        )
        assertEquals(ChallengeStatus.NOT_STARTED, notStarted.status)
        assertFalse(notStarted.goals.single().satisfied)
        assertEquals(MedalTier.NONE, notStarted.medal)
        assertEquals(0, notStarted.countedActivities)
        val started = ChallengeEngine.evaluate(
            futureSnapshot,
            ChallengeData(listOf(futureWindowRun)),
            nowIn(futureSnapshot.window.start.plusDays(2), 12),
        )
        assertEquals(ChallengeStatus.REACHED, started.status)
        assertEquals(MedalTier.BRONZE, started.medal)
    }

    @Test
    fun configuratorInputUnitsUseBaseUnitsCorrectly() {
        assertEquals(5_000.0, ChallengeInputUnits.targetValue(GoalKind.SINGLE_ACTIVITY_THRESHOLD, 5.0, SingleActivityMetric.DISTANCE_METERS), 0.0)
        assertEquals(1_800.0, ChallengeInputUnits.targetValue(GoalKind.SINGLE_ACTIVITY_THRESHOLD, 30.0, SingleActivityMetric.DURATION_SECONDS), 0.0)
        assertEquals(2_500.0, ChallengeInputUnits.targetValue(GoalKind.TOTAL_DISTANCE_METERS, 2.5), 0.0)
        assertEquals(5_400.0, ChallengeInputUnits.targetValue(GoalKind.TOTAL_DURATION_SECONDS, 90.0), 0.0)
        assertEquals(3.0, ChallengeInputUnits.targetValue(GoalKind.ACTIVITY_COUNT, 3.0), 0.0)
        assertEquals(30_000.0, ChallengeInputUnits.minimumDurationSeconds(500.0)!!, 0.0)
        assertEquals(5_000.0, ChallengeInputUnits.minimumDistanceMeters(5.0)!!, 0.0)
        assertNull(ChallengeInputUnits.minimumDurationSeconds(null))
        assertNull(ChallengeInputUnits.minimumDistanceMeters(null))
        var rejected = false
        try {
            ChallengeInputUnits.targetValue(GoalKind.SINGLE_ACTIVITY_THRESHOLD, 0.0, SingleActivityMetric.DISTANCE_METERS)
        } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }

    @Test
    fun generatorProducesMinimumRequirementsAndCorrectSingleActivityUnits() {
        val rules = (1L..12L).flatMap { seed ->
            ChallengeGenerator().generate(GeneratorRequest(seed = seed, count = 50))
        }
        assertTrue(rules.isNotEmpty())
        val withDistanceMin = rules.firstOrNull { rule ->
            rule.goals.any { it.minActivityDistanceMeters != null }
        }
        val withDurationMin = rules.firstOrNull { rule ->
            rule.goals.any { it.minActivityDurationSeconds != null }
        }
        assertNotNull("generator must produce per-activity distance minimums", withDistanceMin)
        assertNotNull("generator must produce per-activity duration minimums", withDurationMin)

        val singleGoals = rules.flatMap { rule -> rule.goals.map { rule to it } }
            .filter { it.second.kind == GoalKind.SINGLE_ACTIVITY_THRESHOLD }
        assertTrue("generator must exercise single-activity thresholds", singleGoals.isNotEmpty())
        for ((rule, goal) in singleGoals) {
            assertEquals(SingleActivityMetric.DISTANCE_METERS, goal.singleActivityMetric)
            assertTrue(goal.target > 0.0 && goal.target < 100_000.0)
            val km = goal.target / 1000.0
            val rounded = (km * 10).roundToInt() / 10.0
            val text = if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
            assertTrue("single-activity title must show km, was '${rule.title}'", rule.title.contains("$text km"))
            assertFalse("single-activity title must not show raw metres", rule.title.contains("${goal.target.toLong()} km"))
        }
        for (rule in rules.take(100)) {
            assertTrue(validator.validate(rule).isEmpty())
            val windowDays = ChallengeFeasibility.minimumWindowDays(rule.period.kind) ?: 30
            val report = ChallengeFeasibility.check(rule, windowDays, CapabilityCatalog.PRODUCTION, validator)
            assertTrue("generated rule ${rule.ruleId} infeasible: ${report.thresholdIssues}", report.thresholdIssues.isEmpty())
        }
    }

    @Test
    fun customLimitedWindowsGetReachableMedalsAndImpossibleRulesAreFlagged() {
        val weekendTwoDays = GoalSpec("days", GoalKind.DISTINCT_ACTIVE_DAYS, 2.0)
        assertEquals(MedalSpec(1.0, null, null), ChallengeMedalPolicy.feasibleMedals(listOf(weekendTwoDays), 2))
        val weekTwoDays = GoalSpec("days", GoalKind.DISTINCT_ACTIVE_DAYS, 2.0)
        assertEquals(MedalSpec(1.0, 1.25, 2.0), ChallengeMedalPolicy.feasibleMedals(listOf(weekTwoDays), 7))
        val weekendOneRun = GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))
        assertEquals(MedalSpec(1.0, 1.25, 3.0), ChallengeMedalPolicy.feasibleMedals(listOf(weekendOneRun), 2))
        val manySports = GoalSpec("sports", GoalKind.DISTINCT_SPORTS, 8.0)
        val sportsMedals = ChallengeMedalPolicy.feasibleMedals(listOf(manySports), 90)
        assertEquals(1.0, sportsMedals.bronzeRatio, 0.0)
        assertEquals(1.25, sportsMedals.silverRatio!!, 0.0)
        assertNull(sportsMedals.goldRatio)

        val threeFiveKm = GoalSpec(
            "runs", GoalKind.ACTIVITY_COUNT, 3.0,
            sports = setOf(SportIds.RUNNING), minActivityDistanceMeters = 5_000.0,
        )
        assertEquals(MedalSpec(1.0, 1.25, 1.5), ChallengeMedalPolicy.feasibleMedals(listOf(threeFiveKm), 30))

        val impossible = ChallengeRule(
            ruleId = "impossible-day",
            category = "Test",
            title = "20 Einheiten an einem Tag",
            description = "test",
            period = PeriodSpec.day(),
            goals = listOf(GoalSpec("sessions", GoalKind.ACTIVITY_COUNT, 20.0)),
        )
        assertTrue(validator.validate(impossible).isEmpty())
        val impossibleReport = ChallengeFeasibility.check(impossible, 1)
        assertTrue(impossibleReport.thresholdsFeasible.not())
        assertTrue(impossibleReport.thresholdIssues.any { it.contains("20") || it.contains("capacity") })
    }

    @Test
    fun legacyV1StateAndFrozenSnapshotsMigrateWithoutChangingSemantics() {
        val legacyMedals = MedalSpec(1.0, 1.25, 1.5)
        val weekendActiveDays = ChallengeRule(
            ruleId = "custom-weekend-days",
            category = "Eigene",
            title = "Alt gespeicherte Wochenendvorlage",
            description = "alt",
            period = PeriodSpec.weekend(),
            goals = listOf(GoalSpec("days", GoalKind.DISTINCT_ACTIVE_DAYS, 2.0)),
            medals = legacyMedals,
        )
        val acceptedRule = ChallengeRule(
            ruleId = "legacy-instance",
            category = "Test",
            title = "2 Läufe/Monat",
            description = "alt",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.RUNNING))),
            medals = MedalSpec(1.0, 1.5, 2.0),
        )
        val accepted = ChallengeSnapshots.accept(acceptedRule, monday, zone, 5_000L, "legacy-instance", validator) as AcceptanceResult.Accepted
        val current = GamificationState(
            customRules = listOf(weekendActiveDays),
            instances = listOf(ChallengeInstance(accepted.snapshot, createdAtEpochMs = 7_000L)),
            suggestionNonce = 3L,
        )
        val encodedCurrent = GamificationStateCodec.encode(current)
        var legacyJson = encodedCurrent
            .replace("\"schemaVersion\":2", "\"schemaVersion\":1")
            .replace(
                ",\"minActivityDurationSeconds\":null,\"minActivityDistanceMeters\":null,\"minActivityCaloriesKcal\":null",
                "",
            )
        assertTrue(legacyJson.contains("\"schemaVersion\":1"))
        assertFalse(legacyJson.contains("minActivity"))

        val decoded = GamificationStateCodec.decode(legacyJson)
        assertEquals(GamificationState.SCHEMA_VERSION, decoded.schemaVersion)
        assertEquals(2, decoded.schemaVersion)
        assertEquals(2, decoded.customRules.single().schemaVersion)
        assertEquals(legacyMedals, decoded.customRules.single().medals)
        assertEquals(weekendActiveDays.goals, decoded.customRules.single().goals)
        assertNull(decoded.customRules.single().goals.single().minActivityDistanceMeters)
        val instance = decoded.instances.single()
        assertEquals(2, instance.snapshot.schemaVersion)
        assertEquals(2, instance.snapshot.rule.schemaVersion)
        assertEquals(accepted.snapshot.window, instance.snapshot.window)
        assertEquals(accepted.snapshot.zoneId, instance.snapshot.zoneId)
        assertEquals(accepted.snapshot.acceptedAtEpochMs, instance.snapshot.acceptedAtEpochMs)
        assertEquals(acceptedRule.goals, instance.snapshot.rule.goals)
        assertEquals(acceptedRule.medals, instance.snapshot.rule.medals)
        assertEquals(7_000L, instance.createdAtEpochMs)
        assertEquals(3L, decoded.suggestionNonce)
        assertTrue(decoded.instances.single().snapshot.rule.goals.all {
            it.minActivityDistanceMeters == null && it.minActivityDurationSeconds == null && it.minActivityCaloriesKcal == null
        })

        val reencoded = GamificationStateCodec.encode(decoded)
        assertTrue(reencoded.contains("\"schemaVersion\":2"))
        assertEquals(decoded, GamificationStateCodec.decode(reencoded))

        val legacyRule = acceptedRule.copy(schemaVersion = 1)
        val legacySnapshot = ChallengeSnapshot(
            "legacy-instance", 1, legacyRule, accepted.snapshot.window, zone.id, 5_000L,
        )
        val migratedRule = ChallengeMigrations.migrateRule(legacyRule)
        val migratedSnapshot = ChallengeMigrations.migrateSnapshot(legacySnapshot)
        assertEquals(2, migratedRule.schemaVersion)
        assertEquals(2, migratedSnapshot.schemaVersion)
        assertEquals(legacyRule.goals, migratedRule.goals)
        assertEquals(legacyRule.medals, migratedRule.medals)
        assertEquals(legacySnapshot.window, migratedSnapshot.window)

        var unmigratedRejected = false
        try {
            ChallengeEngine.evaluate(legacySnapshot, ChallengeData.EMPTY, 1_000L)
        } catch (_: IllegalArgumentException) { unmigratedRejected = true }
        assertTrue(unmigratedRejected)

        var badRootRejected = false
        try {
            GamificationStateCodec.decode(encodedCurrent.replaceFirst("\"schemaVersion\":2", "\"schemaVersion\":99"))
        } catch (_: IllegalArgumentException) { badRootRejected = true }
        assertTrue(badRootRejected)
    }
}
