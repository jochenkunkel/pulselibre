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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16H.2 Q1/Q4 (P2-16G-2, P3-16G-5): terminal FAILED never opens adapter/session/transport/collection/history
 * resources, quarantine rejects explicitly and retains the primary failure, admission races clean up opened
 * resources and never publish a usable session. Synthetic isolated SQLite/preferences only.
 */
@RunWith(AndroidJUnit4::class)
class Wave16h2TerminalAdmissionInstrumentedTest {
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
            val disk = "w16h2_term_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16h2-term-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class CountingSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16h2-term-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(
                WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA, WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
            ),
        )
        val bindCalls = AtomicInteger(0)
        val startCalls = AtomicInteger(0)
        val syncCalls = AtomicInteger(0)
        val metadataCalls = AtomicInteger(0)
        val endCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)
        val quiescentCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            startCalls.incrementAndGet()
            liveListener = listener
        }

        override fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation) {
            bindCalls.incrementAndGet()
        }

        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            syncCalls.incrementAndGet()
            historyListener = listener
            return WearableOperationHandle { cancelCalls.incrementAndGet() }
        }

        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
            metadataCalls.incrementAndGet()
            return WearableOperationHandle { cancelCalls.incrementAndGet() }
        }

        override fun requestEndActivity(): Boolean {
            endCalls.incrementAndGet()
            return true
        }

        override fun close() {
            closeCalls.incrementAndGet()
            closeFailure?.let { throw it }
        }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            quiescentCalls.incrementAndGet()
            onQuiescent()
        }

        fun emitLive(sampleId: String) {
            liveListener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(72), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L, receivedAtEpochMillis = 1_800_000_000_100L,
                provenance = WearableProvenance(
                    identity.id, "w16h2-term-protocol", "w16h2-term-1", sampleId,
                    vendor = "w16h2-term-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST",
                ),
            )))
        }
    }

    private class CountingAdapter(
        private val session: WearableSession,
        private val onOpen: (() -> WearableSession)? = null,
    ) : WearableAdapter {
        override val id = "w16h2-term-adapter-${session.identity.id}"
        val openCalls = AtomicInteger(0)
        override fun supports(identity: WearableIdentity) = true
        override fun profile(identity: WearableIdentity) = session.profile
        override fun openSession(identity: WearableIdentity): WearableSession {
            openCalls.incrementAndGet()
            return onOpen?.invoke() ?: session
        }
    }

    private fun registry(adapter: WearableAdapter) = WearableAdapterRegistry(listOf(adapter))

    private fun recorderField(recorder: WearableCanonicalRecorder, name: String): Any? {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder)
    }

    private fun ownedStore(recorder: WearableCanonicalRecorder, name: String): DatabaseCanonicalObservationStore =
        recorderField(recorder, name) as DatabaseCanonicalObservationStore

    private fun sessionToken(session: CanonicalWearableSession): CanonicalSessionToken {
        val field = CanonicalWearableSession::class.java.getDeclaredField("token")
        field.isAccessible = true
        return field.get(session) as CanonicalSessionToken
    }

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun makeFailedRecorder(context: Context): Pair<WearableCanonicalRecorder, Throwable> {
        val recorder = WearableCanonicalRecorder(context)
        val primary = IllegalStateException("w16h2-terminal-primary")
        val session = CountingSession(WearableIdentity("w16h2-fail-initial"), closeFailure = primary)
        val canonical = recorder.openSession(registry(CountingAdapter(session)), session.identity) as CanonicalWearableSession
        val thrown = try {
            canonical.close(); null
        } catch (t: Throwable) {
            t
        }
        assertTrue("delegate failure must propagate", thrown === primary)
        assertEquals("FAILED", recorder.technicalDiagnostics().state)
        assertTrue(recorder.terminalFailureOrNull() === primary)
        return recorder to primary
    }

    @Test fun failedRecorderRejectsOpenBeforeAdapterAndQuarantineDelegatesNothing() {
        val context = isolated("failed-open")
        try {
            val (recorder, primary) = makeFailedRecorder(context)
            val counting = CountingSession(WearableIdentity("w16h2-quarantine"))
            val adapter = CountingAdapter(counting)
            val quarantine = recorder.openSession(registry(adapter), counting.identity)
            assertNotNull("existing API returns an explicit rejected wrapper", quarantine)
            val rejected = quarantine as CanonicalWearableSession
            assertTrue("wrapper must be marked rejected", rejected.isRejected)
            assertEquals(CanonicalSessionRejectionReason.TERMINAL_FAILURE, rejected.rejection?.reason)
            assertTrue("original terminal failure must be retained", rejected.rejection?.terminalFailure === primary)
            assertTrue(rejected.terminalFailureOrNull() === primary)
            assertEquals("rejected session must not open an adapter session", 0, adapter.openCalls.get())
            assertEquals("rejected session must not be counted as active", 0,
                recorder.technicalDiagnostics().activeSessions)

            val reservation = WearableSessionCoordinator.reserve(WearableSessionCoordinator.JobKind.OTHER)!!
            val events = CopyOnWriteArrayList<WearableEvent>()
            val listener = WearableEventListener { events += it }
            try {
                rejected.bindTransportReservation(reservation)
                rejected.startCollection(WearableCollectionMode.FULL_RECORDING, listener)
                val history = rejected.syncHistory(WearableSyncReason.MANUAL, listener)
                history.cancel("test")
                val metadata = rejected.refreshMetadata(listener)
                metadata.cancel("test")
                assertFalse(rejected.requestEndActivity())
                var quiescentDelivered = false
                rejected.closeWhenQuiescent { quiescentDelivered = true }
                assertFalse("rejected close must not report successful quiescence", quiescentDelivered)
                assertEquals(QuiescenceCloseState.FAILED, rejected.quiescenceState)
                rejected.close()
            } finally {
                WearableSessionCoordinator.releaseReservation(reservation)
            }
            assertEquals(0, counting.bindCalls.get())
            assertEquals(0, counting.startCalls.get())
            assertEquals(0, counting.syncCalls.get())
            assertEquals(0, counting.metadataCalls.get())
            assertEquals(0, counting.endCalls.get())
            assertEquals(0, counting.closeCalls.get())
            assertEquals(0, counting.quiescentCalls.get())
            assertEquals(0, counting.cancelCalls.get())
            assertTrue("no live listener may be installed on rejected session", counting.liveListener == null)
            assertTrue("no history listener may be installed on rejected session", counting.historyListener == null)
            val rejectedEvents = events.filterIsInstance<WearableEvent.Failed>()
            assertTrue(rejectedEvents.any { it.operation == WearableOperation.FULL_RECORDING &&
                it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure") })
            assertTrue(rejectedEvents.any { it.operation == WearableOperation.HISTORICAL_SYNC &&
                it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure") })
            assertTrue(rejectedEvents.any { it.operation == WearableOperation.METADATA_REFRESH &&
                it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure") })
            assertTrue(rejectedEvents.all { !it.failure.safeMessage.contains("primary") })

            recorder.close() // idempotent terminal no-op, must not masquerade as successful CLOSED
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertTrue(recorder.terminalFailureOrNull() === primary)
            assertEquals("no active sessions after failed terminal close", 0,
                recorder.technicalDiagnostics().activeSessions)
            val secondAdapter = CountingAdapter(CountingSession(WearableIdentity("w16h2-quarantine-2")))
            val second = recorder.openSession(registry(secondAdapter), WearableIdentity("w16h2-quarantine-2"))!!
            assertTrue((second as CanonicalWearableSession).isRejected)
            assertEquals(0, secondAdapter.openCalls.get())
            assertEquals(0L, rowCount(context, "w16h2-fail-initial"))
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
        } finally {
            context.cleanup()
        }
    }

    @Test fun terminalFailureDuringInFlightOpenClosesOpenedSessionAndCleansOwnedResourcesOnce() {
        val context = isolated("race-terminal-open")
        val primary = IllegalStateException("w16h2-race-terminal")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val oldLive = ownedStore(recorder, "livePort")
            val oldHistory = ownedStore(recorder, "historyPort")
            val failing = CountingSession(WearableIdentity("w16h2-race-fail"), closeFailure = primary)
            val failingCanonical = recorder.openSession(
                registry(CountingAdapter(failing)), failing.identity,
            ) as CanonicalWearableSession
            failingCanonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            failing.emitLive("w16h2-race-before")
            assertEquals(1L, rowCount(context, "w16h2-race-before"))

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val openedSession = CountingSession(WearableIdentity("w16h2-race-open"))
            val adapter = CountingAdapter(openedSession) {
                entered.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                openedSession
            }
            val executor = Executors.newFixedThreadPool(2)
            try {
                val openFuture = executor.submit<CanonicalWearableSession?> {
                    recorder.openSession(registry(adapter), openedSession.identity)
                }
                assertTrue("adapter.openSession must be in flight", entered.await(5, TimeUnit.SECONDS))
                assertEquals("second admission is counted while open is in flight", 2,
                    recorder.technicalDiagnostics().activeSessions)
                val thrown = try {
                    failingCanonical.close(); null
                } catch (t: Throwable) {
                    t
                }
                assertTrue(thrown === primary)
                assertEquals("FAILED", recorder.technicalDiagnostics().state)
                assertEquals("owned stores must not close while in-flight admission still active", 0,
                    oldLive.helperCloseRequestedCount)
                assertEquals(0, oldHistory.helperCloseRequestedCount)
                release.countDown()
                val result = openFuture.get(10, TimeUnit.SECONDS)
                assertNotNull(result)
                val rejected = result as CanonicalWearableSession
                assertTrue("in-flight open must not publish a usable session", rejected.isRejected)
                assertTrue(rejected.rejection?.terminalFailure === primary)
                assertEquals("just-created adapter session must be closed exactly once", 1,
                    openedSession.closeCalls.get())
                assertEquals(0, openedSession.startCalls.get())
                assertEquals(0, openedSession.syncCalls.get())
                assertEquals(0, openedSession.bindCalls.get())
                assertEquals(0, openedSession.metadataCalls.get())
                assertEquals(0, openedSession.endCalls.get())
                assertEquals("no active session may remain", 0,
                    recorder.technicalDiagnostics().activeSessions)
                assertEquals("owned live store closes exactly once after quiescence", 1,
                    oldLive.helperCloseRequestedCount)
                assertEquals("owned history store closes exactly once after quiescence", 1,
                    oldHistory.helperCloseRequestedCount)
                assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldLive.helperState)
                assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, oldHistory.helperState)
                rejected.close() // rejected close must not double close or touch adapter
                assertEquals(1, openedSession.closeCalls.get())
                assertEquals(1, oldLive.helperCloseRequestedCount)
                assertEquals("FAILED", recorder.technicalDiagnostics().state)
                assertTrue(recorder.terminalFailureOrNull() === primary)
                assertEquals("terminal failure must reject writes", 1L, rowCount(context, "w16h2-race-before"))
                assertNull("no live listener installed on rejected session", openedSession.liveListener)
            } finally {
                release.countDown()
                executor.shutdownNow()
                executor.awaitTermination(5, TimeUnit.SECONDS)
            }
        } finally {
            context.cleanup()
        }
    }

    @Test fun terminalFailureAndAdapterOpenExceptionReturnsRejectedWithoutLeakingResources() {
        val context = isolated("race-open-throw")
        val primary = IllegalStateException("w16h2-open-throw-terminal")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val oldLive = ownedStore(recorder, "livePort")
            val failing = CountingSession(WearableIdentity("w16h2-throw-fail"), closeFailure = primary)
            val failingCanonical = recorder.openSession(
                registry(CountingAdapter(failing)), failing.identity,
            ) as CanonicalWearableSession
            failingCanonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            failing.emitLive("w16h2-throw-before")

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val adapter = CountingAdapter(failing) {
                entered.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                throw IllegalStateException("synthetic adapter open failure after terminal transition")
            }
            val executor = Executors.newFixedThreadPool(2)
            try {
                val openFuture = executor.submit<CanonicalWearableSession?> {
                    recorder.openSession(registry(adapter), WearableIdentity("w16h2-throw-new"))
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val thrown = try {
                    failingCanonical.close(); null
                } catch (t: Throwable) {
                    t
                }
                assertTrue(thrown === primary)
                assertEquals("FAILED", recorder.technicalDiagnostics().state)
                release.countDown()
                val result = openFuture.get(10, TimeUnit.SECONDS)
                assertNotNull("terminal failure outranks adapter open exception as explicit rejection", result)
                val rejected = result as CanonicalWearableSession
                assertTrue(rejected.isRejected)
                assertTrue(rejected.rejection?.terminalFailure === primary)
                assertEquals(0, recorder.technicalDiagnostics().activeSessions)
                assertEquals("owned live store must close exactly once after quiescence", 1,
                    oldLive.helperCloseRequestedCount)
                assertEquals("FAILED", recorder.technicalDiagnostics().state)
                assertTrue(recorder.terminalFailureOrNull() === primary)
                assertEquals(1L, rowCount(context, "w16h2-throw-before"))
            } finally {
                release.countDown()
                executor.shutdownNow()
                executor.awaitTermination(5, TimeUnit.SECONDS)
            }
        } finally {
            context.cleanup()
        }
    }

    @Test fun concurrentOpenAndExplicitRecorderCloseNeverPublishesUsableSession() {
        val context = isolated("concurrent-open-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val oldLive = ownedStore(recorder, "livePort")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val openedSession = CountingSession(WearableIdentity("w16h2-close-race-open"))
            val adapter = CountingAdapter(openedSession) {
                entered.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                openedSession
            }
            val executor = Executors.newFixedThreadPool(2)
            try {
                val openFuture = executor.submit<CanonicalWearableSession?> {
                    recorder.openSession(registry(adapter), openedSession.identity)
                }
                assertTrue("admission must reach adapter open", entered.await(5, TimeUnit.SECONDS))
                recorder.close()
                assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
                assertEquals("deferred close must not close owned stores under outstanding open admission", 0,
                    oldLive.helperCloseRequestedCount)
                release.countDown()
                val thrown = try {
                    openFuture.get(10, TimeUnit.SECONDS); null
                } catch (e: java.util.concurrent.ExecutionException) {
                    e.cause
                }
                assertTrue("concurrent explicit close must reject the in-flight open: $thrown",
                    thrown is IllegalStateException)
                assertEquals("adapter session created before close must be closed exactly once", 1,
                    openedSession.closeCalls.get())
                assertEquals(0, openedSession.startCalls.get())
                assertEquals(0, recorder.technicalDiagnostics().activeSessions)
                assertEquals("explicit close completes once after aborted admission", 1,
                    oldLive.helperCloseRequestedCount)
                assertEquals("CLOSED", recorder.technicalDiagnostics().state)
                assertNull(recorder.terminalFailureOrNull())
            } finally {
                release.countDown()
                executor.shutdownNow()
                executor.awaitTermination(5, TimeUnit.SECONDS)
            }
        } finally {
            context.cleanup()
        }
    }

    @Test fun inactiveTokenRejectsStartCollectionAndSyncHistoryWithoutDelegateCalls() {
        val context = isolated("invalid-token")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = CountingSession(WearableIdentity("w16h2-token-session"))
            val adapter = CountingAdapter(session)
            val canonical = recorder.openSession(registry(adapter), session.identity) as CanonicalWearableSession
            assertEquals(1, recorder.technicalDiagnostics().activeSessions)
            val token = sessionToken(canonical)
            recorder.deactivateSession(token)
            assertFalse(recorder.isSessionUsable(token))

            val events = CopyOnWriteArrayList<WearableEvent>()
            val listener = WearableEventListener { events += it }
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, listener)
            val history = canonical.syncHistory(WearableSyncReason.MANUAL, listener)
            history.cancel("invalid-token")
            val metadata = canonical.refreshMetadata(listener)
            metadata.cancel("invalid-token")
            val reservation = WearableSessionCoordinator.reserve(WearableSessionCoordinator.JobKind.OTHER)!!
            try {
                canonical.bindTransportReservation(reservation)
            } finally {
                WearableSessionCoordinator.releaseReservation(reservation)
            }
            assertFalse(canonical.requestEndActivity())

            assertEquals("invalid token must not call delegate.startCollection", 0, session.startCalls.get())
            assertEquals("invalid token must not call delegate.syncHistory", 0, session.syncCalls.get())
            assertEquals("invalid token must not call delegate.refreshMetadata", 0, session.metadataCalls.get())
            assertEquals("invalid token must not call delegate.bindTransportReservation", 0, session.bindCalls.get())
            assertEquals("invalid token must not call delegate.requestEndActivity", 0, session.endCalls.get())
            assertEquals(0, session.cancelCalls.get())
            val failures = events.filterIsInstance<WearableEvent.Failed>()
            assertTrue(failures.any { it.operation == WearableOperation.FULL_RECORDING &&
                it.failure.safeMessage == "canonical_session_inactive" })
            assertTrue(failures.any { it.operation == WearableOperation.HISTORICAL_SYNC &&
                it.failure.safeMessage == "canonical_session_inactive" })
            assertTrue(failures.any { it.operation == WearableOperation.METADATA_REFRESH &&
                it.failure.safeMessage == "canonical_session_inactive" })
            assertNull(session.liveListener)
            assertNull(session.historyListener)
            assertEquals(0L, rowCount(context, "w16h2-token-session"))
            canonical.close()
            assertEquals(1, session.closeCalls.get())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
        } finally {
            context.cleanup()
        }
    }
}
