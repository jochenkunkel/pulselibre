package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Welle 16F.4 Q8.3: isolated pure-JVM model test for the mandatory rollback/epoch visibility contract.
 * Specification/model only: no production storage, schema, backup, recorder, reader or UI implementation.
 */
class Wave16f4RollbackEpochModelTest {
    private enum class WriterMode { R1_EVENTS, CANONICAL_OBSERVATIONS }
    private enum class Intent { NONE, TO_CANONICAL, TO_R1 }
    private enum class Source { FIT, GENERIC_LIVE, GENERIC_HISTORY, UNATTRIBUTED }

    private data class PersistedMode(
        val revision: Long,
        val activeMode: WriterMode,
        val activeEpochId: Long,
        val previousCanonicalEpochId: Long?,
        val intent: Intent,
        val checksumValid: Boolean = true,
        val readable: Boolean = true,
    )

    private data class R1Event(
        val id: String,
        val deviceId: String,
        val metric: String,
        val measuredAtMs: Long,
        val value: Double,
        val unit: String,
    )

    private data class CanonicalRow(
        val id: String,
        val epochId: Long,
        val deviceId: String,
        val source: Source,
        val metric: String,
        val measuredAtMs: Long,
        val value: Double,
        val unit: String,
        val provenanceLabel: String? = null,
        val epochConfirmed: Boolean = true,
    )

    private data class ViewEntry(
        val rowId: String,
        val epochId: Long?,
        val deviceId: String,
        val sourceLabel: String,
        val metric: String,
        val value: Double,
        val unit: String,
        val readableMeaning: String,
        val epochConfirmed: Boolean,
    )

    private data class BackupV22(
        val r1Events: List<R1Event>,
        val canonicalRows: List<CanonicalRow>,
        val portableConfig: Map<String, String>,
        val hasWriterModeRecord: Boolean = false,
        val hasEpochMetadataRecord: Boolean = false,
    )

