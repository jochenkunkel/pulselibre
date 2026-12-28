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
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSessionCoordinator
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Wave16jW8CleanupFailClosedInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val preferenceNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "w16j_${root.name}_$name"
            preferenceNames += isolatedName
            return base.getSharedPreferences(isolatedName, mode)
        }
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
        ): SQLiteDatabase = openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            preferenceNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16j-w8-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class CallerOwnedPort : CanonicalObservationLiveWritePort,
        CanonicalObservationHistoryWritePort,
        Closeable {
        val closeCalls = AtomicInteger(0)
        override fun appendOne(observation: CanonicalObservationRecord) =
            CanonicalObservationWriteOutcome.Inserted(observation)
        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ) = CanonicalObservationWriteContract.classify(observations)
        override fun close() {
            closeCalls.incrementAndGet()
        }
    }

    private class ProbeSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16j-w8-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(
                WearableCapability.LIVE_METRICS,
                WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA,
                WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
            ),
        )
        val closeCalls = AtomicInteger(0)
        override fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation) = Unit
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) = Unit
        override fun syncHistory(
            reason: WearableSyncReason,
            listener: WearableEventListener,
        ): WearableOperationHandle = WearableOperationHandle { _ -> }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle =
            WearableOperationHandle { _ -> }
        override fun requestEndActivity() = true
        override fun close() {
            closeCalls.incrementAndGet()
            closeFailure?.let { throw it }
        }
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
    }

    private class ProbeAdapter(
        private val open: (WearableIdentity) -> WearableSession,
    ) : WearableAdapter {
        override val id = "w16j-w8-adapter"
        val openCalls = AtomicInteger(0)
        override fun supports(identity: WearableIdentity) = true
        override fun profile(identity: WearableIdentity) = open(identity).profile
        override fun openSession(identity: WearableIdentity): WearableSession {
            openCalls.incrementAndGet()
            return open(identity)
        }
    }

    private fun thrownFrom(future: java.util.concurrent.Future<CanonicalWearableSession?>): Throwable {
        return try {
            future.get(10, TimeUnit.SECONDS)
            throw AssertionError("expected openSession to throw after cleanup failure")
        } catch (failure: ExecutionException) {
            failure.cause ?: failure
        }
    }

    @Test
    fun explicitCloseRaceCleanupFailureIsTerminalAndNeverReopens() {
        val context = isolated("explicit-close-race")
        val executor = Executors.newSingleThreadExecutor()
        val cleanupFailure = IllegalStateException("w16j-w8-aborted-session-close")
        val lateSession = ProbeSession(WearableIdentity("w16j-w8-late"), cleanupFailure)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lateAdapter = ProbeAdapter {
            entered.countDown()
            assertTrue("adapter open gate released", release.await(5, TimeUnit.SECONDS))
            lateSession
        }
        val externalPort = CallerOwnedPort()
        val recorder = WearableCanonicalRecorder(context, livePort = externalPort)
        val ownedHistory = recorderField(recorder, "historyPort") as DatabaseCanonicalObservationStore
        try {
            val opening = executor.submit<CanonicalWearableSession?> {
                recorder.openSession(WearableAdapterRegistry(listOf(lateAdapter)), lateSession.identity)
            }
            assertTrue("adapter open entered", entered.await(5, TimeUnit.SECONDS))
            recorder.close()
            assertEquals("CLOSE_REQUESTED", recorder.technicalDiagnostics().state)
            assertEquals(0, ownedHistory.helperCloseRequestedCount)
            assertEquals(0, externalPort.closeCalls.get())
            release.countDown()

            val openFailure = thrownFrom(opening)
            assertTrue(openFailure is IllegalStateException)
            assertSame(cleanupFailure, openFailure.cause)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertSame(cleanupFailure, recorder.terminalFailureOrNull())
            assertEquals(1, lateSession.closeCalls.get())
            assertEquals(1, ownedHistory.helperCloseRequestedCount)
            assertEquals(0, externalPort.closeCalls.get())

            val nextSession = ProbeSession(WearableIdentity("w16j-w8-must-not-open"))
            val nextAdapter = ProbeAdapter { nextSession }
            val rejected = recorder.openSession(
                WearableAdapterRegistry(listOf(nextAdapter)), nextSession.identity,
            )!!
            assertTrue(rejected.isRejected)
            assertSame(cleanupFailure, rejected.terminalFailureOrNull())
            assertEquals(0, nextAdapter.openCalls.get())
            assertEquals(0, nextSession.closeCalls.get())
            assertFalse(recorder.technicalDiagnostics().state == "CLOSED")
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            try { recorder.close() } catch (_: Throwable) { }
            context.cleanup()
        }
    }

    @Test
    fun lateCleanupFailureIsSuppressedUnderEarlierDelegateFailure() {
        val context = isolated("primary-and-secondary")
        val executor = Executors.newSingleThreadExecutor()
        val primary = IllegalStateException("w16j-w8-primary-delegate-close")
        val secondary = IllegalStateException("w16j-w8-secondary-aborted-open-close")
        val failingSession = ProbeSession(WearableIdentity("w16j-w8-primary"), primary)
        val lateSession = ProbeSession(WearableIdentity("w16j-w8-secondary"), secondary)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lateAdapter = ProbeAdapter {
            entered.countDown()
            assertTrue("adapter open gate released", release.await(5, TimeUnit.SECONDS))
            lateSession
        }
        val externalPort = CallerOwnedPort()
        val recorder = WearableCanonicalRecorder(context, livePort = externalPort)
        val ownedHistory = recorderField(recorder, "historyPort") as DatabaseCanonicalObservationStore
        try {
            val primaryWrapper = recorder.openSession(
                WearableAdapterRegistry(listOf(ProbeAdapter { failingSession })), failingSession.identity,
            )!!
            val opening = executor.submit<CanonicalWearableSession?> {
                recorder.openSession(WearableAdapterRegistry(listOf(lateAdapter)), lateSession.identity)
            }
            assertTrue("late adapter open entered", entered.await(5, TimeUnit.SECONDS))
            val primaryThrown = try {
                primaryWrapper.close()
                null
            } catch (failure: Throwable) {
                failure
            }
            assertSame(primary, primaryThrown)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            release.countDown()

            val rejected = opening.get(10, TimeUnit.SECONDS)!!
            assertTrue(rejected.isRejected)
            assertSame(primary, rejected.terminalFailureOrNull())
            assertTrue(primary.suppressed.any { it === secondary })
            assertSame(primary, recorder.terminalFailureOrNull())
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(1, failingSession.closeCalls.get())
            assertEquals(1, lateSession.closeCalls.get())
            assertEquals(1, ownedHistory.helperCloseRequestedCount)
            assertEquals(0, externalPort.closeCalls.get())

            val nextSession = ProbeSession(WearableIdentity("w16j-w8-terminal-reopen"))
            val nextAdapter = ProbeAdapter { nextSession }
            val terminal = recorder.openSession(
                WearableAdapterRegistry(listOf(nextAdapter)), nextSession.identity,
            )!!
            assertTrue(terminal.isRejected)
            assertSame(primary, terminal.terminalFailureOrNull())
            assertEquals(0, nextAdapter.openCalls.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            context.cleanup()
        }
    }

    private fun recorderField(recorder: WearableCanonicalRecorder, name: String): Any? {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder)
    }
}
