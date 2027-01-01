package de.pulselibre

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Dynamic JVM contract tests for the bounded volatile AP17.9 reference tracker. */
class RecorderPersistenceReferenceTrackerTest {
    private var now = 1_000L
    private val tracker = RecorderPersistenceReferenceTracker

    @Before fun setUp() {
        now = 1_000L
        tracker.resetForTest { now }
    }

    @After fun tearDown() {
        tracker.resetForTest()
    }

    private fun confirm(key: Long, line: String) {
        val persisted = tracker.withTaskReference(key) {
            tracker.markWriting(key)
            tracker.onPersistedLine(line)
            true
        }
        assertTrue(persisted)
        tracker.completeTask(key, LiveWriteTaskResult.PERSISTED)
    }

    @Test fun disabledByDefaultAcceptsNoTasksAndUnknownsMissingReferences() {
        assertFalse(tracker.isEnabled)
        assertNull(tracker.beginTask("gen-a", "reading"))
        assertTrue(tracker.views().isEmpty())
        val resolved = tracker.resolveReference(1)
        assertNull(resolved.lineSha256)
        assertEquals("diagnostics_disabled", resolved.unknownReason)
    }

    @Test fun validReferenceExistsOnlyAfterConfirmedPersistedWithExactLineKey() {
        tracker.enable()
        val id = requireNotNull(tracker.beginTask("gen-a", "reading"))
        var view = tracker.views().single()
        assertEquals(RecorderPersistenceReferenceState.SELECTED, view.state)
        assertFalse(view.hasValidReference)
        assertNull(tracker.resolveReference(id).lineSha256)

        tracker.markAdmitted(id)
        tracker.markWriting(id)
        val line = """{"schema":1,"type":"reading","received_at_utc":"2027-01-01T12:00:00Z","service":6,"bpm":70}"""
        val expectedKey = EventPersistenceIdentity.lineSha256(line)
        tracker.withTaskReference(id) {
            tracker.onPersistedLine(line)
            assertNull("captured key is not valid before queue outcome", tracker.resolveReference(id).lineSha256)
        }
        view = tracker.views().single()
        assertEquals(RecorderPersistenceReferenceState.WRITING, view.state)
        assertFalse(view.hasValidReference)
        tracker.completeTask(id, LiveWriteTaskResult.PERSISTED)
        view = tracker.views().single()
        assertEquals(RecorderPersistenceReferenceState.CONFIRMED, view.state)
        assertTrue(view.hasValidReference)
        assertEquals(expectedKey, tracker.resolveReference(id).lineSha256)
        assertFalse("UI projection must never contain the raw line hash", view.toString().contains(expectedKey))
        tracker.recordLookupResult(id, EventPersistenceResult(EventPersistenceStatus.FOUND, "matched"))
        val formatted = EventPersistenceDiagnosticsFormat.text(tracker.views().single().lastLookup!!)
        assertTrue(formatted.contains("GEFUNDEN"))
        assertFalse(formatted.contains(expectedKey))
        assertEquals(1, tracker.views().single().lastLookup?.status?.let { 1 } ?: 0)
    }

    @Test fun admissionRejectionFailureDuplicateAndPersistedWithoutCapturedKeyNeverCreateValidReference() {
        tracker.enable()
        val rejected = requireNotNull(tracker.beginTask("gen-a", "reading"))
        tracker.markAdmissionRejected(rejected, "QUEUE_FULL")
        assertEquals(RecorderPersistenceReferenceState.REJECTED, tracker.views().single { it.referenceId == rejected }.state)
        assertEquals("reference_not_confirmed", tracker.resolveReference(rejected).unknownReason)

        val notPersisted = requireNotNull(tracker.beginTask("gen-a", "reading"))
        tracker.markAdmitted(notPersisted)
        tracker.markWriting(notPersisted)
        tracker.completeTask(notPersisted, LiveWriteTaskResult.NOT_PERSISTED, "store_returned_false")
        val rejectedView = tracker.views().single { it.referenceId == notPersisted }
        assertEquals(RecorderPersistenceReferenceState.FAILED, rejectedView.state)
        assertEquals("store_returned_false", rejectedView.reasonCode)
        assertFalse(rejectedView.hasValidReference)
        assertNull(tracker.resolveReference(notPersisted).lineSha256)

        val noKey = requireNotNull(tracker.beginTask("gen-a", "event"))
        tracker.completeTask(noKey, LiveWriteTaskResult.PERSISTED)
        val noKeyView = tracker.views().single { it.referenceId == noKey }
        assertEquals(RecorderPersistenceReferenceState.FAILED, noKeyView.state)
        assertEquals("reference_not_captured", noKeyView.reasonCode)
        assertNull(tracker.resolveReference(noKey).lineSha256)

        val executorRejected = requireNotNull(tracker.beginTask("gen-a", "reading"))
        tracker.completeTask(executorRejected, LiveWriteTaskResult.REJECTED)
        assertEquals(RecorderPersistenceReferenceState.REJECTED,
            tracker.views().single { it.referenceId == executorRejected }.state)
    }