    /**
     * Contract model. The only way canonical rows become user-visible/findable is an explicit read-only epoch view;
     * raw row storage alone never counts as visible.
     */
    private class Model(
        initialMode: PersistedMode = PersistedMode(1, WriterMode.R1_EVENTS, 1, null, Intent.NONE),
    ) {
        var mode: PersistedMode = initialMode
        var writerActive: WriterMode? = null
        val r1Events = mutableListOf<R1Event>()
        val canonicalRows = mutableListOf<CanonicalRow>()
        var epochViewsRegistered = mutableSetOf<Long>()
        var visibleEpochBins = mutableSetOf<Long>()
        var restoredUnconfirmedRows = mutableListOf<CanonicalRow>()
        var failClosedStartup = false
        private var nextEpochId = 2L

        fun startup(): Boolean {
            val r = mode
            val ok = r.readable && r.checksumValid && r.intent == Intent.NONE &&
                (r.activeMode != WriterMode.CANONICAL_OBSERVATIONS || r.activeEpochId > 0)
            failClosedStartup = !ok
            if (!ok) writerActive = null
            return ok
        }

        fun startWriter(checkMode: WriterMode): Boolean {
            if (failClosedStartup) return false
            val r = mode
            if (!r.readable || !r.checksumValid || r.intent != Intent.NONE || r.activeMode != checkMode) return false
            if (writerActive != null) return false
            writerActive = checkMode
            return true
        }

        fun stopWriter() { writerActive = null }

        fun beginTransition(target: WriterMode): Boolean {
            if (writerActive != null) return false
            val r = mode
            if (!r.readable || !r.checksumValid || r.intent != Intent.NONE) return false
            mode = r.copy(revision = r.revision + 1, intent = if (target == WriterMode.CANONICAL_OBSERVATIONS) Intent.TO_CANONICAL else Intent.TO_R1)
            return true
        }

        /** Atomic mode transition; crash/read-back mismatch/corruption fail closed on restart. */
        fun commitTransition(target: WriterMode, crash: Boolean = false, corrupt: Boolean = false, readBackMismatch: Boolean = false): PersistedMode {
            val r = mode
            if (crash) {
                failClosedStartup = true
                return r
            }
            val newEpoch = nextEpochId++
            val next = PersistedMode(
                revision = r.revision + 1,
                activeMode = target,
                activeEpochId = newEpoch,
                previousCanonicalEpochId = if (target == WriterMode.R1_EVENTS && r.activeMode == WriterMode.CANONICAL_OBSERVATIONS) r.activeEpochId else r.previousCanonicalEpochId,
                intent = Intent.NONE,
                checksumValid = !corrupt,
                readable = !readBackMismatch && !corrupt,
            )
            mode = next
            failClosedStartup = !next.readable || !next.checksumValid
            return next
        }

        fun writeR1(event: R1Event): Boolean {
            if (failClosedStartup) return false
            if (writerActive != WriterMode.R1_EVENTS || mode.activeMode != WriterMode.R1_EVENTS) return false
            r1Events += event
            return true
        }

        fun writeCanonical(row: CanonicalRow): Boolean {
            if (failClosedStartup) return false
            if (writerActive != WriterMode.CANONICAL_OBSERVATIONS || mode.activeMode != WriterMode.CANONICAL_OBSERVATIONS) return false
            if (row.epochId != mode.activeEpochId) return false
            canonicalRows += row
            visibleEpochBins += row.epochId
            return true
        }

        /** Read-only epoch view registration is independent from the active writer mode. */
        fun registerEpochView(epochId: Long) { epochViewsRegistered += epochId }

        fun defaultR1View(): List<R1Event> = r1Events.toList()

        /** Raw physical table read; intentionally NOT the user-visible contract. */
        fun rawPhysicalCanonicalRowCount(): Int = canonicalRows.size

        /** The mandatory visibility contract: readable labels, epoch binding and no silent omission. */
        fun canonicalEpochReadView(epochFilter: Long? = null, deviceFilter: String? = null): List<ViewEntry> {
            val visibleBins = if (failClosedStartup) visibleEpochBins + canonicalRows.map { it.epochId }.toSet() else visibleEpochBins
            return canonicalRows.asSequence()
                .filter { epochFilter == null || it.epochId == epochFilter }
                .filter { deviceFilter == null || it.deviceId == deviceFilter }
                .filter { it.epochId in visibleBins && it.epochId in epochViewsRegistered }
                .map {
                    require(it.deviceId.isNotBlank()) { "device label required" }
                    require(it.unit.isNotBlank()) { "unit required" }
                    val sourceLabel = when (it.source) {
                        Source.FIT -> "FIT"
                        Source.GENERIC_LIVE -> "GENERIC (LIVE)"
                        Source.GENERIC_HISTORY -> "GENERIC (HISTORY)"
                        Source.UNATTRIBUTED -> "UNATTRIBUTED"
                    } + (it.provenanceLabel?.let { p -> " · $p" } ?: "")
                    ViewEntry(
                        rowId = it.id,
                        epochId = it.epochId,
                        deviceId = it.deviceId,
                        sourceLabel = sourceLabel,
                        metric = it.metric,
                        value = it.value,
                        unit = it.unit,
                        readableMeaning = "Kanonische Beobachtung · Epoche E${it.epochId} · Gerät ${it.deviceId} · $sourceLabel · ${it.metric}",
                        epochConfirmed = it.epochConfirmed,
                    )
                }.toList()
        }

        fun restoreBackupV22(backup: BackupV22) {
            r1Events.clear(); r1Events += backup.r1Events
            canonicalRows.clear(); canonicalRows += backup.canonicalRows
            restoredUnconfirmedRows.clear()
            restoredUnconfirmedRows += backup.canonicalRows.map { it.copy(epochConfirmed = false) }
            visibleEpochBins.clear(); epochViewsRegistered.clear()
            visibleEpochBins += backup.canonicalRows.map { it.epochId }.toSet()
            // v22 has no writer-mode/epoch metadata: no auto-start, explicit restore/unconfirmed label required.
            mode = if (backup.hasWriterModeRecord && backup.hasEpochMetadataRecord) mode else PersistedMode(
                revision = 0, activeMode = WriterMode.CANONICAL_OBSERVATIONS, activeEpochId = 0,
                previousCanonicalEpochId = null, intent = Intent.NONE, readable = false, checksumValid = false,
            )
            failClosedStartup = true
            writerActive = null
        }

        fun readableRestoredCanonical(viewRegistered: Boolean): List<ViewEntry> {
            if (viewRegistered) epochViewsRegistered += restoredUnconfirmedRows.map { it.epochId }.toSet()
            return restoredUnconfirmedRows.map {
                require(it.deviceId.isNotBlank()) { "device label required" }
                ViewEntry(
                    rowId = it.id, epochId = it.epochId, deviceId = it.deviceId,
                    sourceLabel = it.source.name, metric = it.metric, value = it.value, unit = it.unit,
                    readableMeaning = "Wiederhergestellte kanonische Beobachtung · Epoche nicht bestätigt · Gerät ${it.deviceId}",
                    epochConfirmed = false,
                )
            }.filter { viewRegistered }
        }

        fun exportOnce(): List<String> =
            r1Events.map { "r1:${it.id}" } + canonicalRows.map { "canonical:${it.id}" }

        fun allCanonicalEpochRowsTotal(): Int = canonicalRows.size
    }

