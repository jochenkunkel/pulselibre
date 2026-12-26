package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16F.1 Q2 (P2-16E-2): Owner contract that caller-injected ports remain caller property and the recorder closes
 * exclusively its own default ports. Covers normal/auto/explicit/deferred close, mixed ownership, parallel sessions,
 * open/reopen, delegate/quiescence failures and shared live/history external instances.
 */
@RunWith(AndroidJUnit4::class)
class Wave16f1OwnerContractInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "w16f1_owner_${root.name}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16f1-owner-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
        private val quiescentFailure: Throwable? = null,
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16f1-owner-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        val closeCalls = AtomicInteger(0)

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            liveListener = listener
        }

        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit

        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            historyListener = listener
            return WearableOperationHandle { }
        }

        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false

        override fun close() {
            closeCalls.incrementAndGet()
            closeFailure?.let { throw it }
        }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            quiescentFailure?.let { throw it }
            onQuiescent()
        }

        fun emit(
            live: Boolean,
            sampleId: String,
            sourceKind: GenericObservationSourceKind =
                if (live) GenericObservationSourceKind.LIVE else GenericObservationSourceKind.HISTORY,
        ) {
            val event = WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate",
                value = WearableValue.Integer(72),
                unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L + (sampleId.hashCode().toLong() and 0xffffL),
                receivedAtEpochMillis = 1_800_000_000_100L + (sampleId.hashCode().toLong() and 0xffffL),
                provenance = WearableProvenance(
                    identity.id, "w16f1-owner-protocol", "w16f1-owner-1", sampleId,
                    vendor = "w16f1-owner-vendor", sourceKind = sourceKind,
                    qualityCode = "UNATTESTED", timeBasis = "TEST",
                ),
            ))
            if (live) liveListener!!.onEvent(event) else historyListener!!.onEvent(event)
        }

        fun emitCompletedHistory() {
            historyListener!!.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC))
        }
    }

    private fun registry(session: FakeSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "w16f1-owner-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private class TrackingPort(
        private val closeFailure: Throwable? = null,
    ) : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val closeCount = AtomicInteger(0)
        val liveRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        val historyRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        @Volatile var closed = false

        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome =
            if (closed) CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            else { liveRecords += observation; CanonicalObservationWriteOutcome.Inserted(observation) }

        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport =
            if (closed) CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "storage_failure", failedOperation = "closed",
            ) else {
                historyRecords += observations
                CanonicalObservationWriteContract.classify(observations)
            }

        override fun close() {
            closeCount.incrementAndGet()
            closed = true
            closeFailure?.let { throw it }
        }
    }

    private fun recorderField(recorder: WearableCanonicalRecorder, name: String): Any? {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder)
    }

    private fun ownedStore(recorder: WearableCanonicalRecorder, name: String): DatabaseCanonicalObservationStore =
        recorderField(recorder, name) as DatabaseCanonicalObservationStore

    @Test fun explicitRecorderCloseLeavesCallerOwnedPortsOpenAndReusable() {
        val context = isolated("explicit-external")
        val live = TrackingPort()
        val history = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            recorder.close()
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
            assertFalse(live.closed)
            assertFalse(history.closed)
            val recorder2 = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val s = FakeSession(WearableIdentity("w16f1-owner-reuse"))
            val c = recorder2.openSession(registry(s), s.identity) as CanonicalWearableSession
            c.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s.emit(live = true, sampleId = "owner-live-1")
            s.emit(live = false, sampleId = "owner-hist-1")
            s.emitCompletedHistory()
            assertEquals(listOf("owner-live-1"), live.liveRecords.map { it.sampleId })
            assertEquals(listOf("owner-hist-1"), history.historyRecords.map { it.sampleId })
            c.close()
            recorder2.close()
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
            assertFalse(live.closed)
            assertFalse(history.closed)
        } finally { context.cleanup() }
    }

    @Test fun normalSessionCloseKeepsCallerOwnedPortsOpenAcrossSessions() {
        val context = isolated("normal-external")
        val live = TrackingPort()
        val history = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val s1 = FakeSession(WearableIdentity("w16f1-owner-normal-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "normal-1")
            c1.close()
            assertEquals(0, live.closeCount.get())
            assertFalse(live.closed)
            val s2 = FakeSession(WearableIdentity("w16f1-owner-normal-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "normal-2")
            assertEquals(listOf("normal-1", "normal-2"), live.liveRecords.map { it.sampleId })
            c2.close()
            recorder.close()
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun mixedOwnershipExternalLiveAndOwnedHistoryClosesOnlyOwnedExactlyOnce() {
        val context = isolated("mixed-live-external")
        val live = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live)
            val oldHistory = ownedStore(recorder, "historyPort")
            val s1 = FakeSession(WearableIdentity("w16f1-mixed-ext-live-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s1.emit(live = true, sampleId = "mixed-ext-live-1")
            s1.emit(live = false, sampleId = "mixed-ext-hist-1")
            s1.emitCompletedHistory()
            c1.close()
            assertEquals("owned history store closes exactly once on last session release",
                1, oldHistory.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldHistory.helperState)
            assertEquals("caller-owned live port must not be closed", 0, live.closeCount.get())
            assertFalse(live.closed)

            val s2 = FakeSession(WearableIdentity("w16f1-mixed-ext-live-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            val freshHistory = ownedStore(recorder, "historyPort")
            assertNotSame("fresh owned history store is created for the next session", oldHistory, freshHistory)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldHistory.helperState)
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c2.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s2.emit(live = true, sampleId = "mixed-ext-live-2")
            s2.emit(live = false, sampleId = "mixed-ext-hist-2")
            s2.emitCompletedHistory()
            c2.close()
            assertEquals(1, freshHistory.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, freshHistory.helperState)
            assertEquals(listOf("mixed-ext-live-1", "mixed-ext-live-2"), live.liveRecords.map { it.sampleId })
            recorder.close()
            assertEquals(1, oldHistory.helperCloseRequestedCount)
            assertEquals(1, freshHistory.helperCloseRequestedCount)
            assertEquals(0, live.closeCount.get())
            assertFalse(live.closed)
        } finally { context.cleanup() }
    }

    @Test fun mixedOwnershipOwnedLiveAndExternalHistoryClosesOnlyOwnedExactlyOnce() {
        val context = isolated("mixed-history-external")
        val history = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, historyPort = history)
            val oldLive = ownedStore(recorder, "livePort")
            val s1 = FakeSession(WearableIdentity("w16f1-mixed-ext-hist-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s1.emit(live = true, sampleId = "mixed-ext-live-1")
            s1.emit(live = false, sampleId = "mixed-ext-hist-1")
            s1.emitCompletedHistory()
            c1.close()
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)
            assertEquals(0, history.closeCount.get())
            assertFalse(history.closed)

            val s2 = FakeSession(WearableIdentity("w16f1-mixed-ext-hist-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            val freshLive = ownedStore(recorder, "livePort")
            assertNotSame(oldLive, freshLive)
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c2.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s2.emit(live = true, sampleId = "mixed-ext-live-2")
            s2.emit(live = false, sampleId = "mixed-ext-hist-2")
            s2.emitCompletedHistory()
            c2.close()
            assertEquals(1, freshLive.helperCloseRequestedCount)
            assertEquals(1L, rowCount(context, "mixed-ext-live-2"))
            assertEquals(listOf("mixed-ext-hist-1", "mixed-ext-hist-2"), history.historyRecords.map { it.sampleId })
            recorder.close()
            assertEquals(0, history.closeCount.get())
            assertFalse(history.closed)
        } finally { context.cleanup() }
    }

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    @Test fun sameExternalPortAsLiveAndHistoryIsNeverClosedAndStaysReusable() {
        val context = isolated("shared-external")
        val shared = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = shared, historyPort = shared)
            val s1 = FakeSession(WearableIdentity("w16f1-owner-shared-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s1.emit(live = true, sampleId = "shared-live-1")
            s1.emit(live = false, sampleId = "shared-hist-1")
            s1.emitCompletedHistory()
            c1.close()
            recorder.close()
            assertEquals(0, shared.closeCount.get())
            assertFalse(shared.closed)
            val recorder2 = WearableCanonicalRecorder(context, livePort = shared, historyPort = shared)
            val s2 = FakeSession(WearableIdentity("w16f1-owner-shared-2"))
            val c2 = recorder2.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "shared-live-2")
            c2.close()
            recorder2.close()
            assertEquals(listOf("shared-live-1", "shared-live-2"), shared.liveRecords.map { it.sampleId })
            assertEquals(listOf("shared-hist-1"), shared.historyRecords.map { it.sampleId })
            assertEquals(0, shared.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun callerOwnedPortCloseFailureIsIgnoredOnCloseAndDelegateFailurePaths() {
        val context = isolated("external-failure")
        val failure = IllegalStateException("caller-owned-port-failure")
        val live = TrackingPort(closeFailure = failure)
        val history = TrackingPort(closeFailure = failure)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            recorder.close()
            val s1 = FakeSession(WearableIdentity("w16f1-owner-external-fail-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            val delegateFailure = IllegalStateException("delegate-close-primary")
            val s2 = FakeSession(WearableIdentity("w16f1-owner-external-fail-2"), closeFailure = delegateFailure)
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            val thrown = try { c2.close(); null } catch (t: Throwable) { t }
            assertTrue("delegate failure must be primary", thrown === delegateFailure)
            assertTrue("caller-owned failure must not be suppressed", thrown!!.suppressed.isEmpty())
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
            assertFalse(live.closed)
            assertFalse(history.closed)
            // Welle 16F.2 Q4 contract correction: delegate failure makes the recorder permanently FAILED, so even
            // another still-active session cannot admit a new write; external ports stay caller-owned/open.
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === delegateFailure)
            val rejectedEvents = ArrayList<WearableEvent>()
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejectedEvents += it })
            assertTrue("terminal FAILED must reject new collection start without delegate call",
                s1.liveListener == null)
            assertTrue("rejected active session start must be visible as typed failure",
                rejectedEvents.any {
                    it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                        it.failure.safeMessage.startsWith("canonical_session_inactive") ||
                        (it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                            it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure"))
                })
            assertEquals("terminal FAILED must reject new writes from another active session",
                emptyList<String>(), live.liveRecords.map { it.sampleId })
            c1.close()
            recorder.close() // terminal close is an idempotent no-op, never reopens or clears the failure
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === delegateFailure)
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun closeWhenQuiescentClosesOwnedHistoryOnceAndKeepsExternalLiveOpen() {
        val context = isolated("quiescent-owner")
        val live = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live)
            val ownedHistory = ownedStore(recorder, "historyPort")
            val s1 = FakeSession(WearableIdentity("w16f1-owner-quiescent-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s1.emit(live = true, sampleId = "quiescent-live-1")
            s1.emit(live = false, sampleId = "quiescent-hist-1")
            s1.emitCompletedHistory()
            val delivered = AtomicInteger(0)
            c1.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(1, delivered.get())
            assertEquals(1, ownedHistory.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, ownedHistory.helperState)
            assertEquals(0, live.closeCount.get())
            assertFalse(live.closed)
            val s2 = FakeSession(WearableIdentity("w16f1-owner-quiescent-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "quiescent-live-2")
            c2.close()
            recorder.close()
            assertEquals(listOf("quiescent-live-1", "quiescent-live-2"), live.liveRecords.map { it.sampleId })
            assertEquals(0, live.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun parallelSessionsWithMixedOwnershipKeepOwnedUntilLastAndExternalAlwaysOpen() {
        val context = isolated("parallel-owner")
        val live = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live)
            val ownedHistory = ownedStore(recorder, "historyPort")
            val s1 = FakeSession(WearableIdentity("w16f1-owner-par-1"))
            val s2 = FakeSession(WearableIdentity("w16f1-owner-par-2"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            c2.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s1.emit(live = true, sampleId = "par-live-1")
            s1.emit(live = false, sampleId = "par-hist-1")
            s1.emitCompletedHistory()
            c1.close()
            assertEquals("owned history stays open while another session is active",
                CanonicalObservationStoreLifecycle.State.OPEN, ownedHistory.helperState)
            assertEquals(0, live.closeCount.get())
            s2.emit(live = true, sampleId = "par-live-2")
            s2.emit(live = false, sampleId = "par-hist-2")
            s2.emitCompletedHistory()
            c2.close()
            assertEquals(1, ownedHistory.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, ownedHistory.helperState)
            assertEquals(0, live.closeCount.get())
            recorder.close()
            assertEquals(0, live.closeCount.get())
            assertFalse(live.closed)
            assertEquals(2L, rowCount(context, "par-hist-1") + rowCount(context, "par-hist-2"))
        } finally { context.cleanup() }
    }

    @Test fun deferredExplicitCloseKeepsExternalOpenAndClosesOwnedAfterLastSession() {
        val context = isolated("deferred-owner")
        val live = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live)
            val ownedHistory = ownedStore(recorder, "historyPort")
            val s1 = FakeSession(WearableIdentity("w16f1-owner-deferred"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            recorder.close() // deferred because session active
            val rejected = try {
                recorder.openSession(registry(FakeSession(WearableIdentity("w16f1-owner-deferred-new"))),
                    WearableIdentity("w16f1-owner-deferred-new"))
                null
            } catch (t: Throwable) { t }
            assertTrue(rejected is IllegalStateException)
            assertEquals("owned history remains open until active session ends",
                CanonicalObservationStoreLifecycle.State.OPEN, ownedHistory.helperState)
            assertEquals(0, live.closeCount.get())
            s1.emit(live = true, sampleId = "deferred-live-after-request")
            assertEquals(1, live.liveRecords.count { it.sampleId == "deferred-live-after-request" })
            c1.close()
            assertEquals(1, ownedHistory.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, ownedHistory.helperState)
            assertEquals(0, live.closeCount.get())
            assertFalse(live.closed)
            recorder.close()
            assertEquals(0, live.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun reopenAfterExplicitCloseReusesExternalHistoryAndCreatesFreshOwnedLive() {
        val context = isolated("reopen-owner")
        val history = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, historyPort = history)
            val oldLive = ownedStore(recorder, "livePort")
            val s1 = FakeSession(WearableIdentity("w16f1-owner-reopen-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.close()
            recorder.close()
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)
            assertEquals(0, history.closeCount.get())
            assertFalse(history.closed)

            val s2 = FakeSession(WearableIdentity("w16f1-owner-reopen-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            val freshLive = ownedStore(recorder, "livePort")
            assertNotSame(oldLive, freshLive)
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c2.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s2.emit(live = true, sampleId = "owner-reopen-live")
            s2.emit(live = false, sampleId = "owner-reopen-hist")
            s2.emitCompletedHistory()
            c2.close()
            assertEquals(1L, rowCount(context, "owner-reopen-live"))
            assertEquals(listOf("owner-reopen-hist"), history.historyRecords.map { it.sampleId })
            assertEquals(1, freshLive.helperCloseRequestedCount)
            recorder.close()
            assertEquals(0, history.closeCount.get())
            assertFalse(history.closed)
        } finally { context.cleanup() }
    }
}