    @Test fun multipleConcurrentTasksStayDistinctAndDelayedOldGenerationCannotTouchNewTasks() {
        tracker.enable()
        val id1 = requireNotNull(tracker.beginTask("gen-1", "reading"))
        val id2 = requireNotNull(tracker.beginTask("gen-1", "reading"))
        assertTrue(id1 != id2)
        val line1 = """{"schema":1,"type":"reading","received_at_utc":"2027-01-01T12:00:01Z","bpm":71}"""
        val line2 = """{"schema":1,"type":"reading","received_at_utc":"2027-01-01T12:00:02Z","bpm":71}""" // similar value, distinct exact line
        val key1 = EventPersistenceIdentity.lineSha256(line1)
        val key2 = EventPersistenceIdentity.lineSha256(line2)
        tracker.withTaskReference(id1) { tracker.markWriting(id1); tracker.onPersistedLine(line1); true }
        tracker.withTaskReference(id2) { tracker.markWriting(id2); tracker.onPersistedLine(line2); true }
        tracker.completeTask(id2, LiveWriteTaskResult.PERSISTED)
        tracker.completeTask(id1, LiveWriteTaskResult.PERSISTED)
        assertEquals(key1, tracker.resolveReference(id1).lineSha256)
        assertEquals(key2, tracker.resolveReference(id2).lineSha256)
        assertTrue(key1 != key2)

        val oldPending = requireNotNull(tracker.beginTask("gen-1", "reading"))
        tracker.onGenerationStarted("gen-2")
        val expired = tracker.views().single { it.referenceId == oldPending }
        assertEquals(RecorderPersistenceReferenceState.EXPIRED, expired.state)
        assertEquals("generation_changed", expired.reasonCode)
        tracker.withTaskReference(oldPending) { tracker.onPersistedLine("late-old-line"); true }
        tracker.completeTask(oldPending, LiveWriteTaskResult.PERSISTED)
        assertNull("late old-generation callback must not create a reference", tracker.resolveReference(oldPending).lineSha256)
        assertEquals("generation_changed", tracker.resolveReference(oldPending).unknownReason)
        val newId = requireNotNull(tracker.beginTask("gen-2", "reading"))
        confirm(newId, """{"schema":1,"type":"reading","bpm":72}""")
        assertNotNull(tracker.resolveReference(newId).lineSha256)
        assertNull(tracker.resolveReference(oldPending).lineSha256)
        assertEquals("old generation reference id remains expired", RecorderPersistenceReferenceState.EXPIRED,
            tracker.views().single { it.referenceId == oldPending }.state)
    }

    @Test fun capacityIsFixedEvictsOldestAndNeverGrowsPastLimit() {
        tracker.enable()
        val ids = (1..RecorderPersistenceReferenceTracker.MAX_REFERENCES).map {
            val id = requireNotNull(tracker.beginTask("gen-cap", "reading"))
            confirm(id, """{"schema":1,"type":"reading","n":$it}""")
            id
        }
        assertEquals(RecorderPersistenceReferenceTracker.MAX_REFERENCES, tracker.views().size)
        val oldest = ids.first()
        assertNotNull(tracker.resolveReference(oldest).lineSha256)
        val overflow = requireNotNull(tracker.beginTask("gen-cap", "reading"))
        confirm(overflow, """{"schema":1,"type":"reading","n":"overflow"}""")
        assertEquals(RecorderPersistenceReferenceTracker.MAX_REFERENCES, tracker.views().size)
        assertNull("evicted old reference is UNKNOWN", tracker.resolveReference(oldest).lineSha256)
        assertEquals("reference_missing", tracker.resolveReference(oldest).unknownReason)
        assertNotNull(tracker.resolveReference(overflow).lineSha256)

        // If all slots are pending, a new selection is refused instead of exceeding capacity.
        tracker.enable()
        repeat(RecorderPersistenceReferenceTracker.MAX_REFERENCES) {
            assertNotNull(tracker.beginTask("gen-pending", "reading"))
        }
        assertNull(tracker.beginTask("gen-pending", "reading"))
        assertEquals(RecorderPersistenceReferenceTracker.MAX_REFERENCES, tracker.views().size)
    }