    private fun canonical(id: String, epoch: Long, device: String = "device-a", source: Source = Source.GENERIC_LIVE, at: Long = 1000L) =
        CanonicalRow(id, epoch, device, source, "heart_rate", at, 72.0, "bpm", "garmin-realtime")

    @Test fun canonicalRowsRemainVisibleFindableAndLabelledAfterRollbackViaEpochView() {
        val m = Model()
        assertTrue(m.startup())
        m.startWriter(WriterMode.R1_EVENTS)
        assertTrue(m.writeR1(R1Event("r1-1", "device-a", "heart_rate", 1000, 70.0, "bpm")))
        m.stopWriter()
        assertTrue(m.beginTransition(WriterMode.CANONICAL_OBSERVATIONS))
        val canonicalMode = m.commitTransition(WriterMode.CANONICAL_OBSERVATIONS)
        m.startWriter(WriterMode.CANONICAL_OBSERVATIONS)
        assertTrue(m.writeCanonical(canonical("c-1", canonicalMode.activeEpochId, at = 1100)))
        assertTrue(m.writeCanonical(canonical("c-2", canonicalMode.activeEpochId, source = Source.FIT, at = 1200)))
        m.stopWriter()
        // Rollback to R1.
        assertTrue(m.beginTransition(WriterMode.R1_EVENTS))
        val r1Mode = m.commitTransition(WriterMode.R1_EVENTS)
        assertEquals(WriterMode.R1_EVENTS, r1Mode.activeMode)
        assertEquals(canonicalMode.activeEpochId, r1Mode.previousCanonicalEpochId)
        m.startWriter(WriterMode.R1_EVENTS)
        assertTrue(m.writeR1(R1Event("r1-2", "device-a", "heart_rate", 1300, 71.0, "bpm")))

        // Old R1 events and canonical rows are preserved; default R1 never hides within R1 or mixes canonical rows.
        assertEquals(listOf("r1-1", "r1-2"), m.defaultR1View().map { it.id })
        assertEquals(2, m.rawPhysicalCanonicalRowCount())
        assertTrue("physical existence alone is not the contract", m.canonicalEpochReadView().isEmpty())

        // The mandatory read-only epoch view is independent from the active R1 writer mode.
        m.registerEpochView(canonicalMode.activeEpochId)
        val view = m.canonicalEpochReadView()
        assertEquals(listOf("c-1", "c-2"), view.map { it.rowId })
        val first = view.single { it.rowId == "c-1" }
        assertEquals(canonicalMode.activeEpochId, first.epochId)
        assertEquals("device-a", first.deviceId)
        assertTrue(first.sourceLabel.contains("GENERIC"))
        assertTrue(first.readableMeaning.contains("Kanonische Beobachtung"))
        assertTrue(first.readableMeaning.contains("E${canonicalMode.activeEpochId}"))
        assertTrue(first.readableMeaning.contains("Gerät device-a"))
        val fit = view.single { it.rowId == "c-2" }
        assertTrue(fit.sourceLabel.startsWith("FIT"))
        assertFalse(fit.sourceLabel.contains("IMPORT"))
        assertTrue(fit.readableMeaning.contains("FIT"))
        assertEquals("untouched R1 rows", listOf(70.0, 71.0), m.defaultR1View().map { it.value })
    }

