package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import org.junit.After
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

    private class FakeLink(private val started: CountDownLatch) : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            started.countDown()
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
    }

    @After
    fun tearDown() {
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.linkFactory = null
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

            assertTrue("stop must close admission and keep its accepted writes pending",
                await(2_000) { queue.snapshot().inFlight >= 2 })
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
}
