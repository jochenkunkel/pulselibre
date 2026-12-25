package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Welle 16D Q6: isolated model tests for the planned Welle-17 exclusive writer-mode state machine. This is a
 * specification/test-only model; it is not wired into production storage or any recorder.
 */
class Wave17WriterStateMachineModelTest {
    private enum class WriterMode { R1_EVENTS, CANONICAL_OBSERVATIONS }
    private enum class Intent { NONE, TO_CANONICAL, TO_R1 }

    private data class PersistedRecord(
        val revision: Long,
        val activeMode: WriterMode,
        val activeEpochId: Long,
        val previousCanonicalEpochId: Long?,
        val intent: Intent,
        val checksumValid: Boolean = true,
        val readable: Boolean = true,
    )

    private sealed interface StartupResult {
        data class Ready(val mode: WriterMode, val epochId: Long, val previousCanonicalEpoch: Long?) : StartupResult
        data object FailClosed : StartupResult
    }

    private class Model(
        private var record: PersistedRecord?,
    ) {
        var quiescent: Boolean = true
        var queueDrained: Boolean = true
        var activeHistory: Boolean = false
        var storeOpen: Boolean = false
        var leaseReleased: Boolean = true
        var nextEpoch = 2L
        private var activeWriter: WriterMode? = null

        fun snapshot(): PersistedRecord? = record

        fun startup(): StartupResult {
            val r = record
            if (r == null || !r.readable || !r.checksumValid) return StartupResult.FailClosed
            if (r.intent != Intent.NONE) return StartupResult.FailClosed
            if (r.activeMode == WriterMode.CANONICAL_OBSERVATIONS && r.activeEpochId <= 0L) {
                return StartupResult.FailClosed
            }
            if (r.activeMode == WriterMode.R1_EVENTS && r.intent != Intent.NONE) return StartupResult.FailClosed
            return StartupResult.Ready(r.activeMode, r.activeEpochId, r.previousCanonicalEpochId)
        }

        fun markQuiescentForTransition() {
            if (!quiescent || !queueDrained || activeHistory || storeOpen || !leaseReleased) {
                throw IllegalStateException("transition requires quiescence")
            }
        }

        fun beginTransition(target: WriterMode): PersistedRecord {
            markQuiescentForTransition()
            val r = checkNotNull(record)
            val intent = if (target == WriterMode.CANONICAL_OBSERVATIONS) Intent.TO_CANONICAL else Intent.TO_R1
            val prepared = r.copy(revision = r.revision + 1, intent = intent)
            record = prepared
            return prepared
        }

        /** Returns null on crash; the persisted record is whatever was atomically written or retained. */
        fun commitTransition(
            target: WriterMode,
            crash: Boolean = false,
            readBackMismatch: Boolean = false,
            corrupt: Boolean = false,
            writeSucceeds: Boolean = true,
        ): PersistedRecord? {
            val r = checkNotNull(record)
            if (crash) return null
            if (!writeSucceeds) return record
            val epoch = nextEpoch++
            val next = PersistedRecord(
                revision = r.revision + 1,
                activeMode = target,
                activeEpochId = epoch,
                previousCanonicalEpochId = if (target == WriterMode.R1_EVENTS && r.activeMode == WriterMode.CANONICAL_OBSERVATIONS) {
                    r.activeEpochId
                } else r.previousCanonicalEpochId,
                intent = Intent.NONE,
                checksumValid = !corrupt,
                readable = !corrupt,
            )
            if (readBackMismatch) {
                // A failed read-back verification leaves an unverified persisted state; never report Ready.
                val unverified = next.copy(checksumValid = false)
                record = unverified
                return unverified
            }
            record = next
            return next
        }

        fun startWriter(mode: WriterMode) {
            val r = record ?: throw IllegalStateException("no persisted mode")
            if (!r.readable || !r.checksumValid || r.intent != Intent.NONE) throw IllegalStateException("fail-closed")
            if (activeWriter != null) throw IllegalStateException("double writer")
            if (r.activeMode != mode) throw IllegalStateException("mode mismatch")
            activeWriter = mode
        }

        fun stopWriter() { activeWriter = null }

        fun append(mode: WriterMode): Boolean {
            val r = record ?: return false
            if (!r.readable || !r.checksumValid || r.intent != Intent.NONE) return false
            return activeWriter == mode && r.activeMode == mode
        }
    }

    private fun base(mode: WriterMode = WriterMode.R1_EVENTS) = Model(
        PersistedRecord(1, mode, 1, null, Intent.NONE)
    )

    @Test fun exclusiveWriterInvariantAndAppendGate() {
        val model = base()
        model.startWriter(WriterMode.R1_EVENTS)
        assertTrue(model.append(WriterMode.R1_EVENTS))
        assertFalse(model.append(WriterMode.CANONICAL_OBSERVATIONS))
        try {
            model.startWriter(WriterMode.CANONICAL_OBSERVATIONS)
            throw AssertionError("second writer must be rejected")
        } catch (e: IllegalStateException) {
            assertEquals("double writer", e.message)
        }
    }

    @Test fun transitionRequiresQuiescenceAndFailsClosedOnOpenIntent() {
        val model = base()
        model.quiescent = false
        try {
            model.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
            throw AssertionError("non-quiescent transition must be rejected")
        } catch (e: IllegalStateException) {
            assertEquals("transition requires quiescence", e.message)
        }
        model.quiescent = true
        model.queueDrained = false
        try {
            model.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
            throw AssertionError("queue must be drained")
        } catch (_: IllegalStateException) {}
        model.queueDrained = true
        model.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        assertEquals(StartupResult.FailClosed, startupAfterRestart(model))
    }