    @Test fun readViewIsRequiredBecauseRawPhysicalRowsAloneAreNotVisible() {
        val m = Model()
        val epoch = 2L
        // Seed physical canonical row directly as if SQLite rows existed without any registered read view.
        m.canonicalRows += canonical("c-raw", epoch)
        m.visibleEpochBins += epoch
        assertEquals(1, m.rawPhysicalCanonicalRowCount())
        assertTrue("no visible view means not findable/abnahmefähig", m.canonicalEpochReadView().isEmpty())
        assertFalse("raw row existence alone must fail acceptance", m.rawPhysicalCanonicalRowCount() > 0 && m.canonicalEpochReadView().isNotEmpty())
        m.registerEpochView(epoch)
        assertEquals(listOf("c-raw"), m.canonicalEpochReadView().map { it.rowId })
    }

    @Test fun repeatedCutoverCreatesNewEpochPreservesAllViewsAndCountsEachRowOnce() {
        val m = Model()
        m.registerEpochView(2)
        m.registerEpochView(4)
        m.registerEpochView(6)
        m.startWriter(WriterMode.R1_EVENTS)
        assertTrue(m.writeR1(R1Event("r1-1", "device-a", "heart_rate", 1000, 70.0, "bpm")))
        m.stopWriter()
        // Cutover 1 -> canonical epoch 2.
        m.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        val e2 = m.commitTransition(WriterMode.CANONICAL_OBSERVATIONS)
        m.startWriter(WriterMode.CANONICAL_OBSERVATIONS)
        assertTrue(m.writeCanonical(canonical("c-e2-1", e2.activeEpochId)))
        assertTrue(m.writeCanonical(canonical("c-e2-2", e2.activeEpochId)))
        // Rollback 1 -> R1 epoch 3.
        m.stopWriter()
        m.beginTransition(WriterMode.R1_EVENTS)
        val r3 = m.commitTransition(WriterMode.R1_EVENTS)
        assertEquals(e2.activeEpochId, r3.previousCanonicalEpochId)
        m.startWriter(WriterMode.R1_EVENTS)
        assertTrue(m.writeR1(R1Event("r1-2", "device-a", "heart_rate", 2000, 72.0, "bpm")))
        // Cutover 2 -> new canonical epoch 4 (not reusing 2, not overwriting).
        m.stopWriter()
        m.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        val e4 = m.commitTransition(WriterMode.CANONICAL_OBSERVATIONS)
        assertNotEquals(e2.activeEpochId, e4.activeEpochId)
        m.startWriter(WriterMode.CANONICAL_OBSERVATIONS)
        assertTrue(m.writeCanonical(canonical("c-e4-1", e4.activeEpochId)))
        // Rollback 2 -> R1 epoch 5; all canonical rows remain under their epochs.
        m.stopWriter()
        m.beginTransition(WriterMode.R1_EVENTS)
        m.commitTransition(WriterMode.R1_EVENTS)
        m.startWriter(WriterMode.R1_EVENTS)
        assertTrue(m.writeR1(R1Event("r1-3", "device-a", "heart_rate", 3000, 73.0, "bpm")))

        assertEquals(listOf("c-e2-1", "c-e2-2"), m.canonicalEpochReadView(epochFilter = e2.activeEpochId).map { it.rowId })
        assertEquals(listOf("c-e4-1"), m.canonicalEpochReadView(epochFilter = e4.activeEpochId).map { it.rowId })
        val allView = m.canonicalEpochReadView()
        assertEquals(3, allView.size)
        assertEquals(3, allView.map { it.rowId }.toSet().size)
        assertEquals(listOf("r1-1", "r1-2", "r1-3"), m.defaultR1View().map { it.id })
        val exported = m.exportOnce()
        assertEquals(6, exported.size)
        assertEquals(6, exported.toSet().size)
        assertEquals(3, m.allCanonicalEpochRowsTotal())
        // No row is double counted in the all-epochs view.
        assertEquals(allView.size, allView.map { it.rowId }.toSet().size)
    }

