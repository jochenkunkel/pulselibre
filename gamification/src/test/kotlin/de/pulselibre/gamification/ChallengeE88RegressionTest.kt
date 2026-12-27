package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** G8.8-E: physical activity identity across imports/sources and evaluation time boundaries. */
class ChallengeE88RegressionTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 3, 2)

    private fun at(hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun activity(
        device: String,
        record: String,
        start: Long,
        sport: Int = SportIds.RUNNING,
        moving: Double? = 1_800.0,
        elapsed: Double? = 1_800.0,
        distance: Double? = 5_000.0,
    ) = ActivityRecord(device, record, sport, start, moving, distance, elapsed)

    private fun countRule(count: Int = 1, minDuration: Double? = null) = ChallengeRule(
        ruleId = "e88-count",
        category = "Test",
        title = "Läufe zählen",
        description = "test",
        period = PeriodSpec.month(),
        goals = listOf(
            GoalSpec("runs", GoalKind.ACTIVITY_COUNT, count.toDouble(), sports = setOf(SportIds.RUNNING),
                minActivityDurationSeconds = minDuration)
        ),
    )

    private fun snapshot(rule: ChallengeRule = countRule()) =
        (ChallengeSnapshots.accept(rule, day, zone, 1_000L, rule.ruleId) as AcceptanceResult.Accepted).snapshot

    @Test fun reimportOfSameFitFileAndChangedDecoderProvenanceStayOneActivity() {
        val start = at(8)
        val original = activity("band-a", "a".repeat(64) + ":18", start, distance = null)
        val resync = original.copy(distanceMeters = 5_000.0)
        val decoderRenamed = original.copy(distanceMeters = 5_000.0)
        val eval = ChallengeEngine.evaluate(
            snapshot(countRule(2)), ChallengeData(listOf(original, resync, decoderRenamed)), at(20),
        )
        assertEquals(1.0, eval.goals.single().current, 0.0)
        assertEquals(1, eval.countedActivities)
        assertFalse(eval.goals.single().satisfied)
    }

    @Test fun overlappingReencodedFitFilesWithIdenticalContentStayOnePhysicalActivity() {
        val start = at(8)
        val fileA = activity("band-a", "a".repeat(64) + ":18", start)
        val fileB = activity("band-a", "b".repeat(64) + ":18", start)
        val eval = ChallengeEngine.evaluate(
            snapshot(countRule(2)), ChallengeData(listOf(fileA, fileB)), at(20),
        )
        assertEquals(1.0, eval.goals.single().current, 0.0)
        assertEquals(1, eval.countedActivities)
    }

    @Test fun differentDevicesOrDifferentContentAtSameStartAreDistinctActivities() {
        val start = at(8)
        val phoneLike = activity("band-b", "b".repeat(64) + ":18", start)
        val differentDistance = activity("band-a", "a".repeat(64) + ":19", start, distance = 7_000.0)
        val sameDeviceFileA = activity("band-a", "a".repeat(64) + ":18", start)
        val eval = ChallengeEngine.evaluate(
            snapshot(countRule(3)), ChallengeData(listOf(sameDeviceFileA, phoneLike, differentDistance)), at(20),
        )
        assertEquals(3.0, eval.goals.single().current, 0.0)
        assertEquals(3, eval.countedActivities)
    }

    @Test fun legacyActivitiesWithoutProvenanceStayConservativePerDeviceAndStart() {
        val start = at(8)
        val legacyDeviceA = ActivityRecord("", "", SportIds.RUNNING, start, 1_800.0, null, 1_800.0)
        val legacyDeviceB = legacyDeviceA.copy()
        val eval = ChallengeEngine.evaluate(
            snapshot(countRule(2)), ChallengeData(listOf(legacyDeviceA, legacyDeviceB)), at(20),
        )
        // Both are indistinguishable legacy rows (no device/record); never invent two separate activities.
        assertEquals(1.0, eval.goals.single().current, 0.0)
    }

    @Test fun activityStartedInPastButEndingInFutureIsNotACountedCompletedActivity() {
        val now = at(12)
        val finished = activity("band-a", "done", at(8), moving = 1_800.0, elapsed = 1_800.0)
        val running = activity("band-b", "running", at(11, 30), moving = 1_800.0, elapsed = 3_600.0)
        val rule = countRule(2)
        val beforeEnd = ChallengeEngine.evaluate(snapshot(rule), ChallengeData(listOf(finished, running)), now)
        assertEquals(1.0, beforeEnd.goals.single().current, 0.0)
        assertFalse(beforeEnd.goals.single().satisfied)
        assertFalse(beforeEnd.goals.single().hasUnknownData)
        val afterEnd = ChallengeEngine.evaluate(snapshot(rule), ChallengeData(listOf(finished, running)), at(13))
        assertEquals(2.0, afterEnd.goals.single().current, 0.0)
        assertTrue(afterEnd.goals.single().satisfied)
    }

    @Test fun activityStartingExactlyAtEvaluationIsNotCompletedYet() {
        val eval = ChallengeEngine.evaluate(
            snapshot(countRule(1)),
            ChallengeData(listOf(activity("band-a", "now", at(12), moving = 600.0, elapsed = 600.0))),
            at(12),
        )
        assertEquals(0.0, eval.goals.single().current, 0.0)
        assertFalse(eval.goals.single().satisfied)
        assertEquals(ChallengeStatus.IN_PROGRESS, eval.status)
        assertEquals(MedalTier.NONE, eval.medal)
    }

    @Test fun futureDatedActivityNeverCounts() {
        val eval = ChallengeEngine.evaluate(
            snapshot(countRule(1)),
            ChallengeData(listOf(activity("band-a", "future", at(13)))), at(12),
        )
        assertEquals(0.0, eval.goals.single().current, 0.0)
        assertEquals(0, eval.countedActivities)
    }
}
