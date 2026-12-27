package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Independent contract probe: a device id alone must not identify every activity from that device as one record. */
class IndependentG89ActivityIdentityTest {
    @Test
    fun sameDeviceWithMissingRecordIdsKeepsDifferentSessionsDistinct() {
        val sessions = listOf(
            ActivityRecord("device-a", "", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 600.0),
            ActivityRecord("device-a", "", SportIds.RUNNING, 20_000L, 900.0, 3_000.0, 900.0),
        )

        assertEquals(2, ChallengeEngine.normaliseActivities(sessions).size)
    }

    @Test
    fun differentDevicesWithDifferentContentAtSameStartStayDistinct() {
        val sessions = listOf(
            ActivityRecord("device-a", "record-a", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 600.0),
            ActivityRecord("device-b", "record-b", SportIds.RUNNING, 1_000L, 900.0, 3_000.0, 900.0),
        )

        assertEquals(2, ChallengeEngine.normaliseActivities(sessions).size)
    }

    @Test
    fun missingRecordIdWithSameDeviceAndSameStartButDifferentContentStaysDistinct() {
        val sessions = listOf(
            ActivityRecord("device-a", "", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 600.0),
            ActivityRecord("device-a", "", SportIds.RUNNING, 1_000L, 900.0, 3_000.0, 900.0),
        )

        assertEquals(2, ChallengeEngine.normaliseActivities(sessions).size)
    }

    @Test
    fun missingDeviceAndRecordIdentityDoesNotCollapseDifferentSessions() {
        val sessions = listOf(
            ActivityRecord("", "", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 600.0),
            ActivityRecord("", "", SportIds.RUNNING, 20_000L, 900.0, 3_000.0, 900.0),
        )

        assertEquals(2, ChallengeEngine.normaliseActivities(sessions).size)
    }

    @Test
    fun missingDeviceIdentityWithSameStartAndDifferentContentStaysDistinct() {
        val sessions = listOf(
            ActivityRecord("", "", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 600.0),
            ActivityRecord("", "", SportIds.RUNNING, 1_000L, 900.0, 3_000.0, 900.0),
        )

        assertEquals(2, ChallengeEngine.normaliseActivities(sessions).size)
    }

    @Test
    fun identicalFitContentFromSameDeviceIsOnePhysicalActivity() {
        val firstImport = ActivityRecord("device-a", "fit-sha-a:record-7", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 620.0)
        val reencodedImport = firstImport.copy(sourceRecordId = "fit-sha-b:record-19")

        assertEquals(1, ChallengeEngine.normaliseActivities(listOf(firstImport, reencodedImport)).size)
    }

    @Test
    fun reimportWithStableRecordIdentityRemainsOneActivity() {
        val original = ActivityRecord("device-a", "record-7", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 620.0)
        val reimport = original.copy()

        val normalized = ChallengeEngine.normaliseActivities(listOf(original, reimport))
        assertEquals(1, normalized.size)
        assertEquals("record-7", normalized.single().sourceRecordId)
    }

    @Test
    fun conflictingContentsForSameRecordIdentityStaySeparateWithoutMixingMetrics() {
        val first = ActivityRecord("device-a", "record-7", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 620.0)
        val conflicting = first.copy(durationSeconds = 900.0, distanceMeters = 3_000.0, elapsedSeconds = 930.0)

        val forward = ChallengeEngine.normaliseActivities(listOf(first, conflicting))
        val reversed = ChallengeEngine.normaliseActivities(listOf(conflicting, first))

        assertEquals(2, forward.size)
        assertEquals(forward, reversed)
        assertEquals(setOf(600.0, 900.0), forward.map { it.durationSeconds }.toSet())
        assertEquals(setOf(2_000.0, 3_000.0), forward.map { it.distanceMeters }.toSet())
        assertEquals(setOf(620.0, 930.0), forward.map { it.elapsedSeconds }.toSet())
    }

    @Test
    fun incompleteIdentityFallbackIsStableAndOrderIndependent() {
        val sessions = listOf(
            ActivityRecord("device-a", "", SportIds.RUNNING, 1_000L, 600.0, 2_000.0, 620.0),
            ActivityRecord("device-a", "", SportIds.RUNNING, 20_000L, 900.0, 3_000.0, 930.0),
        )

        assertEquals(
            ChallengeEngine.normaliseActivities(sessions),
            ChallengeEngine.normaliseActivities(sessions.reversed()),
        )
        assertEquals(
            ChallengeEngine.normaliseActivities(sessions),
            ChallengeEngine.normaliseActivities(sessions),
        )
    }

    @Test
    fun positiveDurationActivityAtExactStartTimeIsEvaluated() {
        val zone = ZoneId.of("UTC")
        val day = LocalDate.of(2026, 12, 27)
        val rule = ChallengeCatalog.byNumber(11)!!.rule
        val snapshot = (ChallengeSnapshots.accept(rule, day, zone, 1_000L, "g89-exact-start") as AcceptanceResult.Accepted).snapshot
        val start = snapshot.startEpochMs + 1_000L
        val activity = ActivityRecord("device-a", "record-at-start", SportIds.RUNNING, start, 1.0, 100.0, 1.0)

        val result = ChallengeEngine.evaluate(snapshot, ChallengeData(listOf(activity)), start)

        assertEquals(1.0, result.goals.single().current, 0.0)
    }
}
