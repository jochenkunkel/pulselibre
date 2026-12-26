package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** G8.3 regression: activity identity, moving duration, daily active calories and frozen-zone/DST evaluation. */
class ChallengeG83RegressionTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val newYork = ZoneId.of("America/New_York")
    private val monday = LocalDate.of(2026, 3, 2)
    private val validator = ChallengeRuleValidator()

    private fun snapshot(rule: ChallengeRule, anchor: LocalDate = monday, zone: ZoneId = berlin): ChallengeSnapshot {
        val result = ChallengeSnapshots.accept(rule, anchor, zone, 1_000L, rule.ruleId)
        assertTrue("rejected: $result", result is AcceptanceResult.Accepted)
        return (result as AcceptanceResult.Accepted).snapshot
    }

    private fun activity(
        startMs: Long,
        sport: Int,
        device: String,
        record: String,
        movingSeconds: Double? = 1_800.0,
        elapsedSeconds: Double? = movingSeconds,
        distanceMeters: Double? = null,
    ) = ActivityRecord(
        sourceDeviceId = device,
        sourceRecordId = record,
        sportId = sport,
        startedAtMs = startMs,
        durationSeconds = movingSeconds,
        distanceMeters = distanceMeters,
        elapsedSeconds = elapsedSeconds,
    )

    private fun at(day: LocalDate, hour: Int, minute: Int = 0, zone: ZoneId = berlin): Long =
        day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun distinctActivitiesWithSameStartAndSportAreNotMerged() {
        val rule = ChallengeRule(
            ruleId = "same-start-two-runs",
            category = "Test",
            title = "2 Läufe",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.RUNNING))),
        )
        val snap = snapshot(rule)
        val start = at(monday, 8)
        val deviceA = activity(start, SportIds.RUNNING, "device-a", "file-a:18", distanceMeters = 5_000.0)
        val deviceB = activity(start, SportIds.RUNNING, "device-b", "file-b:18", distanceMeters = 6_000.0)
        val sameDeviceOtherRecord = activity(start, SportIds.RUNNING, "device-a", "file-c:18", distanceMeters = 7_000.0)
        val sameIdentityResync = deviceA.copy(distanceMeters = null)
        val result = ChallengeEngine.evaluate(
            snap,
            ChallengeData(listOf(deviceA, deviceB, sameDeviceOtherRecord, sameIdentityResync)),
            at(monday.plusDays(1), 12),
        )
        assertEquals(3.0, result.goals.single().current, 0.0)
        assertEquals(3, result.countedActivities)
        assertTrue(result.goals.single().satisfied)

        // Exact same source identity is deduplicated and missing metrics are merged deterministically.
        val merged = ChallengeEngine.evaluate(
            snap,
            ChallengeData(listOf(deviceA.copy(distanceMeters = null), deviceA)),
            at(monday.plusDays(1), 12),
        )
        assertEquals(1.0, merged.goals.single().current, 0.0)
        assertEquals(1, merged.countedActivities)
        assertFalse(merged.goals.single().satisfied)
    }

    @Test
    fun movingDurationIsNotSubstitutedByElapsedTime() {
        val durationRule = ChallengeRule(
            ruleId = "duration-moving",
            category = "Test",
            title = "60 Minuten Laufen",
            description = "test",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec(
                    "duration", GoalKind.TOTAL_DURATION_SECONDS, 3_600.0,
                    sports = setOf(SportIds.RUNNING),
                    minActivityDurationSeconds = 1_200.0,
                )
            ),
        )
        val snap = snapshot(durationRule)
        val elapsedOnly = activity(
            at(monday, 8), SportIds.RUNNING, "band", "elapsed-only",
            movingSeconds = null, elapsedSeconds = 5_400.0,
        )
        val elapsedOnlyResult = ChallengeEngine.evaluate(
            snap, ChallengeData(listOf(elapsedOnly)), at(monday.plusDays(1), 12),
        )
        assertEquals(0.0, elapsedOnlyResult.goals.single().current, 0.0)
        assertTrue(elapsedOnlyResult.goals.single().hasUnknownData)
        assertFalse(elapsedOnlyResult.goals.single().satisfied)

        // The elapsed-only session is still a valid activity for a pure count goal.
        val countRule = durationRule.copy(
            ruleId = "count-elapsed-ok",
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))),
        )
        val countResult = ChallengeEngine.evaluate(
            snapshot(countRule), ChallengeData(listOf(elapsedOnly)), at(monday.plusDays(1), 12),
        )
        assertEquals(1.0, countResult.goals.single().current, 0.0)
        assertTrue(countResult.goals.single().satisfied)
        assertFalse(countResult.goals.single().hasUnknownData)

        // Explicit moving duration 1200 s qualifies; 3600 s reaches the goal.
        val movingTwo = listOf(
            activity(at(monday, 8), SportIds.RUNNING, "band", "moving-1", movingSeconds = 1_200.0, elapsedSeconds = 5_400.0),
            activity(at(monday.plusDays(1), 8), SportIds.RUNNING, "band", "moving-2", movingSeconds = 2_400.0, elapsedSeconds = 5_400.0),
        )
        val movingResult = ChallengeEngine.evaluate(snap, ChallengeData(movingTwo), at(monday.plusDays(2), 12))
        assertEquals(3_600.0, movingResult.goals.single().current, 0.0)
        assertTrue(movingResult.goals.single().satisfied)
        assertFalse(movingResult.goals.single().hasUnknownData)
    }

    @Test
    fun dailyActiveCaloriesUseFrozenLocalDaysAndIgnoreFutureDays() {
        val rule = ChallengeRule(
            ruleId = "weekend-active-kcal",
            category = "Test",
            title = "500 aktive kcal am Wochenende",
            description = "test",
            period = PeriodSpec.weekend(),
            goals = listOf(GoalSpec("kcal", GoalKind.ACTIVE_CALORIES_KCAL, 500.0)),
        )
        val saturday = LocalDate.of(2026, 3, 7)
        val snap = snapshot(rule, saturday)
        assertEquals(CalendarWindow(saturday, saturday.plusDays(2)), snap.window)
        val data = mapOf(
            saturday to 250.0,
            saturday.plusDays(1) to 250.0,
            saturday.plusDays(2) to 9_999.0, // outside window
        )
        val reached = ChallengeEngine.evaluate(snap, ChallengeData(dailyActiveCalories = data), at(saturday.plusDays(1), 20))
        assertEquals(500.0, reached.goals.single().current, 0.0)
        assertTrue(reached.goals.single().satisfied)
        assertEquals(MedalTier.BRONZE, reached.medal)

        // Future Sunday data (evaluated Saturday) never counts; missing elapsed day is unknown, not zero/success.
        val saturdayOnly = ChallengeEngine.evaluate(snap, ChallengeData(dailyActiveCalories = data), at(saturday, 12))
        assertEquals(250.0, saturdayOnly.goals.single().current, 0.0)
        assertFalse(saturdayOnly.goals.single().satisfied)
        assertFalse(saturdayOnly.goals.single().hasUnknownData)
        assertEquals(ChallengeStatus.IN_PROGRESS, saturdayOnly.status)
    }

    @Test
    fun frozenZoneDecidesLocalDayAcrossTravelAndDst() {
        val rule = ChallengeRule(
            ruleId = "one-run-day",
            category = "Test",
            title = "1 Lauf am Tag",
            description = "test",
            period = PeriodSpec.day(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, sports = setOf(SportIds.RUNNING))),
        )
        // 2026-03-01 23:30 UTC = 2026-03-02 00:30 Berlin, still 2026-03-01 18:30 New York.
        val instant = ZonedDateTime.of(2026, 3, 1, 23, 30, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val event = activity(instant, SportIds.RUNNING, "band", "travel-event")
        val berlinDay = snapshot(rule, LocalDate.of(2026, 3, 2), berlin)
        val nyDay = snapshot(rule, LocalDate.of(2026, 3, 2), newYork)
        val inBerlin = ChallengeEngine.evaluate(berlinDay, ChallengeData(listOf(event)), at(LocalDate.of(2026, 3, 2), 12, zone = berlin))
        val inNewYork = ChallengeEngine.evaluate(nyDay, ChallengeData(listOf(event)), at(LocalDate.of(2026, 3, 2), 12, zone = newYork))
        assertEquals(1.0, inBerlin.goals.single().current, 0.0)
        assertEquals(ChallengeStatus.REACHED, inBerlin.status)
        assertEquals(0.0, inNewYork.goals.single().current, 0.0)
        assertEquals(ChallengeStatus.IN_PROGRESS, inNewYork.status)

        // DST freedom: Berlin spring day is 23h and autumn day 25h; local day membership follows the frozen zone.
        val springDay = snapshot(rule, LocalDate.of(2026, 3, 29), berlin)
        val fallDay = snapshot(rule, LocalDate.of(2026, 10, 25), berlin)
        assertEquals(Duration.ofHours(23).toMillis(), springDay.endExclusiveEpochMs - springDay.startEpochMs)
        assertEquals(Duration.ofHours(25).toMillis(), fallDay.endExclusiveEpochMs - fallDay.startEpochMs)
        val springActivity = activity(at(LocalDate.of(2026, 3, 29), 0, 30), SportIds.RUNNING, "band", "spring")
        val fallActivity = activity(at(LocalDate.of(2026, 10, 25), 2, 30), SportIds.RUNNING, "band", "fall")
        assertTrue(ChallengeEngine.evaluate(springDay, ChallengeData(listOf(springActivity)), springDay.endExclusiveEpochMs).goals.single().satisfied)
        assertTrue(ChallengeEngine.evaluate(fallDay, ChallengeData(listOf(fallActivity)), fallDay.endExclusiveEpochMs).goals.single().satisfied)
    }

    @Test
    fun activeCaloriesChallengeUsesDailyCounterOnlyAndRejectsActivityFiltersOrMinimums() {
        val withSport = ChallengeRule(
            ruleId = "kcal-sport",
            category = "Test",
            title = "Aktivkalorien mit Sportfilter",
            description = "test",
            period = PeriodSpec.week(),
            goals = listOf(GoalSpec("kcal", GoalKind.ACTIVE_CALORIES_KCAL, 500.0, sports = setOf(SportIds.RUNNING))),
        )
        assertTrue(validator.validate(withSport).any { it.contains("daily counter") })
        val withMinimum = ChallengeRule(
            ruleId = "kcal-min",
            category = "Test",
            title = "Aktivkalorien mit Mindestdauer",
            description = "test",
            period = PeriodSpec.week(),
            goals = listOf(GoalSpec("kcal", GoalKind.ACTIVE_CALORIES_KCAL, 500.0, minActivityDurationSeconds = 600.0)),
        )
        assertTrue(validator.validate(withMinimum).any { it.contains("minimum") })
        val catalogCalories = ChallengeCatalog.byNumber(73)!!.rule // 1500 aktive kcal/Woche
        assertTrue(validator.validate(catalogCalories).isEmpty())
        assertTrue(validator.capability(catalogCalories).supported)

        val dailyOnly = ChallengeRuleValidator(
            CapabilityCatalog(
                supportedSports = emptySet(),
                supportedMetrics = setOf(MetricCapability.ACTIVITY_CALORIES),
            )
        )
        assertTrue(validator.capability(catalogCalories).supported)
        assertTrue(dailyOnly.capability(catalogCalories).supported)
    }
}
