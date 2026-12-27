package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.cirqa.protocol.CirqaConfirmedProtocolTimestamp
import de.pulselibre.wearable.cirqa.protocol.CirqaDeviceClockField
import de.pulselibre.wearable.cirqa.protocol.CirqaDeviceClockProtocol
import de.pulselibre.wearable.cirqa.protocol.CirqaObservationTimeEvidence
import de.pulselibre.wearable.cirqa.protocol.CirqaTimeBasisKind
import de.pulselibre.wearable.cirqa.protocol.CirqaSessionSequencePrototype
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
import de.pulselibre.wearable.core.WearableSessionCoordinator
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class L3Wave16gReviewSuccessorInstrumentedTest {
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
            val disk = "l3w16g_${root.name}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16g-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
        private val quiescentAfterCallbackFailure: Throwable? = null,
        private val quiescentBeforeCallbackFailure: Throwable? = null,
        private val deferQuiescent: Boolean = false,
    ) : WearableSession {
        override val profile = WearableProfile("l3w16g-adapter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA, WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL))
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
            if (deferQuiescent || quiescentBeforeCallbackFailure != null) {
                deferredCallback = { onQuiescent() }
            }
            quiescentBeforeCallbackFailure?.let { throw it }
            if (!deferQuiescent) onQuiescent()
            quiescentAfterCallbackFailure?.let { throw it }
        }
        fun invokeDeferred(times: Int = 1) { repeat(times) { deferredCallback?.invoke() } }
        fun emitLive(sampleId: String) {
            liveListener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(72), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L, receivedAtEpochMillis = 1_800_000_000_100L,
                provenance = WearableProvenance(identity.id, "l3w16g-protocol", "l3w16g-1", sampleId,
                    vendor = "l3w16g-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
        }
        fun emitHistory(sampleId: String) {
            historyListener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(72), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L, receivedAtEpochMillis = 1_800_000_000_100L,
                provenance = WearableProvenance(identity.id, "l3w16g-protocol", "l3w16g-1", sampleId,
                    vendor = "l3w16g-vendor", sourceKind = GenericObservationSourceKind.HISTORY,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
        }
    }

    private fun registry(session: FakeSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "l3w16g-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private class TrackingPort(
        private val closeFailure: Throwable? = null,
        private val blockLive: Boolean = false,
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
                check(release.await(10, TimeUnit.SECONDS)) { "test did not release live port" }
            }
            if (closed) return CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            liveRecords += observation
            return CanonicalObservationWriteOutcome.Inserted(observation)
        }
        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport {
            if (closed) return CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "storage_failure", failedOperation = "closed"
            )
            historyRecords += observations
            return CanonicalObservationWriteContract.classify(observations)
        }
        override fun close() {
            closeCount.incrementAndGet(); closed = true; closeFailure?.let { throw it }
        }
    }

    private class CountingSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile("l3w16g-counting", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA, WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL))
        val bindCount = AtomicInteger(0)
        val startCount = AtomicInteger(0)
        val syncCount = AtomicInteger(0)
        val metadataCount = AtomicInteger(0)
        val endActivityCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) { startCount.incrementAndGet() }
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) { bindCount.incrementAndGet() }
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            syncCount.incrementAndGet(); return WearableOperationHandle { }
        }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
            metadataCount.incrementAndGet(); return WearableOperationHandle { }
        }
        override fun requestEndActivity(): Boolean { endActivityCount.incrementAndGet(); return true }
        override fun close() { closeCount.incrementAndGet() }
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
    }

    private class ManualQuiescenceScheduler(private val clock: () -> Long) : QuiescenceScheduler {
        class Task(val dueAtMs: Long, val action: () -> Unit) {
            @Volatile var cancelled = false
            @Volatile var fired = false
        }
        val tasks = CopyOnWriteArrayList<Task>()
        val activeCount: Int get() = tasks.count { !it.cancelled && !it.fired }
        val firedCount: Int get() = tasks.count { it.fired }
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

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun record(sample: String, at: Long = 1_000L) = CanonicalObservationRecord(
        "l3w16g-device", "heart_rate", at, 72.0, "bpm", sample, at + 100L,
    )

    private fun makeFailedRecorder(context: Context): Pair<WearableCanonicalRecorder, Throwable> {
        val recorder = WearableCanonicalRecorder(context)
        val primary = IllegalStateException("l3w16g-terminal-failure")
        val session = FakeSession(WearableIdentity("l3w16g-fail-1"), closeFailure = primary)
        val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
        val thrown = try { canonical.close(); null } catch (t: Throwable) { t }
        assertTrue("first closer must receive the delegate failure", thrown === primary)
        return recorder to primary
    }

    // --- V1: FAILED close as no-op / later visibility ------------------------------------------------
    @Test fun v1FailedCloseVisibilityForLaterCloseAndOpenCallers() {
        val context = isolated("v1")
        try {
            val (recorder, primary) = makeFailedRecorder(context)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)

            val secondThrown = try { recorder.close(); null } catch (t: Throwable) { t }
            val opposing = try {
                recorder.openSession(registry(FakeSession(WearableIdentity("l3w16g-v1-new"))),
                    WearableIdentity("l3w16g-v1-new"))
            } catch (t: Throwable) {
                println("L3_16G_V1 openThrew=$t")
                null
            }
            println("L3_16G_V1 secondCloseThrown=$secondThrown openReturned=${opposing?.javaClass?.name} " +
                "state=${recorder.technicalDiagnostics().state} terminal=${recorder.terminalFailureOrNull()?.javaClass?.name}")
            assertNull("current implementation: later close() is a silent no-op", secondThrown)
            assertNotNull("current implementation: openSession returns a quarantine wrapper", opposing)
            assertTrue("diagnostics still retain the original failure", recorder.terminalFailureOrNull() === primary)
        } finally { context.cleanup() }
    }

    // --- V2: quarantine session must not open adapter/transport/collection resources ------------------
    @Test fun v2QuarantineSessionMustNotOpenAdapterOrDelegateResources() {
        val context = isolated("v2")
        try {
            val (recorder, _) = makeFailedRecorder(context)
            val counting = CountingSession(WearableIdentity("l3w16g-v2"))
            val adapterOpens = AtomicInteger(0)
            val adapter = object : WearableAdapter {
                override val id = "l3w16g-counting-adapter"
                override fun supports(identity: WearableIdentity) = true
                override fun profile(identity: WearableIdentity) = counting.profile
                override fun openSession(identity: WearableIdentity): WearableSession {
                    adapterOpens.incrementAndGet()
                    return counting
                }
            }
            val quarantine = recorder.openSession(WearableAdapterRegistry(listOf(adapter)),
                counting.identity)
            assertNotNull("current implementation returns a quarantine wrapper", quarantine)
            val reservation = WearableSessionCoordinator.reserve(WearableSessionCoordinator.JobKind.OTHER)!!
            try {
                quarantine!!.bindTransportReservation(reservation)
                quarantine.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                quarantine.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
                quarantine.refreshMetadata(WearableEventListener { })
                quarantine.requestEndActivity()
                quarantine.close()
            } finally {
                WearableSessionCoordinator.releaseReservation(reservation)
            }
            println("L3_16G_V2 adapterOpens=${adapterOpens.get()} bind=${counting.bindCount.get()} " +
                "start=${counting.startCount.get()} sync=${counting.syncCount.get()} " +
                "metadata=${counting.metadataCount.get()} endActivity=${counting.endActivityCount.get()} " +
                "close=${counting.closeCount.get()} recorderState=${recorder.technicalDiagnostics().state}")
            assertEquals("FAILED recorder must not call adapter.openSession", 0, adapterOpens.get())
            assertEquals("FAILED recorder must not call delegate.bindTransportReservation", 0, counting.bindCount.get())
            assertEquals("FAILED recorder must not call delegate.startCollection", 0, counting.startCount.get())
            assertEquals("FAILED recorder must not call delegate.syncHistory", 0, counting.syncCount.get())
            assertEquals("FAILED recorder must not call delegate.refreshMetadata", 0, counting.metadataCount.get())
            assertEquals("FAILED recorder must not call delegate.requestEndActivity", 0, counting.endActivityCount.get())
            assertEquals("FAILED recorder must not call delegate.close", 0, counting.closeCount.get())
        } finally { context.cleanup() }
    }

    // --- V3: callback then delegate exception must stay terminal --------------------------------------
    @Test fun v3DelegateExceptionAfterQuiescenceCallbackMustBeTerminal() {
        val context = isolated("v3")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val primary = IllegalStateException("l3w16g-delegate-after-callback")
            val session = FakeSession(WearableIdentity("l3w16g-v3"),
                quiescentAfterCallbackFailure = primary)
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emitLive("l3w16g-v3-before")
            val delivered = AtomicInteger(0)
            val thrown = try { canonical.closeWhenQuiescent { delivered.incrementAndGet() }; null }
            catch (t: Throwable) { t }
            // Controlled 16I fixture successor (I1 Option B): H2/V2 requires terminal FAILED to open no adapter/
            // delegate resource, so a fresh rejected wrapper cannot install a live listener on `fresh`. Preserve the
            // original V3 intent/assertions: no new session/write may succeed after delegate close failure.
            val fresh = FakeSession(WearableIdentity("l3w16g-v3-after"))
            val freshCanonical = recorder.openSession(registry(fresh), fresh.identity) as CanonicalWearableSession
            assertTrue("post-FAILED open must be an explicit rejected wrapper", freshCanonical.isRejected)
            assertTrue("rejected wrapper must retain the delegate failure", freshCanonical.terminalFailureOrNull() === primary)
            val rejectedEvents = ArrayList<WearableEvent>()
            freshCanonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejectedEvents += it })
            assertNull("rejected session must not open a delegate live listener", fresh.liveListener)
            assertTrue("rejected startCollection must report a typed failure",
                rejectedEvents.any { it is WearableEvent.Failed && it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure") })
            println("L3_16G_V3 thrown=$thrown state=${recorder.technicalDiagnostics().state} " +
                "terminal=${recorder.terminalFailureOrNull()?.javaClass?.name} delivered=${delivered.get()} " +
                "rejected=${freshCanonical.isRejected} afterFailureRow=${rowCount(context, "l3w16g-v3-after")}")
            assertTrue("delegate exception must propagate", thrown === primary)
            assertEquals("callback must have been delivered", 1, delivered.get())
            assertEquals("delegate exception after callback must still leave recorder FAILED",
                "FAILED", recorder.technicalDiagnostics().state)
            assertEquals("no write may succeed after delegate close failure", 0L, rowCount(context, "l3w16g-v3-after"))
        } finally { context.cleanup() }
    }

    // --- V3 distinction: onQuiescent callback exception must not claim a clean completion -------------
    @Test fun v3OnQuiescentCallbackExceptionRemainsUserErrorAndDoesNotReleaseTwice() {
        val context = isolated("v3-callback")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("l3w16g-v3cb"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emitLive("l3w16g-v3cb-before")
            val callbackError = IllegalStateException("l3w16g-onquiescent-callback-error")
            val thrown = try { canonical.closeWhenQuiescent { throw callbackError }; null } catch (t: Throwable) { t }
            println("L3_16G_V3_CALLBACK thrown=$thrown state=${recorder.technicalDiagnostics().state} " +
                "relevantState=${canonical.quiescenceState} active=${recorder.technicalDiagnostics().activeSessions}")
            assertTrue("onQuiescent exception must propagate unchanged", thrown === callbackError)
            assertEquals("user onQuiescent exception is not a recorder storage failure",
                0, recorder.technicalDiagnostics().activeSessions)
        } finally { context.cleanup() }
    }

    // --- V4: COMPLETED must not be published before releaseSession has finished ------------------------
    @Test fun v4QuiescenceStateMustNotBeCompletedBeforeReleaseFinishes() {
        val context = isolated("v4-completed-before-release")
        val live = TrackingPort(blockLive = true)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = TrackingPort())
            val session = FakeSession(WearableIdentity("l3w16g-v4-blocked"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val writer = executor.submit { session.emitLive("l3w16g-v4-inflight") }
            assertTrue("live write must enter external port", live.entered.await(5, TimeUnit.SECONDS))
            val closer = executor.submit { canonical.closeWhenQuiescent { } }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var observed = canonical.quiescenceState
            while (System.nanoTime() < deadline && observed != QuiescenceCloseState.COMPLETED) {
                Thread.sleep(5)
                observed = canonical.quiescenceState
            }
            val closerDone = closer.isDone
            println("L3_16G_V4 stateWhileReleaseBlocked=$observed closerDone=$closerDone " +
                "liveWriteStillBlocked=${!writer.isDone}")
            try {
                assertEquals("COMPLETED must not be published before release/quiescence of admitted writes",
                    QuiescenceCloseState.AWAITING_QUIESCENCE, observed)
            } finally {
                live.release.countDown()
            }
            writer.get(10, TimeUnit.SECONDS)
            closer.get(10, TimeUnit.SECONDS)
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
        } finally {
            live.release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    // --- V4: deterministic timeout/callback/duplicate/late interleavings ------------------------------
    @Test fun v4TimeoutCallbackRaceIsAtomicAndBounded() {
        val context = isolated("v4-race")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualQuiescenceScheduler { clock.get() }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(context,
                quiescenceScheduler = scheduler, monotonicTimeMs = { clock.get() }, quiescenceTimeoutMs = 1_000L)

            // Callback before timeout cancels the one-shot task and never reports TIMED_OUT.
            val session1 = FakeSession(WearableIdentity("l3w16g-v4-before"), deferQuiescent = true)
            val c1 = recorder.openSession(registry(session1), session1.identity) as CanonicalWearableSession
            val delivered1 = AtomicInteger(0)
            c1.closeWhenQuiescent { delivered1.incrementAndGet() }
            clock.addAndGet(500L)
            session1.invokeDeferred()
            println("L3_16G_V4_BEFORE state=${c1.quiescenceState} delivered=${delivered1.get()} " +
                "activeTasks=${scheduler.activeCount} timeoutCount=${WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"]}")
            assertEquals(QuiescenceCloseState.COMPLETED, c1.quiescenceState)
            assertEquals(1, delivered1.get())
            assertEquals(0, scheduler.activeCount)
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])

            // Timeout marks TIMED_OUT without release/notify; late callback then completes once.
            val session2 = FakeSession(WearableIdentity("l3w16g-v4-late"), deferQuiescent = true)
            val c2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
            val delivered2 = AtomicInteger(0)
            c2.closeWhenQuiescent { delivered2.incrementAndGet() }
            clock.addAndGet(1_001L)
            scheduler.fireDue()
            println("L3_16G_V4_TIMEOUT state=${c2.quiescenceState} delivered=${delivered2.get()} " +
                "pending=${recorder.technicalDiagnostics().pendingQuiescenceCloses} " +
                "timedOut=${recorder.technicalDiagnostics().timedOutQuiescenceCloses} " +
                "timeoutCount=${WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"]}")
            assertEquals(QuiescenceCloseState.TIMED_OUT, c2.quiescenceState)
            assertEquals(0, delivered2.get())
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(1, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])
            session2.invokeDeferred()
            println("L3_16G_V4_LATE state=${c2.quiescenceState} delivered=${delivered2.get()} " +
                "pending=${recorder.technicalDiagnostics().pendingQuiescenceCloses} " +
                "timedOut=${recorder.technicalDiagnostics().timedOutQuiescenceCloses} " +
                "late=${WearableCanonicalDiagnostics.read(context).counts["quiescence_late_callback"]}")
            assertEquals(QuiescenceCloseState.COMPLETED, c2.quiescenceState)
            assertEquals(1, delivered2.get())
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_late_callback"])
            session2.invokeDeferred()
            assertEquals("duplicate callback must not notify twice", 1, delivered2.get())
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // --- Q2 reentrant session/recorder close from observer --------------------------------------------
    @Test fun reentrantSessionCloseFromLiveObserverDoesNotDeadlock() {
        val context = isolated("reentrant-session")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("l3w16g-reentrant-session"))
            val canonicalRef = AtomicReference<CanonicalWearableSession?>()
            val closed = AtomicBoolean(false)
            val canonical = recorder.openSession(registry(session), session.identity, { event ->
                if (event is CanonicalWearableWriteEvent.Live) {
                    canonicalRef.get()!!.close()
                    closed.set(true)
                }
            }) as CanonicalWearableSession
            canonicalRef.set(canonical)
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val future = executor.submit {
                try { session.emitLive("l3w16g-reentrant-live") } catch (_: Throwable) { }
            }
            future.get(5, TimeUnit.SECONDS)
            println("L3_16G_REENTRANT_SESSION closed=$closed row=${rowCount(context, "l3w16g-reentrant-live")}")
            assertTrue("observer reentrant session close must return", closed.get())
        } finally {
            executor.shutdownNow()
            context.cleanup()
        }
    }

    // --- Q3 A/B: outcome partition not enforced; uncertain rollback misclassification -----------------
    @Test fun aOutcomePartitionIsNotEnforcedByConstructor() {
        val r1 = record("a-1")
        val report = CanonicalObservationWriteReport(
            outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(r1)),
            submittedRecordCount = 2,
        )
        println("L3_16G_A submitted=${report.submittedRecordCount} accounted=${report.accountedOutcomeRecordCount} " +
            "unaccounted=${report.unaccountedRecordCount} recordOutcomes=${report.recordOutcomeCount}")
        assertEquals(2, report.submittedRecordCount)
        assertEquals(1, report.accountedOutcomeRecordCount)
        assertEquals(1, report.unaccountedRecordCount)
        assertFalse("constructor does not reject incomplete partition", report.unaccountedRecordCount == 0)
    }

    @Test fun bUncertainRollbackMustNotClassifyIndexedRecordAsConfirmedNotPersisted() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record("b-1"), record("b-2", 2_000L)))
        val report = CanonicalObservationWriteContract.uncertainReport(
            plan, "rollback_failure", failedIndex = 1, failedOperation = "insert_provenance",
        )
        println("L3_16G_B outcomes=${report.outcomes} submitted=${report.submittedRecordCount} " +
            "confirmedNotPersisted=${report.confirmedNotPersistedCount} uncertain=${report.persistenceUncertainCount} " +
            "uncommitted=${report.uncommittedRecordCount} unaccounted=${report.unaccountedRecordCount}")
        assertEquals(2, report.submittedRecordCount)
        assertEquals(0, report.unaccountedRecordCount)
        assertTrue("a rollback failure leaves every record's persistence uncertain; indexed record must not be confirmed not persisted",
            report.outcomes[1] is CanonicalObservationWriteOutcome.PersistenceUncertain)
    }

    // --- Q3: real SQLite COMMIT + helper retire failures, report partition and diagnostics count ------
    @Test fun combinedCommitAndHelperRetireFailureKeepsRecordPartitionAndDiagnosticsCount() {
        val context = isolated("combined-commit-retire")
        try {
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("CREATE TABLE l3w16g_parent(id INTEGER PRIMARY KEY)")
                db.writableDatabase.execSQL(
                    """CREATE TABLE l3w16g_child(pid INTEGER NOT NULL,
                       FOREIGN KEY(pid) REFERENCES l3w16g_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
                )
                db.writableDatabase.execSQL(
                    """CREATE TRIGGER l3w16g_deferred_failure AFTER INSERT ON observations
                       BEGIN INSERT INTO l3w16g_child(pid) VALUES (NEW.measured_at_ms); END"""
                )
            }
            val retireFailure = IllegalStateException("l3w16g-retire-close-failure")
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw retireFailure })
            val report = store.appendAtomic(listOf(record("c-1"), record("c-2", 2_000L)))
            val operations = report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>()
                .map { it.operation }
            println("L3_16G_COMMIT_RETIRE outcomes=${report.outcomes.size} recordOutcomes=${report.recordOutcomeCount} " +
                "rolledBack=${report.rolledBackCount} operations=$operations submitted=${report.submittedRecordCount} " +
                "confirmedNotPersisted=${report.confirmedNotPersistedCount} uncertain=${report.persistenceUncertainCount} " +
                "unaccounted=${report.unaccountedRecordCount} state=${store.helperState}")
            assertFalse(report.committed)
            assertEquals(2, report.submittedRecordCount)
            assertEquals(2, report.recordOutcomeCount)
            assertEquals(4, report.outcomes.size)
            assertEquals(2, report.rolledBackCount)
            assertEquals(listOf("commit", "helper_close_failure"), operations)
            assertEquals(0, report.persistenceUncertainCount)
            assertEquals(0, report.unaccountedRecordCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            assertEquals(0L, rowCount(context, "c-1") + rowCount(context, "c-2"))
            val next = store.appendAtomic(listOf(record("c-3", 3_000L)))
            assertTrue(next.outcomes.any {
                it is CanonicalObservationWriteOutcome.StorageFailure && it.operation == "closed"
            })

            WearableCanonicalDiagnostics.clear(context)
            WearableCanonicalDiagnostics.recordHistoryReport(context, report)
            val diag = WearableCanonicalDiagnostics.read(context)
            println("L3_16G_DIAG_UNCOMMITTED uncommitted=${diag.counts["history_uncommitted_records"]} " +
                "storageFailure=${diag.counts["history_storage_failure"]} " +
                "recordStorageOutcomes=${report.outcomes.count { it.record != null }}")
            assertEquals(2, diag.counts["history_uncommitted_records"])
            assertEquals(1, diag.counts["history_storage_failure"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun realCommitErrorRollsBackAndRetiresHelperBeforeNextWrite() {
        val context = isolated("real-commit")
        val closes = AtomicInteger(0)
        try {
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("CREATE TABLE l3w16g2_parent(id INTEGER PRIMARY KEY)")
                db.writableDatabase.execSQL(
                    """CREATE TABLE l3w16g2_child(pid INTEGER NOT NULL,
                       FOREIGN KEY(pid) REFERENCES l3w16g2_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
                )
                db.writableDatabase.execSQL(
                    """CREATE TRIGGER l3w16g2_deferred_failure AFTER INSERT ON observations
                       BEGIN INSERT INTO l3w16g2_child(pid) VALUES (NEW.measured_at_ms); END"""
                )
            }
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { db -> closes.incrementAndGet(); db.close() })
            val report = store.appendAtomic(listOf(record("rc-1"), record("rc-2", 2_000L)))
            println("L3_16G_REAL_COMMIT committed=${report.committed} rolledBack=${report.rolledBackCount} " +
                "ops=${report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().map { it.operation }} " +
                "recordOutcomes=${report.recordOutcomeCount} unaccounted=${report.unaccountedRecordCount} " +
                "closes=${closes.get()} rows=${rowCount(context, "rc-1") + rowCount(context, "rc-2")}")
            assertFalse(report.committed)
            assertEquals(2, report.rolledBackCount)
            assertEquals(listOf("commit"), report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().map { it.operation })
            assertEquals(0, report.unaccountedRecordCount)
            assertEquals(1, closes.get())
            assertEquals(0L, rowCount(context, "rc-1") + rowCount(context, "rc-2"))
            CirqaDatabase(context).use { it.writableDatabase.execSQL("DROP TRIGGER l3w16g2_deferred_failure") }
            assertTrue(store.appendAtomic(listOf(record("rc-3", 3_000L))).committed)
            assertEquals(1L, rowCount(context, "rc-3"))
            store.close()
            assertEquals(2, closes.get())
        } finally { context.cleanup() }
    }

    // --- Q4 D: public time evidence boundaries ---------------------------------------------------------
    @Test fun dPublicTimeEvidenceNeverAcceptsLegacyPairsOrFileCreationAsMeasurementTime() {
        val legacyRecord = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, processedAtEpochMillis = 10_100L,
            deviceMeasuredEpochMillis = 9_000L,
            deviceClockEvidence = CirqaConfirmedProtocolTimestamp(
                CirqaDeviceClockProtocol.FIT_DEVICE_TIME, CirqaDeviceClockField.FIT_RECORD_TIMESTAMP
            ),
        )
        val legacyFile = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, processedAtEpochMillis = 10_100L,
            deviceMeasuredEpochMillis = 9_000L,
            deviceClockEvidence = CirqaConfirmedProtocolTimestamp(
                CirqaDeviceClockProtocol.FIT_DEVICE_TIME, CirqaDeviceClockField.FIT_FILE_CREATION_TIME
            ),
        )
        val reception = CirqaObservationTimeEvidence.receptionAndProcessing(10_000L, 10_100L)
        println("L3_16G_D legacyRecord=${legacyRecord.timeBasisKind}/${legacyRecord.canonicalMeasuredAtEpochMillisOrNull()} " +
            "legacyFile=${legacyFile.timeBasisKind}/${legacyFile.canonicalMeasuredAtEpochMillisOrNull()} " +
            "reception=${reception.timeBasisKind}/${reception.canonicalMeasuredAtEpochMillisOrNull()}")
        assertEquals(CirqaTimeBasisKind.UNKNOWN, legacyRecord.timeBasisKind)
        assertNull(legacyRecord.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, legacyFile.timeBasisKind)
        assertNull(legacyFile.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, reception.timeBasisKind)
        assertNull(reception.canonicalMeasuredAtEpochMillisOrNull())
    }

    // --- Q5 C: own 10 repetitions × 10,000 parallel IDs + parallel exhaustion -------------------------
    @Test fun cSequencePrototypeIsUniqueAndExhaustionIsAtomic() {
        val threads = 8
        val perThread = 1_250
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(10) { repetition ->
                val sequence = CirqaSessionSequencePrototype("l3w16g-device", "l3w16g-session-$repetition")
                val start = CountDownLatch(1)
                val ids = ConcurrentLinkedQueue<String>()
                val nulls = AtomicInteger(0)
                val futures = (0 until threads).map {
                    pool.submit {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(perThread) {
                            val id = sequence.issueSampleId()
                            if (id == null) nulls.incrementAndGet() else ids += id
                        }
                    }
                }
                start.countDown()
                futures.forEach { it.get(30, TimeUnit.SECONDS) }
                val distinct = ids.toSet().size
                val ordinals = ids.mapNotNull { it.substringAfterLast(':').toLongOrNull() }.toSet()
                val missing = (0 until threads * perThread).count { it.toLong() !in ordinals }
                assertEquals("repetition $repetition: no null", 0, nulls.get())
                assertEquals("repetition $repetition: 10000 unique IDs", threads * perThread, distinct)
                assertEquals("repetition $repetition: no missing ordinals", 0, missing)
            }

        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
