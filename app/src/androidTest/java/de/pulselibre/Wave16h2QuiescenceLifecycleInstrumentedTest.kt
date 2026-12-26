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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16H.2 Q2/Q3 (P2-16G-3, P2-16G-4): delegate quiescence exceptions stay terminal, user callback exceptions stay
 * user errors, COMPLETED is linearized only after session release, bounded timeout/late/duplicate diagnostics remain
 * exact, and no unsafe reopen window is created before the delegate close call completes. Synthetic isolated
 * SQLite/preferences only.
 */
@RunWith(AndroidJUnit4::class)
class Wave16h2QuiescenceLifecycleInstrumentedTest {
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
            val disk = "w16h2_quiesce_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16h2-quiesce-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
        private val quiescentBeforeCallbackFailure: Throwable? = null,
        private val quiescentAfterCallbackFailure: Throwable? = null,
        private val deferQuiescent: Boolean = false,
        private val quiescentCallbacks: Int = 1,
        private val catchUserCallbackAndThrow: Throwable? = null,
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16h2-quiesce-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        @Volatile var deferredCallback: (() -> Unit)? = null
        val closeCalls = AtomicInteger(0)
        val quiescentCalls = AtomicInteger(0)
        val startCalls = AtomicInteger(0)
        @Volatile var caughtUserCallbackFailure: Throwable? = null

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            startCalls.incrementAndGet()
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
            if (deferQuiescent) {
                deferredCallback = { invokeCallbacks(onQuiescent) }
                return
            }
            invokeCallbacks(onQuiescent)
        }

        private fun invokeCallbacks(onQuiescent: () -> Unit) {
            quiescentBeforeCallbackFailure?.let { throw it }
            if (catchUserCallbackAndThrow != null) {
                try {
                    repeat(quiescentCallbacks) { onQuiescent() }
                } catch (t: Throwable) {
                    caughtUserCallbackFailure = t
                    throw catchUserCallbackAndThrow
                }
            } else {
                repeat(quiescentCallbacks) { onQuiescent() }
            }
            quiescentAfterCallbackFailure?.let { throw it }
        }

        fun invokeDeferred(times: Int = 1) {
            repeat(times) { deferredCallback?.invoke() }
        }

        fun emit(live: Boolean, sampleId: String) {
            val event = WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(72), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L, receivedAtEpochMillis = 1_800_000_000_100L,
                provenance = WearableProvenance(
                    identity.id, "w16h2-quiesce-protocol", "w16h2-quiesce-1", sampleId,
                    vendor = "w16h2-quiesce-vendor",
                    sourceKind = if (live) GenericObservationSourceKind.LIVE else GenericObservationSourceKind.HISTORY,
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
            override val id = "w16h2-quiesce-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private open class TrackingPort(
        private val live: Boolean = true,
        private val blockLive: Boolean = false,
        private val blockHistory: Boolean = false,
    ) : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val closeCount = AtomicInteger(0)
        val liveRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        val historyRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var closed = false
        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
            if (blockLive) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "live port release timed out" }
            }
            if (closed) return CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            liveRecords += observation
            return CanonicalObservationWriteOutcome.Inserted(observation)
        }
        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport {
            if (blockHistory) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "history port release timed out" }
            }
            if (closed) return CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "storage_failure", failedOperation = "closed",
            )
            if (cancelled()) return CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "cancelled", cancelled = true,
            )
            historyRecords += observations
            return CanonicalObservationWriteContract.classify(observations)
        }
        override fun close() {
            closeCount.incrementAndGet(); closed = true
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

    private fun ownedStore(recorder: WearableCanonicalRecorder, name: String): DatabaseCanonicalObservationStore =
        recorderField(recorder, name) as DatabaseCanonicalObservationStore

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun runWithTimeout(name: String, block: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, name).apply { isDaemon = true } }
        try {
            executor.submit(block).get(15, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun delegateExceptionBeforeCallbackIsTerminalAndCancelsQuiescenceWait() {
        val context = isolated("before-callback")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(
                context, quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L,
            )
            val oldLive = ownedStore(recorder, "livePort")
            val primary = IllegalStateException("w16h2-delegate-before-callback")
            val session = FakeSession(
                WearableIdentity("w16h2-before"), quiescentBeforeCallbackFailure = primary,
            )
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val thrown = try {
                canonical.closeWhenQuiescent { delivered.incrementAndGet() }; null
            } catch (t: Throwable) {
                t
            }
            assertTrue("delegate failure must propagate", thrown === primary)
            assertEquals(0, delivered.get())
            assertEquals(QuiescenceCloseState.FAILED, canonical.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, scheduler.activeCount)
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertNull("no new live listener after terminal failure", session.liveListener)
            session.invokeDeferred(2)
            assertEquals("no deferred callback may be delivered after terminal failure", 0, delivered.get())
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun callbackThenDelegateExceptionIsTerminalRetainsPrimaryAndRejectsNewResources() {
        val context = isolated("after-callback")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val oldLive = ownedStore(recorder, "livePort")
            val primary = IllegalStateException("w16h2-delegate-after-callback")
            val session = FakeSession(
                WearableIdentity("w16h2-after"), quiescentAfterCallbackFailure = primary,
            )
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val thrown = try {
                canonical.closeWhenQuiescent { delivered.incrementAndGet() }; null
            } catch (t: Throwable) {
                t
            }
            assertSame("original delegate exception must remain primary", primary, thrown)
            assertEquals("quiescence callback was entered before delegate failure", 1, delivered.get())
            assertEquals(QuiescenceCloseState.FAILED, canonical.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals("owned store closes once despite callback before failure", 1, oldLive.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)

            // No usable session/new delegate resources after post-callback failure.
            val fresh = FakeSession(WearableIdentity("w16h2-after-new"))
            val freshWrapper = recorder.openSession(registry(fresh), fresh.identity) as CanonicalWearableSession
            assertTrue(freshWrapper.isRejected)
            freshWrapper.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            assertEquals("rejected post-failure open must not start delegate collection", 0, fresh.startCalls.get())
            assertNull(fresh.liveListener)
            freshWrapper.close()
            assertEquals("rejected close must not call delegate close", 0, fresh.closeCalls.get())

            // Duplicate callbacks after terminal failure are ignored and never release/reopen again.
            session.invokeDeferred(2)
            assertNull(recorder.terminalFailureOrNull()?.suppressed?.takeIf { it.isNotEmpty() })
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
        } finally {
            context.cleanup()
        }
    }

    @Test fun userCallbackExceptionRemainsUserErrorAndDoesNotFailRecorder() {
        val context = isolated("user-callback-error")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("w16h2-user-error"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val userError = IllegalArgumentException("w16h2-user-callback-error")
            val delivered = AtomicInteger(0)
            val thrown = try {
                canonical.closeWhenQuiescent {
                    delivered.incrementAndGet()
                    throw userError
                }
                null
            } catch (t: Throwable) {
                t
            }
            assertSame("external user callback exception propagates unchanged", userError, thrown)
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals("user callback exception is not a recorder failure", "OPEN",
                recorder.technicalDiagnostics().state)
            assertNull(recorder.terminalFailureOrNull())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertTrue("user callback error must not be added as suppressed delegate failure", userError.suppressed.isEmpty())

            val s2 = FakeSession(WearableIdentity("w16h2-user-error-next"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "w16h2-user-error-write")
            assertEquals("recorder remains usable after pure user callback error", 1L,
                rowCount(context, "w16h2-user-error-write"))
            c2.close()
        } finally {
            context.cleanup()
        }
    }

    @Test fun delegateCatchingUserCallbackExceptionAndThrowingOwnFailureKeepsPrimaryAndSecondary() {
        val context = isolated("delegate-catches")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val primary = IllegalStateException("w16h2-delegate-own")
            val userError = IllegalArgumentException("w16h2-user-caught")
            val session = FakeSession(
                WearableIdentity("w16h2-catch"),
                catchUserCallbackAndThrow = primary,
            )
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            val thrown = try {
                canonical.closeWhenQuiescent {
                    delivered.incrementAndGet()
                    throw userError
                }
                null
            } catch (t: Throwable) {
                t
            }
            assertSame("delegate's own exception is primary", primary, thrown)
            assertSame("caught user callback exception retained suppressed", userError,
                session.caughtUserCallbackFailure)
            assertTrue("user callback exception attached as secondary",
                primary.suppressed.any { it === userError })
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.FAILED, canonical.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
        } finally {
            context.cleanup()
        }
    }

    @Test fun blockedInFlightWriteDelaysUserCallbackReleaseAndCompletedPublication() {
        val context = isolated("blocked-live")
        val live = TrackingPort(blockLive = true)
        val history = TrackingPort(live = false)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val session = FakeSession(WearableIdentity("w16h2-blocked-live"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val writer = executor.submit { session.emit(live = true, sampleId = "w16h2-blocked-live-row") }
            assertTrue("live write must enter external port", live.entered.await(5, TimeUnit.SECONDS))
            val delivered = AtomicInteger(0)
            val callbackSawState = java.util.concurrent.atomic.AtomicReference<QuiescenceCloseState?>()
            val callbackSawRows = AtomicInteger(-1)
            val closer = executor.submit {
                canonical.closeWhenQuiescent {
                    delivered.incrementAndGet()
                    callbackSawState.set(canonical.quiescenceState)
                    callbackSawRows.set(live.liveRecords.size)
                }
            }
            Thread.sleep(120)
            assertFalse("closer must wait for admitted live write", closer.isDone)
            assertEquals("COMPLETED must not be published while release/write blocked",
                QuiescenceCloseState.AWAITING_QUIESCENCE, canonical.quiescenceState)
            assertEquals("user callback must not run before admitted write drained", 0, delivered.get())
            live.release.countDown()
            writer.get(10, TimeUnit.SECONDS)
            closer.get(10, TimeUnit.SECONDS)
            assertEquals(1, delivered.get())
            assertEquals("user callback runs after live write drained but before COMPLETED publication",
                QuiescenceCloseState.AWAITING_QUIESCENCE, callbackSawState.get())
            assertEquals(1, callbackSawRows.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(listOf("w16h2-blocked-live-row"), live.liveRecords.map { it.sampleId })
            assertEquals(0, live.closeCount.get())
        } finally {
            live.release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun blockedHistoryCommitIsDrainedBeforeUserCallbackAndCompleted() {
        val context = isolated("blocked-history")
        val live = TrackingPort()
        val history = TrackingPort(live = false, blockHistory = true)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val session = FakeSession(WearableIdentity("w16h2-blocked-history"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emit(live = false, sampleId = "w16h2-blocked-history-1")
            session.emit(live = false, sampleId = "w16h2-blocked-history-2")
            val committer = executor.submit { session.emitCompletedHistory() }
            assertTrue("history commit must enter external port", history.entered.await(5, TimeUnit.SECONDS))
            val delivered = AtomicInteger(0)
            val closer = executor.submit { canonical.closeWhenQuiescent { delivered.incrementAndGet() } }
            Thread.sleep(120)
            assertFalse("closer must wait for admitted history commit", closer.isDone)
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, canonical.quiescenceState)
            assertEquals("user callback must wait for history commit drain", 0, delivered.get())
            history.release.countDown()
            committer.get(10, TimeUnit.SECONDS)
            closer.get(10, TimeUnit.SECONDS)
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals("closeWhenQuiescent cancellation during blocked commit must stay atomic (no partial rows)",
                0, history.historyRecords.size)
            assertTrue("cancelled in-flight commit outcome must be forwarded explicitly", forwarded.any {
                it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC &&
                    it.failure.kind == de.pulselibre.wearable.core.WearableFailureKind.CANCELLED
            })
        } finally {
            history.release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    @Test fun timeoutBeforeCallbackIsDiagnosticOnlyThenLateCallbackCompletesOnce() {
        val context = isolated("timeout-late")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(
                context, quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L,
            )
            val oldLive = ownedStore(recorder, "livePort")
            val session = FakeSession(
                WearableIdentity("w16h2-timeout"), deferQuiescent = true, quiescentCallbacks = 1,
            )
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, canonical.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, scheduler.activeCount)

            clock.addAndGet(1_001L)
            scheduler.fireDue()
            assertEquals(QuiescenceCloseState.TIMED_OUT, canonical.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(1, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])
            assertEquals("timeout must not fake quiescence callback", 0, delivered.get())
            assertEquals("timeout must not close owned resources", 0, oldLive.helperCloseRequestedCount)
            assertEquals(1, recorder.technicalDiagnostics().activeSessions)

            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_late_callback"])
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)

            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"])
            assertEquals(1, oldLive.helperCloseRequestedCount)
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(0, scheduler.activeCount)
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun callbackBeforeTimeoutCancelsTimerAndDuplicateCallbacksCountOnly() {
        val context = isolated("callback-before-timeout")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(
                context, quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L,
            )
            val session = FakeSession(
                WearableIdentity("w16h2-before-timeout"), deferQuiescent = true, quiescentCallbacks = 2,
            )
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            clock.addAndGet(500L)
            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(0, scheduler.activeCount)
            assertEquals(1, scheduler.cancelledCount)
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"])
            clock.addAndGet(2_000L)
            scheduler.fireDue()
            assertEquals(0, scheduler.firedCount)
            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(3, WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"])
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun concurrentCallbackAndTimeoutRaceKeepsConsistentLinearizedState() {
        val context = isolated("callback-timeout-race")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val recorder = WearableCanonicalRecorder(
                context, livePort = TrackingPort(), historyPort = TrackingPort(live = false),
                quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L,
            )
            repeat(10) { iteration ->
                WearableCanonicalDiagnostics.clear(context)
                val session = FakeSession(
                    WearableIdentity("w16h2-race-$iteration"), deferQuiescent = true,
                )
                val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
                val delivered = AtomicInteger(0)
                canonical.closeWhenQuiescent { delivered.incrementAndGet() }
                clock.addAndGet(1_001L)
                val start = CountDownLatch(1)
                val callbackFuture = executor.submit {
                    start.await(5, TimeUnit.SECONDS)
                    session.invokeDeferred()
                }
                val timeoutFuture = executor.submit {
                    start.await(5, TimeUnit.SECONDS)
                    try { scheduler.fireDue() } catch (_: Throwable) { }
                }
                start.countDown()
                callbackFuture.get(10, TimeUnit.SECONDS)
                timeoutFuture.get(10, TimeUnit.SECONDS)
                assertEquals("iteration $iteration: callback delivered once", 1, delivered.get())
                assertEquals("iteration $iteration: final state COMPLETED",
                    QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
                assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
                assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
                assertEquals(0, recorder.technicalDiagnostics().activeSessions)
                val snapshot = WearableCanonicalDiagnostics.read(context)
                val timeout = snapshot.counts["quiescence_timeout"] ?: 0
                val late = snapshot.counts["quiescence_late_callback"] ?: 0
                assertTrue("iteration $iteration: timeout count bounded 0..1", timeout in 0..1)
                assertEquals("iteration $iteration: late callback exactly when timed out", timeout, late)
                val dup = snapshot.counts["quiescence_duplicate_callback"] ?: 0
                assertTrue("iteration $iteration: duplicate callback never double delivers", dup in 0..1)
                assertEquals("iteration $iteration: no task left active", 0, scheduler.activeCount)
            }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun callbackDuringRecorderCloseReleasesAtQuiescenceAndNoDoubleClose() {
        val context = isolated("close-during-quiescence")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            val recorder = WearableCanonicalRecorder(
                context, quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() },
            )
            val oldLive = ownedStore(recorder, "livePort")
            val session = FakeSession(WearableIdentity("w16h2-close-pending"), deferQuiescent = true)
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, canonical.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().activeSessions)

            recorder.close()
            assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
            assertEquals(1, recorder.technicalDiagnostics().activeSessions)
            assertEquals("explicit close must not close owned resources before quiescence", 0,
                oldLive.helperCloseRequestedCount)
            val rejected = try {
                recorder.openSession(registry(FakeSession(WearableIdentity("w16h2-close-new"))),
                    WearableIdentity("w16h2-close-new"))
                null
            } catch (t: Throwable) {
                t
            }
            assertTrue("new open while closing must be rejected", rejected is IllegalStateException)
            assertTrue("no wait timer may be duplicated by rejected open", scheduler.activeCount == 1)

            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals("CLOSED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals("owned resources close exactly once at quiescence", 1, oldLive.helperCloseRequestedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)
            assertEquals(0, scheduler.activeCount)
        } finally {
            context.cleanup()
        }
    }

    @Test fun helperCleanupFailureDuringQuiescencePublishesFailedAndPreservesReleaseFailure() {
        val context = isolated("cleanup-failure")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val cleanupFailure = IllegalStateException("w16h2-owned-cleanup-failure")
            val failingStore = DatabaseCanonicalObservationStore(context, helperCloser = { db ->
                db.close()
                throw cleanupFailure
            })
            setRecorderField(recorder, "livePort", failingStore)
            val session = FakeSession(WearableIdentity("w16h2-cleanup-fail"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "w16h2-cleanup-row")
            assertEquals(1L, rowCount(context, "w16h2-cleanup-row"))
            val delivered = AtomicInteger(0)
            val thrown = try {
                canonical.closeWhenQuiescent { delivered.incrementAndGet() }
                null
            } catch (t: Throwable) {
                t
            }
            assertSame("owned helper close failure must be propagated from quiescence release", cleanupFailure, thrown)
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.FAILED, canonical.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === cleanupFailure)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(1, failingStore.helperCloseFailureCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, failingStore.helperState)
            assertTrue(thrown!!.suppressed.isEmpty())
        } finally {
            context.cleanup()
        }
    }
}
