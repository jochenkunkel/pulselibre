package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteFullException
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Emulator-only integration of the bounded recorder writer with the #1252 BLE handover and restore barrier. */
@RunWith(AndroidJUnit4::class)
class CirqaRecorderQueueIntegrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class PausingExecutor : AbstractExecutorService() {
        private val delegate: ExecutorService = Executors.newSingleThreadExecutor()
        private val first = AtomicBoolean(true)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        override fun execute(command: Runnable) {
            delegate.execute {
                if (first.compareAndSet(true, false)) {
                    firstStarted.countDown()
                    check(releaseFirst.await(10, TimeUnit.SECONDS)) { "test did not release first writer task" }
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

    private class FakeLink(
        private val started: CountDownLatch,
        private val emitReading: Boolean = false,
    ) : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            started.countDown()
            if (emitReading) onReading?.invoke(6, GarminRealtime.Reading.HeartRate(72, null))
            result("ML-Test: Verbinde")
        }
        override fun close() = Unit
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

    @Before
    fun setUp() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS).forEach {
            try { automation.grantRuntimePermission(context.packageName, it) } catch (_: Exception) { }
        }
        context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
    }

    @After
    fun tearDown() {
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.logFactory = null
        CirqaBleSessionGate.release(bleOwner)
        RestoreQuiescenceGate.release(restoreOwner)
        context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        Thread.sleep(500)
    }

    private val bleOwner = Any()
    private val restoreOwner = Any()

