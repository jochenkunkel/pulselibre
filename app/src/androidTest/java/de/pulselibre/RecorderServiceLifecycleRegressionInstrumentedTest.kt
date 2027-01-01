package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real service/BLE/lifecycle regressions for AP18 (isolated synthetic DB, no S25/hardware action). */
@RunWith(AndroidJUnit4::class)
class RecorderServiceLifecycleRegressionInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
    private val bleOwner = Any()
    private val restoreOwner = Any()

    private class PausingExecutor : AbstractExecutorService() {
        private val delegate: ExecutorService = Executors.newSingleThreadExecutor()
        private val first = AtomicBoolean(true)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        override fun execute(command: Runnable) {
            delegate.execute {
                if (first.compareAndSet(true, false)) {
                    firstStarted.countDown()
                    check(releaseFirst.await(15, TimeUnit.SECONDS)) { "test did not release first writer task" }
                }
                command.run()
            }
        }

        override fun shutdown() = delegate.shutdown()
        override fun shutdownNow(): MutableList<Runnable> = delegate.shutdownNow()
        override fun isShutdown(): Boolean = delegate.isShutdown
        override fun isTerminated(): Boolean = delegate.isTerminated
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = delegate.awaitTermination(timeout, unit)
    }

    private class ControlledLink : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        val callbacks = CopyOnWriteArrayList<(String) -> Unit>()
        var continuous = false
        var watch = false
        var visibleRealtime = false
        var closeCalls = 0
        var closeWhenQuiescentCalls = 0
        var holdQuiescence = false
        var quiescentCallback: (() -> Unit)? = null

        private fun opened(result: (String) -> Unit) {
            callbacks += result
            result("ML-Test: Verbinde")
        }

        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            continuous = true
            opened(result)
        }

        override fun startActivityWatcher(result: (String) -> Unit) {
            watch = true
            opened(result)
        }

        override fun startVisibleRealtime(result: (String) -> Unit) {
            visibleRealtime = true
            opened(result)
        }

        override fun close() {
            closeCalls++
        }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            closeWhenQuiescentCalls++
            if (holdQuiescence) {
                quiescentCallback = onQuiescent
            } else {
                closeCalls++
                onQuiescent()
            }
        }

        fun disconnect(reason: String = "disconnect") {
            callbacks.last()(reason)
        }

        fun emitReading(bpm: Int) {
            onReading?.invoke(6, GarminRealtime.Reading.HeartRate(bpm, null))
        }
    }

    private fun intent(action: String?, explicitStart: Boolean = false): Intent =
        Intent(context, CirqaContinuousRecordingService::class.java).apply {
            this.action = action
            if (explicitStart) putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true)
        }

    private fun startService(action: String = CirqaContinuousRecordingService.ACTION_START,
                             explicitStart: Boolean = false) {
        ContextCompat.startForegroundService(context, intent(action, explicitStart))
    }

    private fun await(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (predicate()) return true
            Thread.sleep(25)
        }
        return predicate()
    }

    private fun events(): List<JSONObject> = CirqaDatabase(context).use { db -> db.allLines().map(::JSONObject) }

    private fun resetSeams() {
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = null
        CirqaContinuousRecordingService.recorderStoreFactoryForTest = null
        CirqaContinuousRecordingService.storageFaultPostedForTest = null
        CirqaContinuousRecordingService.startRejectedForTest = null
        CirqaContinuousRecordingService.diagnosticsFinishFailureForTest = null
    }

    private fun cleanupBetweenRuns() {
        resetSeams()
        CirqaBleSessionGate.release(bleOwner)
        RestoreQuiescenceGate.release(restoreOwner)
        RestoreQuiescenceGate.resetForTest()
        context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
        await(4_000) { !AutoStartRecording.isServiceAlive(context) }
        RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
        RecorderStorageRecoveryGate.resetProcessStateForTest()
        RecorderStorageRecoveryGate.beginSession(prefs, clearRecoveryGate = true)
        RecorderStorageRecoveryGate.completeCleanClose(prefs)
        prefs.edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
    }

    private fun stopAndDrain(timeoutMs: Long = 8_000) {
        context.startService(intent(CirqaContinuousRecordingService.ACTION_STOP))
        assertTrue("service stop must drain and release writer lease", await(timeoutMs) {
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                RestoreQuiescenceGate.awaitWritersIdle(50L)
        })
    }

    @Before fun setUp() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS).forEach {
            try { automation.grantRuntimePermission(context.packageName, it) } catch (_: Exception) { }
        }
        cleanupBetweenRuns()
        RestoreQuiescenceGate.resetForTest()
    }

    @After fun tearDown() {
        cleanupBetweenRuns()
    }

    @Test fun fullModeDisconnectReconnectPersistsControlEvents() {
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            assertTrue("FULL start uses startContinuousAllMetrics", links[0].continuous)
            links[0].disconnect("disconnect")
            assertTrue("reconnect attempt must open a second link", await(6_000) { links.size >= 2 })
            assertTrue("reconnect in FULL uses startContinuousAllMetrics", links[1].continuous)
            assertTrue(await(3_000) {
                val list = events()
                list.any { it.optString("type") == "attempt" && it.optString("result") == "disconnect" } &&
                    list.any { it.optString("type") == "reconnect_scheduled" }
            })
            assertTrue(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertFalse("disconnect + persisted control events is not a storage fault",
                RecorderStorageFaultStore.read(prefs).active)
            assertTrue("two attempt_start events persisted", events().count { it.optString("type") == "attempt_start" } >= 2)
            stopAndDrain()
            assertTrue("session_end persisted on clean stop",
                events().any { it.optString("type") == "session_end" })
        } finally {
            stopAndDrain()
        }
    }

    private fun assertModeDisconnectReconnects(action: String, expectWatcher: Boolean) {
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        startService(action)
        assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
        assertEquals(expectWatcher, links[0].watch)
        assertEquals(!expectWatcher, links[0].visibleRealtime)
        assertFalse(links[0].continuous)
        links[0].disconnect("disconnect")
        assertTrue("mode reconnect must start second link", await(6_000) { links.size >= 2 })
        assertEquals(expectWatcher, links[1].watch)
        assertEquals(!expectWatcher, links[1].visibleRealtime)
        assertTrue(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
        assertFalse(RecorderStorageFaultStore.read(prefs).active)
        if (expectWatcher) {
            assertFalse("ACTIVITY_WATCH does not write non-activity events",
                events().any { it.optString("type") == "attempt_start" })
        } else {
            assertTrue(await(3_000) {
                events().any { it.optString("type") == "attempt_start" } &&
                    events().any { it.optString("type") == "attempt" }
            })
        }
        stopAndDrain()
    }

    @Test fun activityWatchDisconnectReconnectsInWatcherMode() {
        assertModeDisconnectReconnects(CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH, expectWatcher = true)
    }

    @Test fun visibleRealtimeDisconnectReconnectsInVisibleMode() {
        assertModeDisconnectReconnects(CirqaContinuousRecordingService.ACTION_VISIBLE_REALTIME, expectWatcher = false)
    }

    @Test fun staleAndDuplicateTerminalBleCallbacksAreIgnored() {
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            val oldCallback = links[0].callbacks.last()
            oldCallback("disconnect")
            oldCallback("disconnect")
            oldCallback("old-late-callback")
            assertTrue(await(6_000) { links.size >= 2 })
            oldCallback("late-after-reconnect")
            links[0].callbacks.last()("duplicate-terminal")
            Thread.sleep(400)
            assertEquals("duplicate/stale callbacks must not open a third link", 2, links.size)
            val all = events()
            assertEquals(2, all.count { it.optString("type") == "attempt_start" })
            assertEquals(1, all.count { it.optString("type") == "attempt" })
            assertEquals(1, all.count { it.optString("type") == "reconnect_scheduled" })
            assertTrue(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            stopAndDrain()
        } finally {
            stopAndDrain()
        }
    }

    @Test fun disconnectDuringConcurrentFitWorkerRetryDoesNotStopRecorder() {
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            assertTrue("restore exclusivity acquired", RestoreQuiescenceGate.acquire(restoreOwner))
            val worker = TestListenableWorkerBuilder<FitImportQueueWorker>(context).build()
            assertEquals("actual FIT worker returns RETRY while restore gate is exclusive",
                ListenableWorker.Result.retry(), worker.doWork())
            links[0].disconnect("disconnect")
            assertTrue("recorder reconnects independently of FIT worker retry", await(6_000) { links.size >= 2 })
            RestoreQuiescenceGate.release(restoreOwner)
            assertTrue(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertFalse("FIT worker retry is not a recorder storage fault", RecorderStorageFaultStore.read(prefs).active)
            stopAndDrain()
        } finally {
            RestoreQuiescenceGate.release(restoreOwner)
            stopAndDrain()
        }
    }

    @Test fun disconnectWhileWriterBlockedQueuesControlEventsAndDrains() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 16)
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue("blocked writer task starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            links[0].disconnect("disconnect")
            assertTrue("reconnect timer still runs while writer is blocked", await(6_000) { links.size >= 2 })
            assertTrue("control events are queued behind blocked writer", queue.snapshot().inFlight >= 4)
            assertFalse("blocked writer holds lease until drain", RestoreQuiescenceGate.awaitWritersIdle(20L))
            executor.releaseFirst.countDown()
            assertTrue("queued control events drain", await(5_000) {
                queue.snapshot().inFlight == 0 && queue.snapshot().persisted >= 4L
            })
            assertFalse("queued control events persist without storage fault", RecorderStorageFaultStore.read(prefs).active)
            assertTrue(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            val all = events()
            assertTrue(all.any { it.optString("type") == "attempt" && it.optString("result") == "disconnect" })
            assertTrue(all.any { it.optString("type") == "reconnect_scheduled" })
            stopAndDrain()
        } finally {
            executor.releaseFirst.countDown()
            stopAndDrain()
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private fun assertControlWriteFailureStopsRecorder(targetType: String) {
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        CirqaContinuousRecordingService.logFactory = {
            CirqaLocalLog(CirqaEventLineStore { line ->
                JSONObject(line).optString("type") != targetType
            })
        }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            links[0].disconnect("disconnect")
            assertTrue("failed $targetType write must trigger expected safety stop", await(8_000) {
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                    RecorderStorageRecoveryGate.isRequired(prefs)
            })
            assertTrue("recovery gate remains required after failed $targetType",
                RecorderStorageRecoveryGate.isRequired(prefs))
            val fault = RecorderStorageFaultStore.read(prefs)
            assertTrue("storage fault visible for $targetType", fault.active)
            assertEquals("store_returned_false", fault.cause)
            assertEquals("no unintended reconnect link after failed $targetType", 1, links.size)
            assertTrue("drain finishes and lease releases after failed $targetType", await(4_000) {
                !AutoStartRecording.isServiceAlive(context) && RestoreQuiescenceGate.awaitWritersIdle(50L)
            })
        } finally {
            stopAndDrain()
            cleanupBetweenRuns()
        }
    }

    @Test fun attemptAndReconnectEventWriteFailuresCauseExpectedSafetyStop() {
        assertControlWriteFailureStopsRecorder("attempt")
        assertControlWriteFailureStopsRecorder("reconnect_scheduled")
    }

    @Test fun queueFullDuringDisconnectIsExpectedSafetyStop() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 2)
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue("blocked writer starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            assertTrue("queue reaches capacity with session_start + attempt_start", await(3_000) {
                queue.snapshot().inFlight == 2 && queue.snapshot().admissionAccepted == 2L
            })
            links[0].disconnect("disconnect")
            assertTrue("queue-full during disconnect triggers storage fault and admission closure", await(4_000) {
                val fault = RecorderStorageFaultStore.read(prefs)
                fault.active && fault.cause == "queue_capacity_exceeded" &&
                    !queue.snapshot().accepting && RecorderStorageRecoveryGate.isRequired(prefs)
            })
            assertEquals(2, queue.snapshot().inFlight)
            assertFalse("lease remains held while accepted tasks are blocked",
                RestoreQuiescenceGate.awaitWritersIdle(30L))
            executor.releaseFirst.countDown()
            assertTrue("accepted tasks drain and lease releases only after drain", await(5_000) {
                queue.snapshot().inFlight == 0 && queue.snapshot().persisted == 2L &&
                    RestoreQuiescenceGate.awaitWritersIdle(50L)
            })
            assertTrue(await(3_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) })
            assertTrue(RecorderStorageFaultStore.read(prefs).active)
            assertEquals("no automatic replacement link after expected safety stop", 1, links.size)
            assertEquals("persisted accepted control events remain", 2L, queue.snapshot().persisted)
            assertTrue("out-of-band fault survives drain", RecorderStorageRecoveryGate.isRequired(prefs))
        } finally {
            executor.releaseFirst.countDown()
            stopAndDrain()
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test fun unexpectedServiceDestructionMarksUnconfirmedAndFreshStartWorksAfterCleanDrain() {
        val queueCalls = AtomicInteger(0)
        val links = CopyOnWriteArrayList<ControlledLink>()
        val queues = CopyOnWriteArrayList<BoundedLiveWriteQueue>()
        CirqaContinuousRecordingService.writerQueueFactory = {
            BoundedLiveWriteQueue(capacity = 8).also { queues += it }.also { queueCalls.incrementAndGet() }
        }
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        val pid = Process.myPid()
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            val generation = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            assertTrue("service destroyed while process stays alive", await(4_000) { !AutoStartRecording.isServiceAlive(context) })
            assertTrue("drain closes and releases lease after destroy", await(5_000) {
                RestoreQuiescenceGate.awaitWritersIdle(50L) &&
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true)
            })
            assertEquals(pid, Process.myPid())
            val diagnostics = RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = false)
            assertNull("destroyed service has no current active snapshot", diagnostics.current)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(generation),
                diagnostics.lastEnded?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, diagnostics.lastEnded?.state)
            assertEquals(RecorderTerminalReason.SERVICE_DESTROYED, diagnostics.lastEnded?.terminalReason)
            assertEquals("no new writer for destroyed instance", 1, queueCalls.get())
            assertEquals("no new link without START", 1, links.size)
            assertTrue("session_end reason=service_destroyed persisted",
                events().any { it.optString("type") == "session_end" && it.optString("reason") == "service_destroyed" })

            // After the destroyed instance's drain completed cleanly a fresh START_OVERNIGHT (automatic allowed)
            // creates a new generation/service instance without old-instance interference.
            startService()
            assertTrue("fresh start after unexpected loss creates new link", await(5_000) {
                links.size >= 2 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)
            })
            val newGeneration = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            assertNotEquals(generation, newGeneration)
            assertTrue(links[1].continuous)
            assertEquals(2, queueCalls.get())
            stopAndDrain()
        } finally {
            stopAndDrain()
            queues.forEach { it.shutdown() }
        }
    }

    @Test fun onDestroyDuringPendingDrainAndRestartRequestNeverRestartsOrReleasesEarly() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 8)
        val queueCalls = AtomicInteger(0)
        val links = CopyOnWriteArrayList<ControlledLink>()
        val stores = CopyOnWriteArrayList<CirqaDatabaseEventLineStore>()
        CirqaContinuousRecordingService.writerQueueFactory = {
            queueCalls.incrementAndGet()
            queue
        }
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = { stores += it }
        try {
            startService()
            assertTrue("blocked writer starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            // Request a mode restart that would normally start a fresh queue/link after drain.
            context.startService(intent(CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH))
            assertTrue("mode change starts drain while writer remains blocked",
                await(3_000) { !queue.snapshot().accepting && queue.snapshot().inFlight > 0 })
            assertFalse("writer lease held while drain pending", RestoreQuiescenceGate.awaitWritersIdle(30L))
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            assertTrue("service destroyed while drain pending", await(4_000) { !AutoStartRecording.isServiceAlive(context) })
            Thread.sleep(250)
            assertEquals("no replacement writer before drain", 1, queueCalls.get())
            assertEquals("no replacement link before drain", 1, links.size)
            assertFalse("destroyed service keeps lease until real drain", RestoreQuiescenceGate.awaitWritersIdle(30L))
            executor.releaseFirst.countDown()
            assertTrue("real drain completes after destroy and releases lease", await(5_000) {
                queue.snapshot().inFlight == 0 && RestoreQuiescenceGate.awaitWritersIdle(50L)
            })
            Thread.sleep(500)
            assertEquals("pending restartAfterStop must not create new writer after onDestroy", 1, queueCalls.get())
            assertEquals("pending restartAfterStop must not create new link after onDestroy", 1, links.size)
            assertFalse(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertEquals("store closed exactly once after drain", 1, stores.lastOrNull()?.closeCount ?: 0)
            val diagnostics = RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = false)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, diagnostics.lastEnded?.state)
            assertEquals(RecorderTerminalReason.SERVICE_DESTROYED, diagnostics.lastEnded?.terminalReason)
        } finally {
            executor.releaseFirst.countDown()
            stopAndDrain()
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test fun onDestroyDuringWriteGateWaitDoesNotForceCloseAndDrainsPersistedEvents() {
        val watchedQueue = BoundedLiveWriteQueue(capacity = 16)
        val gateHeld = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val gateFailure = AtomicReference<Throwable?>(null)
        val gateHolder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.BACKUP) {
                    gateHeld.countDown()
                    check(releaseGate.await(20, TimeUnit.SECONDS))
                }
            } catch (t: Throwable) {
                gateFailure.set(t)
            }
        }, "ap18-gate-holder")
        val links = CopyOnWriteArrayList<ControlledLink>()
        val stores = CopyOnWriteArrayList<CirqaDatabaseEventLineStore>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        CirqaContinuousRecordingService.writerQueueFactory = { watchedQueue }
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = { stores += it }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            assertTrue("baseline session/attempt writes open the store before the gate hold", await(5_000) {
                stores.isNotEmpty() && stores.last().isOpen && watchedQueue.snapshot().inFlight == 0 &&
                    events().count { it.optString("type") == "session_start" || it.optString("type") == "attempt_start" } >= 2
            })
            gateHolder.start()
            assertTrue("external WriteGate holder active", gateHeld.await(4, TimeUnit.SECONDS))
            links[0].emitReading(161)
            assertTrue("reading waits in real WRITE_GATE_WAIT", await(4_000) {
                watchedQueue.snapshot().inFlight >= 1 &&
                    watchedQueue.snapshot().phase == BoundedLiveWriteQueue.ProcessingPhase.WRITER
            })
            Thread.sleep(150)
            val beforeStop = watchedQueue.snapshot()
            android.util.Log.i("AP18_WRITE_GATE", "before stop queue=$beforeStop storeClose=${stores.last().closeCount} " +
                "storeReq=${stores.last().closeRequestedCount} activeOwner=${CirqaSqliteWriteGate.activeOwner()}")
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            assertTrue("service destroyed during WRITE_GATE_WAIT", await(4_000) { !AutoStartRecording.isServiceAlive(context) })
            Thread.sleep(250)
            android.util.Log.i("AP18_WRITE_GATE", "after destroy queue=${watchedQueue.snapshot()} storeClose=${stores.last().closeCount} " +
                "storeReq=${stores.last().closeRequestedCount} activeOwner=${CirqaSqliteWriteGate.activeOwner()}")
            assertEquals("no forced store close during active gate wait", 0, stores.last().closeCount)
            assertFalse("lease stays held until gate wait and drain finish", RestoreQuiescenceGate.awaitWritersIdle(30L))
            releaseGate.countDown()
            gateHolder.join(5_000)
            assertNull("gate holder failed: ${gateFailure.get()}", gateFailure.get())
            assertTrue("accepted event writes drain after gate release", await(6_000) {
                stores.last().closeCount == 1 && RestoreQuiescenceGate.awaitWritersIdle(50L)
            })
            val all = events()
            assertTrue("session_start persisted after drain", all.any { it.optString("type") == "session_start" })
            assertTrue("session_end persisted after drain", all.any { it.optString("type") == "session_end" })
            assertTrue("blocked reading persisted after drain",
                all.any { it.optString("type") == "reading" && it.optInt("bpm") == 161 })
            assertEquals("no replacement link after destroyed gate waiter", 1, links.size)
            val diagnostics = RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = false)
            assertEquals(RecorderTerminalReason.SERVICE_DESTROYED, diagnostics.lastEnded?.terminalReason)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, diagnostics.lastEnded?.state)
        } finally {
            releaseGate.countDown()
            gateHolder.join(2_000)
            stopAndDrain()
            watchedQueue.shutdown()
        }
    }

    @Test fun onDestroyWithStoreCloseFailureKeepsFailClosedRecoveryAndHeldLease() {
        val closeAttempts = AtomicInteger(0)
        var createdStore: CirqaDatabaseEventLineStore? = null
        val handle = object : CirqaLineHandle {
            override fun insertLine(line: String): Boolean = true
            override fun close() {
                closeAttempts.incrementAndGet()
                throw IllegalStateException("synthetic close failure")
            }
        }
        CirqaContinuousRecordingService.recorderStoreFactoryForTest = {
            CirqaDatabaseEventLineStore({ handle }).also { createdStore = it }
        }
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            assertTrue("destroyed service records fail-closed close diagnostic", await(6_000) {
                !AutoStartRecording.isServiceAlive(context) &&
                    RecorderStorageRecoveryGate.isRequired(prefs) &&
                    RecorderStorageRecoveryGate.diagnosticCode(prefs) ==
                    RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED
            })
            assertTrue("store close failed at least once", closeAttempts.get() >= 1)
            assertNotNull(createdStore)
            assertEquals("lease deliberately held fail-closed after close failure",
                false, RestoreQuiescenceGate.awaitWritersIdle(100L))
            assertFalse(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))

            // Automatic START remains rejected and creates no link; explicit recovery is separate.
            startService()
            Thread.sleep(500)
            assertEquals("automatic start rejected by recovery gate", 1, links.size)
            assertFalse(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertTrue(RecorderStorageRecoveryGate.isRequired(prefs))
        } finally {
            CirqaContinuousRecordingService.recorderStoreFactoryForTest = null
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            await(3_000) { !AutoStartRecording.isServiceAlive(context) }
            RestoreQuiescenceGate.resetForTest()
        }
    }

    @Test fun lateBleQuiescenceAndRepeatedShutdownCallbacksStayIdempotent() {
        val links = CopyOnWriteArrayList<ControlledLink>()
        val queueCalls = AtomicInteger(0)
        val stores = CopyOnWriteArrayList<CirqaDatabaseEventLineStore>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        CirqaContinuousRecordingService.writerQueueFactory = {
            queueCalls.incrementAndGet()
            BoundedLiveWriteQueue(capacity = 8)
        }
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = { stores += it }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            links[0].holdQuiescence = true
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            assertTrue("destroyed service waits for late BLE quiescence", await(4_000) {
                !AutoStartRecording.isServiceAlive(context) && links[0].quiescentCallback != null
            })
            assertFalse("lease is not released before late quiescence completes",
                RestoreQuiescenceGate.awaitWritersIdle(80L))
            val quiescent = requireNotNull(links[0].quiescentCallback)
            quiescent()
            Thread.sleep(150)
            quiescent()
            assertTrue("lease releases after late quiescence callback", await(5_000) {
                RestoreQuiescenceGate.awaitWritersIdle(50L)
            })
            Thread.sleep(400)
            assertEquals("late/repeated shutdown callbacks create no replacement queue", 1, queueCalls.get())
            assertEquals("late/repeated shutdown callbacks create no replacement link", 1, links.size)
            assertEquals("store closes exactly once despite multiple shutdown callbacks",
                1, stores.lastOrNull()?.closeCount ?: 0)
            assertFalse(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            val diagnostics = RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = false)
            assertEquals(RecorderTerminalReason.SERVICE_DESTROYED, diagnostics.lastEnded?.terminalReason)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, diagnostics.lastEnded?.state)
        } finally {
            links.firstOrNull()?.let { link -> link.quiescentCallback?.invoke() }
            stopAndDrain()
        }
    }

    @Test fun oldServiceInstanceAfterDrainCannotAlterNewGenerationMarkers() {
        val oldExecutor = PausingExecutor()
        val oldQueue = BoundedLiveWriteQueue(executor = oldExecutor, capacity = 8)
        val newQueue = BoundedLiveWriteQueue(capacity = 8)
        val queueCalls = AtomicInteger(0)
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.writerQueueFactory = {
            if (queueCalls.getAndIncrement() == 0) oldQueue else newQueue
        }
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue("old service writer task starts", oldExecutor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            val oldGeneration = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            assertTrue("old instance destroyed while drain pending", await(4_000) { !AutoStartRecording.isServiceAlive(context) })
            assertFalse("old drain still blocked", oldQueue.snapshot().inFlight == 0)

            startService()
            assertTrue("new service instance starts while old drain is still pending", await(6_000) {
                links.size >= 2 && queueCalls.get() == 2 &&
                    prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)
            })
            val newGeneration = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            assertNotEquals(oldGeneration, newGeneration)
            assertTrue(prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false))
            assertFalse(RecorderStorageRecoveryGate.isRequired(prefs))

            oldExecutor.releaseFirst.countDown()
            assertTrue("old queue drains after new generation started", await(5_000) {
                oldQueue.snapshot().inFlight == 0
            })
            Thread.sleep(500)
            assertTrue("old instance must not clear new running marker",
                prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertEquals("new generation remains authoritative", newGeneration,
                prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            assertTrue("old close must not clear new open-session marker",
                prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false))
            assertFalse("old close must not set recovery gate for healthy new generation",
                RecorderStorageRecoveryGate.isRequired(prefs))
            assertEquals("old drain did not create replacement writer", 2, queueCalls.get())
            assertEquals("old drain did not create replacement link", 2, links.size)
            val read = RecorderLiveQueueDiagnosticsStore.read(
                context, recorderServiceAlive = true,
                expectedGenerationFingerprint = RecorderLiveQueueDiagnosticsStore.fingerprint(newGeneration),
            )
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(newGeneration),
                read.current?.generationFingerprint)
            assertEquals("old destroyed marker remains historical only, not current",
                RecorderLiveQueueDiagnosticsStore.fingerprint(oldGeneration),
                read.lastEnded?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, read.lastEnded?.state)
            stopAndDrain()
            assertFalse("clean new stop clears session marker",
                prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false))
            assertFalse(RecorderStorageRecoveryGate.isRequired(prefs))
        } finally {
            oldExecutor.releaseFirst.countDown()
            stopAndDrain()
            oldQueue.shutdown()
            newQueue.shutdown()
            oldExecutor.shutdown()
            oldExecutor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test fun startOvernightDuringDrainStartsFreshGenerationAfterDrain() {
        val executor = PausingExecutor()
        val firstQueue = BoundedLiveWriteQueue(executor = executor, capacity = 8)
        val secondQueue = BoundedLiveWriteQueue(capacity = 8)
        val queueCalls = AtomicInteger(0)
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.writerQueueFactory = {
            if (queueCalls.getAndIncrement() == 0) firstQueue else secondQueue
        }
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue("initial writer starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            val firstGeneration = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            context.startService(intent(CirqaContinuousRecordingService.ACTION_STOP))
            assertTrue("stop closes admission while writer is blocked", await(3_000) {
                !firstQueue.snapshot().accepting && firstQueue.snapshot().inFlight > 0
            })
            // Explicit START_OVERNIGHT arrives while the old generation is still draining.
            startService(CirqaContinuousRecordingService.ACTION_START)
            Thread.sleep(200)
            executor.releaseFirst.countDown()
            assertTrue("START during drain creates fresh queue/link after old drain", await(8_000) {
                links.size >= 2 && queueCalls.get() == 2 &&
                    prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)
            })
            val secondGeneration = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            assertNotEquals(firstGeneration, secondGeneration)
            assertTrue("old queue fully drained before replacement", await(3_000) { firstQueue.snapshot().inFlight == 0 })
            assertTrue("writer lease remains held across restart", !RestoreQuiescenceGate.awaitWritersIdle(20L))
            assertTrue("new generation persists its own work", await(4_000) { secondQueue.snapshot().persisted >= 1L })
            assertFalse(RecorderStorageFaultStore.read(prefs).active)
            stopAndDrain()
            assertTrue("both generations persisted accepted writes",
                firstQueue.snapshot().persisted >= 1L && secondQueue.snapshot().persisted >= 1L)
        } finally {
            executor.releaseFirst.countDown()
            stopAndDrain()
            firstQueue.shutdown()
            secondQueue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test fun mainActivityDiagnosticsSheetAndTestLabSwitchingDoesNotStopFullRecorder() {
        val links = CopyOnWriteArrayList<ControlledLink>()
        CirqaContinuousRecordingService.linkFactory = { ControlledLink().also { links += it } }
        try {
            startService()
            assertTrue(await(5_000) { links.size == 1 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
            val generation = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                Thread.sleep(400)
                assertTrue("MainActivity resume keeps FULL recorder running",
                    prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
                scenario.onActivity { activity -> DiagnosticsSheet.show(activity) }
                val dialog = DialogTestSupport.awaitDialog("Testlabor")
                assertTrue(DialogTestSupport.containsText(dialog, "F · Live-Recorder-Queue"))
                InstrumentationRegistry.getInstrumentation().runOnMainSync { dialog.dismiss() }
                Thread.sleep(200)
            }
            ActivityScenario.launch(CirqaTestLaboratoryActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    assertNotNull(activity.findViewById(android.R.id.content))
                }
                Thread.sleep(200)
            }
            Thread.sleep(300)
            assertTrue("FULL recorder survives UI/sheet/lab switching",
                prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertEquals("UI switching creates no new writer/link", 1, links.size)
            assertEquals(generation, prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            assertFalse(RecorderStorageFaultStore.read(prefs).active)
            stopAndDrain()
        } finally {
            stopAndDrain()
        }
    }
}
