package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Real elapsed WriteGate holds (30/60/120 s), real service sampler/scheduler threads and isolated synthetic
 * persistent SQLite evidence. Runtime is intentionally long and bounded within authorized CI resources; this is
 * NOT a 77-minute real-time field run.
 */
@RunWith(AndroidJUnit4::class)
class RecorderWriteGateLongHoldInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)

    private class ReadingLink : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        val started = CountDownLatch(1)
        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            started.countDown()
            result("ML-Test: Verbinde")
        }
        override fun close() = Unit
        fun emit(bpm: Int) {
            onReading?.invoke(6, GarminRealtime.Reading.HeartRate(bpm, null))
        }
    }

    private fun intent(action: String) =
        Intent(context, CirqaContinuousRecordingService::class.java).setAction(action)

    private fun await(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (predicate()) return true
            Thread.sleep(25)
        }
        return predicate()
    }

    private fun events(): List<JSONObject> = CirqaDatabase(context).use { db -> db.allLines().map(::JSONObject) }

    private fun resetState() {
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = null
        CirqaContinuousRecordingService.recorderStoreFactoryForTest = null
        CirqaContinuousRecordingService.storageFaultPostedForTest = null
        CirqaContinuousRecordingService.startRejectedForTest = null
        CirqaContinuousRecordingService.diagnosticsFinishFailureForTest = null
        RestoreQuiescenceGate.resetForTest()
        context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
        await(4_000) { !AutoStartRecording.isServiceAlive(context) }
        RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
        RecorderStorageRecoveryGate.resetProcessStateForTest()
        RecorderStorageRecoveryGate.beginSession(prefs, clearRecoveryGate = true)
        RecorderStorageRecoveryGate.completeCleanClose(prefs)
        prefs.edit().clear().commit()
        context.getSharedPreferences(RecorderLiveQueueDiagnosticsStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
    }

    private fun stopAndDrain(timeoutMs: Long = 10_000) {
        context.startService(intent(CirqaContinuousRecordingService.ACTION_STOP))
        assertTrue("service stop must drain and release lease", await(timeoutMs) {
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
        resetState()
    }

    @After fun tearDown() {
        resetState()
    }

    @Test fun real30_60_120SecondGateHoldsKeepSamplerFreshAndPersistAfterDrain() {
        val queue = BoundedLiveWriteQueue(capacity = 64)
        val link = ReadingLink()
        val stores = CopyOnWriteArrayList<CirqaDatabaseEventLineStore>()
        val queueCalls = ArrayList<Int>()
        CirqaContinuousRecordingService.writerQueueFactory = {
            queueCalls += 1
            queue
        }
        CirqaContinuousRecordingService.linkFactory = { link }
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = { stores += it }
        try {
            ContextCompat.startForegroundService(context, intent(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("service starts with synthetic link", link.started.await(5, TimeUnit.SECONDS))
            assertTrue("baseline session/attempt events persist", await(5_000) {
                events().count { it.optString("type") == "session_start" || it.optString("type") == "attempt_start" } >= 2
            })
            val generation = requireNotNull(prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))
            val generationFp = RecorderLiveQueueDiagnosticsStore.fingerprint(generation)
            assertTrue("first real sampler tick is published", await(20_000) {
                val read = RecorderLiveQueueDiagnosticsStore.read(
                    context, recorderServiceAlive = true, expectedGenerationFingerprint = generationFp,
                )
                read.current != null && read.samplerStatus?.state == RecorderSamplerState.RUNNING
            })

            val durations = listOf(30_000L, 60_000L, 120_000L)
            durations.forEachIndexed { index, duration ->
                val bpm = 150 + index
                val gateHeld = CountDownLatch(1)
                val releaseGate = CountDownLatch(1)
                val gateFailure = AtomicReference<Throwable?>(null)
                val holder = Thread({
                    try {
                        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.BACKUP) {
                            gateHeld.countDown()
                            check(releaseGate.await(duration / 1_000L + 30L, TimeUnit.SECONDS))
                        }
                    } catch (t: Throwable) {
                        gateFailure.set(t)
                    }
                }, "long-gate-$duration")
                val beforeRead = RecorderLiveQueueDiagnosticsStore.read(
                    context, recorderServiceAlive = true, expectedGenerationFingerprint = generationFp,
                )
                val attemptsBefore = beforeRead.samplerStatus?.attempts ?: 0L
                val startedAt = SystemClock.elapsedRealtime()
                holder.start()
                try {
                    assertTrue("gate holder acquired for $duration ms", gateHeld.await(4, TimeUnit.SECONDS))
                    link.emit(bpm)
                    // The 15 s sampler publishes the blocked task phase on its next real tick.
                    assertTrue("reading task enters real WRITE_GATE_WAIT for $duration ms", await(20_000) {
                        val snap = queue.snapshot()
                        val read = RecorderLiveQueueDiagnosticsStore.read(
                            context, recorderServiceAlive = true, expectedGenerationFingerprint = generationFp,
                        )
                        snap.inFlight >= 1 && read.current?.storePhases?.current == RecorderWritePhase.WRITE_GATE_WAIT
                    })
                    var nextCheck = 5_000L
                    while (SystemClock.elapsedRealtime() - startedAt < duration) {
                        Thread.sleep(500)
                        val elapsed = SystemClock.elapsedRealtime() - startedAt
                        if (elapsed >= nextCheck) {
                            val read = RecorderLiveQueueDiagnosticsStore.read(
                                context, recorderServiceAlive = true, expectedGenerationFingerprint = generationFp,
                            )
                            assertNotNull("sampler snapshot must stay current during ${duration}ms gate wait at ${elapsed}ms",
                                read.current)
                            assertEquals(RecorderSamplerState.RUNNING, read.samplerStatus?.state)
                            assertTrue("snapshot age stays inside freshness during gate wait: ${read.snapshotAgeMs}",
                                (read.snapshotAgeMs ?: 99_999L) <= RecorderLiveQueueDiagnosticsStore.FRESHNESS_LIMIT_MS)
                            nextCheck += 5_000L
                        }
                    }
                } finally {
                    releaseGate.countDown()
                    holder.join(10_000)
                }
                assertNull("gate holder failed: ${gateFailure.get()}", gateFailure.get())
                val actualMs = SystemClock.elapsedRealtime() - startedAt
                assertTrue("real elapsed hold ${actualMs}ms must reach requested ${duration}ms", actualMs >= duration - 100L)
                assertTrue("reading $bpm persisted to SQLite after drain", await(8_000) {
                    events().any { it.optString("type") == "reading" && it.optInt("bpm") == bpm }
                })
                assertTrue("queue drained after hold $duration", await(5_000) { queue.snapshot().inFlight == 0 })
                val afterRead = RecorderLiveQueueDiagnosticsStore.read(
                    context, recorderServiceAlive = true, expectedGenerationFingerprint = generationFp,
                )
                val attemptsAfter = afterRead.samplerStatus?.attempts ?: 0L
                assertTrue("real sampler ticks continued during ${duration}ms gate wait (before=$attemptsBefore after=$attemptsAfter)",
                    attemptsAfter > attemptsBefore)
                Log.i("AP18_LONG", "gate_hold requestedMs=$duration actualMs=$actualMs samplerAttemptsBefore=$attemptsBefore " +
                    "samplerAttemptsAfter=$attemptsAfter rows=${events().count { it.optString("type") == "reading" }}")
            }
            assertEquals("single service writer queue across all holds", 1, queueCalls.size)
            stopAndDrain(15_000)
            val diagnostics = RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = false)
            val completed = requireNotNull(diagnostics.lastCompleted)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, completed.state)
            assertEquals(RecorderTerminalReason.CLEAN_STOP, completed.terminalReason)
            assertTrue("final slowest gate wait reflects ~120s hold: ${completed.storePhases?.taskDiagnostics?.slowestTaskGateWaitMs}",
                (completed.storePhases?.taskDiagnostics?.slowestTaskGateWaitMs ?: 0L) >= 119_000L)
            val readingBpms = events().filter { it.optString("type") == "reading" }.map { it.optInt("bpm") }
            assertTrue("all three synthetic readings persisted exactly once",
                readingBpms.containsAll(listOf(150, 151, 152)) && readingBpms.size == readingBpms.toSet().size)
            assertFalse("no storage fault during healthy gate holds", RecorderStorageFaultStore.read(prefs).active)
            assertTrue("store closed after final drain", stores.lastOrNull()?.closeCount == 1)
        } finally {
            CirqaContinuousRecordingService.linkFactory = null
            CirqaContinuousRecordingService.writerQueueFactory = null
            stopAndDrain(10_000)
            queue.shutdown()
        }
    }

    @Test fun realElapsedMissedSamplerTickRecoveryAndStaleFreshnessAfterSchedulerStops() {
        val generation = "raw-real-scheduler-freshness"
        val fp = RecorderLiveQueueDiagnosticsStore.fingerprint(generation)
        val isolated = context.getSharedPreferences("test-long-freshness", Context.MODE_PRIVATE)
        isolated.edit().clear().commit()
        val startElapsed = SystemClock.elapsedRealtime()
        val startWall = System.currentTimeMillis()
        RecorderLiveQueueDiagnosticsStore.begin(
            isolated, generation, BoundedLiveWriteQueue(capacity = 4).snapshot(), null,
            generationStartedAtElapsedMs = startElapsed, nowMs = startWall, nowElapsedMs = startElapsed,
        )
        val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ap18-real-scheduler") }
        try {
            var read = RecorderLiveQueueDiagnosticsStore.read(
                isolated, true, fp, nowMs = startWall, nowElapsedMs = startElapsed,
            )
            assertEquals("t=0 current", fp, read.current?.generationFingerprint)
            val tickDone = CountDownLatch(1)
            val tickPublished = AtomicReference<Boolean?>(null)
            // One 15 s tick is intentionally skipped; the next tick publishes at ~17 s.
            scheduler.schedule({
                tickPublished.set(RecorderLiveQueueDiagnosticsStore.publish(
                    isolated, generation, BoundedLiveWriteQueue(capacity = 4).snapshot(), null,
                    generationStartedAtElapsedMs = startElapsed,
                    nowMs = System.currentTimeMillis(),
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                ))
                tickDone.countDown()
            }, 17_000L, TimeUnit.MILLISECONDS)
            Thread.sleep(16_000L)
            read = RecorderLiveQueueDiagnosticsStore.read(
                isolated, true, fp, nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime(),
            )
            assertEquals("after skipped tick within 45 s limit remains current", fp, read.current?.generationFingerprint)
            assertTrue(tickDone.await(5, TimeUnit.SECONDS))
            assertEquals(true, tickPublished.get())
            read = RecorderLiveQueueDiagnosticsStore.read(
                isolated, true, fp, nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime(),
            )
            assertEquals("next real scheduler tick recovers", fp, read.current?.generationFingerprint)
            assertTrue("recovered snapshot age small: ${read.snapshotAgeMs}", (read.snapshotAgeMs ?: 99_999L) < 5_000L)
            // Now stop future ticks entirely; real elapsed time must expire freshness (no virtual clock).
            Thread.sleep(46_000L)
            val staleAt = SystemClock.elapsedRealtime() - startElapsed
            read = RecorderLiveQueueDiagnosticsStore.read(
                isolated, true, fp, nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime(),
            )
            assertNull("blocked/stopped sampler must become stale after real 45 s limit", read.current)
            assertEquals(RecorderCurrentUnavailableReason.SNAPSHOT_STALE, read.currentUnavailableReason)
            assertTrue("stale snapshot remains historical evidence", read.staleCurrent?.generationFingerprint == fp)
            Log.i("AP18_LONG", "real_freshness elapsedMs=$staleAt reason=${read.currentUnavailableReason} age=${read.snapshotAgeMs}")
        } finally {
            scheduler.shutdownNow()
            scheduler.awaitTermination(2, TimeUnit.SECONDS)
            isolated.edit().clear().commit()
        }
    }

    @Test fun stopDuringGateWaitDrainsPersistsAndReleasesOnlyAfterGateRelease() {
        val queue = BoundedLiveWriteQueue(capacity = 64)
        val link = ReadingLink()
        val stores = CopyOnWriteArrayList<CirqaDatabaseEventLineStore>()
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = { link }
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = { stores += it }
        val gateHeld = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val gateFailure = AtomicReference<Throwable?>(null)
        val holder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.BACKUP) {
                    gateHeld.countDown()
                    check(releaseGate.await(20, TimeUnit.SECONDS))
                }
            } catch (t: Throwable) {
                gateFailure.set(t)
            }
        }, "ap18-stop-gate")
        try {
            ContextCompat.startForegroundService(context, intent(CirqaContinuousRecordingService.ACTION_START))
            assertTrue(link.started.await(5, TimeUnit.SECONDS))
            assertTrue(await(5_000) { events().any { it.optString("type") == "session_start" } })
            holder.start()
            assertTrue(gateHeld.await(4, TimeUnit.SECONDS))
            link.emit(160)
            assertTrue("reading waits in gate", await(5_000) { queue.snapshot().inFlight >= 1 })
            context.startService(intent(CirqaContinuousRecordingService.ACTION_STOP))
            assertTrue("STOP closes admission and keeps blocked accepted task", await(3_000) {
                !queue.snapshot().accepting && queue.snapshot().inFlight >= 1
            })
            Thread.sleep(400)
            assertEquals("store not closed while gate wait active", 0, stores.lastOrNull()?.closeCount ?: 0)
            assertFalse("lease not released before gate wait/drain", RestoreQuiescenceGate.awaitWritersIdle(50L))
            releaseGate.countDown()
            holder.join(10_000)
            assertNull("gate holder failed: ${gateFailure.get()}", gateFailure.get())
            assertTrue("stop drains and releases lease after gate release", await(8_000) {
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                    RestoreQuiescenceGate.awaitWritersIdle(50L) && queue.snapshot().inFlight == 0
            })
            assertTrue("waiting reading and session_end persisted",
                events().any { it.optString("type") == "reading" && it.optInt("bpm") == 160 } &&
                    events().any { it.optString("type") == "session_end" })
            assertEquals(1, stores.lastOrNull()?.closeCount ?: 0)
            val diagnostics = RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = false)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, diagnostics.lastCompleted?.state)
            assertEquals(RecorderTerminalReason.CLEAN_STOP, diagnostics.lastCompleted?.terminalReason)
            assertFalse(RecorderStorageFaultStore.read(prefs).active)
        } finally {
            releaseGate.countDown()
            holder.join(5_000)
            stopAndDrain(10_000)
            queue.shutdown()
        }
    }

    @Test fun controlledTwentyHzInputDuringGateWaitSaturatesQueueAndStopsSafely() {
        val queue = BoundedLiveWriteQueue(capacity = 64)
        val link = ReadingLink()
        val links = ArrayList<Int>()
        CirqaContinuousRecordingService.writerQueueFactory = {
            links += 1
            queue
        }
        CirqaContinuousRecordingService.linkFactory = { link }
        val gateHeld = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val gateFailure = AtomicReference<Throwable?>(null)
        val holder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.BACKUP) {
                    gateHeld.countDown()
                    check(releaseGate.await(20, TimeUnit.SECONDS))
                }
            } catch (t: Throwable) {
                gateFailure.set(t)
            }
        }, "ap18-saturation-gate")
        try {
            ContextCompat.startForegroundService(context, intent(CirqaContinuousRecordingService.ACTION_START))
            assertTrue(link.started.await(5, TimeUnit.SECONDS))
            assertTrue("baseline events persisted", await(5_000) {
                events().count { it.optString("type") == "session_start" || it.optString("type") == "attempt_start" } >= 2
            })
            holder.start()
            assertTrue(gateHeld.await(4, TimeUnit.SECONDS))
            val ratePeriodMs = 50L // 20 Hz
            val startedAt = SystemClock.elapsedRealtime()
            var nextBpm = 1000
            while (SystemClock.elapsedRealtime() - startedAt < 5_000L &&
                !RecorderStorageFaultStore.read(prefs).active) {
                link.emit(nextBpm)
                nextBpm++
                Thread.sleep(ratePeriodMs)
            }
            assertTrue("traceable 20 Hz input saturates default 64-slot queue and triggers safety fault", await(4_000) {
                val fault = RecorderStorageFaultStore.read(prefs)
                fault.active && queue.snapshot().peakInFlight == 64
            })
            val faultCause = RecorderStorageFaultStore.read(prefs).cause
            assertEquals("queue_capacity_exceeded", faultCause)
            assertTrue("admission rejections explicit", queue.snapshot().admissionRejected >= 1L)
            assertTrue("recovery gate set after queue-full safety stop", RecorderStorageRecoveryGate.isRequired(prefs))
            releaseGate.countDown()
            holder.join(10_000)
            assertNull("gate holder failed: ${gateFailure.get()}", gateFailure.get())
            assertTrue("accepted readings drain only after gate release", await(10_000) {
                queue.snapshot().inFlight == 0 && RestoreQuiescenceGate.awaitWritersIdle(50L) &&
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true)
            })
            val snap = queue.snapshot()
            assertEquals(64, snap.peakInFlight)
            assertEquals("all admitted tasks finish as persisted or failed without silent loss",
                snap.admissionAccepted, snap.persisted + snap.failed)
            val readingRows = events().filter { it.optString("type") == "reading" }
            val bpms = readingRows.map { it.optInt("bpm") }
            assertEquals("persisted synthetic readings remain unique", bpms.size, bpms.toSet().size)
            assertTrue("some readings persisted after drain: ${bpms.size}", bpms.isNotEmpty())
            assertTrue("rejected input dropped from persisted set", bpms.all { it in 1000 until nextBpm })
            assertEquals("baseline two control events + persisted readings", 2L + bpms.size, snap.persisted)
            assertEquals("no replacement writer/link after saturation stop", 1, links.size)
            Log.i("AP18_LONG", "queue_saturation rateHz=20 peak=${snap.peakInFlight} accepted=${snap.admissionAccepted} " +
                "rejected=${snap.admissionRejected} persistedReadings=${bpms.size} failed=${snap.failed}")
        } finally {
            releaseGate.countDown()
            holder.join(5_000)
            stopAndDrain(10_000)
            queue.shutdown()
        }
    }
}
