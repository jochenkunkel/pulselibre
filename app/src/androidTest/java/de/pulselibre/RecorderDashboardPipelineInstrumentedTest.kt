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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Synthetic emulator-only end-to-end characterization:
 * fake transport callback -> real recorder service/queue -> real SQLite -> natural dashboard draw pass.
 * The transport is synthetic; this does not measure BLE radio/firmware latency or physical-device energy.
 */
@RunWith(AndroidJUnit4::class)
class RecorderDashboardPipelineInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class SyntheticLink : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        val started = CountDownLatch(1)
        val closed = AtomicBoolean(false)

        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            started.countDown()
            result("ML-Test: Verbinde")
        }

        fun emitHeartRate(value: Int): Long {
            check(!closed.get()) { "cannot emit from a closed synthetic transport" }
            val callback = checkNotNull(onReading) { "synthetic recorder callback is not attached" }
            val emittedAtNs = SystemClock.elapsedRealtimeNanos()
            callback(6, GarminRealtime.Reading.HeartRate(value, null))
            return emittedAtNs
        }

        override fun close() { closed.set(true); onReading = null }
    }

    private class Generation {
        val executor: ExecutorService = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 16)
        val link = SyntheticLink()
    }

    private data class Trial(
        val bpm: Int,
        val receiveToPersistMs: Long,
        val persistToNaturalDrawPassMs: Long,
        val receiveToNaturalDrawPassMs: Long,
        val queueWaitMs: Long,
        val queueExecutionMs: Long,
        val sqliteCallMs: Long,
        val busyRetryWaitMs: Long,
    )

    @Test
    fun recordsSyntheticTransportToPersistAndNaturalDashboardDrawPass() {
        val generations = CopyOnWriteArrayList<Generation>()
        val appendMetrics = ConcurrentLinkedQueue<Pair<Long, CirqaAppendMetrics>>()
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS).forEach {
            try { automation.grantRuntimePermission(context.packageName, it) } catch (_: Exception) { }
        }
        prefs.edit().putBoolean(CirqaContinuousRecordingService.KEY_USER_STOPPED, false).commit()
        context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP)
            .putExtra(CirqaContinuousRecordingService.EXTRA_USER_STOP, true))
        assertTrue(
            "ACTION_STOP must be processed, stop any prior recorder, and release its writer lease",
            await(5_000) {
                prefs.getBoolean(CirqaContinuousRecordingService.KEY_USER_STOPPED, false) &&
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) &&
                    RestoreQuiescenceGate.awaitWritersIdle(25)
            },
        )
        prefs.edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }

        CirqaContinuousRecordingService.writerQueueFactory = {
            Generation().also(generations::add).queue
        }
        CirqaContinuousRecordingService.linkFactory = {
            check(generations.isNotEmpty()) { "service requested a link without an owned queue generation" }
            generations.last().link
        }
        CirqaContinuousRecordingService.logFactory = { appContext ->
            CirqaLocalLog(appContext).also { log ->
                log.onAppendMetrics = { appendMetrics.add(SystemClock.elapsedRealtimeNanos() to it) }
            }
        }

        var scenario: ActivityScenario<MainActivity>? = null
        try {
            // Start the non-full mode first, then let MainActivity observe it. The explicit
            // full-recorder transition below must drain generation 1 and allocate generation 2.
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_VISIBLE_REALTIME))
            assertTrue("visible-realtime service must allocate its first owned generation",
                await(5_000) { generations.size == 1 && generations[0].link.started.count == 0L })
            assertTrue("visible-realtime generation must persist startup and drain",
                await(5_000) { generations[0].queue.snapshot().persisted >= 1L &&
                    generations[0].queue.snapshot().inFlight == 0 })

            val activeScenario = ActivityScenario.launch(MainActivity::class.java)
            scenario = activeScenario
            assertTrue("activity must keep the existing visible-realtime generation",
                await(5_000) {
                    generations.size == 1 &&
                        prefs.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false) &&
                        generations[0].link.closed.get().not()
                })

            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("full-recorder mode switch must allocate a fresh generation",
                await(10_000) {
                    generations.size >= 2 &&
                        generations[0].link.closed.get() &&
                        !generations[0].queue.snapshot().accepting &&
                        generations[0].queue.snapshot().inFlight == 0 &&
                        generations.last().link.started.count == 0L &&
                        prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) &&
                        prefs.getBoolean(CirqaContinuousRecordingService.KEY_FULL_WANTED, false) &&
                        !prefs.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, true) &&
                        !prefs.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, true)
                })
            assertEquals("visible-realtime -> full-recorder transition creates exactly one replacement queue",
                2, generations.size)
            val generation = generations.last()
            val queue = generation.queue
            val link = generation.link
            assertTrue("full-recorder startup write must drain before trial snapshots",
                await(5_000) { queue.snapshot().persisted >= 1L && queue.snapshot().inFlight == 0 })
            assertTrue("current queue generation must accept writes", queue.snapshot().accepting)

            val trials = mutableListOf<Trial>()
            for (bpm in listOf(81, 82, 83)) {
                assertTrue("previous trial must drain before queue timing baseline",
                    await(5_000) { queue.snapshot().inFlight == 0 })
                val before = queue.snapshot()
                val drawObservation = armNaturalDashboardDraw(activeScenario, bpm)
                try {
                    val emittedAtNs = link.emitHeartRate(bpm)
                    val persistedMetric = awaitMetric(5_000, appendMetrics, "reading")
                    assertNotNull("real SQLite append metric must be observed for each reading", persistedMetric)
                    val (persistedAtNs, metric) = requireNotNull(persistedMetric)
                    val drained = await(5_000) {
                        queue.snapshot().persisted == before.persisted + 1L &&
                            queue.snapshot().inFlight == 0
                    }
                    assertTrue(
                        "one synthetic reading must have exactly one persisted task and a drained queue; " +
                            "before=$before after=${queue.snapshot()}",
                        drained,
                    )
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

                    assertTrue(
                        "dashboard must naturally draw the expected heart-rate value",
                        drawObservation.drawn.await(15, TimeUnit.SECONDS),
                    )
                    val naturalDrawAtNs = drawObservation.drawnAtNs.get()
                    assertTrue("reading must reach a natural dashboard draw pass after persistence",
                        naturalDrawAtNs > persistedAtNs)
                    trials += Trial(
                        bpm = bpm,
                        receiveToPersistMs = TimeUnit.NANOSECONDS.toMillis(persistedAtNs - emittedAtNs),
                        persistToNaturalDrawPassMs = TimeUnit.NANOSECONDS.toMillis(naturalDrawAtNs - persistedAtNs),
                        receiveToNaturalDrawPassMs = TimeUnit.NANOSECONDS.toMillis(naturalDrawAtNs - emittedAtNs),
                        queueWaitMs = after.totalQueueWaitMs - before.totalQueueWaitMs,
                        queueExecutionMs = after.totalExecutionMs - before.totalExecutionMs,
                        sqliteCallMs = TimeUnit.NANOSECONDS.toMillis(metric.sqliteCallNs),
                        busyRetryWaitMs = TimeUnit.NANOSECONDS.toMillis(metric.busyRetryWaitNs),
                    )
                } finally {
                    removeDrawObserver(activeScenario, drawObservation)
                }
            }

            assertEquals("all synthetic samples must be persisted and displayed", 3, trials.size)
            trials.forEach {
                assertTrue("receive-to-persist timing must be non-negative", it.receiveToPersistMs >= 0L)
                assertTrue("persist-to-natural-draw-pass timing must be non-negative",
                    it.persistToNaturalDrawPassMs > 0L)
                assertTrue("end-to-end path must agree with the two measured legs within millisecond rounding",
                    kotlin.math.abs(
                        it.receiveToNaturalDrawPassMs - it.receiveToPersistMs - it.persistToNaturalDrawPassMs
                    ) <= 2L)
            }
            android.util.Log.i("RecorderPipelineBenchmark",
                "AP06_PIPELINE_SYNTHETIC_RESULT queueGenerations=${generations.size} samples=${trials.size} " +
                    "refreshMinMs=${LiveRefreshPolicy.DASHBOARD_MIN_MS} trials=$trials")
        } finally {
            try {
                // Finish Activity teardown first so its pause/destroy lifecycle cannot race the explicit STOP delivery.
                scenario?.close()
                scenario = null
                context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_STOP))
                val stoppedAndDrained = await(10_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        generations.all { it.queue.snapshot().inFlight == 0 && !it.queue.snapshot().accepting }
                }
                val writersIdle = stoppedAndDrained && RestoreQuiescenceGate.awaitWritersIdle(5_000)
                assertTrue(
                    "service must stop, drain all generation queues, and release writer leases",
                    writersIdle,
                )
                generations.forEach { generation ->
                    assertTrue("every owned synthetic link must close", generation.link.closed.get())
                    assertTrue("service-owned queue executor must terminate after drain",
                        generation.executor.awaitTermination(5, TimeUnit.SECONDS))
                }
                if (!writersIdle) {
                    throw AssertionError(
                        "refusing to delete synthetic event rows while a service writer may still be active"
                    )
                }
            } finally {
                CirqaContinuousRecordingService.writerQueueFactory = null
                CirqaContinuousRecordingService.linkFactory = null
                CirqaContinuousRecordingService.logFactory = null
                if (!prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                    RestoreQuiescenceGate.awaitWritersIdle(5_000)
                ) {
                    CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
                }
            }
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

    private data class DrawObservation(
        val root: View,
        val observer: android.view.ViewTreeObserver,
        val listener: android.view.ViewTreeObserver.OnDrawListener,
        val drawn: CountDownLatch,
        val drawnAtNs: AtomicLong,
    )

    /**
     * Arms before the synthetic callback. The timestamp is a natural root draw-pass
     * observation with the exact gauge value already installed; it is not a claim
     * that a physical display scan-out was measured.
     */
    private fun armNaturalDashboardDraw(scenario: ActivityScenario<MainActivity>, bpm: Int): DrawObservation {
        val drawnAtNs = AtomicLong(0L)
        val drawn = CountDownLatch(1)
        lateinit var observation: DrawObservation
        scenario.onActivity { activity ->
            val root = activity.findViewById<View>(android.R.id.content)
            val observer = root.viewTreeObserver
            val expectedPrefix = activity.getString(
                R.string.dom_gauge_cd,
                "$bpm bpm",
                "",
                "",
                "",
            ).substringBefore("$bpm bpm") + "$bpm bpm."
            val listener = object : android.view.ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    val card = root.findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                    val gauge = card?.findGauge()
                    if (card?.isShown == true && gauge?.contentDescription?.startsWith(expectedPrefix) == true &&
                        drawnAtNs.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())) {
                        drawn.countDown()
                    }
                }
            }
            observation = DrawObservation(root, observer, listener, drawn, drawnAtNs)
            observer.addOnDrawListener(listener)
        }
        return observation
    }

    private fun removeDrawObserver(scenario: ActivityScenario<MainActivity>?, observation: DrawObservation) {
        scenario?.onActivity {
            if (observation.observer.isAlive) {
                observation.observer.removeOnDrawListener(observation.listener)
            } else {
                val current = observation.root.viewTreeObserver
                if (current.isAlive) current.removeOnDrawListener(observation.listener)
            }
        }
    }

    private fun View.findGauge(): HeartRateGaugeView? {
        if (this is HeartRateGaugeView) return this
        if (this is android.view.ViewGroup) {
            for (index in 0 until childCount) {
                val found = getChildAt(index).findGauge()
                if (found != null) return found
            }
        }
        return null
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
