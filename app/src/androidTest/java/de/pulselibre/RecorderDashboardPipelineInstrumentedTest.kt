package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Synthetic emulator-only end-to-end characterization:
 * fake transport callback -> real recorder service/queue -> real SQLite -> visible dashboard tile.
 * The transport is synthetic; this does not measure BLE radio/firmware latency or physical-device energy.
 */
@RunWith(AndroidJUnit4::class)
class RecorderDashboardPipelineInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class SyntheticLink : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        val started = CountDownLatch(1)

        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            started.countDown()
            result("ML-Test: Verbinde")
        }

        fun emitHeartRate(value: Int): Long {
            val emittedAtNs = SystemClock.elapsedRealtimeNanos()
            onReading?.invoke(6, GarminRealtime.Reading.HeartRate(value, null))
            return emittedAtNs
        }

        override fun close() = Unit
    }

    private data class Trial(
        val bpm: Int,
        val receiveToPersistMs: Long,
        val persistToVisibleMs: Long,
        val receiveToVisibleMs: Long,
        val queueWaitMs: Long,
        val queueExecutionMs: Long,
        val sqliteCallMs: Long,
        val busyRetryWaitMs: Long,
    )

    @Test
    fun recordsSyntheticTransportToPersistAndVisibleDashboardLatency() {
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 16)
        val link = SyntheticLink()
        val appendMetrics = ConcurrentLinkedQueue<Pair<Long, CirqaAppendMetrics>>()
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS).forEach {
            try { automation.grantRuntimePermission(context.packageName, it) } catch (_: Exception) { }
        }
        context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        assertTrue("any prior recorder must stop before measurement",
            await(5_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) })
        prefs.edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }

        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { link }
        CirqaContinuousRecordingService.logFactory = { appContext ->
            CirqaLocalLog(appContext).also { log ->
                log.onAppendMetrics = { appendMetrics.add(SystemClock.elapsedRealtimeNanos() to it) }
            }
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("synthetic transport must be started", link.started.await(5, TimeUnit.SECONDS))
            assertTrue("recorder start must persist and drain before trial snapshots",
                await(5_000) { queue.snapshot().persisted >= 1L && queue.snapshot().inFlight == 0 })

            val trials = mutableListOf<Trial>()
            for (bpm in listOf(81, 82, 83)) {
                assertTrue("previous trial must drain before queue timing baseline",
                    await(5_000) { queue.snapshot().inFlight == 0 })
                val before = queue.snapshot()
                val emittedAtNs = link.emitHeartRate(bpm)
                val persistedMetric = awaitMetric(5_000, appendMetrics, "reading")
                assertNotNull("real SQLite append metric must be observed for each reading", persistedMetric)
                val (persistedAtNs, metric) = requireNotNull(persistedMetric)
                assertTrue("reading must reach confirmed queue persistence",
                    await(5_000) {
                        queue.snapshot().persisted == before.persisted + 1L &&
                            queue.snapshot().inFlight == 0
                    })
                val after = queue.snapshot()
                assertEquals("trial must not drop or fail a synthetic reading", before.failed, after.failed)
                assertEquals("trial must not reject a synthetic reading", before.rejected, after.rejected)
                assertTrue("real SQLite call duration must be measured for each reading", metric.sqliteCallNs > 0L)
                assertTrue("append time must include measured SQLite calls and retry wait",
                    metric.elapsedNs >= metric.sqliteCallNs + metric.busyRetryWaitNs)
                assertEquals("reading event must be in the actual SQLite event table",
                    1, CirqaDatabase(context).use { db ->
                        db.allLines().count { line ->
                            val event = JSONObject(line)
                            event.optString("type") == "reading" &&
                                event.optInt("service") == 6 &&
                                JSONObject(line).optInt("bpm") == bpm
                        }
                    })

                val visibleAtNs = awaitDrawnHeartRate(scenario, bpm, 15_000)
                assertTrue("reading must reach the visible dashboard tile", visibleAtNs > persistedAtNs)
                trials += Trial(
                    bpm = bpm,
                    receiveToPersistMs = TimeUnit.NANOSECONDS.toMillis(persistedAtNs - emittedAtNs),
                    persistToVisibleMs = TimeUnit.NANOSECONDS.toMillis(visibleAtNs - persistedAtNs),
                    receiveToVisibleMs = TimeUnit.NANOSECONDS.toMillis(visibleAtNs - emittedAtNs),
                    queueWaitMs = after.totalQueueWaitMs - before.totalQueueWaitMs,
                    queueExecutionMs = after.totalExecutionMs - before.totalExecutionMs,
                    sqliteCallMs = TimeUnit.NANOSECONDS.toMillis(metric.sqliteCallNs),
                    busyRetryWaitMs = TimeUnit.NANOSECONDS.toMillis(metric.busyRetryWaitNs),
                )
            }

            assertEquals("all synthetic samples must be persisted and displayed", 3, trials.size)
            trials.forEach {
                assertTrue("receive-to-persist timing must be non-negative", it.receiveToPersistMs >= 0L)
                assertTrue("persist-to-visible timing must be non-negative", it.persistToVisibleMs > 0L)
                assertTrue("end-to-end path must agree with the two measured legs within millisecond rounding",
                    kotlin.math.abs(
                        it.receiveToVisibleMs - it.receiveToPersistMs - it.persistToVisibleMs
                    ) <= 2L)
            }
            android.util.Log.i("RecorderPipelineBenchmark",
                "AP06_PIPELINE_SYNTHETIC_RESULT samples=${trials.size} refreshMinMs=${LiveRefreshPolicy.DASHBOARD_MIN_MS} trials=$trials")
        } finally {
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            await(5_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) }
            scenario.close()
            CirqaContinuousRecordingService.writerQueueFactory = null
            CirqaContinuousRecordingService.linkFactory = null
            CirqaContinuousRecordingService.logFactory = null
            CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun awaitMetric(
        timeoutMs: Long,
        metrics: ConcurrentLinkedQueue<Pair<Long, CirqaAppendMetrics>>,
        type: String,
    ): Pair<Long, CirqaAppendMetrics>? {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            val found = metrics.firstOrNull { it.second.type == type }
            if (found != null) {
                metrics.remove(found)
                return found
            }
            Thread.sleep(5)
        }
        return null
    }

    private fun awaitDrawnHeartRate(scenario: ActivityScenario<MainActivity>, bpm: Int, timeoutMs: Long): Long {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        val drawInstalled = AtomicBoolean(false)
        val drawnAtNs = AtomicLong(0L)
        val drawn = CountDownLatch(1)
        while (SystemClock.elapsedRealtime() < end) {
            scenario.onActivity { activity ->
                val card = activity.findViewById<View>(android.R.id.content)
                    .findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                if (card?.isShown == true && card.contentDescription?.contains(bpm.toString()) == true &&
                    drawInstalled.compareAndSet(false, true)) {
                    val observer = card.viewTreeObserver
                    val listener = object : android.view.ViewTreeObserver.OnDrawListener {
                        override fun onDraw() {
                            if (card.isShown && card.contentDescription?.contains(bpm.toString()) == true) {
                                drawnAtNs.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())
                                if (observer.isAlive) observer.removeOnDrawListener(this)
                                drawn.countDown()
                            }
                        }
                    }
                    observer.addOnDrawListener(listener)
                    card.invalidate()
                }
            }
            if (drawn.await(20, TimeUnit.MILLISECONDS)) return drawnAtNs.get()
            Thread.sleep(20)
        }
        return 0L
    }

    private fun await(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }
}