    @Test
    fun queuePressurePreservesBleHandoverAndDrainsBeforeRestoreLeaseRelease() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 8)
        val linkStarted = CountDownLatch(1)
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { FakeLink(linkStarted) }

        try {
            assertTrue("test must reserve BLE before starting the recorder", CirqaBleSessionGate.acquire(bleOwner))
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))

            assertTrue("first database task started", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("busy BLE should make the recorder enqueue its wait event",
                await(3_000) { queue.snapshot().inFlight >= 2 })
            assertTrue("recorder owns a restore writer lease",
                !RestoreQuiescenceGate.awaitWritersIdle(20L))

            CirqaBleSessionGate.release(bleOwner)
            assertTrue("queued BLE handover callback should start the recorder link under write backlog",
                linkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("restore must obtain exclusivity before requesting stop",
                RestoreQuiescenceGate.acquire(restoreOwner))
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))

            assertTrue("stop closes admission and keeps accepted writes pending",
                await(2_000) { !queue.snapshot().accepting && queue.snapshot().inFlight >= 2 })
            assertFalse("restore cannot proceed while accepted writes are blocked",
                RestoreQuiescenceGate.awaitWritersIdle(30L))
            executor.releaseFirst.countDown()

            val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
            assertTrue("recorder stop publishes only after queue drain",
                await(5_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) })
            assertTrue("restore observes service lease release after queue drain",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            assertTrue("queue drains all accepted writes", await(2_000) {
                queue.snapshot().inFlight == 0 && queue.snapshot().persisted >= 3
            })
            assertTrue("session end persisted after queued start/wait events",
                events().any { it.optString("type") == "session_end" })
        } finally {
            executor.releaseFirst.countDown()
            CirqaBleSessionGate.release(bleOwner)
            RestoreQuiescenceGate.release(restoreOwner)
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun fullQueueRejectsReadingAndPersistsVisibleFaultOutsideQueue() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 2)
        val linkStarted = CountDownLatch(1)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { FakeLink(linkStarted, emitReading = true) }

        try {
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("writer task begins before the synthetic reading", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("the fake transport starts without BLE", linkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("full queue must reject a real service reading",
                await(3_000) {
                    RecorderStorageFaultStore.read(prefs).active &&
                        RecorderStorageFaultStore.read(prefs).droppedReadings == 1
                })
            assertTrue("automatic stop closes queue admission before drain",
                await(2_000) { !queue.snapshot().accepting })
            executor.releaseFirst.countDown()
            assertTrue("storage fault must stop active collection",
                await(5_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) })
            assertTrue("the out-of-band fault survives queue drain",
                RecorderStorageFaultStore.read(prefs).failedWrites >= 1)
            assertTrue("all admitted writes still drain",
                await(2_000) { queue.snapshot().inFlight == 0 && queue.snapshot().persisted >= 2L })
            assertTrue("restore lease releases after accepted writes drain",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            RecorderStorageFaultStore.acknowledge(prefs)
            assertFalse("only explicit acknowledgement clears the persisted fault",
                RecorderStorageFaultStore.read(prefs).active)
        } finally {
            executor.releaseFirst.countDown()
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun injectedStoreWriteFailureDuringDrainRemainsVisibleAfterRecorderStops() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 4)
        val linkStarted = CountDownLatch(1)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { FakeLink(linkStarted, emitReading = true) }
        CirqaContinuousRecordingService.logFactory = {
            CirqaLocalLog(CirqaEventLineStore { line -> JSONObject(line).optString("type") != "reading" })
        }

        try {
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("first write starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("synthetic transport starts", linkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("reading must be accepted behind start and attempt events",
                await(3_000) { queue.snapshot().inFlight >= 3 })

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            assertTrue("explicit stop reaches the drain before release",
                await(2_000) { !queue.snapshot().accepting })
            executor.releaseFirst.countDown()
            assertTrue("accepted event-store write fails during drain and fault persists",
                await(5_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        RecorderStorageFaultStore.read(prefs).reason == "storage_drain_failed"
                })
            val fault = RecorderStorageFaultStore.read(prefs)
            assertEquals("failed SQLite write is reflected in queue metrics", 1L, queue.snapshot().failed)
            assertEquals("accepted start, attempt, and terminal writes persist", 3L, queue.snapshot().persisted)
            assertTrue("drain failure is counted independently from queue admission", fault.failedWrites >= 1)
            assertEquals(1, fault.droppedReadings)
            assertEquals(0, queue.snapshot().inFlight)
            assertTrue("restore lease is released after rejected tasks are terminal",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
        } finally {
            executor.releaseFirst.countDown()
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun syntheticSqliteFullExceptionDuringDrainRemainsVisibleAfterRecorderStops() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 4)
        val linkStarted = CountDownLatch(1)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { FakeLink(linkStarted, emitReading = true) }
        CirqaContinuousRecordingService.logFactory = {
            CirqaLocalLog(CirqaEventLineStore { line ->
                if (JSONObject(line).optString("type") == "reading") {
                    throw SQLiteFullException("synthetic SQLITE_FULL")
                }
                true
            })
        }

        try {
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("first writer task starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("synthetic transport starts", linkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("reading must be accepted before the SQLite-full condition is exercised",
                await(3_000) { queue.snapshot().inFlight >= 3 })

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            assertTrue("explicit stop reaches the drain before release",
                await(2_000) { !queue.snapshot().accepting })
            executor.releaseFirst.countDown()
            assertTrue("SQLiteFullException during drain is recorded in the out-of-band fault state",
                await(5_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        RecorderStorageFaultStore.read(prefs).reason == "storage_drain_failed"
                })

            val fault = RecorderStorageFaultStore.read(prefs)
            assertEquals("exception-backed append is a failed queue task", 1L, queue.snapshot().failed)
            assertEquals("all other admitted writes drain in FIFO order", 3L, queue.snapshot().persisted)
            assertTrue("failed write count survives the SQLite-full exception", fault.failedWrites >= 1)
            assertEquals(1, fault.droppedReadings)
            assertEquals(0, queue.snapshot().inFlight)
            assertTrue("writer lease releases after accepted tasks become terminal",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
        } finally {
            executor.releaseFirst.countDown()
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun recorderRestartAfterDrainUsesFreshQueueAndKeepsWriterLease() {
        val firstExecutor = PausingExecutor()
        val secondExecutor = PausingExecutor()
        val firstQueue = BoundedLiveWriteQueue(executor = firstExecutor, capacity = 8)
        val secondQueue = BoundedLiveWriteQueue(executor = secondExecutor, capacity = 8)
        val queueFactoryCalls = AtomicInteger(0)
        val linkFactoryCalls = AtomicInteger(0)
        val firstLinkStarted = CountDownLatch(1)
        val secondLinkStarted = CountDownLatch(1)
        CirqaContinuousRecordingService.writerQueueFactory = {
            if (queueFactoryCalls.getAndIncrement() == 0) firstQueue else secondQueue
        }
        CirqaContinuousRecordingService.linkFactory = {
            if (linkFactoryCalls.getAndIncrement() == 0) {
                FakeLink(firstLinkStarted, emitReading = true)
            } else {
                FakeLink(secondLinkStarted, emitReading = true)
            }
        }

        try {
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("initial session write starts", firstExecutor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("initial transport starts", firstLinkStarted.await(3, TimeUnit.SECONDS))

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH))
            assertTrue("mode transition starts old-queue drain before release",
                await(2_000) { !firstQueue.snapshot().accepting })
            assertTrue("old queue has accepted writes to drain", await(3_000) {
                firstQueue.snapshot().inFlight >= 2
            })
            firstExecutor.releaseFirst.countDown()

            assertTrue("mode restart constructs and starts a fresh queue", secondExecutor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("new activity watcher opens its transport", secondLinkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("old queue is fully drained before replacement",
                await(3_000) { firstQueue.snapshot().inFlight == 0 })
            assertTrue("new queue has independent accepted work", secondQueue.snapshot().inFlight > 0)
            assertTrue("writer lease remains held across restart",
                !RestoreQuiescenceGate.awaitWritersIdle(20L))

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            secondExecutor.releaseFirst.countDown()
            val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
            assertTrue("final stop waits for fresh queue drain",
                await(5_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) })
            assertTrue("writer lease releases after fresh queue drain",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            assertTrue("both queue generations completed accepted writes",
                firstQueue.snapshot().persisted >= 1 && secondQueue.snapshot().persisted >= 1)
            assertFalse("a healthy restart does not latch a storage fault",
                RecorderStorageFaultStore.read(prefs).active)
        } finally {
            firstExecutor.releaseFirst.countDown()
            secondExecutor.releaseFirst.countDown()
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            firstQueue.shutdown()
            secondQueue.shutdown()
            firstExecutor.shutdown()
            secondExecutor.shutdown()
            firstExecutor.awaitTermination(2, TimeUnit.SECONDS)
            secondExecutor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
}
