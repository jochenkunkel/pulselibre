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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16F.2 Q4 (P2-16E-7, missing quiescence, #1390 callback window): terminal recorder failure state, bounded
 * diagnostic quiescence timeout, and generation-window callback/lock invariants. Synthetic isolated SQLite/prefs.
 */
@RunWith(AndroidJUnit4::class)
class Wave16f2TerminalQuiescenceInstrumentedTest {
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
            val disk = "w16f2_q4_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16f2-q4-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
        private val quiescentFailure: Throwable? = null,
        private val deferQuiescent: Boolean = false,
        private val quiescentCallbacks: Int = 1,
        private val retainCallbackOnQuiescentThrow: Boolean = false,
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16f2-q4-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        @Volatile var deferredCallback: (() -> Unit)? = null
        val closeCalls = AtomicInteger(0)
        val quiescentCalls = AtomicInteger(0)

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
            quiescentCalls.incrementAndGet()
            if (deferQuiescent || (quiescentFailure != null && retainCallbackOnQuiescentThrow)) {
                deferredCallback = { repeat(quiescentCallbacks) { onQuiescent() } }
            }
            quiescentFailure?.let { throw it }
            if (!deferQuiescent) repeat(quiescentCallbacks) { onQuiescent() }
        }
        fun invokeDeferred(times: Int = 1) {
            repeat(times) { deferredCallback?.invoke() }
        }
        fun emit(live: Boolean, sampleId: String, sourceKind: GenericObservationSourceKind =
            if (live) GenericObservationSourceKind.LIVE else GenericObservationSourceKind.HISTORY) {
            val event = WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate",
                value = WearableValue.Integer(72),
                unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L + (sampleId.hashCode().toLong() and 0xffffL),
                receivedAtEpochMillis = 1_800_000_000_100L + (sampleId.hashCode().toLong() and 0xffffL),
                provenance = WearableProvenance(
                    identity.id, "w16f2-q4-protocol", "w16f2-q4-1", sampleId,
                    vendor = "w16f2-q4-vendor", sourceKind = sourceKind,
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
            override val id = "w16f2-q4-adapter-${session.identity.id}"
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
            ) else { historyRecords += observations; CanonicalObservationWriteContract.classify(observations) }
        override fun close() {
            closeCount.incrementAndGet()
            closed = true
            closeFailure?.let { throw it }
        }
    }

    private class ManualQuiescenceScheduler(private val clock: () -> Long) : QuiescenceScheduler {
        class Task(val dueAtMs: Long, val action: () -> Unit) {
            @Volatile var cancelled = false
            @Volatile var fired = false
        }
        val tasks = CopyOnWriteArrayList<Task>()
        val activeCount: Int get() = tasks.count { !it.cancelled && !it.fired }
        val firedCount: Int get() = tasks.count { it.fired }
        val cancelledCount: Int get() = tasks.count { it.cancelled }
        override fun schedule(delayMs: Long, onTimeout: () -> Unit): QuiescenceScheduledTask {
            val task = Task(clock() + delayMs, onTimeout)
            tasks += task
            return QuiescenceScheduledTask { task.cancelled = true }
        }
        fun fireDue() {
            val now = clock()
            tasks.filter { !it.cancelled && !it.fired && it.dueAtMs <= now }.forEach {
                it.fired = true
                it.action()
            }
        }
    }

    private fun currentTimeMs() = AtomicLong(1_000_000L)

    private fun recorderField(recorder: WearableCanonicalRecorder, name: String): Any? {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder)
    }

    private fun storeField(recorder: WearableCanonicalRecorder, name: String): DatabaseCanonicalObservationStore =
        recorderField(recorder, name) as DatabaseCanonicalObservationStore

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun totalRows(context: Context): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                it.moveToFirst(); it.getLong(0)
            }
        }

    private fun runWithTimeout(name: String, block: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, name).apply { isDaemon = true } }
        try {
            executor.submit(block).get(15, TimeUnit.SECONDS)
        } finally { executor.shutdownNow() }
    }

    // --- Q4.1 terminal failure -----------------------------------------------------------------------------

    @Test fun delegateCloseFailureIsTerminalAcrossRecorderCloseAndReopenOnDefaultStores() {
        val context = isolated("terminal-default")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(context)
            val primary = IllegalStateException("w16f2-q4-delegate-failure")
            val s1 = FakeSession(WearableIdentity("w16f2-q4-default-1"), closeFailure = primary)
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "q4-default-before")
            val oldLive = storeField(recorder, "livePort")
            val oldHistory = storeField(recorder, "historyPort")
            val thrown = try { c1.close(); null } catch (t: Throwable) { t }
            assertTrue("original delegate exception must be thrown", thrown === primary)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldHistory.helperState)
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals(1, oldHistory.helperCloseRequestedCount)

            runWithTimeout("q4-terminal-close") { recorder.close() }
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)

            val s2 = FakeSession(WearableIdentity("w16f2-q4-default-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            assertTrue("post-failure open must be rejected", c2.isRejected)
            assertTrue(c2.terminalFailureOrNull() === primary)
            val rejected = ArrayList<WearableEvent>()
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejected += it })
            assertTrue("quarantine must not start delegate collection", s2.liveListener == null)
            assertTrue(rejected.any {
                it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                    it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
            })
            c2.close()
            assertEquals("rejected close must not invoke delegate", 0, s2.closeCalls.get())
            assertEquals(0L, rowCount(context, "q4-default-after-failure"))
            assertEquals(1L, totalRows(context))
            assertTrue("no fresh owned store may be opened after terminal failure",
                storeField(recorder, "livePort") === oldLive)
            assertEquals(1, oldLive.helperOpenCount)
            runWithTimeout("q4-terminal-close-2") { recorder.close() }
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
        } finally { context.cleanup() }
    }

    @Test fun delegateCloseFailureWithOnlyExternalPortsIsTerminalDespiteUsablePorts() {
        val context = isolated("terminal-external")
        val live = TrackingPort()
        val history = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val primary = IllegalStateException("w16f2-q4-external-delegate-failure")
            val s1 = FakeSession(WearableIdentity("w16f2-q4-ext-1"), closeFailure = primary)
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "q4-ext-before")
            val thrown = try { c1.close(); null } catch (t: Throwable) { t }
            assertTrue(thrown === primary)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
            assertFalse(live.closed)
            assertFalse(history.closed)

            recorder.close()
            assertTrue(recorder.terminalFailureOrNull() === primary)
            val s2 = FakeSession(WearableIdentity("w16f2-q4-ext-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            assertNotNull(c2)
            assertTrue("post-failure open must be rejected", c2.isRejected)
            val rejected = ArrayList<WearableEvent>()
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejected += it })
            assertTrue("quarantine must not start delegate collection", s2.liveListener == null)
            assertTrue(rejected.any {
                it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                    it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
            })
            c2.close()
            assertEquals("rejected close must not invoke delegate", 0, s2.closeCalls.get())
            assertEquals("terminal FAILED must reject new writes even though external ports stay usable",
                1, live.liveRecords.size)
            assertEquals(listOf("q4-ext-before"), live.liveRecords.map { it.sampleId })
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, live.closeCount.get())
            assertFalse(live.closed)
            // External ports remain caller-owned and reusable by a different recorder.
            val recorder2 = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val s3 = FakeSession(WearableIdentity("w16f2-q4-ext-reuse"))
            val c3 = recorder2.openSession(registry(s3), s3.identity) as CanonicalWearableSession
            c3.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s3.emit(live = true, sampleId = "q4-ext-reuse")
            assertEquals(2, live.liveRecords.size)
            c3.close()
            recorder2.close()
        } finally { context.cleanup() }
    }

    @Test fun delegateCloseFailureWithMixedOwnershipClosesOwnedOnceAndKeepsExternalOpen() {
        val context = isolated("terminal-mixed")
        val externalLive = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = externalLive)
            val ownedHistory = storeField(recorder, "historyPort")
            val primary = IllegalStateException("w16f2-q4-mixed-delegate-failure")
            val s1 = FakeSession(WearableIdentity("w16f2-q4-mixed-1"), closeFailure = primary)
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s1.emit(live = true, sampleId = "q4-mixed-live-before")
            s1.emit(live = false, sampleId = "q4-mixed-hist-before")
            s1.emitCompletedHistory()
            val thrown = try { c1.close(); null } catch (t: Throwable) { t }
            assertTrue(thrown === primary)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(1, ownedHistory.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, ownedHistory.helperState)
            assertEquals(0, externalLive.closeCount.get())
            assertFalse(externalLive.closed)
            recorder.close()
            val s2 = FakeSession(WearableIdentity("w16f2-q4-mixed-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            assertTrue("post-failure open must be rejected", c2.isRejected)
            val rejectedMixed = ArrayList<WearableEvent>()
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejectedMixed += it })
            assertTrue("quarantine must not start delegate collection", s2.liveListener == null)
            assertTrue(rejectedMixed.any {
                it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                    it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
            })
            c2.close()
            assertEquals("rejected close must not invoke delegate", 0, s2.closeCalls.get())
            assertEquals(1, externalLive.liveRecords.size)
            assertEquals(1L, rowCount(context, "q4-mixed-hist-before"))
            assertEquals(0L, rowCount(context, "q4-mixed-live-after"))
            assertTrue(recorder.terminalFailureOrNull() === primary)
        } finally { context.cleanup() }
    }

    @Test fun combinedDelegateAndOwnedHelperCloseFailurePreservesPrimaryAndSuppressesCleanup() {
        val context = isolated("combined-close-failure")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val cleanupFailure = IllegalStateException("w16f2-q4-owned-helper-close-failure")
            val failingStore = DatabaseCanonicalObservationStore(context, helperCloser = { db ->
                db.close()
                throw cleanupFailure
            })
            val liveField = WearableCanonicalRecorder::class.java.getDeclaredField("livePort")
            liveField.isAccessible = true
            liveField.set(recorder, failingStore)
            val primary = IllegalStateException("w16f2-q4-combined-delegate")
            val s1 = FakeSession(WearableIdentity("w16f2-q4-combined"), closeFailure = primary)
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "q4-combined-before")
            val thrown = try { c1.close(); null } catch (t: Throwable) { t }
            assertTrue("original delegate exception must remain primary", thrown === primary)
            assertTrue("owned helper cleanup failure must be attached as suppressed",
                primary.suppressed.any { it === cleanupFailure })
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, failingStore.helperState)
            assertEquals(1, failingStore.helperCloseFailureCount)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            recorder.close()
            val s2 = FakeSession(WearableIdentity("w16f2-q4-combined-after"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            assertTrue("post-failure open must be rejected", c2.isRejected)
            val rejectedCombined = ArrayList<WearableEvent>()
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejectedCombined += it })
            assertTrue("quarantine must not start delegate collection", s2.liveListener == null)
            assertTrue(rejectedCombined.any {
                it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                    it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
            })
            c2.close()
            assertEquals("rejected close must not invoke delegate", 0, s2.closeCalls.get())
            assertEquals(0L, rowCount(context, "q4-combined-after"))
            assertTrue(liveField.get(recorder) === failingStore)
        } finally { context.cleanup() }
    }

    @Test fun failureWhileMultipleSessionsActiveRejectsWritesAndReleasesOwnedOnlyAfterQuiescence() {
        val context = isolated("multi-session-terminal")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val oldLive = storeField(recorder, "livePort")
            val oldHistory = storeField(recorder, "historyPort")
            val primary = IllegalStateException("w16f2-q4-multi-failure")
            val s1 = FakeSession(WearableIdentity("w16f2-q4-multi-1"))
            val s2 = FakeSession(WearableIdentity("w16f2-q4-multi-2"), closeFailure = primary)
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "q4-multi-1-before")
            s2.emit(live = true, sampleId = "q4-multi-2-before")
            val thrown = try { c2.close(); null } catch (t: Throwable) { t }
            assertTrue(thrown === primary)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals("second session is still active", 1, recorder.technicalDiagnostics().activeSessions)
            assertEquals("owned resources must not be closed before remaining session quiesces",
                0, oldLive.helperCloseRequestedCount)
            assertEquals(0, oldHistory.helperCloseRequestedCount)

            s1.emit(live = true, sampleId = "q4-multi-1-after-failure")
            assertEquals(0L, rowCount(context, "q4-multi-1-after-failure"))
            val multiNewSession = FakeSession(WearableIdentity("w16f2-q4-multi-new"))
            val quarantine = recorder.openSession(registry(multiNewSession),
                WearableIdentity("w16f2-q4-multi-new")) as CanonicalWearableSession
            assertTrue("post-failure open must be rejected", quarantine.isRejected)
            quarantine.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            assertTrue("quarantine must not start delegate collection", multiNewSession.liveListener == null)
            assertEquals("quarantined wrapper must not be counted as active session",
                1, recorder.technicalDiagnostics().activeSessions)
            recorder.close() // terminal no-op while another session still active
            assertEquals("FAILED", recorder.technicalDiagnostics().state)

            c1.close()
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals(1, oldHistory.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldHistory.helperState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(2L, totalRows(context))
            assertTrue(recorder.terminalFailureOrNull() === primary)
        } finally { context.cleanup() }
    }

    @Test fun multipleConcurrentlyClosingSessionsWithDelegateFailureCloseOwnedResourcesOnce() {
        val context = isolated("concurrent-session-close")
        try {
            repeat(10) { iteration ->
                val recorder = WearableCanonicalRecorder(context)
                val oldLive = storeField(recorder, "livePort")
                val oldHistory = storeField(recorder, "historyPort")
                val primary = IllegalStateException("w16f2-q4-concurrent-$iteration")
                val s1 = FakeSession(WearableIdentity("w16f2-q4-concurrent-1-$iteration"))
                val s2 = FakeSession(WearableIdentity("w16f2-q4-concurrent-2-$iteration"), closeFailure = primary)
                val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
                val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
                c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                s1.emit(live = true, sampleId = "q4-concur-1-$iteration")
                s2.emit(live = true, sampleId = "q4-concur-2-$iteration")
                val executor = Executors.newFixedThreadPool(2)
                val barrier = CountDownLatch(1)
                try {
                    val f1 = executor.submit { barrier.await(5, TimeUnit.SECONDS); c1.close() }
                    val f2 = executor.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        try { c2.close() } catch (t: Throwable) { throw t }
                    }
                    barrier.countDown()
                    f1.get(10, TimeUnit.SECONDS)
                    val thrown = try { f2.get(10, TimeUnit.SECONDS); null } catch (e: java.util.concurrent.ExecutionException) { e.cause }
                    assertTrue("delegate failure must surface exactly as primary", thrown === primary)
                } finally { executor.shutdownNow() }
                assertEquals(0, recorder.technicalDiagnostics().activeSessions)
                assertEquals(1, oldLive.helperCloseRequestedCount)
                assertEquals(1, oldHistory.helperCloseRequestedCount)
                assertEquals("FAILED", recorder.technicalDiagnostics().state)
                val s3 = FakeSession(WearableIdentity("w16f2-q4-concurrent-after-$iteration"))
                val c3 = recorder.openSession(registry(s3), s3.identity) as CanonicalWearableSession
                assertTrue("post-failure open must be rejected", c3.isRejected)
                val rejectedConcurrent = ArrayList<WearableEvent>()
                c3.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejectedConcurrent += it })
                assertTrue("quarantine must not start delegate collection", s3.liveListener == null)
                assertTrue(rejectedConcurrent.any {
                    it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                        it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
                })
                c3.close()
                assertEquals("rejected close must not invoke delegate", 0, s3.closeCalls.get())
                assertEquals(0L, rowCount(context, "q4-concur-after-$iteration"))
            }
        } finally { context.cleanup() }
    }

    @Test fun callbackAfterTerminalFailureIsIgnoredWithoutDoubleReleaseOrNotice() {
        val context = isolated("callback-after-terminal")
        val clock = currentTimeMs()
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            val threadsBeforeManual = Thread.getAllStackTraces().keys.count {
                it.name == "wearable-canonical-quiescence" && it.isAlive
            }
            val recorder = WearableCanonicalRecorder(context,
                quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() })
            val primary = IllegalStateException("w16f2-q4-quiescence-delegate-failure")
            val session = FakeSession(
                WearableIdentity("w16f2-q4-callback-after-failure"),
                quiescentFailure = primary,
                retainCallbackOnQuiescentThrow = true,
                quiescentCallbacks = 2,
            )
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val thrown = try { canonical.closeWhenQuiescent { delivered.incrementAndGet() }; null } catch (t: Throwable) { t }
            assertTrue(thrown === primary)
            assertEquals(QuiescenceCloseState.FAILED, canonical.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals("delegate exception must cancel the one-shot timeout", 0, scheduler.activeCount)
            clock.addAndGet(WearableCanonicalRecorder.QUIESCENCE_TIMEOUT_MS + 10)
            scheduler.fireDue()
            assertEquals("no timeout may fire after synchronous failure", 0, scheduler.firedCount)
            session.invokeDeferred(2)
            assertEquals("late callbacks after terminal failure must not notify", 0, delivered.get())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            recorder.close()
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
        } finally { context.cleanup() }
    }

    @Test fun pendingQuiescenceCallbackAfterAnotherSessionTerminalFailureReleasesOnlyAtQuiescence() {
        val context = isolated("pending-after-terminal")
        val clock = currentTimeMs()
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            val recorder = WearableCanonicalRecorder(context,
                quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() })
            val oldLive = storeField(recorder, "livePort")
            val s1 = FakeSession(WearableIdentity("w16f2-q4-pending-1"), deferQuiescent = true)
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            c1.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, c1.quiescenceState)
            assertTrue(scheduler.activeCount == 1)

            val primary = IllegalStateException("w16f2-q4-other-session-failure")
            val s2 = FakeSession(WearableIdentity("w16f2-q4-pending-2"), closeFailure = primary)
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            val thrown = try { c2.close(); null } catch (t: Throwable) { t }
            assertTrue(thrown === primary)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(1, recorder.technicalDiagnostics().activeSessions)
            assertEquals("owned stores stay open until the pending session quiesces", 0, oldLive.helperCloseRequestedCount)
            assertEquals(0, delivered.get())

            s1.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals(QuiescenceCloseState.COMPLETED, c1.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            assertEquals(0, scheduler.activeCount)
        } finally { context.cleanup() }
    }

    // --- Q4.2 missing/late/duplicate quiescence ------------------------------------------------------------

    @Test fun missingQuiescenceCallbackTimesOutAsDiagnosticOnlyThenLateCallbackReleasesOnce() {
        val context = isolated("quiescence-timeout")
        val clock = currentTimeMs()
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(context,
                quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() })
            val ownedLive = storeField(recorder, "livePort")
            val session = FakeSession(WearableIdentity("w16f2-q4-missing"), deferQuiescent = true)
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, canonical.quiescenceState)
            assertEquals(1, scheduler.activeCount)
            assertEquals("missing callback is visible as pending close", 1, recorder.technicalDiagnostics().activeSessions)

            // Before timeout no diagnostic/forced release.
            clock.addAndGet(WearableCanonicalRecorder.QUIESCENCE_TIMEOUT_MS - 10)
            scheduler.fireDue()
            assertEquals(0, scheduler.firedCount)
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])

            clock.addAndGet(20)
            scheduler.fireDue()
            assertEquals(1, scheduler.firedCount)
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(1, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(QuiescenceCloseState.TIMED_OUT, canonical.quiescenceState)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])
            assertEquals("timeout must not fake onQuiescent", 0, delivered.get())
            assertEquals("timeout must not force physical close", 0, ownedLive.helperCloseRequestedCount)
            assertEquals(1, recorder.technicalDiagnostics().activeSessions)
            assertEquals("one-shot timeout must not retry", 0, scheduler.activeCount)
            assertEquals(1, scheduler.firedCount)

            // Explicit recorder close cannot force completion/reopen while session still unquiesced.
            recorder.close()
            assertEquals(1, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, ownedLive.helperCloseRequestedCount)
            val blocked = try {
                recorder.openSession(registry(FakeSession(WearableIdentity("w16f2-q4-missing-new"))),
                    WearableIdentity("w16f2-q4-missing-new"))
                null
            } catch (t: Throwable) { t }
            assertTrue("closing recorder rejects new sessions", blocked is IllegalStateException)

            // Late callback releases resources once and is diagnosed as late.
            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, ownedLive.helperCloseRequestedCount)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_late_callback"])
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])
            scheduler.fireDue()
            assertEquals("no further timeout/retry after late completion", 1, scheduler.firedCount)
            assertEquals(1, delivered.get())
            session.invokeDeferred()
            assertEquals("duplicate late callback is ignored", 1, delivered.get())
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun synchronousQuiescenceCallbackCancelsTimerAndDuplicateCallbacksCountOnly() {
        val context = isolated("quiescence-duplicate")
        val clock = currentTimeMs()
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(context,
                quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() })
            val ownedLive = storeField(recorder, "livePort")
            val session = FakeSession(
                WearableIdentity("w16f2-q4-duplicate"),
                deferQuiescent = true,
                quiescentCallbacks = 3,
            )
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(1, scheduler.activeCount)
            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, scheduler.activeCount)
            assertTrue("timer task must be cancelled", scheduler.cancelledCount == 1)
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(1, ownedLive.helperCloseRequestedCount)
            assertEquals(2, WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"])
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])
            clock.addAndGet(WearableCanonicalRecorder.QUIESCENCE_TIMEOUT_MS + 10)
            scheduler.fireDue()
            assertEquals(0, scheduler.firedCount)
            assertEquals(1, delivered.get())
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun manyQuiescenceCyclesLeaveNoTimerOrThreadLeaks() {
        val context = isolated("quiescence-leaks")
        val clock = currentTimeMs()
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            val threadsBeforeManual = Thread.getAllStackTraces().keys.count {
                it.name == "wearable-canonical-quiescence" && it.isAlive
            }
            val recorder = WearableCanonicalRecorder(context,
                quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() })
            repeat(50) { index ->
                val session = FakeSession(
                    WearableIdentity("w16f2-q4-leak-$index"),
                    deferQuiescent = true,
                    quiescentCallbacks = 1,
                )
                val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
                val delivered = AtomicInteger(0)
                canonical.closeWhenQuiescent { delivered.incrementAndGet() }
                assertEquals(1, scheduler.activeCount)
                if (index % 5 == 0) {
                    clock.addAndGet(WearableCanonicalRecorder.QUIESCENCE_TIMEOUT_MS + 10)
                    scheduler.fireDue()
                }
                session.invokeDeferred()
                assertEquals(1, delivered.get())
                assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
                assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
                assertEquals("no active timeout task may remain", 0, scheduler.activeCount)
            }
            assertEquals(50, scheduler.tasks.size)
            assertEquals(50, scheduler.tasks.count { it.cancelled || it.fired })
            val threadsAfterManual = Thread.getAllStackTraces().keys.count {
                it.name == "wearable-canonical-quiescence" && it.isAlive
            }
            assertEquals("manual scheduler must not create a quiescence thread", threadsBeforeManual, threadsAfterManual)
            // Production shared scheduler: repeated synchronous callbacks must not create per-session threads.
            val sharedRecorder = WearableCanonicalRecorder(context)
            repeat(20) { index ->
                val s = FakeSession(WearableIdentity("w16f2-q4-shared-$index"))
                val c = sharedRecorder.openSession(registry(s), s.identity) as CanonicalWearableSession
                c.closeWhenQuiescent { }
            }
            sharedRecorder.close()
            val quiescenceThreads = Thread.getAllStackTraces().keys.count {
                it.name == "wearable-canonical-quiescence" && it.isAlive
            }
            assertTrue("at most one shared scheduler thread may exist, was $quiescenceThreads", quiescenceThreads <= 1)
        } finally { context.cleanup() }
    }

    // --- Q4.3 callback window after endOperation / generation change ---------------------------------------

    @Test fun liveObserverCallbackWindowAllowsOldSessionEndAndNewGenerationWithDocumentedRecorderClose() {
        val context = isolated("live-callback-window")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val observerEntered = CountDownLatch(1)
            val releaseObserver = CountDownLatch(1)
            val observerReturned = AtomicBoolean(false)
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val session1 = FakeSession(WearableIdentity("w16f2-q4-window-1"))
            val canonicalRef = AtomicReference<CanonicalWearableSession?>()
            val canonical1 = recorder.openSession(registry(session1), session1.identity) { event ->
                if (event is CanonicalWearableWriteEvent.Live) {
                    events += event
                    observerEntered.countDown()
                    assertTrue(releaseObserver.await(10, TimeUnit.SECONDS))
                    // Old observer legally invokes recorder-wide close and old-session close after the window.
                    canonicalRef.get()!!.close()
                    recorder.close()
                    observerReturned.set(true)
                }
            } as CanonicalWearableSession
            canonicalRef.set(canonical1)
            canonical1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val oldLive = storeField(recorder, "livePort")
            val executor = Executors.newFixedThreadPool(2)
            try {
                val writer = executor.submit { session1.emit(live = true, sampleId = "q4-window-gen1") }
                assertTrue("observer must run after endOperation", observerEntered.await(5, TimeUnit.SECONDS))
                assertEquals(1L, rowCount(context, "q4-window-gen1"))
                // Operation is complete: another thread can end old session and rotate to a new generation.
                canonical1.close()
                assertEquals(1, oldLive.helperCloseRequestedCount)
                assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)
                val session2 = FakeSession(WearableIdentity("w16f2-q4-window-2"))
                val canonical2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
                canonical2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                session2.emit(live = true, sampleId = "q4-window-gen2")
                assertEquals(1L, rowCount(context, "q4-window-gen2"))

                releaseObserver.countDown()
                writer.get(10, TimeUnit.SECONDS)
                assertTrue("old observer must return without self-deadlock", observerReturned.get())
                assertEquals(1, events.size)
                assertTrue((events.single() as CanonicalWearableWriteEvent.Live).outcome is
                    CanonicalObservationWriteOutcome.Inserted)
                assertEquals("documented recorder-wide close from old callback is deferred for active new session",
                    "CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
                // Active new-generation session may finish its already-open work; no new sessions may open.
                session2.emit(live = true, sampleId = "q4-window-gen2-drain")
                assertEquals(1L, rowCount(context, "q4-window-gen2-drain"))
                val rejected = try {
                    recorder.openSession(registry(FakeSession(WearableIdentity("w16f2-q4-window-new"))),
                        WearableIdentity("w16f2-q4-window-new"))
                    null
                } catch (t: Throwable) { t }
                assertTrue(rejected is IllegalStateException)
                // Old invalid token cannot write after generation change.
                session1.emit(live = true, sampleId = "q4-window-old-late")
                assertEquals(0L, rowCount(context, "q4-window-old-late"))
                canonical2.close()
                assertEquals("CLOSED", recorder.technicalDiagnostics().state)
                assertEquals(0, recorder.technicalDiagnostics().activeSessions)
                assertEquals(3L, totalRows(context))
                canonical1.close() // idempotent
                recorder.close()
            } finally {
                releaseObserver.countDown()
                executor.shutdownNow()
            }
        } finally { context.cleanup() }
    }

    @Test fun historyReportAfterGenerationChangePreservesCommittedResultAndSingleTerminalEvent() {
        val context = isolated("history-callback-window")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val observerEntered = CountDownLatch(1)
            val releaseObserver = CountDownLatch(1)
            val reports = CopyOnWriteArrayList<CanonicalObservationWriteReport>()
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            val session1 = FakeSession(WearableIdentity("w16f2-q4-hist-window-1"))
            val canonicalRef = AtomicReference<CanonicalWearableSession?>()
            val canonical1 = recorder.openSession(registry(session1), session1.identity) { event ->
                if (event is CanonicalWearableWriteEvent.History) {
                    reports += event.report
                    observerEntered.countDown()
                    assertTrue(releaseObserver.await(10, TimeUnit.SECONDS))
                    canonicalRef.get()!!.close()
                    recorder.close()
                }
            } as CanonicalWearableSession
            canonicalRef.set(canonical1)
            canonical1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session1.emit(live = false, sampleId = "q4-hist-gen1-a")
            session1.emit(live = false, sampleId = "q4-hist-gen1-b")
            val executor = Executors.newFixedThreadPool(2)
            try {
                val committer = executor.submit { session1.emitCompletedHistory() }
                assertTrue("history observer must run after atomic commit/endOperation", observerEntered.await(5, TimeUnit.SECONDS))
                assertEquals(2L, rowCount(context, "q4-hist-gen1-a") + rowCount(context, "q4-hist-gen1-b"))
                canonical1.close()
                val session2 = FakeSession(WearableIdentity("w16f2-q4-hist-window-2"))
                val canonical2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
                canonical2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                session2.emit(live = true, sampleId = "q4-hist-window-gen2-live")
                assertEquals(1L, rowCount(context, "q4-hist-window-gen2-live"))

                releaseObserver.countDown()
                committer.get(10, TimeUnit.SECONDS)
                assertEquals(1, reports.size)
                val report = reports.single()
                assertTrue("actual committed result must not be suppressed or faked", report.committed)
                assertEquals(2, report.persistedCount)
                assertTrue("no writes via invalid old token",
                    rowCount(context, "q4-hist-window-old-late") == 0L)
                session1.emit(live = false, sampleId = "q4-hist-window-old-late")
                assertEquals(0L, rowCount(context, "q4-hist-window-old-late"))
                assertEquals("one terminal history notification only",
                    1, forwarded.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
                assertEquals(1, forwarded.count { it is WearableEvent.Completed })
                assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
                canonical2.close()
                assertEquals("CLOSED", recorder.technicalDiagnostics().state)
                assertEquals(3L, totalRows(context))
            } finally {
                releaseObserver.countDown()
                executor.shutdownNow()
            }
        } finally { context.cleanup() }
    }

    @Test fun oldForwardListenerAfterGenerationChangeRunsOnceWithoutWritesOrDeadlock() {
        val context = isolated("forward-callback-window")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val forwardEntered = CountDownLatch(1)
            val releaseForward = CountDownLatch(1)
            val forwardCalls = AtomicInteger(0)
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val session1 = FakeSession(WearableIdentity("w16f2-q4-fwd-1"))
            val canonical1 = recorder.openSession(registry(session1), session1.identity, { events += it }) as CanonicalWearableSession
            canonical1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener {
                forwardCalls.incrementAndGet()
                forwardEntered.countDown()
                assertTrue(releaseForward.await(10, TimeUnit.SECONDS))
                canonical1.close()
                recorder.close()
            })
            val executor = Executors.newFixedThreadPool(2)
            try {
                val writer = executor.submit { session1.emit(live = true, sampleId = "q4-fwd-gen1") }
                assertTrue(forwardEntered.await(5, TimeUnit.SECONDS))
                canonical1.close()
                val session2 = FakeSession(WearableIdentity("w16f2-q4-fwd-2"))
                val canonical2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
                canonical2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                session2.emit(live = true, sampleId = "q4-fwd-gen2")
                releaseForward.countDown()
                writer.get(10, TimeUnit.SECONDS)
                assertEquals(1, forwardCalls.get())
                assertEquals(1, events.size)
                assertTrue((events.single() as CanonicalWearableWriteEvent.Live).record.sampleId == "q4-fwd-gen1")
                assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
                canonical2.close()
                assertEquals("CLOSED", recorder.technicalDiagnostics().state)
                assertEquals(2L, totalRows(context))
            } finally {
                releaseForward.countDown()
                executor.shutdownNow()
            }
        } finally { context.cleanup() }
    }
}