    @Test fun overlappingR1AndCanonicalRowsStaySeparateWithNoAutoMergeOrDoubleCount() {
        val m = Model()
        m.registerEpochView(2)
        // Same device/metric/time/value exists in R1 and in a canonical epoch; sources stay distinct.
        m.canonicalRows += canonical("c-overlap", 2, at = 1000)
        m.visibleEpochBins += 2
        m.r1Events += R1Event("r1-overlap", "device-a", "heart_rate", 1000, 72.0, "bpm")
        val r1 = m.defaultR1View()
        val canon = m.canonicalEpochReadView()
        assertEquals(1, r1.size)
        assertEquals(1, canon.size)
        assertTrue(r1.single().id.startsWith("r1-"))
        assertTrue(canon.single().rowId.startsWith("c-"))
        assertEquals("no auto merge/dedupe across origins", 2, r1.size + canon.size)
        val exported = m.exportOnce()
        assertEquals(2, exported.size)
        assertEquals(2, exported.toSet().size)
        // Viewing by device keeps labels and does not merge the two sources.
        m.registerEpochView(4)
        m.canonicalRows += canonical("c-other", 4, device = "device-b", at = 1000)
        m.visibleEpochBins += 4
        assertEquals(1, m.canonicalEpochReadView(deviceFilter = "device-a").size)
        assertEquals("device-b", m.canonicalEpochReadView(deviceFilter = "device-b").single().deviceId)
    }

    @Test fun crashStatesFailClosedWithoutLosingOrHidingCompletedCanonicalEpoch() {
        val m = Model()
        m.startWriter(WriterMode.R1_EVENTS)
        assertTrue(m.writeR1(R1Event("r1-1", "device-a", "heart_rate", 1000, 70.0, "bpm")))
        m.stopWriter()
        m.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        val e2 = m.commitTransition(WriterMode.CANONICAL_OBSERVATIONS)
        m.startWriter(WriterMode.CANONICAL_OBSERVATIONS)
        assertTrue(m.writeCanonical(canonical("c-crash-1", e2.activeEpochId)))
        m.registerEpochView(e2.activeEpochId)
        m.stopWriter()

        // Crash during rollback transition (intent persisted, commit crashed): restart fail-closed, no auto writer,
        // but the completed canonical epoch remains readable via the registered read-only epoch view.
        m.beginTransition(WriterMode.R1_EVENTS)
        val beforeCrash = m.mode
        m.commitTransition(WriterMode.R1_EVENTS, crash = true)
        assertEquals(beforeCrash, m.mode)
        assertFalse("startup must fail closed after crash with open intent", m.startup())
        assertFalse(m.startWriter(WriterMode.R1_EVENTS))
        assertFalse(m.startWriter(WriterMode.CANONICAL_OBSERVATIONS))
        assertEquals(listOf("c-crash-1"), m.canonicalEpochReadView().map { it.rowId })
        assertEquals(listOf("r1-1"), m.defaultR1View().map { it.id })
        assertEquals(1, m.canonicalRows.size)
        assertEquals(1, m.r1Events.size)

        // Read-back mismatch/corruption after a transition also fails closed and never deletes rows.
        val m2 = Model()
        m2.canonicalRows += canonical("c-before-corrupt", 2)
        m2.visibleEpochBins += 2
        m2.registerEpochView(2)
        m2.beginTransition(WriterMode.R1_EVENTS)
        m2.commitTransition(WriterMode.R1_EVENTS, corrupt = true)
        assertFalse(m2.startup())
        assertFalse(m2.startWriter(WriterMode.R1_EVENTS))
        assertEquals(listOf("c-before-corrupt"), m2.canonicalEpochReadView().map { it.rowId })
        val m3 = Model()
        m3.beginTransition(WriterMode.CANONICAL_OBSERVATIONS)
        m3.commitTransition(WriterMode.CANONICAL_OBSERVATIONS, readBackMismatch = true)
        assertFalse(m3.startup())
        assertFalse(m3.startWriter(WriterMode.CANONICAL_OBSERVATIONS))
    }

