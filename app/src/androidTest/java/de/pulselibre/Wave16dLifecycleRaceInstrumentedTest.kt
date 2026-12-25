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
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Welle 16D Q1: deterministic adversarial lifecycle/race regressions with latches (no sleep-only races). */
@RunWith(AndroidJUnit4::class)
class Wave16dLifecycleRaceInstrumentedTest {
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
            val diskName = "w16d_${root.name}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16d-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private data class SessionBehavior(
        val throwOnQuiescent: Throwable? = null,
        val deferQuiescent: Boolean = false,
        val quiescentCallbacks: Int = 1,
        val closeFailure: Throwable? = null,
        val emitDuringStart: Boolean = false,
    )

    private class FakeSession(
        override val identity: WearableIdentity,
        private val behavior: SessionBehavior = SessionBehavior(),
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16d-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        val closeCalls = AtomicInteger(0)
        val quiescentCalls = AtomicInteger(0)
        @Volatile var deferredQuiescent: (() -> Unit)? = null

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            liveListener = listener
            if (behavior.emitDuringStart) {
                emit(live = true, sampleId = "sync-start-${identity.id}")
            }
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
            behavior.closeFailure?.let { throw it }
        }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            quiescentCalls.incrementAndGet()
            behavior.throwOnQuiescent?.let { throw it }
            if (behavior.deferQuiescent) {
                deferredQuiescent = {
                    repeat(behavior.quiescentCallbacks) { onQuiescent() }
                }
            } else {
                repeat(behavior.quiescentCallbacks) { onQuiescent() }
            }
        }

        fun emit(
            live: Boolean,
            sampleId: String,
            metric: String = "heart_rate",
            unit: String = "bpm",
            sourceKind: GenericObservationSourceKind = GenericObservationSourceKind.LIVE,
        ) {
            val event = WearableEvent.Measurement(WearableObservation(
                metricId = metric,
                value = WearableValue.Integer(72),
                unit = unit,
                measuredAtEpochMillis = 1_800_000_000_000L,
                receivedAtEpochMillis = 1_800_000_000_100L,
                provenance = WearableProvenance(
                    identity.id, "w16d-protocol", "w16d-1", sampleId,
                    vendor = "w16d-vendor", sourceKind = sourceKind,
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
            override val id = "w16d-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private open class RecordingPort(
        private val live: Boolean = true,
        private val closeFailure: Throwable? = null,
    ) : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val closeCount = AtomicInteger(0)
        val liveAppendCalls = AtomicInteger(0)
        val historyAppendCalls = AtomicInteger(0)
        val records = CopyOnWriteArrayList<CanonicalObservationRecord>()
        @Volatile var closed = false
        @Volatile var liveEntered: CountDownLatch? = null
        @Volatile var liveRelease: CountDownLatch? = null
        @Volatile var historyEntered: CountDownLatch? = null
        @Volatile var historyRelease: CountDownLatch? = null

        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
            liveAppendCalls.incrementAndGet()
            liveEntered?.countDown()
            liveRelease?.await(10, TimeUnit.SECONDS)
            if (closed) return CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            records += observation
            return CanonicalObservationWriteOutcome.Inserted(observation)
        }

        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport {
            historyAppendCalls.incrementAndGet()
            historyEntered?.countDown()
            historyRelease?.await(10, TimeUnit.SECONDS)
            if (closed) return CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "storage_failure", failedOperation = "closed")
            if (cancelled()) return CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "cancelled", cancelled = true)
            records += observations
            return CanonicalObservationWriteContract.classify(observations)
        }

        override fun close() {
            closeCount.incrementAndGet()
            closed = true
            closeFailure?.let { throw it }
        }
    }

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun awaitCondition(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    @Test fun liveWriteAdmittedBeforeSessionCloseCompletesAndLateCallbackIsRejected() {
        val context = isolated("live-admit-close")
        val port = RecordingPort(live = true)
        port.liveEntered = CountDownLatch(1)
        port.liveRelease = CountDownLatch(1)
        val recorder = WearableCanonicalRecorder(context, livePort = port, historyPort = RecordingPort(live = false))
        try {
            val session = FakeSession(WearableIdentity("w16d-admit"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val executor = Executors.newFixedThreadPool(2)
            try {
                val writer = executor.submit { session.emit(live = true, sampleId = "admitted") }
                assertTrue(port.liveEntered!!.await(5, TimeUnit.SECONDS))
                val closer = executor.submit { canonical.close() }
                // Close must not finish while the admitted write is still running under the external port.
                val timedOut = try {
                    closer.get(100, TimeUnit.MILLISECONDS)
                    false
                } catch (_: TimeoutException) { true }
                assertTrue("session close must wait for admitted live write", timedOut)
                // A callback after invalidation must not enter the port while close is waiting.
                session.emit(live = true, sampleId = "late-while-closing")
                assertEquals("late callback must not call appendOne", 1, port.liveAppendCalls.get())
                port.liveRelease!!.countDown()
                writer.get(10, TimeUnit.SECONDS)
                closer.get(10, TimeUnit.SECONDS)
                assertEquals("only the admitted record may be persisted", listOf("admitted"), port.records.map { it.sampleId })
                assertEquals("normal session close must not close external ports", 0, port.closeCount.get())
            } finally {
                port.liveRelease!!.countDown(); executor.shutdownNow()
            }
        } finally { context.cleanup() }
    }

    @Test fun callbackAfterSessionInvalidationDoesNotEnterPort() {
        val context = isolated("late-invalid")
        val port = RecordingPort(live = true)
        val recorder = WearableCanonicalRecorder(context, livePort = port, historyPort = RecordingPort(live = false))
        try {
            val session = FakeSession(WearableIdentity("w16d-invalid"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val oldListener = session.liveListener!!
            canonical.close()
            oldListener.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(73), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_002_000L, receivedAtEpochMillis = 1_800_000_002_100L,
                provenance = WearableProvenance("w16d-invalid", "w16d-protocol", "w16d-1", "late",
                    vendor = "w16d-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
            assertEquals(0, port.liveAppendCalls.get())
            assertEquals(0, port.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun oldSessionCallbackAfterRecorderReopenDoesNotWriteNewStore() {
        val context = isolated("late-reopen")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val s1 = FakeSession(WearableIdentity("w16d-old"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "old-early")
            assertEquals(1L, rowCount(context, "old-early"))
            val oldListener = s1.liveListener!!
            c1.close()

            val s2 = FakeSession(WearableIdentity("w16d-new"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            oldListener.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(74), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_003_000L, receivedAtEpochMillis = 1_800_000_003_100L,
                provenance = WearableProvenance("w16d-old", "w16d-protocol", "w16d-1", "old-late",
                    vendor = "w16d-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
            assertEquals(0L, rowCount(context, "old-late"))
            s2.emit(live = true, sampleId = "new-own")
            assertEquals(1L, rowCount(context, "new-own"))
            c2.close()
        } finally { context.cleanup() }
    }

    @Test fun synchronousCallbackDuringStartCollectionIsAdmittedAndPersisted() {
        val context = isolated("sync-start")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("w16d-startsync"), SessionBehavior(emitDuringStart = true))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            assertEquals(1L, rowCount(context, "sync-start-${session.identity.id}"))
            canonical.close()
            assertEquals(0L, rowCount(context, "late"))
        } finally { context.cleanup() }
    }

    @Test fun adapterOpenFailureDoesNotLeakSessionReference() {
        val context = isolated("open-throw")
        try {
            val goodSession = FakeSession(WearableIdentity("w16d-good"))
            val opens = AtomicInteger(0)
            val adapter = object : WearableAdapter {
                override val id = "w16d-throwing-adapter"
                override fun supports(identity: WearableIdentity) = true
                override fun profile(identity: WearableIdentity) = goodSession.profile
                override fun openSession(identity: WearableIdentity): WearableSession {
                    if (identity.id == "w16d-bad") throw IllegalStateException("synthetic open failure")
                    return goodSession
                }
            }
            val registry = WearableAdapterRegistry(listOf(adapter))
            val recorder = WearableCanonicalRecorder(context)
            assertNull(recorder.openSession(registry, WearableIdentity("w16d-bad")))
            val opened = recorder.openSession(registry, WearableIdentity("w16d-good")) as CanonicalWearableSession
            opened.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            goodSession.emit(live = true, sampleId = "after-open-throw")
            assertEquals(1L, rowCount(context, "after-open-throw"))
            opened.close()
            // A leaked session reference would keep activeSessions > 0 and prevent closing owned defaults.
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun multipleQuiescenceCallbacksReleaseAndNotifyExactlyOnce() {
        val context = isolated("multi-quiescent")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val behavior = SessionBehavior(quiescentCallbacks = 3)
            val session = FakeSession(WearableIdentity("w16d-multi-q"), behavior)
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "multi-q-before")
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals("onQuiescent must be delivered exactly once", 1, delivered.get())
            // Release happened once: a later session can still open and write normally.
            val s2 = FakeSession(WearableIdentity("w16d-after-multi-q"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "multi-q-after")
            assertEquals(1L, rowCount(context, "multi-q-after"))
            c2.close()
        } finally { context.cleanup() }
    }

    @Test fun synchronousDelegateQuiescenceFailurePreservesPrimaryAndReleases() {
        val context = isolated("quiescent-fail")
        val secondary = IllegalStateException("w16d-port-close-secondary")
        val livePort = RecordingPort(live = true, closeFailure = secondary)
        try {
            val recorder = WearableCanonicalRecorder(
                context, livePort = livePort, historyPort = RecordingPort(live = false),
            )
            val primary = IllegalStateException("w16d-delegate-quiescence-primary")
            val session = FakeSession(WearableIdentity("w16d-qfail"), SessionBehavior(throwOnQuiescent = primary))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val thrown = try { canonical.closeWhenQuiescent { }; null } catch (t: Throwable) { t }
            assertTrue("primary delegate failure must be preserved", thrown === primary)
            assertTrue("caller-owned port close failure must not be invoked or suppressed", thrown!!.suppressed.isEmpty())
            assertEquals("caller-owned port must not be closed on delegate failure", 0, livePort.closeCount.get())
            assertFalse("caller-owned port must remain open", livePort.closed)
        } finally { context.cleanup() }
    }

    @Test fun lateQuiescenceCallbackStillReleasesAndBlocksWritesUntilThen() {
        val context = isolated("late-quiescent")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("w16d-late-q"), SessionBehavior(deferQuiescent = true))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "late-q-before")
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(0, delivered.get())
            // Session is invalidated immediately while the delegate has not yet reported quiescence.
            session.emit(live = true, sampleId = "late-q-after-invalidate")
            assertEquals(0L, rowCount(context, "late-q-after-invalidate"))
            assertTrue(session.deferredQuiescent != null)
            session.deferredQuiescent!!.invoke()
            assertEquals(1, delivered.get())
            session.deferredQuiescent!!.invoke()
            assertEquals("duplicate late quiescence must not deliver twice", 1, delivered.get())
            val s2 = FakeSession(WearableIdentity("w16d-after-late-q"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "late-q-after-release")
            assertEquals(1L, rowCount(context, "late-q-after-release"))
            c2.close()
        } finally { context.cleanup() }
    }

    @Test fun concurrentCloseAndCloseWhenQuiescentDoNotDoubleCloseOrDeadlock() {
        val context = isolated("concurrent-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("w16d-concurrent"), SessionBehavior(quiescentCallbacks = 2))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "concurrent-before")
            val executor = Executors.newFixedThreadPool(2)
            try {
                val f1 = executor.submit { canonical.close() }
                val f2 = executor.submit { canonical.closeWhenQuiescent { } }
                f1.get(10, TimeUnit.SECONDS)
                f2.get(10, TimeUnit.SECONDS)
            } finally { executor.shutdownNow() }
            assertEquals("exactly one session-close path must run",
                1, session.closeCalls.get() + session.quiescentCalls.get())
            val s2 = FakeSession(WearableIdentity("w16d-after-concurrent"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "concurrent-after")
            assertEquals(1L, rowCount(context, "concurrent-after"))
            c2.close()
        } finally { context.cleanup() }
    }

    @Test fun explicitRecorderCloseWithMultipleSessionsDefersAndRejectsNewSessions() {
        val context = isolated("explicit-multi")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val s1 = FakeSession(WearableIdentity("w16d-multi-1"))
            val s2 = FakeSession(WearableIdentity("w16d-multi-2"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "multi-1-before")
            s2.emit(live = true, sampleId = "multi-2-before")
            recorder.close() // deferred: must not close stores under active sessions
            val newSession = try {
                recorder.openSession(registry(FakeSession(WearableIdentity("w16d-multi-new"))),
                    WearableIdentity("w16d-multi-new"))
                null
            } catch (t: Throwable) { t }
            assertTrue("new session during deferred explicit close must be rejected",
                newSession is IllegalStateException)
            s1.emit(live = true, sampleId = "multi-1-after-close-request")
            assertEquals(1L, rowCount(context, "multi-1-after-close-request"))
            c1.close()
            s2.emit(live = true, sampleId = "multi-2-after-s1")
            assertEquals(1L, rowCount(context, "multi-2-after-s1"))
            c2.close()
            // Clean explicit close completed; default stores reopen freshly on a later session.
            val s3 = FakeSession(WearableIdentity("w16d-multi-3"))
            val c3 = recorder.openSession(registry(s3), s3.identity) as CanonicalWearableSession
            c3.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s3.emit(live = true, sampleId = "multi-3-reopened")
            assertEquals(1L, rowCount(context, "multi-3-reopened"))
            c3.close()
        } finally { context.cleanup() }
    }

    @Test fun explicitRecorderCloseDuringHistoryCommitWaitsAndPersistsAtomically() {
        val context = isolated("history-close")
        val history = RecordingPort(live = false)
        history.historyEntered = CountDownLatch(1)
        history.historyRelease = CountDownLatch(1)
        val recorder = WearableCanonicalRecorder(context, livePort = RecordingPort(live = true), historyPort = history)
        try {
            val session = FakeSession(WearableIdentity("w16d-hist-close"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            session.emit(live = false, sampleId = "hist-close-1", sourceKind = GenericObservationSourceKind.HISTORY)
            session.emit(live = false, sampleId = "hist-close-2", sourceKind = GenericObservationSourceKind.HISTORY)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val commit = executor.submit { session.emitCompletedHistory() }
                assertTrue(history.historyEntered!!.await(5, TimeUnit.SECONDS))
                val closer = executor.submit { recorder.close() }
                val timedOut = try {
                    closer.get(100, TimeUnit.MILLISECONDS)
                    false
                } catch (_: TimeoutException) { true }
                assertTrue("explicit recorder close must wait for admitted history commit", timedOut)
                history.historyRelease!!.countDown()
                commit.get(10, TimeUnit.SECONDS)
                closer.get(10, TimeUnit.SECONDS)
                assertEquals(setOf("hist-close-1", "hist-close-2"), history.records.map { it.sampleId }.toSet())
                assertEquals("deferred explicit close must not close external history port under active session",
                    0, history.closeCount.get())
                canonical.close()
            } finally {
                history.historyRelease!!.countDown(); executor.shutdownNow()
            }
        } finally { context.cleanup() }
    }

    @Test fun externalLivePortAndOwnedHistoryStoreHaveIndependentOwnership() {
        val context = isolated("mixed-ownership")
        val externalLive = RecordingPort(live = true)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = externalLive)
            val s1 = FakeSession(WearableIdentity("w16d-mixed-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c1.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s1.emit(live = true, sampleId = "mixed-live-1")
            s1.emit(live = false, sampleId = "mixed-hist-1", sourceKind = GenericObservationSourceKind.HISTORY)
            s1.emitCompletedHistory()
            // History port is owned default; live measurement goes through the external port.
            assertEquals(1, externalLive.records.count { it.sampleId == "mixed-live-1" })
            c1.close()
            assertEquals("owned history close must not close external live port", 0, externalLive.closeCount.get())
            assertFalse(externalLive.closed)

            val s2 = FakeSession(WearableIdentity("w16d-mixed-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "mixed-live-2")
            assertEquals(1, externalLive.records.count { it.sampleId == "mixed-live-2" })
            c2.close()
            recorder.close()
            assertEquals("explicit recorder close must not close caller-owned external port", 0, externalLive.closeCount.get())
            assertFalse("caller-owned external port must remain open", externalLive.closed)
            // The caller-owned port remains reusable by a fresh recorder; owned default history is recreated.
            val s3 = FakeSession(WearableIdentity("w16d-mixed-3"))
            val c3 = recorder.openSession(registry(s3), s3.identity) as CanonicalWearableSession
            c3.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c3.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            s3.emit(live = true, sampleId = "mixed-live-after-close")
            s3.emit(live = false, sampleId = "mixed-hist-after-close", sourceKind = GenericObservationSourceKind.HISTORY)
            s3.emitCompletedHistory()
            assertEquals(1, externalLive.records.count { it.sampleId == "mixed-live-after-close" })
            assertEquals(1L, rowCount(context, "mixed-hist-after-close"))
            c3.close()
            recorder.close()
            assertEquals(0, externalLive.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun delegateCloseFailurePreservesPrimaryAndDoesNotCloseCallerOwnedPort() {
        val context = isolated("primary-secondary")
        val secondary = IllegalStateException("w16d-live-port-secondary")
        val primary = IllegalStateException("w16d-delegate-primary")
        val externalLive = RecordingPort(live = true, closeFailure = secondary)
        try {
            val recorder = WearableCanonicalRecorder(
                context, livePort = externalLive, historyPort = RecordingPort(live = false),
            )
            val session = FakeSession(WearableIdentity("w16d-primary-secondary"), SessionBehavior(closeFailure = primary))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val thrown = try { canonical.close(); null } catch (t: Throwable) { t }
            assertTrue("delegate failure must be primary", thrown === primary)
            assertTrue("caller-owned port close failure must not be invoked or suppressed", thrown!!.suppressed.isEmpty())
            assertEquals("caller-owned port must not be closed on delegate failure", 0, externalLive.closeCount.get())
            assertFalse("caller-owned port must remain open", externalLive.closed)
        } finally { context.cleanup() }
    }

    @Test fun cleanExplicitCloseAllowsFreshDefaultReopenAndCallerOwnedFailureIsIgnored() {
        val context = isolated("reopen-clean")
        val recorder = WearableCanonicalRecorder(context)
        try {
            val s1 = FakeSession(WearableIdentity("w16d-reopen-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "reopen-before")
            c1.close()
            recorder.close()
            val s2 = FakeSession(WearableIdentity("w16d-reopen-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "reopen-after-clean-close")
            assertEquals(1L, rowCount(context, "reopen-after-clean-close"))
            c2.close()
            recorder.close()
        } finally { context.cleanup() }
        val callerOwnedContext = isolated("caller-owned-close-failure")
        try {
            val failure = IllegalStateException("w16d-reopen-failure")
            val port = RecordingPort(live = true, closeFailure = failure)
            val failed = WearableCanonicalRecorder(callerOwnedContext, livePort = port,
                historyPort = RecordingPort(live = false))
            val thrown = try { failed.close(); null } catch (t: Throwable) { t }
            assertNull("caller-owned port failure must not fail recorder close", thrown)
            assertEquals("caller-owned port must not be closed", 0, port.closeCount.get())
            assertFalse("caller-owned port must remain open", port.closed)
            val s3 = FakeSession(WearableIdentity("w16d-reopen-caller-owned"))
            val c3 = failed.openSession(registry(s3), s3.identity) as CanonicalWearableSession
            c3.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s3.emit(live = true, sampleId = "reopen-after-caller-owned-failure")
            assertEquals(listOf("reopen-after-caller-owned-failure"),
                port.records.filter { it.sampleId == "reopen-after-caller-owned-failure" }.map { it.sampleId })
            c3.close()
            failed.close()
            assertEquals(0, port.closeCount.get())
        } finally { callerOwnedContext.cleanup() }
    }

    @Test fun repeatedOpenCloseCyclesReleaseDatabaseHelpers() {
        val context = isolated("helper-cycles")
        try {
            val recorder = WearableCanonicalRecorder(context)
            repeat(20) { index ->
                val session = FakeSession(WearableIdentity("w16d-cycle-$index"))
                val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
                canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                session.emit(live = true, sampleId = "cycle-$index")
                canonical.close()
                assertEquals(1L, rowCount(context, "cycle-$index"))
            }
            recorder.close()
            val dbPath = context.getDatabasePath("cirqa_measurements.db").absolutePath
            val open = File("/proc/self/fd").listFiles()?.mapNotNull { fd ->
                runCatching { fd.canonicalPath }.getOrNull()
            }?.count { it.contains(dbPath) } ?: 0
            assertEquals("no helper file descriptor may remain open after close cycles", 0, open)
        } finally { context.cleanup() }
    }
}
