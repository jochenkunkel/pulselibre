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
import de.pulselibre.wearable.core.WearableSessionCoordinator
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16I.1 independent review-only probes for the original W4-W8 watchpoints of PRs #1423/#1424.
 * No production change; all SQLite/preferences are synthetic and isolated, no hardware or productive data.
 *
 * W4: race between session usability check and actual delegate invocation.
 * W5: reentrant external quiescence callback (close/open/closeWhenQuiescent).
 * W6: asynchronous callback admission racing terminal delegate failure/timeout.
 * W7: rejected canonical wrapper in productive callers.
 * W8: cleanup error while an admission is being aborted.
 */
@RunWith(AndroidJUnit4::class)
class Wave16i1LifecycleWatchpointsInstrumentedTest {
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
            val disk = "w16i1_l3_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16i1-l3-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private companion object {
        val ALL_CAPABILITIES = setOf(
            WearableCapability.LIVE_METRICS,
            WearableCapability.HISTORICAL_SYNC,
            WearableCapability.DEVICE_METADATA,
            WearableCapability.ACTIVITY_DETECTION,
            WearableCapability.ACTIVITY_CONTROL,
        )
    }

    /** Set implementation that can deterministically pause the wrapper after isSessionUsable() and before delegate. */
    private class GatedCapabilities(
        private val delegate: Set<WearableCapability>,
    ) : Set<WearableCapability> by delegate {
        @Volatile private var gateElement: WearableCapability? = null
        @Volatile private var gateEntered = CountDownLatch(0)
        @Volatile private var gateRelease = CountDownLatch(0)

        fun arm(element: WearableCapability) {
            gateEntered = CountDownLatch(1)
            gateRelease = CountDownLatch(1)
            gateElement = element
        }

        fun awaitGateEntered(timeoutSeconds: Long = 5): Boolean = gateEntered.await(timeoutSeconds, TimeUnit.SECONDS)
        fun releaseGate() = gateRelease.countDown()

        override fun contains(element: WearableCapability): Boolean {
            if (element == gateElement) {
                val entered = gateEntered
                val release = gateRelease
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw AssertionError("W4 capability gate timed out")
                }
            }
            return delegate.contains(element)
        }
    }

    private class TrackingPort(
        private val live: Boolean = true,
    ) : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val closeCount = AtomicInteger(0)
        val liveRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        val historyRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        @Volatile var closed = false

        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
            if (closed) return CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            liveRecords += observation
            return CanonicalObservationWriteOutcome.Inserted(observation)
        }

        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport {
            val plan = CanonicalObservationWriteContract.classify(observations)
            if (closed) return CanonicalObservationWriteContract.rolledBackReport(plan, "storage_failure", failedOperation = "closed")
            if (cancelled()) return CanonicalObservationWriteContract.rolledBackReport(plan, "cancelled", cancelled = true)
            historyRecords += observations
            return plan
        }

        override fun close() {
            closeCount.incrementAndGet()
            closed = true
        }
    }

    private class BlockingOwnedPort : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val writeEntered = CountDownLatch(1)
        val writeRelease = CountDownLatch(1)
        val closeCount = AtomicInteger(0)
        val records = CopyOnWriteArrayList<CanonicalObservationRecord>()
        @Volatile var closed = false

        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
            writeEntered.countDown()
            if (!writeRelease.await(10, TimeUnit.SECONDS)) throw AssertionError("W6 write release timed out")
            if (closed) return CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            records += observation
            return CanonicalObservationWriteOutcome.Inserted(observation)
        }

        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport {
            writeEntered.countDown()
            if (!writeRelease.await(10, TimeUnit.SECONDS)) throw AssertionError("W6 history release timed out")
            val plan = CanonicalObservationWriteContract.classify(observations)
            if (closed) return CanonicalObservationWriteContract.rolledBackReport(plan, "storage_failure", failedOperation = "closed")
            records += observations
            return plan
        }

        override fun close() {
            closeCount.incrementAndGet()
            closed = true
        }
    }

    private enum class QuiescentMode { SYNC, DEFER, ASYNC_THEN_THROW, DEFER_THEN_THROW }
    private enum class W4PauseAt { SELECTION, OPEN }
    private enum class W4Transition { FAILED, CLOSE_REQUESTED }

    private class ProbeSession(
        override val identity: WearableIdentity,
        val profileOverride: WearableProfile? = null,
        private val closeFailure: Throwable? = null,
        private val quiescentMode: QuiescentMode = QuiescentMode.SYNC,
        private val quiescentFailure: Throwable? = null,
    ) : WearableSession {
        override val profile: WearableProfile = profileOverride ?: WearableProfile(
            "w16i1-probe-adapter",
            setOf(WearableTransport.SYNTHETIC),
            ALL_CAPABILITIES,
        )
        val bindCalls = AtomicInteger(0)
        val startCalls = AtomicInteger(0)
        val syncCalls = AtomicInteger(0)
        val metadataCalls = AtomicInteger(0)
        val endCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)
        val quiescentCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        val startAfterClose = AtomicBoolean(false)
        val syncAfterClose = AtomicBoolean(false)
        val metadataAfterClose = AtomicBoolean(false)
        val endAfterClose = AtomicBoolean(false)
        val bindAfterClose = AtomicBoolean(false)
        val throwGate = CountDownLatch(1)
        val callbackFinished = CountDownLatch(0)
        val callbackThreadFailure = AtomicReference<Throwable?>(null)
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        @Volatile var deferredCallback: (() -> Unit)? = null
        @Volatile var callbackThread: Thread? = null

        override fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation) {
            bindCalls.incrementAndGet()
            bindAfterClose.set(closed.get())
        }

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            startCalls.incrementAndGet()
            startAfterClose.set(closed.get())
            liveListener = listener
        }

        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            syncCalls.incrementAndGet()
            syncAfterClose.set(closed.get())
            historyListener = listener
            return WearableOperationHandle { _ ->
                cancelCalls.incrementAndGet()
            }
        }

        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
            metadataCalls.incrementAndGet()
            metadataAfterClose.set(closed.get())
            return WearableOperationHandle { _ ->
                cancelCalls.incrementAndGet()
            }
        }

        override fun requestEndActivity(): Boolean {
            endCalls.incrementAndGet()
            endAfterClose.set(closed.get())
            return true
        }

        override fun close() {
            closeCalls.incrementAndGet()
            closed.set(true)
            closeFailure?.let { throw it }
        }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            quiescentCalls.incrementAndGet()
            when (quiescentMode) {
                QuiescentMode.SYNC -> onQuiescent()
                QuiescentMode.DEFER -> deferredCallback = onQuiescent
                QuiescentMode.DEFER_THEN_THROW -> {
                    deferredCallback = onQuiescent
                    throw quiescentFailure ?: IllegalStateException("w16i1-configured-quiescent-failure")
                }
                QuiescentMode.ASYNC_THEN_THROW -> {
                    deferredCallback = onQuiescent
                    val thread = Thread({
                        try {
                            onQuiescent()
                        } catch (t: Throwable) {
                            callbackThreadFailure.set(t)
                        }
                    }, "w16i1-checked-callback").apply { isDaemon = true }
                    callbackThread = thread
                    thread.start()
                    if (!throwGate.await(5, TimeUnit.SECONDS)) {
                        throw AssertionError("W6 throw gate timed out")
                    }
                    throw quiescentFailure ?: IllegalStateException("w16i1-configured-async-failure")
                }
            }
        }

        fun invokeDeferred() {
            deferredCallback?.invoke() ?: error("no deferred callback")
        }

        fun awaitCallbackThread(timeoutSeconds: Long = 5) {
            callbackThread?.join(timeoutSeconds * 1_000L)
            if (callbackThread?.isAlive == true) throw AssertionError("callback thread did not finish")
        }

        fun emitLive(sampleId: String) {
            val at = 1_800_000_000_000L
            liveListener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate",
                value = WearableValue.Integer(72),
                unit = "bpm",
                measuredAtEpochMillis = at,
                receivedAtEpochMillis = at + 100L,
                provenance = WearableProvenance(
                    identity.id, "w16i1-l3-protocol", "w16i1-l3-1", sampleId,
                    vendor = "w16i1-l3-vendor",
                    sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED",
                    timeBasis = "TEST",
                ),
            )))
        }
    }

    private class ProbeAdapter(
        private val sessionFor: (WearableIdentity) -> WearableSession,
    ) : WearableAdapter {
        override val id = "w16i1-probe-adapter"
        val openCalls = AtomicInteger(0)
        override fun supports(identity: WearableIdentity) = true
        override fun profile(identity: WearableIdentity): WearableProfile =
            sessionFor(identity).profile
        override fun openSession(identity: WearableIdentity): WearableSession {
            openCalls.incrementAndGet()
            return sessionFor(identity)
        }
    }

    private fun registryFor(session: WearableSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(ProbeAdapter { session }))

    private fun recorderField(recorder: WearableCanonicalRecorder, name: String): Any? {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder)
    }

    private fun setRecorderField(recorder: WearableCanonicalRecorder, name: String, value: Any?) {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(recorder, value)
    }

    private fun sessionFlagLocked(session: CanonicalWearableSession, name: String): Any? {
        val lockField = CanonicalWearableSession::class.java.getDeclaredField("quiescenceLock")
        lockField.isAccessible = true
        val lock = lockField.get(session)!!
        val field = CanonicalWearableSession::class.java.getDeclaredField(name)
        field.isAccessible = true
        return synchronized(lock) { field.get(session) }
    }

    private fun waitForSessionFlag(
        session: CanonicalWearableSession,
        name: String,
        predicate: (Any?) -> Boolean,
        timeoutMs: Long = 5_000L,
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate(sessionFlagLocked(session, name))) return true
            Thread.sleep(5)
        }
        return predicate(sessionFlagLocked(session, name))
    }

    private fun failureOf(future: java.util.concurrent.Future<*>): Throwable? = try {
        future.get(10, TimeUnit.SECONDS)
        null
    } catch (e: ExecutionException) {
        e.cause
    }

    // ---------------------------------------------------------------------------------------------
    // W4 - race between isSessionUsable() and the delegate invocation
    // ---------------------------------------------------------------------------------------------

    @Test fun w4StartCollectionCanInvokeDelegateAfterSessionClose() {
        val context = isolated("w4-start")
        val executor = Executors.newSingleThreadExecutor()
        val gate = GatedCapabilities(ALL_CAPABILITIES)
        val delegate = ProbeSession(
            WearableIdentity("w4-start"), profileOverride = WearableProfile("w16i1-probe-adapter", setOf(WearableTransport.SYNTHETIC), gate),
        )
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = TrackingPort(), historyPort = TrackingPort(live = false))
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            gate.arm(WearableCapability.LIVE_METRICS)
            val startFuture = executor.submit {
                session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            }
            assertTrue("startCollection must pause after isSessionUsable", gate.awaitGateEntered())
            assertEquals("delegate must not be called while paused before close", 0, delegate.startCalls.get())
            session.close()
            assertTrue("delegate was already closed", delegate.closed.get())
            assertEquals(1, delegate.closeCalls.get())
            gate.releaseGate()
            startFuture.get(10, TimeUnit.SECONDS)
            assertEquals("delegate.startCollection invoked after delegate close", 1, delegate.startCalls.get())
            assertTrue("delegate observed closed at entry", delegate.startAfterClose.get())
            assertNotNull("live listener installed on closed delegate", delegate.liveListener)
            println("W16I1_W4 method=startCollection delegateCalls=${delegate.startCalls.get()} " +
                "afterDelegateClose=${delegate.startAfterClose.get()} closeCalls=${delegate.closeCalls.get()}")
        } finally {
            gate.releaseGate()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w4RefreshMetadataCanInvokeDelegateAfterSessionClose() {
        val context = isolated("w4-metadata")
        val executor = Executors.newSingleThreadExecutor()
        val gate = GatedCapabilities(ALL_CAPABILITIES)
        val delegate = ProbeSession(
            WearableIdentity("w4-metadata"), profileOverride = WearableProfile("w16i1-probe-adapter", setOf(WearableTransport.SYNTHETIC), gate),
        )
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = TrackingPort(), historyPort = TrackingPort(live = false))
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            gate.arm(WearableCapability.DEVICE_METADATA)
            val metadataFuture = executor.submit<WearableOperationHandle> {
                session.refreshMetadata(WearableEventListener { })
            }
            assertTrue("refreshMetadata must pause after isSessionUsable", gate.awaitGateEntered())
            assertEquals(0, delegate.metadataCalls.get())
            session.close()
            assertTrue(delegate.closed.get())
            gate.releaseGate()
            val handle = metadataFuture.get(10, TimeUnit.SECONDS)
            assertNotNull(handle)
            assertEquals("delegate.refreshMetadata invoked after delegate close", 1, delegate.metadataCalls.get())
            assertTrue(delegate.metadataAfterClose.get())
            println("W16I1_W4 method=refreshMetadata delegateCalls=${delegate.metadataCalls.get()} " +
                "afterDelegateClose=${delegate.metadataAfterClose.get()} closeCalls=${delegate.closeCalls.get()}")
        } finally {
            gate.releaseGate()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w4RequestEndActivityCanInvokeDelegateAfterSessionClose() {
        val context = isolated("w4-end")
        val executor = Executors.newSingleThreadExecutor()
        val gate = GatedCapabilities(ALL_CAPABILITIES)
        val delegate = ProbeSession(
            WearableIdentity("w4-end"), profileOverride = WearableProfile("w16i1-probe-adapter", setOf(WearableTransport.SYNTHETIC), gate),
        )
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = TrackingPort(), historyPort = TrackingPort(live = false))
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            gate.arm(WearableCapability.ACTIVITY_CONTROL)
            val endFuture = executor.submit<Boolean> { session.requestEndActivity() }
            assertTrue("requestEndActivity must pause after isSessionUsable", gate.awaitGateEntered())
            assertEquals(0, delegate.endCalls.get())
            session.close()
            assertTrue(delegate.closed.get())
            gate.releaseGate()
            assertTrue("delegate result returned after close", endFuture.get(10, TimeUnit.SECONDS))
            assertEquals("delegate.requestEndActivity invoked after delegate close", 1, delegate.endCalls.get())
            assertTrue(delegate.endAfterClose.get())
            println("W16I1_W4 method=requestEndActivity delegateCalls=${delegate.endCalls.get()} " +
                "afterDelegateClose=${delegate.endAfterClose.get()} result=true")
        } finally {
            gate.releaseGate()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w4DelegateCallCanStartAfterRecorderCloseInitiated() {
        val context = isolated("w4-recorder-close")
        val executor = Executors.newSingleThreadExecutor()
        val gate = GatedCapabilities(ALL_CAPABILITIES)
        val delegate = ProbeSession(
            WearableIdentity("w4-recorder-close"), profileOverride = WearableProfile("w16i1-probe-adapter", setOf(WearableTransport.SYNTHETIC), gate),
        )
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = TrackingPort(), historyPort = TrackingPort(live = false))
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            gate.arm(WearableCapability.LIVE_METRICS)
            val startFuture = executor.submit {
                session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            }
            assertTrue(gate.awaitGateEntered())
            recorder.close()
            assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
            assertEquals("delegate close is deferred until session release", 0, delegate.closeCalls.get())
            assertEquals("no delegate start before the usability window resumes", 0, delegate.startCalls.get())
            gate.releaseGate()
            startFuture.get(10, TimeUnit.SECONDS)
            assertEquals("delegate.startCollection invoked after recorder.close", 1, delegate.startCalls.get())
            assertNotNull(delegate.liveListener)
            assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
            session.close()
            assertEquals("CLOSED", recorder.technicalDiagnostics().state)
            println("W16I1_W4 method=startCollection trigger=recorderClose delegatedStarts=${delegate.startCalls.get()} " +
                "finalRecorderState=${recorder.technicalDiagnostics().state}")
        } finally {
            gate.releaseGate()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w4DelegateCallCanStartAfterTerminalRecorderFailure() {
        val context = isolated("w4-terminal-fail")
        val executor = Executors.newSingleThreadExecutor()
        val gate = GatedCapabilities(ALL_CAPABILITIES)
        val delegate = ProbeSession(
            WearableIdentity("w4-terminal-active"), profileOverride = WearableProfile("w16i1-probe-adapter", setOf(WearableTransport.SYNTHETIC), gate),
        )
        val primary = IllegalStateException("w16i1-w4-primary")
        val failing = ProbeSession(WearableIdentity("w4-terminal-failing"), closeFailure = primary)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = TrackingPort(), historyPort = TrackingPort(live = false))
            val failingSession = recorder.openSession(registryFor(failing), failing.identity) as CanonicalWearableSession
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            gate.arm(WearableCapability.LIVE_METRICS)
            val startFuture = executor.submit {
                session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            }
            assertTrue(gate.awaitGateEntered())
            val thrown = try {
                failingSession.close(); null
            } catch (t: Throwable) {
                t
            }
            assertSame(primary, thrown)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, delegate.startCalls.get())
            gate.releaseGate()
            startFuture.get(10, TimeUnit.SECONDS)
            assertEquals("delegate.startCollection invoked after terminal FAILED", 1, delegate.startCalls.get())
            assertNotNull("live listener installed after terminal FAILED", delegate.liveListener)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            session.close()
            assertEquals(1, delegate.closeCalls.get())
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            println("W16I1_W4 method=startCollection trigger=terminalFailed recorderState=${recorder.technicalDiagnostics().state} " +
                "delegatedStarts=${delegate.startCalls.get()} activeAfter=${recorder.technicalDiagnostics().activeSessions}")
        } finally {
            gate.releaseGate()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w4ReleasedGenerationRejectsStaleSessionWithoutDelegateCalls() {
        val context = isolated("w4-generation")
        val oldDelegate = ProbeSession(WearableIdentity("w4-generation-old"))
        val newDelegate = ProbeSession(WearableIdentity("w4-generation-new"))
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = TrackingPort(), historyPort = TrackingPort(live = false))
            val old = recorder.openSession(registryFor(oldDelegate), oldDelegate.identity) as CanonicalWearableSession
            old.close()
            val fresh = recorder.openSession(registryFor(newDelegate), newDelegate.identity) as CanonicalWearableSession
            assertFalse(fresh.isRejected)
            val events = CopyOnWriteArrayList<WearableEvent>()
            val listener = WearableEventListener { events += it }
            old.startCollection(WearableCollectionMode.FULL_RECORDING, listener)
            old.refreshMetadata(listener)
            old.syncHistory(WearableSyncReason.MANUAL, listener).cancel("stale")
            assertFalse(old.requestEndActivity())
            val reservation = WearableSessionCoordinator.reserve(WearableSessionCoordinator.JobKind.OTHER)!!
            try {
                old.bindTransportReservation(reservation)
            } finally {
                WearableSessionCoordinator.releaseReservation(reservation)
            }
            assertEquals(0, oldDelegate.startCalls.get())
            assertEquals(0, oldDelegate.metadataCalls.get())
            assertEquals(0, oldDelegate.syncCalls.get())
            assertEquals(0, oldDelegate.endCalls.get())
            assertEquals(0, oldDelegate.bindCalls.get())
            assertEquals(0, newDelegate.startCalls.get())
            assertTrue(events.filterIsInstance<WearableEvent.Failed>().any {
                it.operation == WearableOperation.FULL_RECORDING &&
                    it.failure.safeMessage == "canonical_session_inactive"
            })
            fresh.close()
            println("W16I1_W4 staleAfterGeneration oldDelegateCalls=0 newDelegateCalls=0 failures=" +
                events.filterIsInstance<WearableEvent.Failed>().size)
        } finally {
            context.cleanup()
        }
    }

    @Test fun w4SyncHistoryOuterCapabilityWindowRechecksTokenBeforeDelegate() {
        val context = isolated("w4-sync-outer")
        val executor = Executors.newSingleThreadExecutor()
        val gate = GatedCapabilities(ALL_CAPABILITIES)
        val delegate = ProbeSession(
            WearableIdentity("w4-sync-outer"),
            profileOverride = WearableProfile("w16i1-probe-adapter", setOf(WearableTransport.SYNTHETIC), gate),
        )
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = TrackingPort(), historyPort = TrackingPort(live = false))
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            gate.arm(WearableCapability.HISTORICAL_SYNC)
            val events = CopyOnWriteArrayList<WearableEvent>()
            val syncFuture = executor.submit<WearableOperationHandle> {
                session.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { events += it })
            }
            assertTrue("syncHistory must pause in capability check after outer usability check", gate.awaitGateEntered())
            assertEquals(0, delegate.syncCalls.get())
            session.close()
            assertTrue(delegate.closed.get())
            gate.releaseGate()
            val handle = syncFuture.get(10, TimeUnit.SECONDS)
            handle.cancel("review")
            assertEquals("inner HistorySession check prevents delegate call after close", 0, delegate.syncCalls.get())
            assertEquals(1, events.size)
            val failed = events.single() as WearableEvent.Failed
            assertEquals(WearableOperation.HISTORICAL_SYNC, failed.operation)
            assertEquals("canonical_history_session_inactive", failed.failure.safeMessage)
            println("W16I1_W4 method=syncHistory outerCapabilityWindow delegateCalls=${delegate.syncCalls.get()} " +
                "failure=${failed.failure.safeMessage}")
        } finally {
            gate.releaseGate()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w4TerminalAndExplicitCloseDuringAdapterSelectionOrOpenNeverPublishUsableSession() {
        for (pauseAt in W4PauseAt.values()) {
            for (transition in W4Transition.values()) {
                val context = isolated("w4-admission-${pauseAt.name.lowercase()}-${transition.name.lowercase()}")
                val externalLive = TrackingPort()
                val primary = IllegalStateException("w16i1a-w4-terminal")
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val late = ProbeSession(WearableIdentity("w16i1a-${pauseAt.name}-${transition.name}"))
                val openCalls = AtomicInteger(0)
                val supportsCalls = AtomicInteger(0)
                val adapter = object : WearableAdapter {
                    override val id = "w16i1a-gated-${pauseAt.name}-${transition.name}"
                    override fun supports(identity: WearableIdentity): Boolean {
                        supportsCalls.incrementAndGet()
                        if (pauseAt == W4PauseAt.SELECTION) {
                            entered.countDown()
                            if (!release.await(10, TimeUnit.SECONDS)) {
                                throw AssertionError("W4 selection barrier timed out")
                            }
                        }
                        return true
                    }
                    override fun profile(identity: WearableIdentity) = late.profile
                    override fun openSession(identity: WearableIdentity): WearableSession {
                        openCalls.incrementAndGet()
                        if (pauseAt == W4PauseAt.OPEN) {
                            entered.countDown()
                            if (!release.await(10, TimeUnit.SECONDS)) {
                                throw AssertionError("W4 adapter-open barrier timed out")
                            }
                        }
                        return late
                    }
                }
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val recorder = WearableCanonicalRecorder(context, livePort = externalLive)
                    val ownedHistory = recorderField(recorder, "historyPort") as DatabaseCanonicalObservationStore
                    var failing: CanonicalWearableSession? = null
                    if (transition == W4Transition.FAILED) {
                        val existing = ProbeSession(
                            WearableIdentity("w16i1a-w4-failing-${pauseAt.name}"),
                            closeFailure = primary,
                        )
                        failing = recorder.openSession(registryFor(existing), existing.identity) as CanonicalWearableSession
                    }

                    val openFuture = executor.submit<WearableSession?> {
                        recorder.openSession(WearableAdapterRegistry(listOf(adapter)), late.identity)
                    }
                    assertTrue("$pauseAt must be reached before transition", entered.await(5, TimeUnit.SECONDS))
                    if (transition == W4Transition.FAILED) {
                        val thrown = try {
                            failing!!.close()
                            null
                        } catch (t: Throwable) {
                            t
                        }
                        assertSame(primary, thrown)
                        assertEquals("FAILED", recorder.technicalDiagnostics().state)
                    } else {
                        recorder.close()
                        assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
                    }
                    assertEquals("owned history store stays open until admission abort", 0,
                        ownedHistory.helperCloseRequestedCount)
                    assertEquals("external live port remains caller-owned", 0, externalLive.closeCount.get())

                    release.countDown()
                    val publishedOrThrown = try {
                        openFuture.get(10, TimeUnit.SECONDS)
                    } catch (e: ExecutionException) {
                        e.cause
                    }
                    assertEquals("adapter selected once", 1, supportsCalls.get())
                    assertEquals(
                        "admitted selection can finish, but no usable session may be published after transition",
                        1, openCalls.get(),
                    )
                    assertEquals("late adapter session gets exactly one cleanup attempt", 1, late.closeCalls.get())
                    assertEquals(0, late.startCalls.get())
                    assertEquals(0, late.syncCalls.get())
                    assertEquals(0, late.bindCalls.get())
                    assertEquals(0, late.metadataCalls.get())
                    assertEquals(0, late.endCalls.get())
                    assertEquals(0, recorder.technicalDiagnostics().activeSessions)
                    assertEquals("owned default history store cleaned exactly once", 1,
                        ownedHistory.helperCloseRequestedCount)
                    assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, ownedHistory.helperState)
                    assertEquals("caller-owned external port remains open", 0, externalLive.closeCount.get())

                    if (transition == W4Transition.FAILED) {
                        val rejected = publishedOrThrown as CanonicalWearableSession
                        assertTrue(rejected.isRejected)
                        assertSame(primary, rejected.terminalFailureOrNull())
                        assertEquals("FAILED", recorder.technicalDiagnostics().state)
                        rejected.close()
                        assertEquals(1, late.closeCalls.get())
                    } else {
                        assertTrue("explicit close rejects in-flight open: $publishedOrThrown",
                            publishedOrThrown is IllegalStateException)
                        assertEquals("CLOSED", recorder.technicalDiagnostics().state)
                        assertNull(recorder.terminalFailureOrNull())
                    }
                    println("W16I1A_W4 pause=$pauseAt transition=$transition supports=${supportsCalls.get()} " +
                        "adapterOpens=${openCalls.get()} lateClose=${late.closeCalls.get()} ownedClose=1 externalClose=0 " +
                        "publishedUsable=false final=${recorder.technicalDiagnostics().state}")
                } finally {
                    release.countDown()
                    executor.shutdownNow()
                    executor.awaitTermination(5, TimeUnit.SECONDS)
                    context.cleanup()
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // W5 - reentrant external quiescence callback
    // ---------------------------------------------------------------------------------------------

    @Test fun w5ReentrantCallbackCanCloseOpenNewSessionWithoutDeadlock() {
        val context = isolated("w5-open")
        val executor = Executors.newSingleThreadExecutor()
        val live = TrackingPort()
        val history = TrackingPort(live = false)
        val delegate = ProbeSession(WearableIdentity("w5-open-old"), quiescentMode = QuiescentMode.DEFER)
        val freshDelegate = ProbeSession(WearableIdentity("w5-open-new"))
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val callbackState = AtomicReference<QuiescenceCloseState?>()
            val callbackActive = AtomicInteger(-1)
            val secondCloseWhenQuiescentCalls = AtomicInteger(0)
            val openedFresh = AtomicReference<CanonicalWearableSession?>()
            session.closeWhenQuiescent {
                delivered.incrementAndGet()
                callbackState.set(session.quiescenceState)
                callbackActive.set(recorder.technicalDiagnostics().activeSessions)
                session.close()
                session.closeWhenQuiescent { secondCloseWhenQuiescentCalls.incrementAndGet() }
                openedFresh.set(
                    recorder.openSession(registryFor(freshDelegate), freshDelegate.identity) as CanonicalWearableSession
                )
            }
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, session.quiescenceState)
            val callbackFuture = executor.submit { delegate.invokeDeferred() }
            callbackFuture.get(10, TimeUnit.SECONDS)
            assertEquals("callback delivered exactly once", 1, delivered.get())
            assertEquals("old session not released before external callback", QuiescenceCloseState.AWAITING_QUIESCENCE, callbackState.get())
            assertEquals("old session still counted during callback", 1, callbackActive.get())
            assertEquals(0, secondCloseWhenQuiescentCalls.get())
            assertEquals(QuiescenceCloseState.COMPLETED, session.quiescenceState)
            assertEquals(0, delegate.closeCalls.get())
            assertEquals("new session admitted from callback remains active", 1, recorder.technicalDiagnostics().activeSessions)
            assertEquals("OPEN", recorder.technicalDiagnostics().state)
            assertEquals(1L, recorder.technicalDiagnostics().generationOrdinal)
            val fresh = openedFresh.get()!!
            assertFalse("new session is not rejected", fresh.isRejected)
            assertEquals(0, freshDelegate.startCalls.get())
            fresh.close()
            assertEquals(1, freshDelegate.closeCalls.get())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals("owned external ports never closed", 0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
            println("W16I1_W5 callback=session.close+closeWhenQuiescent+openSession delivered=1 " +
                "callbackState=${callbackState.get()} finalOld=${session.quiescenceState} " +
                "newActiveDuringCallbackThenClosed generation=${recorder.technicalDiagnostics().generationOrdinal}")
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w5ReentrantCallbackRecorderCloseCompletesWithoutSelfDeadlock() {
        val context = isolated("w5-close")
        val executor = Executors.newSingleThreadExecutor()
        val delegate = ProbeSession(WearableIdentity("w5-close-old"), quiescentMode = QuiescentMode.DEFER)
        val secondDelegate = ProbeSession(WearableIdentity("w5-close-new"))
        val secondAdapter = ProbeAdapter { secondDelegate }
        try {
            val recorder = WearableCanonicalRecorder(context)
            val oldLive = recorderField(recorder, "livePort") as DatabaseCanonicalObservationStore
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val recorderStateInside = AtomicReference<String?>()
            val openDuringClose = AtomicReference<Throwable?>()
            session.closeWhenQuiescent {
                delivered.incrementAndGet()
                session.close()
                recorder.close()
                recorderStateInside.set(recorder.technicalDiagnostics().state)
                openDuringClose.set(try {
                    recorder.openSession(WearableAdapterRegistry(listOf(secondAdapter)), secondDelegate.identity)
                    null
                } catch (t: Throwable) {
                    t
                })
                session.closeWhenQuiescent { }
            }
            val callbackFuture = executor.submit { delegate.invokeDeferred() }
            callbackFuture.get(10, TimeUnit.SECONDS)
            assertEquals(1, delivered.get())
            assertEquals("CLOSE_REQUESTED", recorderStateInside.get())
            assertTrue("open while close requested must throw closing", openDuringClose.get() is IllegalStateException)
            assertEquals("no second adapter open under close request", 0, secondAdapter.openCalls.get())
            assertEquals(QuiescenceCloseState.COMPLETED, session.quiescenceState)
            assertEquals("CLOSED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertNull(recorder.terminalFailureOrNull())
            assertEquals("owned live store closed exactly once", 1, oldLive.helperCloseRequestedCount)
            println("W16I1_W5 callback=recorder.close+openSession delivered=1 stateInside=${recorderStateInside.get()} " +
                "finalRecorder=${recorder.technicalDiagnostics().state} ownedCloseRequested=${oldLive.helperCloseRequestedCount}")
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w5ReentrantQuiescenceCallbackWaitsForAdmittedWriteThenClosesWithoutDoubleRelease() {
        val context = isolated("w5-write-reentrant")
        val executor = Executors.newFixedThreadPool(2)
        val live = BlockingOwnedPort()
        val history = TrackingPort(live = false)
        val delegate = ProbeSession(
            WearableIdentity("w16i1a-w5-write"),
            quiescentMode = QuiescentMode.DEFER,
        )
        val fresh = ProbeSession(WearableIdentity("w16i1a-w5-write-reopen"))
        val freshAdapter = ProbeAdapter { fresh }
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val writeFuture = executor.submit { delegate.emitLive("w16i1a-w5-admitted-row") }
            assertTrue("admitted write reaches blocking port", live.writeEntered.await(5, TimeUnit.SECONDS))
            assertEquals(1, recorder.technicalDiagnostics().inFlightOperations)

            val delivered = AtomicInteger(0)
            val nestedCallback = AtomicInteger(0)
            val callbackState = AtomicReference<QuiescenceCloseState?>()
            val callbackActive = AtomicInteger(-1)
            val reopenFailure = AtomicReference<Throwable?>()
            session.closeWhenQuiescent {
                delivered.incrementAndGet()
                callbackState.set(session.quiescenceState)
                callbackActive.set(recorder.technicalDiagnostics().activeSessions)
                session.close()
                session.closeWhenQuiescent { nestedCallback.incrementAndGet() }
                recorder.close()
                reopenFailure.set(try {
                    recorder.openSession(WearableAdapterRegistry(listOf(freshAdapter)), fresh.identity)
                    null
                } catch (t: Throwable) {
                    t
                })
            }
            val callbackFuture = executor.submit { delegate.invokeDeferred() }
            assertTrue("delegate callback is admitted while write remains in flight",
                waitForSessionFlag(session, "quiescenceCallbackSeen", predicate = { it == true }))
            assertEquals(0, delivered.get())
            assertFalse("callback thread waits for admitted write drain", callbackFuture.isDone)
            assertEquals(0, live.closeCount.get())

            live.writeRelease.countDown()
            writeFuture.get(10, TimeUnit.SECONDS)
            callbackFuture.get(10, TimeUnit.SECONDS)

            assertEquals(listOf("w16i1a-w5-admitted-row"), live.records.map { it.sampleId })
            assertEquals(1, delivered.get())
            assertEquals(0, nestedCallback.get())
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, callbackState.get())
            assertEquals(1, callbackActive.get())
            assertTrue(reopenFailure.get() is IllegalStateException)
            assertEquals(0, freshAdapter.openCalls.get())
            assertEquals(QuiescenceCloseState.COMPLETED, session.quiescenceState)
            assertEquals("CLOSED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().inFlightOperations)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals("explicit recorder close rotates the generation exactly once", 2L,
                recorder.technicalDiagnostics().generationOrdinal)
            assertEquals(0, delegate.closeCalls.get())
            assertEquals("external live port remains caller-owned", 0, live.closeCount.get())
            assertEquals("external history port remains caller-owned", 0, history.closeCount.get())
            println("W16I1A_W5 admittedWrite=${live.records.size} callback=${delivered.get()} " +
                "nested=${nestedCallback.get()} activeInCallback=${callbackActive.get()} " +
                "reopenRejected=${reopenFailure.get() is IllegalStateException} final=${recorder.technicalDiagnostics().state}")
        } finally {
            live.writeRelease.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // W6 - asynchronous callback racing terminal delegate failure and timeout
    // ---------------------------------------------------------------------------------------------

    @Test fun w6AcceptedCallbackRacingDelegateFailureNeverCompletesOrReopens() {
        val context = isolated("w6-race")
        val executor = Executors.newFixedThreadPool(2)
        val port = BlockingOwnedPort()
        val primary = IllegalStateException("w16i1-w6-primary")
        val delegate = ProbeSession(
            WearableIdentity("w6-race-session"),
            quiescentMode = QuiescentMode.ASYNC_THEN_THROW,
            quiescentFailure = primary,
        )
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(context)
            setRecorderField(recorder, "livePort", port)
            setRecorderField(recorder, "historyPort", port)
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val writerFuture = executor.submit { delegate.emitLive("w16i1-w6-row") }
            assertTrue("admitted live write must be in flight", port.writeEntered.await(5, TimeUnit.SECONDS))
            assertEquals(1, recorder.technicalDiagnostics().inFlightOperations)

            val delivered = AtomicInteger(0)
            val callbackState = AtomicReference<QuiescenceCloseState?>()
            val closerFuture = executor.submit {
                session.closeWhenQuiescent {
                    delivered.incrementAndGet()
                    callbackState.set(session.quiescenceState)
                }
            }
            assertTrue("callback must be accepted and wait on admitted write",
                waitForSessionFlag(session, "quiescenceCallbackSeen", predicate = { it == true }))
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, session.quiescenceState)
            assertEquals(0, delivered.get())
            assertFalse("closer waits for delegate close call", closerFuture.isDone)
            assertEquals("owned port must not close while write is in flight", 0, port.closeCount.get())

            delegate.throwGate.countDown()
            assertTrue("delegate failure must be registered before callback continues",
                waitForSessionFlag(session, "quiescenceDelegateFailed", predicate = { it != null }))
            assertFalse("failure release must still wait for admitted write", closerFuture.isDone)
            assertTrue("accepted callback must still wait for write drain", delegate.callbackThread?.isAlive == true)
            assertEquals("user callback not delivered before admitted write drains", 0, delivered.get())
            assertEquals(0, port.closeCount.get())

            port.writeRelease.countDown()
            writerFuture.get(10, TimeUnit.SECONDS)
            val primaryThrown = failureOf(closerFuture)
            assertSame("delegate primary failure propagates unchanged", primary, primaryThrown)
            delegate.awaitCallbackThread()
            assertNull("accepted callback itself did not fail", delegate.callbackThreadFailure.get())

            assertEquals("already accepted callback delivered at most/ exactly once", 1, delivered.get())
            assertTrue("callback never observes COMPLETED", callbackState.get() != QuiescenceCloseState.COMPLETED)
            assertEquals("terminal failure state", QuiescenceCloseState.FAILED, session.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertSame(primary, recorder.terminalFailureOrNull())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().inFlightOperations)
            assertEquals(1L, recorder.technicalDiagnostics().generationOrdinal)
            assertEquals("owned port closed exactly once after write drain", 1, port.closeCount.get())
            assertEquals("admitted write completed once", listOf("w16i1-w6-row"), port.records.map { it.sampleId })

            val fresh = ProbeSession(WearableIdentity("w6-race-new"))
            val freshAdapter = ProbeAdapter { fresh }
            val rejected = recorder.openSession(WearableAdapterRegistry(listOf(freshAdapter)), fresh.identity) as CanonicalWearableSession
            assertTrue(rejected.isRejected)
            assertSame(primary, rejected.terminalFailureOrNull())
            assertEquals(0, freshAdapter.openCalls.get())
            rejected.close()
            assertEquals(0, fresh.closeCalls.get())

            val duplicateFuture = executor.submit {
                delegate.invokeDeferred() // invokes the wrapper callback again after terminal failure
            }
            duplicateFuture.get(10, TimeUnit.SECONDS)
            assertEquals("duplicate/late callback never delivers user callback again", 1, delivered.get())
            assertEquals(QuiescenceCloseState.FAILED, session.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(1, port.closeCount.get())
            assertEquals(1L, recorder.technicalDiagnostics().generationOrdinal)
            val duplicateCount = WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"] ?: 0
            assertTrue("duplicate callback diagnosed", duplicateCount >= 1)
            println("W16I1_W6 acceptedCallbackRacingDelegateFailure primaryPreserved=true delivered=${delivered.get()} " +
                "callbackStateObserved=${callbackState.get()} finalState=${session.quiescenceState} " +
                "portCloses=${port.closeCount.get()} rows=${port.records.size} duplicateDiag=$duplicateCount")
        } finally {
            port.writeRelease.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun w6CallbackAdmissionBeatsTimeoutWithoutFalseTimeoutOrMissingCompletion() {
        val context = isolated("w6-timeout-race")
        val executor = Executors.newFixedThreadPool(2)
        val port = BlockingOwnedPort()
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualScheduler { clock.get() }
        val delegate = ProbeSession(WearableIdentity("w6-timeout-race"), quiescentMode = QuiescentMode.DEFER)
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(
                context, quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L,
            )
            setRecorderField(recorder, "livePort", port)
            setRecorderField(recorder, "historyPort", port)
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val writerFuture = executor.submit { delegate.emitLive("w16i1-w6-timeout-row") }
            assertTrue(port.writeEntered.await(5, TimeUnit.SECONDS))
            val delivered = AtomicInteger(0)
            session.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, session.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)

            val callbackFuture = executor.submit { delegate.invokeDeferred() }
            assertTrue("callback admitted and waiting on admitted write",
                waitForSessionFlag(session, "quiescenceCallbackSeen", predicate = { it == true }))
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            clock.addAndGet(1_001L)
            scheduler.fireDue()
            assertEquals("admitted callback prevents TIMED_OUT transition", QuiescenceCloseState.AWAITING_QUIESCENCE, session.quiescenceState)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"] ?: 0)
            assertEquals(0, delivered.get())
            assertEquals(0, port.closeCount.get())

            port.writeRelease.countDown()
            writerFuture.get(10, TimeUnit.SECONDS)
            callbackFuture.get(10, TimeUnit.SECONDS)
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, session.quiescenceState)
            assertEquals("OPEN", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, scheduler.activeCount)
            assertEquals(1, port.closeCount.get())
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"] ?: 0)
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_late_callback"] ?: 0)
            println("W16I1_W6 callbackAdmissionVsTimeout final=${session.quiescenceState} delivered=${delivered.get()} " +
                "timeoutDiag=${WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"] ?: 0} " +
                "portCloses=${port.closeCount.get()}")
        } finally {
            port.writeRelease.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun w6DelegateFailureBeforeDeferredCallbackCancelsTimeoutAndIgnoresLateCallback() {
        val context = isolated("w6-defer-throw")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualScheduler { clock.get() }
        val port = BlockingOwnedPort()
        port.writeRelease.countDown() // no blocked write in this scenario
        val primary = IllegalStateException("w16i1-w6-defer-primary")
        val delegate = ProbeSession(
            WearableIdentity("w6-defer-throw"),
            quiescentMode = QuiescentMode.DEFER_THEN_THROW,
            quiescentFailure = primary,
        )
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(
                context, quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L,
            )
            setRecorderField(recorder, "livePort", port)
            setRecorderField(recorder, "historyPort", port)
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val thrown = try {
                session.closeWhenQuiescent { delivered.incrementAndGet() }
                null
            } catch (t: Throwable) {
                t
            }
            assertSame(primary, thrown)
            assertEquals(0, delivered.get())
            assertEquals(QuiescenceCloseState.FAILED, session.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals("quiescence timer cancelled on terminal failure", 0, scheduler.activeCount)
            assertEquals(1, port.closeCount.get())
            val beforeLate = WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"] ?: 0

            delegate.invokeDeferred()
            assertEquals("late callback must not deliver user callback", 0, delivered.get())
            assertEquals(QuiescenceCloseState.FAILED, session.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(1, port.closeCount.get())
            assertEquals("late callback diagnosed only as duplicate", beforeLate + 1,
                WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"] ?: 0)
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"] ?: 0)
            println("W16I1_W6 lateAfterFailure primaryPreserved=true delivered=${delivered.get()} " +
                "state=${session.quiescenceState} timerActive=${scheduler.activeCount} portCloses=${port.closeCount.get()}")
        } finally {
            scheduler.tasks.forEach { task -> task.cancelled = true }
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun w6TimeoutBeforeLateCallbackCompletesOnceWithoutDoubleRelease() {
        val context = isolated("w6-late-after-timeout")
        val executor = Executors.newSingleThreadExecutor()
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualScheduler { clock.get() }
        val port = BlockingOwnedPort()
        port.writeRelease.countDown() // no blocked write in this scenario
        val delegate = ProbeSession(WearableIdentity("w6-late-after-timeout"), quiescentMode = QuiescentMode.DEFER)
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(
                context, quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L,
            )
            setRecorderField(recorder, "livePort", port)
            setRecorderField(recorder, "historyPort", port)
            val session = recorder.openSession(registryFor(delegate), delegate.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val callbackState = AtomicReference<QuiescenceCloseState?>()
            session.closeWhenQuiescent {
                delivered.incrementAndGet()
                callbackState.set(session.quiescenceState)
            }
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, session.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)

            clock.addAndGet(1_001L)
            scheduler.fireDue()
            assertEquals(QuiescenceCloseState.TIMED_OUT, session.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"] ?: 0)
            assertEquals("timeout alone never releases active session or closes owned stores", 1,
                recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, port.closeCount.get())
            assertEquals(0, delivered.get())
            assertEquals(0, scheduler.activeCount)

            val callbackFuture = executor.submit { delegate.invokeDeferred() }
            callbackFuture.get(10, TimeUnit.SECONDS)
            assertEquals("late callback still delivered exactly once", 1, delivered.get())
            assertEquals("callback observes timed-out state, never a false COMPLETED before its drain", QuiescenceCloseState.TIMED_OUT, callbackState.get())
            assertEquals(QuiescenceCloseState.COMPLETED, session.quiescenceState)
            assertEquals("OPEN", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, port.closeCount.get())
            assertEquals(2L, recorder.technicalDiagnostics().generationOrdinal)
            val counts = WearableCanonicalDiagnostics.read(context).counts
            assertEquals(1, counts["quiescence_timeout"] ?: 0)
            assertEquals(1, counts["quiescence_late_callback"] ?: 0)
            assertEquals(0, counts["quiescence_duplicate_callback"] ?: 0)
            println("W16I1_W6 timeoutThenLateCallback delivered=1 final=${session.quiescenceState} " +
                "portCloses=${port.closeCount.get()} generation=${recorder.technicalDiagnostics().generationOrdinal} " +
                "timeoutDiag=${counts["quiescence_timeout"]} lateDiag=${counts["quiescence_late_callback"]}")
        } finally {
            scheduler.tasks.forEach { task -> task.cancelled = true }
            WearableCanonicalDiagnostics.clear(context)
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // W7 - rejected wrapper in actual productive consumers
    // ---------------------------------------------------------------------------------------------

    @Test fun w7CirqaRecorderLinkTreatsRejectedWrapperAsTypedFailureWithoutDelegateAccess() {
        val context = isolated("w7-link")
        val port = TrackingPort()
        val recorder = WearableCanonicalRecorder(context, livePort = port, historyPort = TrackingPort(live = false))
        val primary = IllegalStateException("w16i1-w7-primary-secret")
        val failing = ProbeSession(WearableIdentity("w7-failing"), closeFailure = primary)
        val unused = ProbeSession(WearableIdentity("w7-unused"))
        val unusedAdapter = ProbeAdapter { unused }
        val reservation = WearableSessionCoordinator.reserve(WearableSessionCoordinator.JobKind.OTHER)!!
        try {
            val first = recorder.openSession(registryFor(failing), failing.identity) as CanonicalWearableSession
            val thrown = try {
                first.close(); null
            } catch (t: Throwable) {
                t
            }
            assertSame(primary, thrown)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)

            val rejected = recorder.openSession(
                WearableAdapterRegistry(listOf(unusedAdapter)), unused.identity,
            ) as CanonicalWearableSession
            assertTrue(rejected.isRejected)
            assertSame(primary, rejected.terminalFailureOrNull())
            assertEquals(0, unusedAdapter.openCalls.get())

            val readings = AtomicInteger(0)
            val results = CopyOnWriteArrayList<String>()
            val link = CirqaRecorderLink(rejected)
            link.onReading = { _, _ -> readings.incrementAndGet() }
            link.startContinuousAllMetrics { results += it }
            assertEquals("rejected start must deliver exactly one typed failure result", 1, results.size)
            assertTrue("fixed safe failure code, no secret", results.single().startsWith("canonical_recorder_terminal_failure"))
            assertFalse("secret never leaked", results.single().contains("secret"))
            assertFalse("no reading forwarded", readings.get() > 0)
            assertFalse(link.requestEndActivity())
            var quiescentDelivered = false
            link.closeWhenQuiescent { quiescentDelivered = true }
            assertFalse("rejected closeWhenQuiescent emits no completion callback", quiescentDelivered)
            link.close()

            val syncEvents = CopyOnWriteArrayList<WearableEvent>()
            val syncListener = WearableEventListener { syncEvents += it }
            rejected.bindTransportReservation(reservation)
            val handle = rejected.syncHistory(WearableSyncReason.MANUAL, syncListener)
            assertEquals("rejected sync delivers immediate failure", 1, syncEvents.size)
            val failed = syncEvents.single() as WearableEvent.Failed
            assertEquals(WearableOperation.HISTORICAL_SYNC, failed.operation)
            assertTrue(failed.failure.safeMessage.startsWith("canonical_recorder_terminal_failure"))
            assertNull("sync failure has no retry delay / reconnect path", HistorySyncRetryPolicy.delayFor(failed.failure.safeMessage, 1))
            handle.cancel("review")
            rejected.close()

            assertEquals(0, unused.bindCalls.get())
            assertEquals(0, unused.startCalls.get())
            assertEquals(0, unused.syncCalls.get())
            assertEquals(0, unused.metadataCalls.get())
            assertEquals(0, unused.endCalls.get())
            assertEquals(0, unused.closeCalls.get())
            assertEquals(0, unused.quiescentCalls.get())
            println("W16I1_W7 rejectedWrapper startResult=${results.single()} delegateCalls=0 " +
                "syncImmediateFailure=1 retryDelay=null closeWhenQuiescentCallback=$quiescentDelivered")
        } finally {
            WearableSessionCoordinator.releaseReservation(reservation)
            try { recorder.close() } catch (_: Throwable) { }
            context.cleanup()
        }
    }

    @Test fun w7FreshOpenCanonicalSessionNeverProducesRejectedWrapper() {
        val context = isolated("w7-open")
        val first = ProbeSession(WearableIdentity("w7-open-first"))
        val second = ProbeSession(WearableIdentity("w7-open-second"))
        try {
            val firstWrapper = WearableAdapters.openCanonicalSession(
                context, first.identity, null, registryFor(first),
            ) as CanonicalWearableSession
            assertFalse("normal fresh recorder open is not rejected", firstWrapper.isRejected)
            assertNull(firstWrapper.rejection)
            firstWrapper.close()
            assertEquals(1, first.closeCalls.get())

            val secondWrapper = WearableAdapters.openCanonicalSession(
                context, second.identity, null, registryFor(second),
            ) as CanonicalWearableSession
            assertFalse("each productive open uses a fresh non-failed recorder", secondWrapper.isRejected)
            assertNull(secondWrapper.rejection)
            assertTrue("fresh wrapper is usable", secondWrapper.terminalFailureOrNull() == null)
            secondWrapper.close()
            assertEquals(1, second.closeCalls.get())

            val failingAdapter = ProbeAdapter { throw IllegalStateException("w7-open-throw") }
            val result = WearableAdapters.openCanonicalSession(
                context, WearableIdentity("w7-open-throw"), null, WearableAdapterRegistry(listOf(failingAdapter)),
            )
            assertNull("adapter open exception returns null, never a rejected wrapper", result)
            assertEquals(1, failingAdapter.openCalls.get())
            println("W16I1_W7 productiveOpenCanonicalSession freshNonRejected=true " +
                "secondFreshNonRejected=true adapterExceptionResult=null")
        } finally {
            context.cleanup()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // W8 - cleanup error while abandoning an admitted adapter open
    // ---------------------------------------------------------------------------------------------

    @Test fun w8CleanupFailureDuringAbortedAdmissionMustNotReopen() {
        val context = isolated("w8-close")
        val executor = Executors.newFixedThreadPool(2)
        val cleanupFailure = IllegalStateException("w16i1-w8-cleanup-failure")
        val opened = ProbeSession(WearableIdentity("w8-late-session"), closeFailure = cleanupFailure)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val adapter = ProbeAdapter {
            entered.countDown()
            if (!release.await(10, TimeUnit.SECONDS)) throw AssertionError("W8 open release timed out")
            opened
        }
        try {
            val externalLive = TrackingPort()
            val recorder = WearableCanonicalRecorder(context, livePort = externalLive)
            val oldHistory = recorderField(recorder, "historyPort") as DatabaseCanonicalObservationStore
            val openFuture = executor.submit<CanonicalWearableSession?> {
                recorder.openSession(WearableAdapterRegistry(listOf(adapter)), opened.identity)
            }
            assertTrue("adapter.openSession must be in flight", entered.await(5, TimeUnit.SECONDS))
            recorder.close()
            assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
            assertEquals("owned history store waits for admission abort", 0, oldHistory.helperCloseRequestedCount)
            assertEquals("external live port remains caller-owned", 0, externalLive.closeCount.get())
            release.countDown()
            val thrown = failureOf(openFuture)
            assertTrue("open throws closing with cleanup failure cause", thrown is IllegalStateException)
            assertSame("adapter cleanup failure preserved as cause", cleanupFailure, thrown?.cause)
            assertEquals("adapter close attempted exactly once", 1, opened.closeCalls.get())
            assertEquals("no active session remains", 0, recorder.technicalDiagnostics().activeSessions)
            assertEquals("owned history store close requested once", 1, oldHistory.helperCloseRequestedCount)
            assertEquals("external live port not closed by recorder", 0, externalLive.closeCount.get())
            val stateAfterFailure = recorder.technicalDiagnostics().state
            val terminalAfterFailure = recorder.terminalFailureOrNull()

            val next = ProbeSession(WearableIdentity("w8-next-session"))
            val nextAdapter = ProbeAdapter { next }
            val nextWrapper = try {
                recorder.openSession(WearableAdapterRegistry(listOf(nextAdapter)), next.identity)
            } catch (t: Throwable) {
                null
            }
            val reused = nextWrapper != null && !nextWrapper.isRejected
            nextWrapper?.close()
            println("W16I1_W8 abortedAdmissionCleanupFailure stateAfterFailure=$stateAfterFailure " +
                "terminalFailure=${terminalAfterFailure?.javaClass?.simpleName ?: "null"} " +
                "adapterCloseCalls=${opened.closeCalls.get()} reusableAfterCleanupFailure=$reused " +
                "nextAdapterOpenCalls=${nextAdapter.openCalls.get()} finalState=${recorder.technicalDiagnostics().state}")

            assertEquals("recorder reports CLOSED after explicit close", "CLOSED", stateAfterFailure)
            assertNull("explicit close path does not currently retain cleanup failure as terminal", terminalAfterFailure)
            assertFalse(
                "W8 contract: uncertain adapter cleanup must fail closed instead of admitting a new session",
                reused,
            )
            assertEquals("W8 contract: no adapter reopen after uncertain cleanup", 0, nextAdapter.openCalls.get())
            assertEquals("external port remains caller-owned after cleanup exception", 0, externalLive.closeCount.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun w8CleanupFailureDuringTerminalAbortedAdmissionKeepsPrimaryAndRejectsReuse() {
        val context = isolated("w8-terminal")
        val executor = Executors.newFixedThreadPool(2)
        val primary = IllegalStateException("w16i1-w8-terminal-primary")
        val cleanupFailure = IllegalStateException("w16i1-w8-late-cleanup")
        val failing = ProbeSession(WearableIdentity("w8-terminal-failing"), closeFailure = primary)
        val late = ProbeSession(WearableIdentity("w8-terminal-late"), closeFailure = cleanupFailure)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val adapter = ProbeAdapter {
            entered.countDown()
            if (!release.await(10, TimeUnit.SECONDS)) throw AssertionError("W8 terminal open release timed out")
            late
        }
        try {
            val externalLive = TrackingPort()
            val recorder = WearableCanonicalRecorder(context, livePort = externalLive)
            val oldHistory = recorderField(recorder, "historyPort") as DatabaseCanonicalObservationStore
            val failingWrapper = recorder.openSession(registryFor(failing), failing.identity) as CanonicalWearableSession
            val openFuture = executor.submit<CanonicalWearableSession?> {
                recorder.openSession(WearableAdapterRegistry(listOf(adapter)), late.identity)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val thrown = try {
                failingWrapper.close(); null
            } catch (t: Throwable) {
                t
            }
            assertSame(primary, thrown)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals("owned history store waits while late admission active", 0,
                oldHistory.helperCloseRequestedCount)
            release.countDown()
            val abandoned = openFuture.get(10, TimeUnit.SECONDS) as CanonicalWearableSession
            assertTrue("terminal abort returns explicit rejected wrapper", abandoned.isRejected)
            assertSame("primary terminal failure retained", primary, abandoned.terminalFailureOrNull())
            assertEquals("late session close attempted once", 1, late.closeCalls.get())
            assertTrue("late cleanup failure attached as suppressed secondary",
                primary.suppressed.any { it === cleanupFailure })
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertSame(primary, recorder.terminalFailureOrNull())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals("default history port closes once after late admission exits", 1,
                oldHistory.helperCloseRequestedCount)
            assertEquals("caller-owned external port remains open", 0, externalLive.closeCount.get())

            val fresh = ProbeSession(WearableIdentity("w8-terminal-new"))
            val freshAdapter = ProbeAdapter { fresh }
            val rejected = recorder.openSession(
                WearableAdapterRegistry(listOf(freshAdapter)), fresh.identity,
            ) as CanonicalWearableSession
            assertTrue(rejected.isRejected)
            assertSame(primary, rejected.terminalFailureOrNull())
            assertEquals(0, freshAdapter.openCalls.get())
            assertEquals(0, fresh.closeCalls.get())
            assertEquals("no external port close even after terminal cleanup failure", 0, externalLive.closeCount.get())
            println("W16I1_W8 terminalAbortedAdmission primaryPreserved=true " +
                "cleanupSuppressed=${primary.suppressed.any { it === cleanupFailure }} state=FAILED reuseRejected=true")
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Shared bounded one-shot scheduler for timeout probes
    // ---------------------------------------------------------------------------------------------

    private class ManualScheduler(private val clock: () -> Long) : QuiescenceScheduler {
        class Task(val dueAtMs: Long, val action: () -> Unit) {
            @Volatile var cancelled = false
            @Volatile var fired = false
        }
        val tasks = CopyOnWriteArrayList<Task>()
        val activeCount: Int get() = tasks.count { !it.cancelled && !it.fired }
        override fun schedule(delayMs: Long, onTimeout: () -> Unit): QuiescenceScheduledTask {
            val task = Task(clock() + delayMs, onTimeout)
            tasks += task
            return QuiescenceScheduledTask { task.cancelled = true }
        }
        fun fireDue() {
            val now = clock()
            tasks.filter { !it.cancelled && !it.fired && it.dueAtMs <= now }.forEach { task ->
                synchronized(task) {
                    if (!task.cancelled && !task.fired && task.dueAtMs <= now) {
                        task.fired = true
                        task.action()
                    }
                }
            }
        }
    }
}