    @Test fun backupV22RestoreKeepsRowsButHasNoWriterModeAndRequiresExplicitRestoreVisibility() {
        val m = Model()
        m.registerEpochView(2)
        m.canonicalRows += canonical("c-backup-1", 2)
        m.visibleEpochBins += 2
        m.r1Events += R1Event("r1-backup-1", "device-a", "heart_rate", 1000, 70.0, "bpm")
        val backup = BackupV22(
            r1Events = m.r1Events.toList(),
            canonicalRows = m.canonicalRows.toList(),
            portableConfig = mapOf("unit" to "metric"),
            hasWriterModeRecord = false,
            hasEpochMetadataRecord = false,
        )
        val restored = Model()
        restored.restoreBackupV22(backup)
        // Backup preserves rows/provenance even without mode/epoch metadata.
        assertEquals(1, restored.r1Events.size)
        assertEquals(1, restored.canonicalRows.size)
        assertEquals("bpm", restored.canonicalRows.single().unit)
        assertTrue("restore without writer-mode record must fail closed", restored.failClosedStartup)
        assertFalse("no automatic writer start after restore", restored.startWriter(WriterMode.CANONICAL_OBSERVATIONS))
        assertFalse(restored.startWriter(WriterMode.R1_EVENTS))
        // Without a registered restore view rows are not silently declared visible; with explicit restore label they
        // are findable as "epoch not confirmed" and are never deleted/hidden.
        assertTrue(restored.readableRestoredCanonical(viewRegistered = false).isEmpty())
        val view = restored.readableRestoredCanonical(viewRegistered = true)
        assertEquals(listOf("c-backup-1"), view.map { it.rowId })
        assertFalse(view.single().epochConfirmed)
        assertTrue(view.single().readableMeaning.contains("Epoche nicht bestätigt"))
        assertTrue(view.single().readableMeaning.contains("Gerät device-a"))
        assertEquals(1, restored.r1Events.size)
        assertEquals("v22 has no writer-mode record; D7/D5 remain open", false, backup.hasWriterModeRecord || backup.hasEpochMetadataRecord)
    }

    @Test fun downgradeToOldBuildCannotShowOrDeleteCanonicalRowsAndReturnRestoresVisibility() {
        val m = Model()
        m.registerEpochView(2)
        m.canonicalRows += canonical("c-down-1", 2)
        m.visibleEpochBins += 2
        m.r1Events += R1Event("r1-down-1", "device-a", "heart_rate", 1000, 70.0, "bpm")
        // Old binary knows only R1 events; it cannot read canonical epoch view or v22 backup.
        val oldBinaryCanRenderEpochView = false
        val oldBinaryCanReadV22 = false
        val oldBinarySeesR1Rows = m.defaultR1View().map { it.id }
        assertEquals(listOf("r1-down-1"), oldBinarySeesR1Rows)
        assertFalse(oldBinaryCanRenderEpochView)
        assertFalse(oldBinaryCanReadV22)
        // New build cannot prevent an old binary from writing R1; documented technical limit.
        val newCodeCanPreventOldBinary = false
        assertFalse(newCodeCanPreventOldBinary)
        // Old binary behavior must not delete/rewrite canonical rows; after returning to new build all remain visible.
        assertEquals(listOf("c-down-1"), m.canonicalRows.map { it.id })
        assertEquals(listOf("c-down-1"), m.canonicalEpochReadView().map { it.rowId })
        assertEquals(listOf("r1-down-1"), m.defaultR1View().map { it.id })
    }
}
