package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class ChallengeEngineTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val monday = LocalDate.of(2026, 3, 2)
    private val validator = ChallengeRuleValidator()

    private fun snapshot(rule: ChallengeRule, anchor: LocalDate = monday, instanceId: String = rule.ruleId): ChallengeSnapshot {
        val result = ChallengeSnapshots.accept(rule, anchor, zone, acceptedAtEpochMs = 1_000L, instanceId = instanceId)
        if (result is AcceptanceResult.Rejected) throw AssertionError("rejected: ${result.errors}")
        return (result as AcceptanceResult.Accepted).snapshot
    }

    private fun activity(
        day: LocalDate,
        sport: Int,
        hour: Int = 18,
        duration: Double = 1800.0,
        distance: Double? = null,
        device: String = "band",
        record: String = "$day-$sport-$hour",
    ) = ActivityRecord(
        sourceDeviceId = device,
        sourceRecordId = record,
        sportId = sport,
        startedAtMs = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(),
        durationSeconds = duration,
        distanceMeters = distance,
    )

    private fun nowIn(day: LocalDate, hour: Int = 12) =
        day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun andCombinedGoalsRequireEveryGoal() {
        val rule = ChallengeCatalog.byNumber(91)!!.rule
        val snap = snapshot(rule)
        val twoRuns = (1..2).map { activity(monday.plusDays(it.toLong()), SportIds.RUNNING) }
        val threeHikes = (3..5).map { activity(monday.plusDays(it.toLong()), SportIds.HIKING) }

        val missingHikes = ChallengeEngine.evaluate(snap, ChallengeData(twoRuns + threeHikes.take(2)), nowIn(monday.plusDays(10)))
        assertFalse(missingHikes.goals.all { it.satisfied })
        assertEquals(ChallengeStatus.IN_PROGRESS, missingHikes.status)
        assertEquals(2.0, missingHikes.goals.first { it.goalId == "runs" }.current, 0.0)
        assertEquals(2.0, missingHikes.goals.first { it.goalId == "hikes" }.current, 0.0)
        assertEquals(MedalTier.NONE, missingHikes.medal)

        val complete = ChallengeEngine.evaluate(snap, ChallengeData(twoRuns + threeHikes), nowIn(monday.plusDays(10)))
        assertTrue(complete.goals.all { it.satisfied })
        assertEquals(ChallengeStatus.REACHED, complete.status)
        assertEquals(MedalTier.BRONZE, complete.medal)
    }

    @Test
    fun singleActivityThresholdNeedsOneQualifyingActivity() {
        val rule = ChallengeCatalog.byNumber(25)!!.rule // 20 km in one cycling tour
        val snap = snapshot(rule)
        val split = listOf(
            activity(monday, SportIds.CYCLING, hour = 8, distance = 12_000.0),
            activity(monday.plusDays(1), SportIds.CYCLING, hour = 8, distance = 12_000.0),
        )
        val splitResult = ChallengeEngine.evaluate(snap, ChallengeData(split), nowIn(monday.plusDays(5)))
        assertFalse(splitResult.goals.single().satisfied)
        assertEquals(12_000.0, splitResult.goals.single().current, 0.0)
        assertTrue(splitResult.goals.single().current < 20_000.0)

        val single = ChallengeEngine.evaluate(snap, ChallengeData(split + activity(monday.plusDays(2), SportIds.CYCLING, hour = 9, distance = 20_000.0)), nowIn(monday.plusDays(5)))
        assertTrue(single.goals.single().satisfied)
        assertEquals(ChallengeStatus.REACHED, single.status)
        assertEquals(20_000.0, single.goals.single().current, 0.0)
    }

    @Test
    fun unknownDataIsNeitherZeroNorSuccess() {
        val distanceRule = ChallengeCatalog.byNumber(16)!!.rule // 10 km running/week
        val snap = snapshot(distanceRule)
        val unknownDistance = activity(monday, SportIds.RUNNING, distance = null)
        val result = ChallengeEngine.evaluate(snap, ChallengeData(listOf(unknownDistance)), nowIn(monday.plusDays(3)))
        assertFalse(result.goals.single().satisfied)
        assertTrue(result.goals.single().hasUnknownData)
        assertEquals(0.0, result.goals.single().current, 0.0)
        assertEquals(ChallengeStatus.IN_PROGRESS, result.status)
        assertEquals(MedalTier.NONE, result.medal)

        val stepsRule = ChallengeCatalog.byNumber(3)!!.rule // 75k steps/week
        val stepsSnap = snapshot(stepsRule)
        val partialDays = (0..2).associate { offset ->
            val day = monday.plusDays(offset.toLong())
            day to DailyStepRecord(day, 10_000L)
        }
        val stepsResult = ChallengeEngine.evaluate(stepsSnap, ChallengeData(dailySteps = partialDays), nowIn(monday.plusDays(3)))
        assertFalse(stepsResult.goals.single().satisfied)
        assertTrue(stepsResult.goals.single().hasUnknownData)
        assertEquals(30_000.0, stepsResult.goals.single().current, 0.0)

        val completeSteps = (0..6).associate { offset ->
            val day = monday.plusDays(offset.toLong())
            day to DailyStepRecord(day, 11_000L)
        }
        val reached = ChallengeEngine.evaluate(stepsSnap, ChallengeData(dailySteps = completeSteps), stepsSnap.endExclusiveEpochMs)
        assertTrue(reached.goals.single().satisfied)
        assertEquals(ChallengeStatus.REACHED, reached.status)
        assertEquals(77_000.0, reached.goals.single().current, 0.0)
    }

    @Test
    fun invalidAndDuplicateActivitiesAreIgnoredOrCountedOnce() {
        val rule = ChallengeRule(
            ruleId = "count-runs",
            category = "test",
            title = "2 Läufe",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.RUNNING))),
        )
        assertEquals(emptyList<String>(), validator.validate(rule))
        val snap = snapshot(rule)
        val run = activity(monday, SportIds.RUNNING, hour = 7, device = "band-a", record = "rec-1")
        val duplicateSameIdentity = run.copy()
        val otherRun = activity(monday.plusDays(1), SportIds.RUNNING, hour = 7, device = "band-a", record = "rec-2")
        val invalidDuration = activity(monday.plusDays(2), SportIds.RUNNING, hour = 7, duration = 0.0)
        val negative = run.copy(distanceMeters = -1.0)
        val result = ChallengeEngine.evaluate(snap, ChallengeData(listOf(run, duplicateSameIdentity, otherRun, invalidDuration, negative)), nowIn(monday.plusDays(5)))
        // the same source identity counts once; invalid entries are dropped
        assertEquals(2.0, result.goals.single().current, 0.0)
        assertTrue(result.goals.single().satisfied)
        assertEquals(2, result.countedActivities)
    }

    @Test
    fun multipleDevicesMergeMissingMetricsDeterministically() {
        val snap = snapshot(ChallengeCatalog.byNumber(16)!!.rule)
        val recordA = activity(monday, SportIds.RUNNING, hour = 7, distance = null, device = "a", record = "1")
        val recordB = recordA.copy(distanceMeters = 10_500.0)
        val result = ChallengeEngine.evaluate(snap, ChallengeData(listOf(recordA, recordB)), nowIn(monday.plusDays(2)))
        assertTrue(result.goals.single().satisfied)
        assertEquals(10_500.0, result.goals.single().current, 0.0)
        assertEquals(1, result.countedActivities)
    }

    @Test
    fun distinctSportsActiveDaysAndPerSportCountsWork() {
        val diversity = snapshot(ChallengeCatalog.byNumber(81)!!.rule) // 2 sports/week
        val twoKinds = listOf(
            activity(monday, SportIds.RUNNING),
            activity(monday.plusDays(1), SportIds.CYCLING),
            activity(monday.plusDays(2), SportIds.RUNNING),
        )
        val diversityResult = ChallengeEngine.evaluate(diversity, ChallengeData(twoKinds), nowIn(monday.plusDays(3)))
        assertEquals(2.0, diversityResult.goals.single().current, 0.0)
        assertTrue(diversityResult.goals.single().satisfied)

        val activeDays = snapshot(ChallengeCatalog.byNumber(104)!!.rule) // both weekend days, Sat+Sun
        val weekendAnchor = LocalDate.of(2026, 3, 7) // Saturday
        val weekendSnap = snapshot(activeDays.rule, weekendAnchor)
        val saturday = activity(weekendAnchor, SportIds.WALKING, hour = 10)
        val onlySaturday = ChallengeEngine.evaluate(weekendSnap, ChallengeData(listOf(saturday)), nowIn(weekendAnchor.plusDays(1)))
        assertFalse(onlySaturday.goals.single().satisfied)
        val sunday = activity(weekendAnchor.plusDays(1), SportIds.HIKING, hour = 10)
        val both = ChallengeEngine.evaluate(weekendSnap, ChallengeData(listOf(saturday, sunday)), nowIn(weekendAnchor.plusDays(1)))
        assertEquals(2.0, both.goals.single().current, 0.0)
        assertTrue(both.goals.single().satisfied)

        val each = snapshot(ChallengeCatalog.byNumber(90)!!.rule) // 3 sports each 2 activities/month
        val uneven = listOf(
            activity(monday, SportIds.RUNNING), activity(monday.plusDays(1), SportIds.RUNNING),
            activity(monday.plusDays(2), SportIds.CYCLING), activity(monday.plusDays(3), SportIds.CYCLING),
            activity(monday.plusDays(4), SportIds.HIKING), // only one
        )
        val unevenResult = ChallengeEngine.evaluate(each, ChallengeData(uneven), nowIn(monday.plusDays(6)))
        assertEquals(2.0, unevenResult.goals.single().current, 0.0)
        assertFalse(unevenResult.goals.single().satisfied)
        val complete = uneven + activity(monday.plusDays(5), SportIds.HIKING)
        val completeResult = ChallengeEngine.evaluate(each, ChallengeData(complete), nowIn(monday.plusDays(6)))
        assertEquals(3.0, completeResult.goals.single().current, 0.0)
        assertTrue(completeResult.goals.single().satisfied)
    }

    @Test
    fun medalThresholdsAreExplicitAndRequireAllGoals() {
        val rule = ChallengeCatalog.byNumber(12)!!.rule // 3 runs/week, thresholds 1.0/1.25/1.5
        val snap = snapshot(rule)
        fun runs(count: Int) = (0 until count).map { offset ->
            val day = monday.plusDays((offset % 7).toLong())
            activity(day, SportIds.RUNNING, hour = offset + 1, record = "r$offset")
        }
        // 3 runs -> ratio 1.0 -> bronze
        assertEquals(MedalTier.BRONZE, ChallengeEngine.evaluate(snap, ChallengeData(runs(3)), nowIn(monday.plusDays(6))).medal)
        // 4 runs -> 1.333 -> silver
        assertEquals(MedalTier.SILVER, ChallengeEngine.evaluate(snap, ChallengeData(runs(4)), nowIn(monday.plusDays(6))).medal)
        // 5 runs -> 1.667 -> gold
        assertEquals(MedalTier.GOLD, ChallengeEngine.evaluate(snap, ChallengeData(runs(5)), nowIn(monday.plusDays(6))).medal)
        // 2 runs -> incomplete -> no medal
        assertEquals(MedalTier.NONE, ChallengeEngine.evaluate(snap, ChallengeData(runs(2)), nowIn(monday.plusDays(6))).medal)
    }

    @Test
    fun minOfGoalsDeterminesAchievementRatio() {
        val rule = ChallengeRule(
            ruleId = "two-goal-medal",
            category = "test",
            title = "two goals",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.RUNNING)),
                GoalSpec("hikes", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.HIKING)),
            ),
        )
        val snap = snapshot(rule)
        val runs = (0 until 4).map { activity(monday, SportIds.RUNNING, hour = it + 1) }
        val hikes = { count: Int -> (0 until count).map { activity(monday.plusDays(1), SportIds.HIKING, hour = it + 1) } }
        val gold = ChallengeEngine.evaluate(snap, ChallengeData(runs + hikes(4)), nowIn(monday.plusDays(2)))
        assertEquals(2.0, gold.achievementRatio, 0.0)
        assertEquals(MedalTier.GOLD, gold.medal)
        val bronze = ChallengeEngine.evaluate(snap, ChallengeData(runs + hikes(2)), nowIn(monday.plusDays(2)))
        assertEquals(1.0, bronze.achievementRatio, 0.0)
        assertEquals(MedalTier.BRONZE, bronze.medal)
        val missingGoal = ChallengeEngine.evaluate(snap, ChallengeData(runs + hikes(1)), nowIn(monday.plusDays(2)))
        assertEquals(MedalTier.NONE, missingGoal.medal)
    }

    @Test
    fun statusTransitionsAndExpiry() {
        val rule = ChallengeCatalog.byNumber(11)!!.rule // 2 runs/week
        val snap = snapshot(rule)
        val empty = ChallengeData()
        assertEquals(ChallengeStatus.NOT_STARTED, ChallengeEngine.evaluate(snap, empty, nowIn(monday.minusDays(1))).status)
        assertEquals(ChallengeStatus.IN_PROGRESS, ChallengeEngine.evaluate(snap, empty, nowIn(monday.plusDays(2))).status)
        assertEquals(ChallengeStatus.EXPIRED, ChallengeEngine.evaluate(snap, empty, nowIn(monday.plusDays(8))).status)
        val reached = ChallengeData(listOf(
            activity(monday, SportIds.RUNNING, hour = 7),
            activity(monday.plusDays(1), SportIds.RUNNING, hour = 7),
        ))
        assertEquals(ChallengeStatus.REACHED, ChallengeEngine.evaluate(snap, reached, nowIn(monday.plusDays(8))).status)
        assertEquals(0L, ChallengeEngine.evaluate(snap, reached, nowIn(monday.plusDays(8))).remainingMs)
    }

    @Test
    fun snapshotIsFrozenAndRevisionDoesNotChangeGoalOrWindow() {
        val rule = ChallengeCatalog.byNumber(11)!!.rule
        val accepted = ChallengeSnapshots.accept(rule, monday, zone, acceptedAtEpochMs = 123L)
        assertTrue(accepted is AcceptanceResult.Accepted)
        val snapshot = (accepted as AcceptanceResult.Accepted).snapshot
        val original = rule.copy(title = "changed", medals = MedalSpec(1.0, 2.0, 3.0),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 10.0, sports = setOf(SportIds.RUNNING))))
        // Changing the definition object and re-accepting later must not alter the existing snapshot.
        val later = (ChallengeSnapshots.accept(original, monday.plusDays(30), zone, 456L) as AcceptanceResult.Accepted).snapshot
        assertEquals(rule.goals, snapshot.rule.goals)
        assertEquals(CalendarWindow(monday, monday.plusDays(7)), snapshot.window)
        assertEquals(123L, snapshot.acceptedAtEpochMs)
        assertTrue(later.window.start.isAfter(snapshot.window.start))
        assertEquals(10.0, later.rule.goals.single().target, 0.0)
    }

    @Test
    fun rejectionOfInvalidAndUnsupportedRules() {
        val invalid = ChallengeRule(
            ruleId = "BAD ID",
            category = "",
            title = "",
            description = "",
            period = PeriodSpec.custom(monday.plusDays(2), monday),
            goals = listOf(GoalSpec("x", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(-5))),
        )
        val rejected = ChallengeSnapshots.accept(invalid, monday, zone, 1L)
        assertTrue(rejected is AcceptanceResult.Rejected)
        assertTrue((rejected as AcceptanceResult.Rejected).errors.isNotEmpty())

        val unsupported = ChallengeCatalog.byNumber(51)!!.rule
        val capability = validator.capability(unsupported)
        assertFalse(capability.supported)
        assertTrue(capability.reasons.any { it.contains("STRENGTH") })
        val unsupportedAccept = ChallengeSnapshots.accept(unsupported, monday, zone, 1L)
        assertTrue(unsupportedAccept is AcceptanceResult.Rejected)
        assertTrue((unsupportedAccept as AcceptanceResult.Rejected).errors.any { it.contains("sport group") })
    }

    @Test
    fun recurrenceCreatesSeparateImmutableInstances() {
        val rule = ChallengeCatalog.byNumber(11)!!.rule.copy(
            repetition = RepetitionSpec(enabled = true, interval = PeriodKind.WEEK, maxInstances = 3),
        )
        val accepted = ChallengeSnapshots.accept(rule, monday, zone, 1L) as AcceptanceResult.Accepted
        assertEquals(3, accepted.series.size)
        assertEquals(3, accepted.series.map { it.instanceId }.toSet().size)
        assertEquals(CalendarWindow(monday, monday.plusDays(7)), accepted.series[0].window)
        assertEquals(CalendarWindow(monday.plusDays(7), monday.plusDays(14)), accepted.series[1].window)
        assertEquals(CalendarWindow(monday.plusDays(14), monday.plusDays(21)), accepted.series[2].window)
        assertTrue(accepted.series[1].instanceId.endsWith("@${monday.plusDays(7).toEpochDay()}"))
        // Same data may contribute to independent instances; old result never changes.
        val runs = listOf(
            activity(monday, SportIds.RUNNING, hour = 7),
            activity(monday.plusDays(1), SportIds.RUNNING, hour = 7),
        )
        val first = ChallengeEngine.evaluate(accepted.series[0], ChallengeData(runs), nowIn(monday.plusDays(3)))
        val second = ChallengeEngine.evaluate(accepted.series[1], ChallengeData(runs), nowIn(monday.plusDays(10)))
        assertEquals(ChallengeStatus.REACHED, first.status)
        assertEquals(ChallengeStatus.IN_PROGRESS, second.status)
        assertEquals(3, accepted.series.size)
    }

    @Test
    fun dstDayWindowHasCorrectLengthAndLocalBoundaries() {
        val springForward = LocalDate.of(2026, 3, 29)
        val dayRule = ChallengeRule(ruleId = "dst-day", category = "test", title = "dst", description = "dst",
            period = PeriodSpec.day(), goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))))
        val spring = snapshot(dayRule, springForward)
        assertEquals(Duration.ofHours(23).toMillis(), spring.endExclusiveEpochMs - spring.startEpochMs)
        val springActivity = ActivityRecord("d", "1", SportIds.RUNNING,
            ZonedDateTime.of(2026, 3, 29, 0, 30, 0, 0, zone).toInstant().toEpochMilli(), 1200.0)
        val beforeSpring = ChallengeEngine.evaluate(spring, ChallengeData(listOf(springActivity)), spring.endExclusiveEpochMs)
        assertEquals(ChallengeStatus.REACHED, beforeSpring.status)

        val fallBack = LocalDate.of(2026, 10, 25)
        val fall = snapshot(dayRule, fallBack)
        assertEquals(Duration.ofHours(25).toMillis(), fall.endExclusiveEpochMs - fall.startEpochMs)
        val nextDay = ActivityRecord("d", "2", SportIds.RUNNING,
            ZonedDateTime.of(2026, 10, 26, 0, 10, 0, 0, zone).toInstant().toEpochMilli(), 1200.0)
        val fallResult = ChallengeEngine.evaluate(fall, ChallengeData(listOf(nextDay)), fall.endExclusiveEpochMs)
        assertEquals(ChallengeStatus.EXPIRED, fallResult.status)
        assertFalse(fallResult.goals.single().satisfied)
    }

    @Test
    fun timezoneAndLeapYearBoundariesAreLocalCalendarDates() {
        val leapRule = ChallengeRule(ruleId = "leap", category = "test", title = "leap", description = "leap",
            period = PeriodSpec.month(), goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))))
        val leapSnap = snapshot(leapRule, LocalDate.of(2024, 2, 1))
        assertEquals(29, leapSnap.window.days.toInt())
        // 23:30 UTC on 31 Jan is already 00:30 on 1 Feb in Berlin -> belongs to the February window.
        val utcRecord = ActivityRecord("d", "1", SportIds.RUNNING,
            ZonedDateTime.of(2024, 1, 31, 23, 30, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli(), 1200.0)
        val result = ChallengeEngine.evaluate(leapSnap, ChallengeData(listOf(utcRecord)), nowIn(LocalDate.of(2024, 2, 10)))
        assertTrue(result.goals.single().satisfied)
        // Same instant evaluated in a New York snapshot stays in January -> not counted.
        val nySnap = (ChallengeSnapshots.accept(leapRule, LocalDate.of(2024, 2, 1), ZoneId.of("America/New_York"), 1L) as AcceptanceResult.Accepted).snapshot
        val nyResult = ChallengeEngine.evaluate(nySnap, ChallengeData(listOf(utcRecord)), nowIn(LocalDate.of(2024, 2, 10)))
        assertFalse(nyResult.goals.single().satisfied)
    }

    @Test
    fun activeCaloriesUseValidatedDailyCounterNotActivityTotalCalories() {
        val snap = snapshot(ChallengeCatalog.byNumber(72)!!.rule) // 1000 active kcal/week
        val data = mapOf(
            monday to 400.0,
            monday.plusDays(1) to 600.0,
            monday.plusDays(2) to null, // unknown, not zero, not success
        )
        val result = ChallengeEngine.evaluate(snap, ChallengeData(dailyActiveCalories = data), nowIn(monday.plusDays(3)))
        assertTrue(result.goals.single().satisfied)
        assertEquals(1000.0, result.goals.single().current, 0.0)
        assertTrue(result.goals.single().hasUnknownData)

        // Activities alone must never supply session total calories as active calories.
        val activitiesOnly = ChallengeEngine.evaluate(
            snap,
            ChallengeData(listOf(activity(monday, SportIds.RUNNING, hour = 7))),
            nowIn(monday.plusDays(3)),
        )
        assertEquals(0.0, activitiesOnly.goals.single().current, 0.0)
        assertFalse(activitiesOnly.goals.single().satisfied)
        assertTrue(activitiesOnly.goals.single().hasUnknownData)
    }

    @Test
    fun weekWindowStartsOnMondayAndWeekendIsSaturdayToMonday() {
        val saturday = LocalDate.of(2026, 3, 7)
        assertEquals(CalendarWindow(saturday, saturday.plusDays(2)), CalendarWindows.resolve(PeriodSpec.weekend(), saturday))
        assertEquals(DayOfWeek.SATURDAY, CalendarWindows.resolve(PeriodSpec.weekend(), saturday).start.dayOfWeek)
        val wednesday = LocalDate.of(2026, 3, 4)
        val week = CalendarWindows.resolve(PeriodSpec.week(), wednesday)
        assertEquals(LocalDate.of(2026, 3, 2), week.start)
        assertEquals(LocalDate.of(2026, 3, 9), week.endExclusive)
        assertEquals(LocalDate.of(2026, 1, 1), CalendarWindows.resolve(PeriodSpec.quarter(), wednesday).start)
        assertEquals(LocalDate.of(2026, 4, 1), CalendarWindows.resolve(PeriodSpec.quarter(), wednesday).endExclusive)
    }

    @Test
    fun capabilityCatalogGatesUnsupportedSportsAndMetrics() {
        val noDistance = CapabilityCatalog(
            supportedSports = setOf(SportIds.RUNNING),
            supportedMetrics = setOf(MetricCapability.ACTIVITY_SESSION),
            metricReasons = mapOf(MetricCapability.ACTIVITY_DISTANCE to "test unavailable"),
        )
        val rule = ChallengeRule(ruleId = "cap-test", category = "test", title = "cap", description = "cap",
            period = PeriodSpec.month(), goals = listOf(GoalSpec("dist", GoalKind.TOTAL_DISTANCE_METERS, 1000.0, sports = setOf(SportIds.RUNNING))))
        val status = ChallengeRuleValidator(noDistance).capability(rule)
        assertFalse(status.supported)
        assertTrue(status.reasons.any { it.contains("ACTIVITY_DISTANCE") && it.contains("test unavailable") })
        assertNotNull(ChallengeCatalog.TEMPLATES.firstOrNull())
    }
}
