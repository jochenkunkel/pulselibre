package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class RetentionProofTest {
    private val zone=ZoneId.of("Europe/Berlin")
    private val day=java.time.LocalDate.of(2026,10,25)
    private val start=day.atStartOfDay(zone).toInstant()
    private val end=day.plusDays(1).atStartOfDay(zone).toInstant()
    private val now=end.plusSeconds(5*86400)
    private val samples=listOf(RetentionSample("a",start.plusSeconds(7200),70.0,RetentionSample.Ownership.MONITORING,true),
        RetentionSample("b",start.plusSeconds(10800),80.0,RetentionSample.Ownership.MONITORING,true))
    private val policies=AggregationPolicy.defaults()
    private val stored=Resolution.entries.associateWith { tier ->
        AggregationEngine.aggregate(samples.map { Sample(it.time,it.value) },tier,zone,end)
    }
    private fun prove(rows: List<RetentionSample> = samples, buckets: Map<Resolution,List<Bucket>> = stored,
                      policy: Map<Resolution,Retention> = policies, cutoff: Instant = end) =
        RetentionProof.verify(rows,start,end,now,zone,cutoff,policy,buckets)

    @Test fun exactCompletedLocalDayIsEligible() {
        assertEquals(25*3600L,end.epochSecond-start.epochSecond)
        assertEquals(setOf("a","b"),prove().identities)
    }

    @Test fun missingFineCoverageOrDisabledPermanentTierBlocksDeletion() {
        assertEquals(RetentionProof.Blocker.MISSING_REPLACEMENT,prove(buckets=stored-Resolution.FIVE_MINUTES).blocker)
        assertEquals(RetentionProof.Blocker.NO_PERMANENT_TIER,prove(policy=policies+(Resolution.DAY to Retention(false,null))).blocker)
    }

    @Test fun unexpectedStaleTierBucketBlocksDeletion() {
        val extra = Bucket(start,start.plusSeconds(300),1,65.0,65.0,65.0,start.plusSeconds(1),65.0)
        val changed = stored + (Resolution.FIVE_MINUTES to (stored.getValue(Resolution.FIVE_MINUTES) + extra))
        assertEquals(RetentionProof.Blocker.MISSING_REPLACEMENT,prove(buckets=changed).blocker)
        val disabled = policies + (Resolution.FIVE_MINUTES to Retention(false,policies.getValue(Resolution.FIVE_MINUTES).keepFor))
        assertEquals(RetentionProof.Blocker.MISSING_REPLACEMENT,prove(policy=disabled).blocker)
    }

    @Test fun protectedUnknownDuplicateAndIncompleteRowsFailClosed() {
        assertEquals(RetentionProof.Blocker.PROTECTED,prove(rows=listOf(samples[0].copy(ownership=RetentionSample.Ownership.ACTIVITY),samples[1])).blocker)
        assertEquals(RetentionProof.Blocker.UNPROVEN_ORIGIN,prove(rows=listOf(samples[0].copy(provenanceVerified=false),samples[1])).blocker)
        assertEquals(RetentionProof.Blocker.DUPLICATE_IDENTITY,prove(rows=listOf(samples[0],samples[1].copy(identity="a"))).blocker)
        assertEquals(RetentionProof.Blocker.NOT_EXPIRED,prove(cutoff=end.minusSeconds(1)).blocker)
    }

    @Test fun alreadyExpiredTierDoesNotNeedReplacementButStaleRowsStillBlock() {
        val nowInsideChildWindow = end.plusSeconds(8 * 86400)
        val expiredFiveMinutePolicy = policies + (Resolution.FIVE_MINUTES to Retention(true, java.time.Duration.ofDays(7)))
        val expiredFiveMinuteRows = stored - Resolution.FIVE_MINUTES
        val eligible = RetentionProof.verify(samples,start,end,nowInsideChildWindow,zone,end,
            expiredFiveMinutePolicy,expiredFiveMinuteRows)
        assertTrue(eligible.eligible)
        assertEquals(setOf("a","b"),eligible.identities)

        val stale = stored.filterKeys { it != Resolution.FIVE_MINUTES && it != Resolution.FIFTEEN_MINUTES }
        val staleResult = RetentionProof.verify(samples,start,end,nowInsideChildWindow,zone,end,
            expiredFiveMinutePolicy,stale)
        assertEquals(RetentionProof.Blocker.MISSING_REPLACEMENT,staleResult.blocker)
    }
}