    @Test fun expiryResetDisableAndSimulatedProcessRestartMakeOldReferencesUnknown() {
        tracker.enable()
        val id = requireNotNull(tracker.beginTask("gen-exp", "reading"))
        confirm(id, """{"schema":1,"type":"reading","expiry":1}""")
        now += RecorderPersistenceReferenceTracker.REFERENCE_TTL_MS - 1
        assertNotNull(tracker.resolveReference(id).lineSha256)
        now += 1
        assertNull(tracker.resolveReference(id).lineSha256)
        assertEquals("reference_expired", tracker.resolveReference(id).unknownReason)
        assertEquals(RecorderPersistenceReferenceState.EXPIRED,
            tracker.views().single { it.referenceId == id }.state)
        assertFalse(tracker.views().single { it.referenceId == id }.hasValidReference)

        val pending = requireNotNull(tracker.beginTask("gen-exp", "event"))
        now += RecorderPersistenceReferenceTracker.REFERENCE_TTL_MS
        assertEquals("selection_expired", tracker.resolveReference(pending).unknownReason)

        tracker.enable()
        val cleared = requireNotNull(tracker.beginTask("gen-cleared", "reading"))
        confirm(cleared, """{"schema":1,"type":"reading","cleared":1}""")
        tracker.disable()
        assertEquals("diagnostics_disabled", tracker.resolveReference(cleared).unknownReason)
        tracker.enable()
        assertEquals("reference_missing", tracker.resolveReference(cleared).unknownReason)
        assertTrue(tracker.views().isEmpty())
        val newIdAfterReset = requireNotNull(tracker.beginTask("gen-cleared", "reading"))
        assertTrue("reference ids must never be reused across disable/re-enable", newIdAfterReset != cleared)
        tracker.withTaskReference(cleared) {
            tracker.onPersistedLine("""{"schema":1,"type":"reading","old":1}""")
            true
        }
        tracker.completeTask(cleared, LiveWriteTaskResult.PERSISTED)
        assertNull("stale old callback must not create a valid reference", tracker.resolveReference(cleared).lineSha256)
        assertNull("stale old callback must not bind a key to the new entry", tracker.resolveReference(newIdAfterReset).lineSha256)
        assertEquals(RecorderPersistenceReferenceState.SELECTED,
            tracker.views().single { it.referenceId == newIdAfterReset }.state)

        val beforeRestart = requireNotNull(tracker.beginTask("gen-restart", "reading"))
        confirm(beforeRestart, """{"schema":1,"type":"reading","restart":1}""")
        // Simulated process restart: volatile state is discarded, no persistence/recovery is invented.
        tracker.resetForTest { now }
        tracker.enable()
        assertEquals("reference_missing", tracker.resolveReference(beforeRestart).unknownReason)
    }

    @Suppress("DEPRECATION")
    @Test fun disabledAndEnabledTrackerOverheadStaysBounded() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val threadId = Thread.currentThread().id
        tracker.resetForTest { now }
        // warmup
        repeat(1_000) {
            assertNull(tracker.beginTask("warm", "reading"))
            assertTrue(tracker.withTaskReference(null) { true })
        }
        val disabledAllocBefore = bean.getThreadAllocatedBytes(threadId)
        val disabledStart = System.nanoTime()
        repeat(50_000) {
            assertNull(tracker.beginTask("warm", "reading"))
            assertTrue(tracker.withTaskReference(null) { true })
        }
        val disabledAlloc = bean.getThreadAllocatedBytes(threadId) - disabledAllocBefore
        val disabledNs = System.nanoTime() - disabledStart

        tracker.enable()
        repeat(1_000) {
            val id = tracker.beginTask("warm-on", "reading") ?: return@repeat
            confirm(id, """{"schema":1,"type":"reading","warm":$it}""")
        }
        val enabledAllocBefore = bean.getThreadAllocatedBytes(threadId)
        val enabledStart = System.nanoTime()
        repeat(50_000) {
            val id = tracker.beginTask("gen-overhead", "reading") ?: error("capacity eviction failed")
            confirm(id, """{"schema":1,"type":"reading","i":$it}""")
        }
        val enabledAlloc = bean.getThreadAllocatedBytes(threadId) - enabledAllocBefore
        val enabledNs = System.nanoTime() - enabledStart
        println(
            "RECORDER_PERSISTENCE_TRACKER_OVERHEAD disabled_50k_alloc=${disabledAlloc}B " +
                "disabled_50k_ms=${disabledNs / 1_000_000} enabled_50k_alloc=${enabledAlloc}B " +
                "enabled_50k_ms=${enabledNs / 1_000_000}"
        )
        assertTrue("disabled tracker must stay cheap (alloc=$disabledAlloc B, elapsed=${disabledNs / 1_000_000} ms)",
            disabledAlloc < 1_000_000L && disabledNs < 1_000_000_000L)
        assertTrue("enabled tracker must stay bounded (alloc=$enabledAlloc B, elapsed=${enabledNs / 1_000_000} ms)",
            enabledAlloc < 100_000_000L && enabledNs < 5_000_000_000L)
    }
}
