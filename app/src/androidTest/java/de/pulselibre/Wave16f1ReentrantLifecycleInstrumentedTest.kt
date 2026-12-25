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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16F.1 Q1 (P1-16E-1): reentrant recorder/session close from live and history observers must not deadlock,
 * while concurrent closes still wait for admitted writes, results/failures are preserved and late callbacks reject.
 * Synthetic isolated SQLite/preferences only; latches/barriers make every race deterministic.
 */
@RunWith(AndroidJUnit4::class)
class Wave16f1ReentrantLifecycleInstrumentedTest {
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
            val disk = "w16f1_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16f1-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
        private val emitOnDelegateClose: String? = null,
        private val quiescentCallbacks: Int = 1,
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16f1-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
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
            emitOnDelegateClose?.let { id -> emit(live = true, sampleId = id) }
            closeFailure?.let { throw it }
        }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            quiescentCalls.incrementAndGet()
            repeat(quiescentCallbacks) { onQuiescent() }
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
                measuredAtEpochMillis = 1_800_000_000_000L + (sampleId.hashCode().toLong() and 0xffffL),
                receivedAtEpochMillis = 1_800_000_000_100L + (sampleId.hashCode().toLong() and 0xffffL),
                provenance = WearableProvenance(
                    identity.id, "w16f1-protocol", "w16f1-1", sampleId,
                    vendor = "w16f1-vendor", sourceKind = sourceKind,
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
            override val id = "w16f1-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private class ProbePort(
        @Volatile var liveResponse: (CanonicalObservationRecord) -> CanonicalObservationWriteOutcome =
            { record -> CanonicalObservationWriteOutcome.Inserted(record) },
        @Volatile var historyResponse: ((List<CanonicalObservationRecord>) -> CanonicalObservationWriteReport)? = null,
    ) : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val closeCount = AtomicInteger(0)
        val liveCalls = AtomicInteger(0)
        val historyCalls = AtomicInteger(0)
        val records = CopyOnWriteArrayList<CanonicalObservationRecord>()
        @Volatile var closed = false
        @Volatile var liveEntered: CountDownLatch? = null
        @Volatile var liveRelease: CountDownLatch? = null
        @Volatile var historyEntered: CountDownLatch? = null
        @Volatile var historyRelease: CountDownLatch? = null

        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
            liveCalls.incrementAndGet()
            liveEntered?.countDown()
            liveRelease?.await(10, TimeUnit.SECONDS)
            if (closed) return CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            val outcome = liveResponse(observation)
            if (outcome is CanonicalObservationWriteOutcome.Inserted) records += observation
            return outcome
        }

        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport {
            historyCalls.incrementAndGet()
            historyEntered?.countDown()
            historyRelease?.await(10, TimeUnit.SECONDS)
            if (closed) return CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "storage_failure",
                failedOperation = "closed",
            )
            historyResponse?.let { return it(observations) }
            records += observations
            return CanonicalObservationWriteContract.classify(observations)
        }

        override fun close() {
            closeCount.incrementAndGet()
            closed = true
        }
    }

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun runWithTimeout(name: String, block: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }
        try {
            executor.submit(block).get(10, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun liveObserverReentrantRecorderCloseIsDeferredAndPreservesInsertedOutcome() {
        val context = isolated("live-observer-recorder-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val observerReturned = AtomicBoolean(false)
            val observer: (CanonicalWearableWriteEvent) -> Unit = { event ->
                if (event is CanonicalWearableWriteEvent.Live) {
                    events += event
                    recorder.close()
                    observerReturned.set(true)
                }
            }
            val session = FakeSession(WearableIdentity("w16f1-live-recorder-close"))
            val canonical = recorder.openSession(registry(session), session.identity, observer) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            runWithTimeout("w16f1-live-recorder-close") { session.emit(live = true, sampleId = "live-rec-1") }

            assertTrue("observer must return after reentrant close", observerReturned.get())
            assertEquals(1, events.size)
            val live = events.single() as CanonicalWearableWriteEvent.Live
            assertTrue("actual inserted outcome must be preserved", live.outcome is CanonicalObservationWriteOutcome.Inserted)
            assertEquals(1L, rowCount(context, "live-rec-1"))
            assertEquals(1, forwarded.size)
            // Deferred terminal close: new sessions are rejected until the active session ends.
            val rejected = try {
                recorder.openSession(registry(FakeSession(WearableIdentity("w16f1-live-rec-order"))),
                    WearableIdentity("w16f1-live-rec-order"))
                null
            } catch (t: Throwable) { t }
            assertTrue("close request must reject new sessions", rejected is IllegalStateException)
            canonical.close()
            assertEquals(1, session.closeCalls.get())
            // Clean explicit close allows fresh default stores after the last session ended.
            val s2 = FakeSession(WearableIdentity("w16f1-live-rec-after"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "live-rec-after-close")
            assertEquals(1L, rowCount(context, "live-rec-after-close"))
            c2.close()
            recorder.close()
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun liveObserverReentrantSessionClosePersistsOutcomeAndRejectsLateCallbacks() {
        val context = isolated("live-observer-session-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val canonicalRef = AtomicReference<CanonicalWearableSession?>(null)
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val observer: (CanonicalWearableWriteEvent) -> Unit = { event ->
                if (event is CanonicalWearableWriteEvent.Live) {
                    events += event
                    canonicalRef.get()!!.close()
                }
            }
            val session = FakeSession(WearableIdentity("w16f1-live-session-close"))
            val canonical = recorder.openSession(registry(session), session.identity, observer) as CanonicalWearableSession
            canonicalRef.set(canonical)
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            runWithTimeout("w16f1-live-session-close") { session.emit(live = true, sampleId = "live-sess-1") }

            assertEquals(1, session.closeCalls.get())
            assertEquals(1, events.size)
            assertTrue((events.single() as CanonicalWearableWriteEvent.Live).outcome is CanonicalObservationWriteOutcome.Inserted)
            assertEquals(1L, rowCount(context, "live-sess-1"))
            assertEquals(1, forwarded.size)
            // Late callback through the closed session generation must not write.
            val oldListener = session.liveListener!!
            oldListener.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(70), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_009_000L, receivedAtEpochMillis = 1_800_000_009_100L,
                provenance = WearableProvenance(session.identity.id, "w16f1-protocol", "w16f1-1", "late-after-session-close",
                    vendor = "w16f1-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
            assertEquals(0L, rowCount(context, "late-after-session-close"))
            canonical.close() // multiple session close is idempotent
            assertEquals(1, session.closeCalls.get())
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun liveObserverReentrantClosePreservesStorageFailureOutcome() {
        val context = isolated("live-observer-storage-failure")
        val live = ProbePort(liveResponse = { CanonicalObservationWriteOutcome.StorageFailure(0, "synthetic_storage_failure") })
        val history = ProbePort()
        val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
        try {
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val observerReturned = AtomicBoolean(false)
            val observer: (CanonicalWearableWriteEvent) -> Unit = { event ->
                if (event is CanonicalWearableWriteEvent.Live) {
                    events += event
                    recorder.close()
                    observerReturned.set(true)
                }
            }
            val session = FakeSession(WearableIdentity("w16f1-live-failure"))
            val canonical = recorder.openSession(registry(session), session.identity, observer) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            runWithTimeout("w16f1-live-storage-failure") { session.emit(live = true, sampleId = "live-failure-1") }

            assertTrue(observerReturned.get())
            val event = events.single() as CanonicalWearableWriteEvent.Live
            val outcome = event.outcome as CanonicalObservationWriteOutcome.StorageFailure
            assertEquals("synthetic_storage_failure", outcome.operation)
            assertEquals(0L, rowCount(context, "live-failure-1"))
            assertEquals(1, live.liveCalls.get())
            canonical.close()
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun historyObserverReentrantRecorderClosePreservesCommittedReport() {
        val context = isolated("history-observer-recorder-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val reports = CopyOnWriteArrayList<CanonicalObservationWriteReport>()
            val observerReturned = AtomicBoolean(false)
            val observer: (CanonicalWearableWriteEvent) -> Unit = { event ->
                if (event is CanonicalWearableWriteEvent.History) {
                    reports += event.report
                    recorder.close()
                    observerReturned.set(true)
                }
            }
            val session = FakeSession(WearableIdentity("w16f1-hist-recorder-close"))
            val canonical = recorder.openSession(registry(session), session.identity, observer) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emit(live = false, sampleId = "hist-rec-1", sourceKind = GenericObservationSourceKind.HISTORY)
            session.emit(live = false, sampleId = "hist-rec-2", sourceKind = GenericObservationSourceKind.HISTORY)
            runWithTimeout("w16f1-hist-recorder-close") { session.emitCompletedHistory() }

            assertTrue(observerReturned.get())
            val report = reports.single()
            assertTrue(report.committed)
            assertEquals(2, report.persistedCount)
            assertEquals(2L, rowCount(context, "hist-rec-1") + rowCount(context, "hist-rec-2"))
            assertTrue(forwarded.any { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            val rejected = try {
                recorder.openSession(registry(FakeSession(WearableIdentity("w16f1-hist-close-order"))),
                    WearableIdentity("w16f1-hist-close-order"))
                null
            } catch (t: Throwable) { t }
            assertTrue("close request must reject new sessions", rejected is IllegalStateException)
            canonical.close()
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun historyObserverReentrantSessionClosePreservesCommittedReport() {
        val context = isolated("history-observer-session-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val canonicalRef = AtomicReference<CanonicalWearableSession?>(null)
            val reports = CopyOnWriteArrayList<CanonicalObservationWriteReport>()
            val observer: (CanonicalWearableWriteEvent) -> Unit = { event ->
                if (event is CanonicalWearableWriteEvent.History) {
                    reports += event.report
                    canonicalRef.get()!!.close()
                }
            }
            val session = FakeSession(WearableIdentity("w16f1-hist-session-close"))
            val canonical = recorder.openSession(registry(session), session.identity, observer) as CanonicalWearableSession
            canonicalRef.set(canonical)
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emit(live = false, sampleId = "hist-sess-1", sourceKind = GenericObservationSourceKind.HISTORY)
            session.emit(live = false, sampleId = "hist-sess-2", sourceKind = GenericObservationSourceKind.HISTORY)
            runWithTimeout("w16f1-hist-session-close") { session.emitCompletedHistory() }

            assertEquals(1, session.closeCalls.get())
            val report = reports.single()
            assertTrue(report.committed)
            assertEquals(2, report.persistedCount)
            assertEquals(2L, rowCount(context, "hist-sess-1") + rowCount(context, "hist-sess-2"))
            assertTrue(forwarded.any { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            canonical.close()
            assertEquals(1, session.closeCalls.get())
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun historyObserverReentrantClosePreservesPersistenceUncertainReport() {
        val context = isolated("history-observer-uncertain")
        val history = ProbePort(historyResponse = { records ->
            val plan = CanonicalObservationWriteContract.classify(records)
            CanonicalObservationWriteContract.uncertainReport(plan, "commit_failure", failedOperation = "commit")
        })
        val recorder = WearableCanonicalRecorder(context, livePort = ProbePort(), historyPort = history)
        try {
            val reports = CopyOnWriteArrayList<CanonicalObservationWriteReport>()
            val observerReturned = AtomicBoolean(false)
            val observer: (CanonicalWearableWriteEvent) -> Unit = { event ->
                if (event is CanonicalWearableWriteEvent.History) {
                    reports += event.report
                    recorder.close()
                    observerReturned.set(true)
                }
            }
            val session = FakeSession(WearableIdentity("w16f1-hist-uncertain"))
            val canonical = recorder.openSession(registry(session), session.identity, observer) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emit(live = false, sampleId = "hist-uncertain-1", sourceKind = GenericObservationSourceKind.HISTORY)
            session.emit(live = false, sampleId = "hist-uncertain-2", sourceKind = GenericObservationSourceKind.HISTORY)
            runWithTimeout("w16f1-hist-uncertain") { session.emitCompletedHistory() }

            assertTrue(observerReturned.get())
            val report = reports.single()
            assertFalse(report.committed)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(0L, rowCount(context, "hist-uncertain-1"))
            assertTrue(forwarded.any {
                it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC &&
                    it.failure.kind == de.pulselibre.wearable.core.WearableFailureKind.STORAGE
            })
            canonical.close()
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun concurrentRecorderCloseWaitsForInFlightLiveWriteAndPreservesPersistence() {
        val context = isolated("concurrent-live-close")
        val live = ProbePort()
        val history = ProbePort()
        live.liveEntered = CountDownLatch(1)
        live.liveRelease = CountDownLatch(1)
        val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val session = FakeSession(WearableIdentity("w16f1-concurrent-live"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val writer = executor.submit { session.emit(live = true, sampleId = "concurrent-live-1") }
            assertTrue(live.liveEntered!!.await(5, TimeUnit.SECONDS))
            val closer = executor.submit { recorder.close() }
            val timedOut = try {
                closer.get(100, TimeUnit.MILLISECONDS)
                false
            } catch (_: TimeoutException) { true }
            assertTrue("concurrent recorder close must wait for admitted live write", timedOut)
            assertFalse("physical port must not be closed before admitted write completes", live.closed)
            assertEquals(0, live.closeCount.get())
            live.liveRelease!!.countDown()
            writer.get(10, TimeUnit.SECONDS)
            closer.get(10, TimeUnit.SECONDS)
            assertEquals(1, live.liveCalls.get())
            assertEquals(listOf("concurrent-live-1"), live.records.map { it.sampleId })
            canonical.close()
            recorder.close()
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
        } finally {
            live.liveRelease!!.countDown()
            executor.shutdownNow()
            context.cleanup()
        }
    }

    @Test fun concurrentRecorderCloseWaitsForInFlightHistoryCommitAndPreservesPersistence() {
        val context = isolated("concurrent-history-close")
        val live = ProbePort()
        val history = ProbePort()
        history.historyEntered = CountDownLatch(1)
        history.historyRelease = CountDownLatch(1)
        val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val reports = CopyOnWriteArrayList<CanonicalObservationWriteReport>()
            val session = FakeSession(WearableIdentity("w16f1-concurrent-history"))
            val canonical = recorder.openSession(registry(session), session.identity) { event ->
                if (event is CanonicalWearableWriteEvent.History) reports += event.report
            } as CanonicalWearableSession
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            session.emit(live = false, sampleId = "concurrent-hist-1", sourceKind = GenericObservationSourceKind.HISTORY)
            session.emit(live = false, sampleId = "concurrent-hist-2", sourceKind = GenericObservationSourceKind.HISTORY)
            val committer = executor.submit { session.emitCompletedHistory() }
            assertTrue(history.historyEntered!!.await(5, TimeUnit.SECONDS))
            val closer = executor.submit { recorder.close() }
            val timedOut = try {
                closer.get(100, TimeUnit.MILLISECONDS)
                false
            } catch (_: TimeoutException) { true }
            assertTrue("concurrent recorder close must wait for admitted history commit", timedOut)
            assertFalse("history port must not close before atomic commit completes", history.closed)
            assertEquals(0, history.closeCount.get())
            history.historyRelease!!.countDown()
            committer.get(10, TimeUnit.SECONDS)
            closer.get(10, TimeUnit.SECONDS)
            assertTrue(reports.single().committed)
            assertEquals(2, reports.single().persistedCount)
            assertEquals(setOf("concurrent-hist-1", "concurrent-hist-2"), history.records.map { it.sampleId }.toSet())
            canonical.close()
            recorder.close()
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
        } finally {
            history.historyRelease!!.countDown()
            executor.shutdownNow()
            context.cleanup()
        }
    }

    @Test fun recorderCloseDuringOwnedHistoryCommitDoesNotCloseStoreBeforeSQLiteCommit() {
        val context = isolated("owned-history-close")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("w16f1-owned-history"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            session.emit(live = false, sampleId = "owned-hist-1", sourceKind = GenericObservationSourceKind.HISTORY)
            session.emit(live = false, sampleId = "owned-hist-2", sourceKind = GenericObservationSourceKind.HISTORY)
            DatabaseCanonicalObservationStore.beforeCommitForTest = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "test did not release owned history commit" }
            }
            val committer = executor.submit { session.emitCompletedHistory() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val closer = executor.submit { recorder.close() }
            val timedOut = try {
                closer.get(100, TimeUnit.MILLISECONDS)
                false
            } catch (_: TimeoutException) { true }
            assertTrue("close must wait while owned SQLite commit is admitted", timedOut)
            release.countDown()
            committer.get(10, TimeUnit.SECONDS)
            closer.get(10, TimeUnit.SECONDS)
            assertEquals(2L, rowCount(context, "owned-hist-1") + rowCount(context, "owned-hist-2"))
            canonical.close()
            recorder.close()
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            release.countDown()
            executor.shutdownNow()
            context.cleanup()
        }
    }

    @Test fun lateCallbacksAfterReentrantCloseAndReopenAreRejected() {
        val context = isolated("reentrant-reopen-late")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session1 = FakeSession(WearableIdentity("w16f1-reopen-1"))
            val canonical1 = recorder.openSession(registry(session1), session1.identity) { event ->
                if (event is CanonicalWearableWriteEvent.Live) recorder.close()
            } as CanonicalWearableSession
            canonical1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            runWithTimeout("w16f1-reopen-late") { session1.emit(live = true, sampleId = "reopen-first") }
            val oldListener = session1.liveListener!!
            canonical1.close()

            val session2 = FakeSession(WearableIdentity("w16f1-reopen-2"))
            val canonical2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
            canonical2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session2.emit(live = true, sampleId = "reopen-second")
            oldListener.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(71), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_010_000L, receivedAtEpochMillis = 1_800_000_010_100L,
                provenance = WearableProvenance(session1.identity.id, "w16f1-protocol", "w16f1-1", "reopen-late",
                    vendor = "w16f1-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
            assertEquals(1L, rowCount(context, "reopen-first"))
            assertEquals(1L, rowCount(context, "reopen-second"))
            assertEquals(0L, rowCount(context, "reopen-late"))
            canonical2.close()
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun multipleReentrantAndConcurrentClosesAreIdempotent() {
        val context = isolated("multiple-closes")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val canonicalRef = AtomicReference<CanonicalWearableSession?>(null)
            val observerReturned = AtomicBoolean(false)
            val observer: (CanonicalWearableWriteEvent) -> Unit = { event ->
                if (event is CanonicalWearableWriteEvent.Live) {
                    recorder.close()
                    recorder.close()
                    canonicalRef.get()!!.close()
                    canonicalRef.get()!!.close()
                    recorder.close()
                    observerReturned.set(true)
                }
            }
            val session = FakeSession(WearableIdentity("w16f1-multi-close"))
            val canonical = recorder.openSession(registry(session), session.identity, observer) as CanonicalWearableSession
            canonicalRef.set(canonical)
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            runWithTimeout("w16f1-multi-close") { session.emit(live = true, sampleId = "multi-close-1") }
            assertTrue(observerReturned.get())
            assertEquals(1, session.closeCalls.get())
            assertEquals(1L, rowCount(context, "multi-close-1"))

            val executor = Executors.newFixedThreadPool(4)
            try {
                val futures = (0 until 4).map { executor.submit { recorder.close() } }
                futures.forEach { it.get(5, TimeUnit.SECONDS) }
            } finally {
                executor.shutdownNow()
            }
            canonical.close()
            assertEquals(1, session.closeCalls.get())
        } finally { context.cleanup() }
    }

    @Test fun delegateCloseSynchronouslyEmittingLiveCallbackIsRejectedWithoutDeadlock() {
        val context = isolated("delegate-close-callback")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            val session = FakeSession(
                WearableIdentity("w16f1-delegate-callback"),
                emitOnDelegateClose = "delegate-close-late",
            )
            val canonical = recorder.openSession(registry(session), session.identity, { events += it }) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            session.emit(live = true, sampleId = "delegate-close-before")
            assertEquals(1L, rowCount(context, "delegate-close-before"))
            events.clear()
            forwarded.clear()
            runWithTimeout("w16f1-delegate-close-callback") { canonical.close() }
            assertEquals(1, session.closeCalls.get())
            assertEquals(0L, rowCount(context, "delegate-close-late"))
            assertTrue(events.any { it is CanonicalWearableWriteEvent.Skipped && it.reason == "SESSION_CLOSED" })
            assertTrue(forwarded.any { it is WearableEvent.Measurement })
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun closeWhenQuiescentCallbackClosingRecorderDoesNotDeadlock() {
        val context = isolated("quiescent-callback-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("w16f1-quiescent-callback"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "quiescent-before")
            val callbackReturned = AtomicBoolean(false)
            runWithTimeout("w16f1-quiescent-callback") {
                canonical.closeWhenQuiescent {
                    recorder.close()
                    callbackReturned.set(true)
                }
            }
            assertTrue(callbackReturned.get())
            assertEquals(1, session.quiescentCalls.get())
            // After quiescent release + explicit close, fresh default stores are reusable.
            val s2 = FakeSession(WearableIdentity("w16f1-quiescent-after"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "quiescent-after")
            assertEquals(1L, rowCount(context, "quiescent-after"))
            c2.close()
            recorder.close()
        } finally { context.cleanup() }
    }

    @Test fun observerExceptionsDoNotAlterLiveOrHistoryResultsOrForwarding() {
        val context = isolated("observer-exception")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(context)
            val forwardedLive = CopyOnWriteArrayList<WearableEvent>()
            val liveSession = FakeSession(WearableIdentity("w16f1-observer-ex-live"))
            val liveCanonical = recorder.openSession(registry(liveSession), liveSession.identity, {
                throw IllegalStateException("synthetic live observer exception")
            }) as CanonicalWearableSession
            liveCanonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwardedLive += it })
            liveSession.emit(live = true, sampleId = "observer-ex-live")
            assertEquals(1L, rowCount(context, "observer-ex-live"))
            assertEquals(1, forwardedLive.size)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["live_inserted"])
            liveCanonical.close()

            val forwardedHistory = CopyOnWriteArrayList<WearableEvent>()
            val historySession = FakeSession(WearableIdentity("w16f1-observer-ex-hist"))
            val historyCanonical = recorder.openSession(registry(historySession), historySession.identity, {
                throw IllegalStateException("synthetic history observer exception")
            }) as CanonicalWearableSession
            historyCanonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwardedHistory += it })
            historySession.emit(live = false, sampleId = "observer-ex-hist-1", sourceKind = GenericObservationSourceKind.HISTORY)
            historySession.emit(live = false, sampleId = "observer-ex-hist-2", sourceKind = GenericObservationSourceKind.HISTORY)
            historySession.emitCompletedHistory()
            assertEquals(2L, rowCount(context, "observer-ex-hist-1") + rowCount(context, "observer-ex-hist-2"))
            assertTrue(forwardedHistory.any {
                it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC
            })
            historyCanonical.close()
            recorder.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }
}