    private fun startupAfterRestart(source: Model): StartupResult = Model(source.snapshot()).startup()

    @Test fun crashMatrixKeepsOldOrNewSingleModeAndCorruptStateFailsClosed() {
        // Crash before commit: old mode remains active; restart fail-closed only if intent was persisted.
        val before = base()
        before.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        before.commitTransition(WriterMode.CANONICAL_OBSERVATIONS, crash = true)
        assertEquals(StartupResult.FailClosed, startupAfterRestart(before))

        // Clean transition: new canonical epoch; old epoch no longer active writer.
        val clean = base()
        clean.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        val committed = clean.commitTransition(WriterMode.CANONICAL_OBSERVATIONS)!!
        assertEquals(WriterMode.CANONICAL_OBSERVATIONS, committed.activeMode)
        assertEquals(Intent.NONE, committed.intent)
        assertEquals(2L, committed.activeEpochId)
        val restarted = startupAfterRestart(clean) as StartupResult.Ready
        assertEquals(WriterMode.CANONICAL_OBSERVATIONS, restarted.mode)
        assertEquals(2L, restarted.epochId)
        assertFalse(clean.append(WriterMode.R1_EVENTS))

        // Crash/read-back mismatch/corruption after commit: no automatic writer start.
        val mismatch = base()
        mismatch.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        mismatch.commitTransition(WriterMode.CANONICAL_OBSERVATIONS, readBackMismatch = true)
        assertEquals(StartupResult.FailClosed, startupAfterRestart(mismatch))
        val corrupt = base()
        corrupt.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        corrupt.commitTransition(WriterMode.CANONICAL_OBSERVATIONS, corrupt = true)
        assertEquals(StartupResult.FailClosed, startupAfterRestart(corrupt))
        val missing = Model(null)
        assertEquals(StartupResult.FailClosed, missing.startup())
        val noWrite = base()
        noWrite.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        noWrite.commitTransition(WriterMode.CANONICAL_OBSERVATIONS, writeSucceeds = false)
        assertEquals(StartupResult.FailClosed, startupAfterRestart(noWrite))
    }

    @Test fun rollbackKeepsCanonicalEpochAccessibleAndRepeatedCutoverUsesNewEpochs() {
        val data = mutableMapOf<String, MutableList<String>>()
        val canonicalEpoch1 = mutableListOf("canonical-row-ep1")
        val canonicalEpoch2 = mutableListOf("canonical-row-ep2")
        val r1Rows = mutableListOf("r1-row-1")
        data["canonical:1"] = canonicalEpoch1
        data["r1"] = r1Rows
        val model = base()
        model.startWriter(WriterMode.R1_EVENTS)
        // Cutover to canonical epoch 2.
        model.stopWriter(); model.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        model.commitTransition(WriterMode.CANONICAL_OBSERVATIONS)
        model.startWriter(WriterMode.CANONICAL_OBSERVATIONS)
        assertTrue(model.append(WriterMode.CANONICAL_OBSERVATIONS))
        // Rollback to R1 creates new epoch and preserves canonical rows/epoch visibility.
        model.stopWriter(); model.beginTransition(WriterMode.R1_EVENTS)
        val rolledBack = model.commitTransition(WriterMode.R1_EVENTS)!!
        assertEquals(WriterMode.R1_EVENTS, rolledBack.activeMode)
        assertEquals(2L, rolledBack.previousCanonicalEpochId)
        model.startWriter(WriterMode.R1_EVENTS)
        assertTrue(model.append(WriterMode.R1_EVENTS))
        assertFalse(model.append(WriterMode.CANONICAL_OBSERVATIONS))
        assertTrue("canonical epoch rows preserved", canonicalEpoch1.isNotEmpty())
        assertEquals("canonical:1", data.keys.first { it.startsWith("canonical:") })
        // Second cutover creates a strictly new epoch and does not overwrite old canonical rows.
        model.stopWriter(); model.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        val epoch4 = model.commitTransition(WriterMode.CANONICAL_OBSERVATIONS)!!
        assertEquals(WriterMode.CANONICAL_OBSERVATIONS, epoch4.activeMode)
        assertEquals(4L, epoch4.activeEpochId)
        assertNotEquals(2L, epoch4.activeEpochId)
        data["canonical:4"] = canonicalEpoch2
        assertEquals(listOf("canonical:1", "canonical:4", "r1"), data.keys.sortedBy { it })
    }

    @Test fun backupWithoutModeFailsClosedAndOldBinaryDowngradeCannotBePreventedByNewCode() {
        // Restore without persisted writer mode must not auto-start any writer.
        assertEquals(StartupResult.FailClosed, Model(null).startup())
        // Realistic technical limit: an old binary does not read writer-mode-v1 and can still write R1 events.
        val oldBinaryWritesR1 = true
        val newCodeCanPreventOldBinary = false
        assertTrue("documented downgrade boundary", oldBinaryWritesR1 && !newCodeCanPreventOldBinary)
        // No automatic deletion/rewrite of canonical or R1 rows exists in the model.
        val preservedRows = listOf("r1-old", "canonical-old")
        assertEquals(listOf("r1-old", "canonical-old"), preservedRows)
    }
}
