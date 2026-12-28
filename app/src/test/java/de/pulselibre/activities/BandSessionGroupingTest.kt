package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G8.3 regression: session identity and moving duration are separate from elapsed time and total calories. */
class BandSessionGroupingTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    private fun row(device: String, metric: String, value: Double, sha: String? = null, ordinal: Int? = null, sample: String = metric) =
        BandSessionObservation(device, metric, 1_000_000L, value, sha, ordinal, sample)

    @Test
    fun distinctSourcesWithIdenticalStartStaySeparateAndKeepExplicitFields() {
        val rows = listOf(
            row("band-a", "activity_duration", 1_800.0, shaA, 18),
            row("band-a", "activity_moving_time", 1_200.0, shaA, 18),
            row("band-a", "activity_calories", 300.0, shaA, 18),
            row("band-a", "activity_sport", 1.0, shaA, 18),
            row("band-b", "activity_duration", 2_400.0, shaB, 18),
            row("band-b", "activity_moving_time", 2_000.0, shaB, 18),
            row("band-b", "activity_calories", 450.0, shaB, 18),
            row("band-b", "activity_sport", 1.0, shaB, 18),
        )
        val sessions = DatabaseActivitiesReadPort.groupBandSessions(rows, emptyList())
        assertEquals(2, sessions.size)
        assertEquals(setOf("band-a", "band-b"), sessions.map { it.sourceDeviceId }.toSet())
        assertNotEquals(sessions[0].sessionKey, sessions[1].sessionKey)
        assertEquals(setOf("$shaA:18", "$shaB:18"), sessions.map { it.sourceRecordId }.toSet())
        assertEquals(setOf(1_200.0, 2_000.0), sessions.map { it.movingSeconds }.toSet())
        assertEquals(setOf(1_800.0, 2_400.0), sessions.map { it.durationSeconds }.toSet())
        assertEquals(setOf(300.0, 450.0), sessions.map { it.calories }.toSet())
        // ActivityTab identity keys must differ even though the start timestamp and sport are identical.
        val entries = ActivityCatalog.merge(sessions, emptyList(), 3_000_000L)
        assertEquals(2, entries.size)
        assertNotEquals(entries[0].key, entries[1].key)
    }

    @Test
    fun duplicateFieldsOfOneProvenanceSessionStayOneSession() {
        val rows = listOf(
            row("band", "activity_duration", 1_800.0, shaA, 18, sample = "s1"),
            row("band", "activity_duration", 1_800.0, shaA, 18, sample = "s1"),
            row("band", "activity_calories", 300.0, shaA, 18, sample = "s2"),
        )
        val sessions = DatabaseActivitiesReadPort.groupBandSessions(rows, emptyList())
        assertEquals(1, sessions.size)
        assertEquals("$shaA:18", sessions.single().sourceRecordId)
        assertNull("missing moving time is null, never elapsed", sessions.single().movingSeconds)
    }

    @Test
    fun legacyRowsWithoutProvenanceFallBackToDeviceAndStart() {
        val rows = listOf(
            row("band-a", "activity_duration", 1_000.0),
            row("band-b", "activity_duration", 2_000.0),
        )
        val sessions = DatabaseActivitiesReadPort.groupBandSessions(rows, emptyList())
        assertEquals(2, sessions.size)
        assertEquals(setOf("band-a", "band-b"), sessions.map { it.sourceDeviceId }.toSet())
        assertTrue(sessions.all { it.movingSeconds == null })
        assertEquals(setOf("legacy:1000000"), sessions.map { it.sourceRecordId }.toSet())
    }

    @Test
    fun missingMovingTimeNeverFallsBackToElapsedOrTimer() {
        val rows = listOf(
            row("band", "activity_duration", 5_400.0, shaA, 18),
            row("band", "activity_timer_time", 3_600.0, shaA, 18),
            row("band", "activity_calories", 500.0, shaA, 18),
        )
        val session = DatabaseActivitiesReadPort.groupBandSessions(rows, emptyList()).single()
        assertEquals(5_400.0, session.durationSeconds, 0.0)
        assertEquals(3_600.0, session.timerSeconds!!, 0.0)
        assertNull(session.movingSeconds)
        assertEquals(500.0, session.calories!!, 0.0)
    }

    @Test
    fun legacyRowsSameDeviceAndStartStayOneSessionButDifferentDevicesStaySeparate() {
        val rows = listOf(
            row("band-a", "activity_duration", 1_000.0),
            row("band-a", "activity_duration", 1_000.0),
            row("band-b", "activity_duration", 2_000.0),
        )
        val sessions = DatabaseActivitiesReadPort.groupBandSessions(rows, emptyList())
        assertEquals(2, sessions.size)
        assertEquals(setOf("band-a", "band-b"), sessions.map { it.sourceDeviceId }.toSet())
        assertEquals("legacy:1000000", sessions.first { it.sourceDeviceId == "band-a" }.sourceRecordId)
    }
}
