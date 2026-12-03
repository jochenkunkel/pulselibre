package de.pulselibre.datenaggregation

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplacementProofTest {
    private val start = Instant.parse("2026-11-01T10:00:00Z")
    private val firstChild = Bucket(start, start.plusSeconds(300), 1, 70.0, 70.0, 70.0,
        start.plusSeconds(10), 70.0, start.plusSeconds(10))
    private val secondChild = Bucket(start.plusSeconds(300), start.plusSeconds(600), 1, 80.0, 80.0, 80.0,
        start.plusSeconds(310), 80.0, start.plusSeconds(310))
    private val hourlyParent = Bucket(start, start.plusSeconds(3600), 2, 150.0, 70.0, 80.0,
        start.plusSeconds(310), 80.0, start.plusSeconds(10))
    private val candidates = listOf(ReplacementCandidate(Resolution.HOUR, hourlyParent,
        listOf(firstChild, secondChild)))
    private val policy = AggregationPolicy.defaults()
    private val now = start.plus(Duration.ofDays(20))

    @Test fun expiredChildrenWithExactParentReplacementAreEligible() {
        val result = ReplacementProof.verifyExpiredChildren(Resolution.FIVE_MINUTES, firstChild,
            now, policy, candidates)
        assertTrue(result.eligible)
        assertEquals(listOf(firstChild, secondChild), result.children)
    }

    @Test fun missingChildOrIncompleteStatisticsBlockDeletion() {
        val missing = ReplacementCandidate(Resolution.HOUR, hourlyParent, listOf(secondChild))
        assertEquals(ReplacementProof.Blocker.INCOMPLETE_COVERAGE,
            ReplacementProof.verifyExpiredChildren(Resolution.FIVE_MINUTES, firstChild, now, policy,
                listOf(missing)).blocker)
        val altered = secondChild.copy(sum = 81.0)
        val incomplete = ReplacementCandidate(Resolution.HOUR, hourlyParent, listOf(firstChild, altered))
        assertEquals(ReplacementProof.Blocker.INCOMPLETE_COVERAGE,
            ReplacementProof.verifyExpiredChildren(Resolution.FIVE_MINUTES, firstChild, now, policy,
                listOf(incomplete)).blocker)
    }

    @Test fun childMustBeExpiredAndParentMustOutliveIt() {
        val recent = ReplacementProof.verifyExpiredChildren(Resolution.FIVE_MINUTES, firstChild,
            start.plus(Duration.ofDays(5)), policy, candidates)
        assertEquals(ReplacementProof.Blocker.CHILD_NOT_EXPIRED, recent.blocker)

        val shortLived = policy + (Resolution.HOUR to Retention(true, Duration.ofDays(5))) +
            (Resolution.FIFTEEN_MINUTES to Retention(false, Duration.ofDays(15))) +
            (Resolution.THREE_HOURS to Retention(false, Duration.ofDays(365))) +
            (Resolution.DAY to Retention(false, null))
        val noReplacement = ReplacementProof.verifyExpiredChildren(Resolution.FIVE_MINUTES, firstChild,
            now, shortLived, candidates)
        assertEquals(ReplacementProof.Blocker.NO_LONGER_LIVED_TIER, noReplacement.blocker)
    }

    @Test fun overlappingChildrenAreRejected() {
        val overlapping = secondChild.copy(start = start.plusSeconds(240))
        val invalid = ReplacementCandidate(Resolution.HOUR, hourlyParent,
            listOf(firstChild, overlapping))
        val result = ReplacementProof.verifyExpiredChildren(Resolution.FIVE_MINUTES, firstChild,
            now, policy, listOf(invalid))
        assertEquals(ReplacementProof.Blocker.INCOMPLETE_COVERAGE, result.blocker)
        assertFalse(result.eligible)
    }
}
