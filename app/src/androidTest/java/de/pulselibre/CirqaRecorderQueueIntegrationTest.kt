package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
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
import org.junit.Assert.assertNull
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
import java.util.concurrent.atomic.AtomicReference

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
        private val bpm: Int = 72,
    ) : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            started.countDown()
            if (emitReading) onReading?.invoke(6, GarminRealtime.Reading.HeartRate(bpm, null))
            result("ML-Test: Verbinde")
        }
        override fun close() = Unit
    }

    private class BurstLink(
        private val started: CountDownLatch,
        private val readings: List<Int>,
    ) : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            started.countDown()
            readings.forEach { bpm -> onReading?.invoke(6, GarminRealtime.Reading.HeartRate(bpm, null)) }
            result("connected")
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

    /**
     * Synthetic AP5 reproduction: a long-held raw SQLite write lock plus a controlled coordinated-gate
     * hold must reproduce the bounded BUSY path (~19 s cumulative store call for one task), queue saturation
     * with explicit admission rejections, a visible storage fault, clean drain, new task diagnostics and
     * fail-closed recovery. No SQLite timeout, queue capacity, durability or recovery semantics are changed.
     */
    @Test
    fun syntheticHeldSqliteLockReproducesBusyPressureRejectionsStorageFaultDrainAndRecovery() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val dbFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val capacity = 64
        val emittedReadings = 80
        val readings = (0 until emittedReadings).map { 100 + it }
        val queue = BoundedLiveWriteQueue(capacity = capacity)
        val rawLockHeld = CountDownLatch(1)
        val releaseRawLock = CountDownLatch(1)
        val rawLockReleased = CountDownLatch(1)
        val gateHeld = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val linkStarted = CountDownLatch(1)
        val faultPosted = CountDownLatch(1)
        val linkCalls = AtomicInteger(0)
        val insertAttempts = AtomicInteger(0)
        val readerCallback = AtomicReference<((Int, GarminRealtime.Reading) -> Unit)?>(null)
        val rawLockFailure = AtomicReference<Throwable?>(null)
        val gateFailure = AtomicReference<Throwable?>(null)
        val rawLockThread = Thread({
            val raw = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                raw.beginTransaction()
                raw.execSQL(
                    """INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                       VALUES('synthetic-raw-lock-${System.nanoTime()}', '2026-12-31T20:00:00Z',
                              '2026-12-31T20:00:00.000000000Z', 'synthetic_lock_holder', 6, '{}')"""
                )
                rawLockHeld.countDown()
                releaseRawLock.await(45, TimeUnit.SECONDS)
                raw.endTransaction()
            } catch (t: Throwable) {
                rawLockFailure.set(t)
            } finally {
                try { raw.close() } catch (_: Throwable) { }
                rawLockReleased.countDown()
            }
        }, "synthetic-raw-sqlite-lock")
        val gateHolder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.BACKUP) {
                    gateHeld.countDown()
                    check(releaseGate.await(30, TimeUnit.SECONDS))
                }
            } catch (t: Throwable) {
                gateFailure.set(t)
            }
        }, "synthetic-backup-gate-holder")
        try {
            prefs.edit().clear().commit()
            RecorderStorageRecoveryGate.resetProcessStateForTest()
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied(); it.writableDatabase.execSQL("DELETE FROM events") }
            CirqaContinuousRecordingService.writerQueueFactory = { queue }
            CirqaContinuousRecordingService.linkFactory = {
                linkCalls.incrementAndGet()
                object : RecorderLink {
                    override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
                    override fun startContinuousAllMetrics(result: (String) -> Unit) {
                        readerCallback.set(onReading)
                        linkStarted.countDown()
                        // Keep the probe open so no reconnect attempt adds control writes while the lock is held.
                        result("ML-Test: Verbinde")
                    }
                    override fun close() = Unit
                }
            }
            CirqaContinuousRecordingService.storageFaultPostedForTest = { faultPosted.countDown() }

            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java).setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            assertTrue("link must start", linkStarted.await(5, TimeUnit.SECONDS))
            assertTrue("recorder session start/attempt must persist and open the store handle before the lock",
                await(5_000) {
                    val snapshot = queue.snapshot()
                    snapshot.persisted >= 2L && snapshot.inFlight == 0 && snapshot.failed == 0L &&
                        linkCalls.get() == 1
                })
            rawLockThread.start()
            assertTrue("raw SQLite write lock must be held", rawLockHeld.await(5, TimeUnit.SECONDS))
            gateHolder.start()
            assertTrue("coordinated BACKUP gate must be held", gateHeld.await(5, TimeUnit.SECONDS))
            // First reading task performs all six bounded SQLite attempts against the raw lock. On the first
            // insert attempt of the next accepted task (attempt 7), release the raw lock and wait until its
            // connection is closed; this yields exactly one exhausted task and successful subsequent inserts.
            CirqaDatabaseEventLineStore.beforeInsertForTest = {
                if (insertAttempts.incrementAndGet() == 7) {
                    releaseRawLock.countDown()
                    check(rawLockReleased.await(5, TimeUnit.SECONDS)) { "raw lock was not released" }
                }
            }
            val onReading = requireNotNull(readerCallback.get())
            readings.forEach { bpm -> onReading(6, GarminRealtime.Reading.HeartRate(bpm, null)) }
            assertTrue("queue must saturate at capacity with explicit admission rejection",
                await(5_000) {
                    val snapshot = queue.snapshot()
                    snapshot.peakInFlight == capacity && snapshot.inFlight == capacity &&
                        snapshot.admissionRejected >= 1L && snapshot.persisted >= 2L
                })
            assertTrue("storage fault handler must be posted", faultPosted.await(5, TimeUnit.SECONDS))
            val holdUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < holdUntil) Thread.sleep(10)
            releaseGate.countDown()
            gateHolder.join(5_000)
            assertNull("gate holder failed: ${gateFailure.get()}", gateFailure.get())
            assertTrue("service must stop only after the accepted writes drain",
                await(30_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        !AutoStartRecording.isServiceAlive(context) &&
                        queue.snapshot().inFlight == 0 && !queue.snapshot().accepting
                })

            val fault = RecorderStorageFaultStore.read(prefs)
            assertTrue("storage fault must be active", fault.active)
            assertEquals("16 rejected plus 1 failed reading must be counted independently", 17, fault.droppedReadings)
            assertTrue("fault history must contain the real SQLite busy exhaustion",
                fault.eventHistory.any { it.cause == "sqlite_busy_exhausted" } || fault.cause == "sqlite_busy_exhausted")
            val queueSnapshot = queue.snapshot()
            assertEquals(capacity, queueSnapshot.peakInFlight)
            assertEquals("two control tasks plus 64 admitted readings", (capacity + 2).toLong(), queueSnapshot.admissionAccepted)
            assertEquals(queueSnapshot.admissionAccepted, queueSnapshot.persisted + queueSnapshot.failed)
            assertEquals("one accepted task must fail after exhausted BUSY retries", 1L, queueSnapshot.failed)
            assertEquals("all other accepted tasks must persist", 65L, queueSnapshot.persisted)
            assertTrue("at least 16 readings must be explicitly rejected", queueSnapshot.admissionRejected >= 16L)
            val persistedReadings = CirqaDatabase(context).use { db -> db.readingLines().map { JSONObject(it).getInt("bpm") } }
            assertEquals("independent SQLite reading count must equal accepted readings",
                emittedReadings - fault.droppedReadings, persistedReadings.size)
            assertEquals("persisted readings must be unique", persistedReadings.size, persistedReadings.toSet().size)
            assertTrue("persisted readings must be the accepted subset of the synthetic burst",
                persistedReadings.all { it in readings })

            val diagnostics = RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = false)
            val ended = requireNotNull(diagnostics.lastEnded)
            assertEquals(RecorderGenerationQueueSample.State.ENDED_WITH_ERROR, ended.state)
            val phases = requireNotNull(ended.storePhases)
            val tasks = requireNotNull(phases.taskDiagnostics)
            assertTrue("slowest task cumulative time must be around 19-20 s: ${tasks.slowestTaskTotalMs}",
                (tasks.slowestTaskTotalMs ?: 0L) in 17_000L..25_000L)
            assertEquals(6, tasks.slowestTaskSqliteAttempts)
            assertEquals(5, tasks.slowestTaskBusyBackoffs)
            assertEquals(true, tasks.slowestTaskExhausted)
            assertEquals("sqlite_busy_exhausted", tasks.slowestTaskErrorCode)
            assertEquals(1L, tasks.exhaustedTaskCount)
            assertTrue("gate wait around controlled 3 s hold: ${tasks.slowestTaskGateWaitMs}",
                (tasks.slowestTaskGateWaitMs ?: 0L) in 2_000L..6_000L)
            assertTrue("slowest task must include actual insert/backoff phases",
                tasks.slowestTaskPhasesMs.containsKey(RecorderWritePhase.WRITE_GATE_WAIT) &&
                    tasks.slowestTaskPhasesMs.containsKey(RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT) &&
                    tasks.slowestTaskPhasesMs.containsKey(RecorderWritePhase.SQLITE_BUSY_BACKOFF) &&
                    tasks.slowestTaskPhasesMs.containsKey(RecorderWritePhase.SQLITE_BUSY_RETRY))
            assertTrue("historical gate owner must remain visible after task finish",
                phases.gateOwnerHistory.any { it.kind == CoordinatedWriteKind.BACKUP && it.waitCount >= 1L })
            assertEquals(CoordinatedWriteKind.BACKUP, tasks.lastWaitCorrelation?.gateOwner)
            assertTrue("no native SQLite lock-holder attribution may be invented",
                RecorderLiveQueueDiagnosticsFormat.report(diagnostics)
                    .contains("KEIN Nachweis des tatsächlichen nativen SQLite-Lock-Halters"))

            // Fail-closed recovery: an automatic START must be rejected without a new link or persisted row.
            assertTrue("recovery gate must be required", RecorderStorageRecoveryGate.isRequired(prefs))
            val beforeStartReadings = CirqaDatabase(context).use { db -> db.eventCount() }
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java).setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            Thread.sleep(500)
            assertEquals("automatic restart must not open another recorder link", 1, linkCalls.get())
            assertFalse("automatic restart must not resume running", prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertEquals("automatic restart must not persist more rows", beforeStartReadings,
                CirqaDatabase(context).use { db -> db.eventCount() })
        } finally {
            releaseGate.countDown()
            releaseRawLock.countDown()
            gateHolder.join(2_000)
            rawLockThread.join(2_000)
            CirqaContinuousRecordingService.writerQueueFactory = null
            CirqaContinuousRecordingService.logFactory = null
            CirqaContinuousRecordingService.linkFactory = null
            CirqaContinuousRecordingService.storageFaultPostedForTest = null
            CirqaDatabaseEventLineStore.beforeInsertForTest = null
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            queue.shutdown()
            rawLockThread.join(2_000)
            assertNull("raw lock thread failed: ${rawLockFailure.get()}", rawLockFailure.get())
            RecorderStorageRecoveryGate.beginSession(prefs, clearRecoveryGate = true)
            RecorderStorageRecoveryGate.completeCleanClose(prefs)
            prefs.edit().clear().commit()
        }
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
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = null
        CirqaContinuousRecordingService.storageFaultPostedForTest = null
        CirqaContinuousRecordingService.startRejectedForTest = null
    }

    @After
    fun tearDown() {
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = null
        CirqaContinuousRecordingService.storageFaultPostedForTest = null
        CirqaContinuousRecordingService.startRejectedForTest = null
        CirqaContinuousRecordingService.recorderStoreFactoryForTest = null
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
            assertEquals("admission failure is diagnosed without exposing payloads",
                "queue_capacity_exceeded", RecorderStorageFaultStore.read(prefs).cause)
            assertEquals(2, RecorderStorageFaultStore.read(prefs).queueDepthAtFailure)
            assertEquals(2, RecorderStorageFaultStore.read(prefs).queueCapacity)
            val queueDiagnostics = requireNotNull(RecorderStorageFaultStore.read(prefs).queueDiagnostics)
            assertEquals("queue tasks remain distinct from readings rejected by the recorder", 2L, queueDiagnostics.admissionAccepted)
            assertEquals(2, queueDiagnostics.inFlight)
            assertEquals(2, queueDiagnostics.peakInFlight)
            assertEquals(1L, queueDiagnostics.admissionRejected)
            assertEquals(0L, queueDiagnostics.executorRejected)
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
            assertEquals("false store result is distinguishable from SQLite exceptions",
                "store_returned_false", fault.cause)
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
        prefs.edit().putLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, 1_700_000_000_000L).commit()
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
            assertEquals("SQLite FULL is retained as a bounded cause code", "sqlite_full", fault.cause)
            assertEquals(1, fault.droppedReadings)
            assertEquals("unpersisted reading must not advance persisted-reading freshness",
                1_700_000_000_000L, prefs.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, -1L))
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
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        RecorderStorageFaultStore.record(
            prefs,
            reason = "storage_write_failed",
            cause = "sqlite_full",
            recordingGeneration = "older-recording",
            droppedReadings = 2,
            atMs = 1_700_000_000_000L,
        )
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
            val firstGeneration = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)
            assertTrue(firstGeneration != null && firstGeneration != "older-recording")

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
            val secondGeneration = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)
            assertTrue("restart is assigned a new recording generation",
                secondGeneration != null && secondGeneration != firstGeneration)
            assertTrue("old queue is fully drained before replacement",
                await(3_000) { firstQueue.snapshot().inFlight == 0 })
            assertTrue("new queue has independent accepted work", secondQueue.snapshot().inFlight > 0)
            assertTrue("writer lease remains held across restart",
                !RestoreQuiescenceGate.awaitWritersIdle(20L))

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            secondExecutor.releaseFirst.countDown()
            assertTrue("final stop waits for fresh queue drain",
                await(5_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) })
            assertTrue("writer lease releases after fresh queue drain",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            assertTrue("both queue generations completed accepted writes",
                firstQueue.snapshot().persisted >= 1 && secondQueue.snapshot().persisted >= 1)
            val retainedFault = RecorderStorageFaultStore.read(prefs)
            assertTrue("a healthy restart does not silently clear the earlier warning", retainedFault.active)
            assertEquals("earlier warning keeps its origin generation", "older-recording", retainedFault.recordingGeneration)
            assertEquals("earlier warning keeps its failure count", 1, retainedFault.failedWrites)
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

    @Test
    fun failedWriteDuringModeChangeDrainCancelsAutomaticRestart() {
        val executor = PausingExecutor()
        val firstQueue = BoundedLiveWriteQueue(executor = executor, capacity = 8)
        val secondQueue = BoundedLiveWriteQueue(capacity = 8)
        val queueFactoryCalls = AtomicInteger(0)
        val linkStarted = CountDownLatch(1)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        CirqaContinuousRecordingService.writerQueueFactory = {
            if (queueFactoryCalls.getAndIncrement() == 0) firstQueue else secondQueue
        }
        CirqaContinuousRecordingService.linkFactory = { FakeLink(linkStarted, emitReading = true) }
        CirqaContinuousRecordingService.logFactory = {
            CirqaLocalLog(CirqaEventLineStore { line -> JSONObject(line).optString("type") != "reading" })
        }

        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            assertTrue(executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(linkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("sample is accepted before the mode-change drain",
                await(3_000) { firstQueue.snapshot().inFlight >= 3 })

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH))
            assertTrue("mode transition begins draining old generation",
                await(2_000) { !firstQueue.snapshot().accepting })
            executor.releaseFirst.countDown()

            assertTrue("failed drain stops rather than starting the requested replacement mode",
                await(5_000) { !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) })
            assertEquals("failed generation must not create another writer queue", 1, queueFactoryCalls.get())
            assertTrue("failure disarms automatic/full restart until a new explicit START",
                prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false) &&
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_FULL_WANTED, true))
            assertEquals("false event-store result remains diagnosed",
                "store_returned_false", RecorderStorageFaultStore.read(prefs).cause)
            assertTrue("restore lease releases only after failed task becomes terminal",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
        } finally {
            executor.releaseFirst.countDown()
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            firstQueue.shutdown()
            secondQueue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun storageFaultQueuedBeforeModeChangeStopCannotBeLostByCallbackRemoval() {
        val executor = PausingExecutor()
        val firstQueue = BoundedLiveWriteQueue(executor = executor, capacity = 8)
        val replacementQueue = BoundedLiveWriteQueue(capacity = 8)
        val queueFactoryCalls = AtomicInteger(0)
        val linkStarts = AtomicInteger(0)
        val firstLinkStarted = CountDownLatch(1)
        val faultHandlerPosted = CountDownLatch(1)
        val mainEntered = CountDownLatch(1)
        val releaseMain = CountDownLatch(1)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        CirqaContinuousRecordingService.writerQueueFactory = {
            if (queueFactoryCalls.getAndIncrement() == 0) firstQueue else replacementQueue
        }
        CirqaContinuousRecordingService.linkFactory = {
            linkStarts.incrementAndGet()
            FakeLink(firstLinkStarted, emitReading = true)
        }
        CirqaContinuousRecordingService.logFactory = {
            CirqaLocalLog(CirqaEventLineStore { line -> JSONObject(line).optString("type") != "reading" })
        }
        CirqaContinuousRecordingService.storageFaultPostedForTest = { faultHandlerPosted.countDown() }

        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            assertTrue(executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(firstLinkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("failed reading is accepted behind the initial writes",
                await(2_000) { firstQueue.snapshot().inFlight >= 3 })

            val modeRequest = Thread {
                assertTrue("test has blocked service main before racing the stop", mainEntered.await(3, TimeUnit.SECONDS))
                context.startService(
                    Intent(context, CirqaContinuousRecordingService::class.java)
                        .setAction(CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH),
                )
                // Queue the mode-change message first, then let the accepted reading fail and post its handler.
                executor.releaseFirst.countDown()
                assertTrue("fault handler was queued while service main was blocked",
                    faultHandlerPosted.await(3, TimeUnit.SECONDS))
                releaseMain.countDown()
            }.apply { start() }

            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                mainEntered.countDown()
                assertTrue("test releases main after both competing messages are queued",
                    releaseMain.await(5, TimeUnit.SECONDS))
            }
            modeRequest.join(3_000)
            assertFalse("race coordinator must terminate", modeRequest.isAlive)

            assertTrue("recovery decision survives removal of the queued fault callback",
                RecorderStorageRecoveryGate.isRequired(prefs))
            assertTrue("recording remains fail-closed after the failed drain",
                await(5_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false)
                })
            assertEquals("mode change must not create a replacement writer", 1, queueFactoryCalls.get())
            assertEquals("automatic mode must not open another recorder link", 1, linkStarts.get())
            assertTrue("accepted writes drain before restore lease release",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
        } finally {
            releaseMain.countDown()
            executor.releaseFirst.countDown()
            CirqaContinuousRecordingService.storageFaultPostedForTest = null
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            firstQueue.shutdown()
            replacementQueue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun recoveryInterlockSurvivesWarningAcknowledgementAndBlocksAutomaticStarts() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val linkStarted = CountDownLatch(1)
        val linkFactoryCalls = AtomicInteger(0)
        CirqaContinuousRecordingService.linkFactory = {
            linkFactoryCalls.incrementAndGet()
            FakeLink(linkStarted)
        }
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue() }
        RecorderStorageRecoveryGate.require(prefs)
        RecorderStorageFaultStore.record(
            prefs, "storage_write_failed", "sqlite_full", "failed-run", droppedReadings = 1, atMs = 10L,
        )
        RecorderStorageFaultStore.acknowledge(prefs)

        try {
            assertFalse("acknowledging the warning does not acknowledge recovery",
                RecorderStorageFaultStore.read(prefs).active)
            assertTrue("recovery interlock remains set after warning acknowledgement",
                RecorderStorageRecoveryGate.isRequired(prefs))

            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH),
            )
            assertFalse("automatic full and watcher starts cannot create a link",
                linkStarted.await(400, TimeUnit.MILLISECONDS))
            assertEquals(0, linkFactoryCalls.get())
            assertTrue(RecorderStorageRecoveryGate.isRequired(prefs))
            assertTrue(prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false))

            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START)
                    .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
            )
            assertTrue("explicitly confirmed Start is the recovery route", linkStarted.await(3, TimeUnit.SECONDS))
            assertFalse("explicit Start clears the recovery interlock", RecorderStorageRecoveryGate.isRequired(prefs))
            assertTrue("a successful explicit start resumes full-recording intent",
                prefs.getBoolean(CirqaContinuousRecordingService.KEY_FULL_WANTED, false))
        } finally {
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        }
    }

    @Test
    fun faultLatchKeepsFirstCausePerGenerationAndMovesToNewGeneration() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        RecorderStorageFaultStore.record(
            prefs, "storage_write_failed", "sqlite_full", "generation-a", droppedReadings = 1, atMs = 10L,
        )
        val repeated = RecorderStorageFaultStore.record(
            prefs, "storage_drain_failed", "queue_capacity_or_closed", "generation-a",
            droppedReadings = 1, atMs = 20L,
        )
        assertEquals("first failure remains the diagnostic cause for its generation", "sqlite_full", repeated.cause)
        assertEquals("first failure timestamp remains attached to its cause", 10L, repeated.atMs)
        assertEquals(2, repeated.failedWrites)
        assertEquals(2, repeated.droppedReadings)
        assertEquals("later causes remain inspectable", listOf("sqlite_full", "queue_capacity_or_closed"),
            repeated.eventHistory.map { it.cause })

        RecorderStorageFaultStore.record(
            prefs, "storage_drain_failed", "sqlite_io", "generation-a", droppedReadings = 0, atMs = 25L,
        )
        val ringFull = RecorderStorageFaultStore.record(
            prefs, "storage_write_failed", "store_returned_false", "generation-a",
            droppedReadings = 1, atMs = 28L,
        )
        assertEquals("the stable first cause survives a full event ring", "sqlite_full", ringFull.cause)
        assertEquals("ring keeps the first event and the latest later events",
            listOf("sqlite_full", "sqlite_io", "store_returned_false"),
            ringFull.eventHistory.map { it.cause })

        val nextGeneration = RecorderStorageFaultStore.record(
            prefs, "storage_write_failed", "sqlite_busy_exhausted", "generation-b",
            droppedReadings = 1, atMs = 30L,
        )
        assertEquals("new run gets its own cause", "sqlite_busy_exhausted", nextGeneration.cause)
        assertEquals("new run gets its own timestamp", 30L, nextGeneration.atMs)
        assertEquals("counters remain cumulative until explicit acknowledgement", 5, nextGeneration.failedWrites)
        assertEquals("new failure belongs to its actual run", "generation-b", nextGeneration.recordingGeneration)
        assertEquals("new generation starts a fresh event history", listOf("sqlite_busy_exhausted"),
            nextGeneration.eventHistory.map { it.cause })
    }

    @Test
    fun activeFaultRecordedBeforeEventHistoryKeepsFirstCauseAndShowsLaterEvents() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        RecorderStorageFaultStore.acknowledge(prefs)
        try {
            assertTrue(prefs.edit()
                .putBoolean(RecorderStorageFaultStore.KEY_ACTIVE, true)
                .putInt(RecorderStorageFaultStore.KEY_FAILED_WRITES, 1)
                .putInt(RecorderStorageFaultStore.KEY_DROPPED_READINGS, 1)
                .putString(RecorderStorageFaultStore.KEY_REASON, "storage_write_failed")
                .putString(RecorderStorageFaultStore.KEY_CAUSE, "sqlite_full")
                .putLong(RecorderStorageFaultStore.KEY_AT_MS, 10L)
                .putString(RecorderStorageFaultStore.KEY_GENERATION, "generation-a")
                .commit())
            val later = RecorderStorageFaultStore.record(
                prefs, "storage_drain_failed", "queue_closed", "generation-a", droppedReadings = 1, atMs = 20L,
            )
            assertEquals("legacy first cause stays primary", "sqlite_full", later.cause)
            assertEquals("later event is visible alongside the anchored legacy first event",
                listOf("sqlite_full", "queue_closed"), later.eventHistory.map { it.cause })
        } finally {
            RecorderStorageFaultStore.acknowledge(prefs)
        }
    }

    @Test
    fun queueRejectionSnapshotPersistsFirstDepthAndIsClearedWithAcknowledgement() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        RecorderStorageFaultStore.acknowledge(prefs)
        try {
            val first = RecorderStorageFaultStore.record(
                prefs,
                reason = "storage_write_failed",
                cause = "queue_capacity_exceeded",
                recordingGeneration = "generation-a",
                droppedReadings = 1,
                atMs = 10L,
                queueDepthAtFailure = 64,
                queueCapacity = 64,
                queueDiagnostics = RecorderQueueDiagnostics(
                    inFlight = 64,
                    peakInFlight = 64,
                    oldestAgeMs = 1_500,
                    admissionAccepted = 70,
                    finished = 6,
                    persisted = 4,
                    failed = 2,
                    admissionRejected = 4,
                    executorRejected = 0,
                    maxTaskLatencyMs = 1_700,
                    totalQueueWaitMs = 5_000,
                    maxQueueWaitMs = 1_400,
                    totalExecutionMs = 1_000,
                    maxExecutionMs = 500,
                    totalCallbackMs = 40,
                    maxCallbackMs = 12,
                    callbackFailures = 1,
                    totalStoreCallMs = 60,
                    maxStoreCallMs = 30,
                    totalBusyRetryWaitMs = 500,
                    maxBusyRetryWaitMs = 250,
                    busyRetries = 2,
                ),
            )
            assertEquals(64, first.queueDepthAtFailure)
            assertEquals(64, first.queueCapacity)
            assertEquals(1, first.droppedReadings)
            assertEquals(70L, first.queueDiagnostics?.admissionAccepted)
            assertEquals(1_500L, first.queueDiagnostics?.oldestAgeMs)
            assertEquals(12L, first.queueDiagnostics?.maxCallbackMs)
            assertEquals(1L, first.queueDiagnostics?.callbackFailures)
            assertEquals("first persisted event round trips", listOf("queue_capacity_exceeded"),
                RecorderStorageFaultStore.read(prefs).eventHistory.map { it.cause })

            val repeated = RecorderStorageFaultStore.record(
                prefs,
                reason = "storage_drain_failed",
                cause = "queue_closed",
                recordingGeneration = "generation-a",
                droppedReadings = 0,
                atMs = 20L,
                queueDepthAtFailure = 2,
                queueCapacity = 64,
            )
            assertEquals("first rejection cause is stable within a generation", "queue_capacity_exceeded", repeated.cause)
            assertEquals("first queue depth remains attached to its cause", 64, repeated.queueDepthAtFailure)
            assertEquals(64, repeated.queueCapacity)
            assertEquals("the original failure snapshot is retained within a generation", 70L,
                repeated.queueDiagnostics?.admissionAccepted)
            assertEquals("later event is persisted without changing the first-cause fields",
                listOf("queue_capacity_exceeded", "queue_closed"), repeated.eventHistory.map { it.cause })
            assertEquals(64, RecorderStorageFaultStore.read(prefs).queueDepthAtFailure)

            RecorderStorageFaultStore.acknowledge(prefs)
            val cleared = RecorderStorageFaultStore.read(prefs)
            assertFalse(cleared.active)
            assertEquals(null, cleared.queueDepthAtFailure)
            assertEquals(null, cleared.queueCapacity)
            assertEquals(null, cleared.queueDiagnostics)
        } finally {
            RecorderStorageFaultStore.acknowledge(prefs)
        }
    }

    @Test
    fun exhaustedSqliteBusyRetriesExposeBoundedCauseCode() {
        val attempts = AtomicInteger(0)
        val log = CirqaLocalLog(CirqaEventLineStore {
            attempts.incrementAndGet()
            throw SQLiteDatabaseLockedException("synthetic SQLITE_BUSY")
        })

        assertFalse("a lock that persists beyond the retry budget is not reported as persisted",
            log.append("reading"))
        assertEquals("busy retries are bounded", 6, attempts.get())
        assertEquals("only a non-sensitive cause category is retained",
            "sqlite_busy_exhausted", log.lastFailureCode)
    }

    @Test
    fun r1ServiceOwnsOneLazyReusableHelperPerLifecycleAndClosesItAfterDrain() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val stores = java.util.concurrent.CopyOnWriteArrayList<CirqaDatabaseEventLineStore>()
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = { stores += it }
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        val firstStarted = CountDownLatch(1)
        CirqaContinuousRecordingService.linkFactory = { BurstLink(firstStarted, listOf(71, 72, 73)) }
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            assertTrue("first recorder generation must start", firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("all synthetic readings must be persisted through one helper",
                await(8_000) {
                    stores.isNotEmpty() && stores.last().openCount == 1 &&
                        events().count { it.optString("type") == "reading" } >= 3
                })
            val first = stores.last()
            assertEquals("each reading uses the one lazy helper", 1, first.openCount)
            assertEquals("helper stays open while the queue drains", 0, first.closeCount)
            assertTrue(first.isOpen)

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            assertTrue("stop must drain, close the helper, and release the writer lease",
                await(8_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        RestoreQuiescenceGate.awaitWritersIdle(50L)
                })
            assertEquals("owned helper closes exactly once after drain", 1, first.closeCount)
            assertFalse("closed store must not retain a handle", first.isOpen)
            assertFalse("append after completed shutdown must not reopen",
                first.appendLine("""{"schema":1,"type":"reading","received_at_utc":"2026-12-23T00:00:00Z","service":6,"bpm":74}"""))
            assertEquals(1, first.openCount)

            val secondStarted = CountDownLatch(1)
            CirqaContinuousRecordingService.linkFactory = { BurstLink(secondStarted, listOf(81)) }
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START)
                    .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
            )
            assertTrue("restarted recorder generation must start", secondStarted.await(5, TimeUnit.SECONDS))
            assertTrue("restart must open a fresh helper and keep old events",
                await(8_000) {
                    stores.size >= 2 && stores.last().openCount == 1 &&
                        events().any { it.optString("type") == "reading" && it.optInt("bpm") == 81 }
                })
            val second = stores.last()
            assertTrue("each lifecycle owns a separate store", second !== first)
            assertEquals(1, first.closeCount)
            assertFalse(first.isOpen)
            assertEquals(1, second.openCount)
            assertEquals(0, second.closeCount)
        } finally {
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            await(5_000) {
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                    RestoreQuiescenceGate.awaitWritersIdle(50L)
            }
            stores.forEach { store ->
                if (store.isOpen) store.close()
            }
        }
    }

    @Test
    fun r1OldHelperStaysClosedAcrossExclusiveRestoreResetAndFreshRecorderRestart() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val stores = java.util.concurrent.CopyOnWriteArrayList<CirqaDatabaseEventLineStore>()
        val token = Any()
        var tokenAcquired = false
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = { stores += it }
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        val firstStarted = CountDownLatch(1)
        CirqaContinuousRecordingService.linkFactory = { BurstLink(firstStarted, listOf(71, 72)) }
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            assertTrue("recorder must start for restore integration", firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("baseline readings must be persisted",
                await(8_000) {
                    stores.isNotEmpty() && stores.last().openCount == 1 &&
                        events().count { it.optString("type") == "reading" } >= 2
                })
            val oldStore = stores.last()
            val baselineReadings = events().count { it.optString("type") == "reading" }

            assertTrue("exclusive maintenance gate acquired like ExportActivity", RestoreQuiescenceGate.acquire(token))
            tokenAcquired = true
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            assertTrue("recorder must drain and close its helper before lease release/quiescence",
                await(8_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        RestoreQuiescenceGate.awaitWritersIdle(50L)
                })
            assertEquals("old helper closes exactly once after drain", 1, oldStore.closeCount)
            assertFalse("no helper remains open when exclusive restore runs", oldStore.isOpen)

            val archive = java.io.ByteArrayOutputStream()
            DatabaseBackup.writeRestoreBeforeImage(context, archive)
            DatabaseBackup.reset(context)
            CirqaDatabase(context).use { database ->
                assertEquals("reset removed events while no old helper was open", 0L, database.eventCount())
            }
            DatabaseBackup.prepareRestore(context, java.io.ByteArrayInputStream(archive.toByteArray())).use { plan ->
                DatabaseBackup.restore(context, plan)
            }
            val restoredReadings = events().count { it.optString("type") == "reading" }
            assertTrue("restore must bring baseline readings back", restoredReadings >= baselineReadings)
            assertFalse("old closed helper still refuses appends after restore",
                oldStore.appendLine("""{"schema":1,"type":"reading","received_at_utc":"2026-12-23T00:00:00Z","service":6,"bpm":99}"""))
            assertEquals("old store never reopened", 1, oldStore.openCount)
            assertEquals("old closed helper did not alter restored database", restoredReadings,
                events().count { it.optString("type") == "reading" })

            RestoreQuiescenceGate.release(token)
            tokenAcquired = false

            val secondStarted = CountDownLatch(1)
            CirqaContinuousRecordingService.linkFactory = { BurstLink(secondStarted, listOf(91)) }
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START)
                    .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
            )
            assertTrue("fresh recorder lifecycle must start after restore", secondStarted.await(5, TimeUnit.SECONDS))
            assertTrue("new lifecycle persists into the restored database",
                await(8_000) {
                    stores.size >= 2 && stores.last().openCount == 1 &&
                        events().any { it.optString("type") == "reading" && it.optInt("bpm") == 91 }
                })
            val newStore = stores.last()
            assertTrue(newStore !== oldStore)
            assertEquals("old store remains closed across restart", 1, oldStore.closeCount)
            assertFalse(oldStore.isOpen)
            assertEquals(1, newStore.openCount)
        } finally {
            if (tokenAcquired) RestoreQuiescenceGate.release(token)
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            await(5_000) {
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                    RestoreQuiescenceGate.awaitWritersIdle(50L)
            }
            stores.forEach { if (it.isOpen) it.close() }
        }
    }
    @Test
    fun failedLeaseTakeoverDuringExplicitRecoveryRetainsGateAndDiagnostic() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val exclusiveToken = Any()
        assertTrue("restore exclusivity must be free before test", RestoreQuiescenceGate.acquire(exclusiveToken))
        val rejected = CountDownLatch(1)
        var rejectedReason: String? = null
        val linkCalls = AtomicInteger(0)
        try {
            CirqaContinuousRecordingService.startRejectedForTest = { reason ->
                rejectedReason = reason
                rejected.countDown()
            }
            CirqaContinuousRecordingService.linkFactory = {
                linkCalls.incrementAndGet()
                FakeLink(CountDownLatch(1))
            }
            assertTrue(RecorderStorageRecoveryGate.recordCloseFailure(prefs, atMs = 123L))
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START)
                    .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
            )
            assertTrue("lease/exclusivity rejection must be reported", rejected.await(5, TimeUnit.SECONDS))
            assertEquals("restore_exclusive", rejectedReason)
            assertTrue("failed lease takeover must keep recovery gate", RecorderStorageRecoveryGate.isRequired(prefs))
            assertEquals("failed lease takeover must keep diagnostic",
                RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED,
                RecorderStorageRecoveryGate.diagnosticCode(prefs))
            assertEquals("no link may start without writer lease", 0, linkCalls.get())
            assertFalse(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
        } finally {
            RestoreQuiescenceGate.release(exclusiveToken)
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            RecorderStorageRecoveryGate.beginSession(prefs, clearRecoveryGate = true)
            RecorderStorageRecoveryGate.completeCleanClose(prefs)
        }
    }

    @Test
    fun failedStoreInitializationDuringExplicitRecoveryRetainsGateAndDiagnostic() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val rejected = CountDownLatch(1)
        var rejectedReason: String? = null
        val linkCalls = AtomicInteger(0)
        try {
            CirqaContinuousRecordingService.startRejectedForTest = { reason ->
                rejectedReason = reason
                rejected.countDown()
            }
            CirqaContinuousRecordingService.linkFactory = {
                linkCalls.incrementAndGet()
                FakeLink(CountDownLatch(1))
            }
            CirqaContinuousRecordingService.recorderStoreFactoryForTest = {
                throw IllegalStateException("synthetic store initialization failure")
            }
            assertTrue(RecorderStorageRecoveryGate.recordCloseFailure(prefs, atMs = 456L))
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START)
                    .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
            )
            assertTrue("store initialization rejection must be reported", rejected.await(5, TimeUnit.SECONDS))
            assertEquals("store_init_failed", rejectedReason)
            assertTrue("failed store initialization must keep recovery gate", RecorderStorageRecoveryGate.isRequired(prefs))
            assertEquals("failed store initialization must retain existing diagnostic",
                RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED,
                RecorderStorageRecoveryGate.diagnosticCode(prefs))
            assertEquals("no link may start after store initialization failure", 0, linkCalls.get())
            assertFalse(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
        } finally {
            CirqaContinuousRecordingService.recorderStoreFactoryForTest = null
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            RecorderStorageRecoveryGate.beginSession(prefs, clearRecoveryGate = true)
            RecorderStorageRecoveryGate.completeCleanClose(prefs)
        }
    }


    @Test
    fun blockedWriterFullQueueStopKeepsRecoveryGateAndNeedsExplicitFreshStart() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 2)
        val replacementQueues = java.util.Collections.synchronizedList(mutableListOf<BoundedLiveWriteQueue>())
        val queueFactoryCalls = AtomicInteger(0)
        val linkCalls = AtomicInteger(0)
        val rejectedReason = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val linkStarted = CountDownLatch(1)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        CirqaContinuousRecordingService.startRejectedForTest = { reason -> rejectedReason.set(reason) }
        CirqaContinuousRecordingService.writerQueueFactory = {
            if (queueFactoryCalls.getAndIncrement() == 0) queue
            else BoundedLiveWriteQueue(capacity = 8).also { replacementQueues += it }
        }
        CirqaContinuousRecordingService.linkFactory = {
            linkCalls.incrementAndGet()
            FakeLink(linkStarted, emitReading = true)
        }

        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            assertTrue("blocked writer task starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("synthetic transport starts", linkStarted.await(3, TimeUnit.SECONDS))

            // Queue saturation publishes the storage fault and requests the stop while the writer is still blocked.
            assertTrue("fault and stop admission closure occur while writer remains blocked",
                await(3_000) {
                    val fault = RecorderStorageFaultStore.read(prefs)
                    fault.active && fault.cause == "queue_capacity_exceeded" &&
                        RecorderStorageRecoveryGate.isRequired(prefs) && !queue.snapshot().accepting
                })
            assertTrue("accepted tasks remain pending behind the blocked writer", queue.snapshot().inFlight > 0)
            assertTrue("running flag is published as stopped only after drain", prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false))
            assertTrue("session safety marker stays open until physical close",
                prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false))
            assertFalse("writer lease remains held while drain is blocked", RestoreQuiescenceGate.awaitWritersIdle(50L))
            assertEquals("no automatic replacement writer while blocked", 1, queueFactoryCalls.get())
            assertEquals("no automatic replacement link while blocked", 1, linkCalls.get())

            // Release the blocked writer: accepted tasks drain, helper closes, lease is released.
            executor.releaseFirst.countDown()
            assertTrue("blocked queue drains all accepted tasks: ${queue.snapshot()}",
                await(5_000) { queue.snapshot().inFlight == 0 })
            assertTrue("writer lease releases after drain", RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            assertTrue("session safety marker closes after drain; required=${RecorderStorageRecoveryGate.isRequired(prefs)} " +
                "running=${prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)} " +
                "stopRequested=${prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false)} " +
                "sessionOpen=${prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false)} " +
                "diagnostic=${RecorderStorageRecoveryGate.diagnosticCode(prefs)} " +
                "fault=${RecorderStorageFaultStore.read(prefs).cause}",
                await(3_000) { !prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false) })
            assertTrue("storage fault survives drain", RecorderStorageFaultStore.read(prefs).active)
            assertTrue("recovery gate remains fail-closed after drain", RecorderStorageRecoveryGate.isRequired(prefs))
            assertTrue("accepted events were persisted before close", queue.snapshot().persisted >= 1L)
            assertTrue("service stops after drain", await(3_000) { !AutoStartRecording.isServiceAlive(context) })
            assertEquals("drain did not create an automatic replacement queue", 1, queueFactoryCalls.get())
            assertEquals("drain did not create an automatic replacement link", 1, linkCalls.get())

            val generationBefore = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)
            // Repeated automatic starts/visibility changes and history-resume markers must not create a generation.
            prefs.edit()
                .putBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, true)
                .putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, true)
                .putBoolean(CirqaContinuousRecordingService.KEY_FULL_WANTED, true)
                .commit()
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_VISIBLE_REALTIME),
            )
            assertTrue("automatic start remains rejected while recovery gate is required",
                await(3_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_FULL_WANTED, true) &&
                        prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false) &&
                        !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true)
                })
            assertTrue("rejected automatic service starts stop themselves",
                await(3_000) { !AutoStartRecording.isServiceAlive(context) })
            assertEquals("rejected automatic starts create no link", 1, linkCalls.get())
            assertTrue("recovery gate is not cleared by automatic starts or history markers",
                RecorderStorageRecoveryGate.isRequired(prefs))
            assertEquals("recording generation is not replaced by rejected automatic starts",
                generationBefore, prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null))

            // Only a fresh explicit user start clears the gate and creates a new generation.
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START)
                    .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
            )
            val explicitStarted = await(5_000) {
                linkCalls.get() >= 2 && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)
            }
            assertTrue("explicit start creates a fresh link and running session: " +
                "linkCalls=${linkCalls.get()} running=${prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)} " +
                "gate=${RecorderStorageRecoveryGate.isRequired(prefs)} diagnostic=${RecorderStorageRecoveryGate.diagnosticCode(prefs)} " +
                "fullWanted=${prefs.getBoolean(CirqaContinuousRecordingService.KEY_FULL_WANTED, false)} " +
                "stopRequested=${prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false)} " +
                "sessionOpen=${prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false)} " +
                "generationBefore=$generationBefore generationNow=${prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)} " +
                "rejected=${rejectedReason.get()} bleAvailable=${CirqaBleSessionGate.isAvailable()} " +
                "restoreExclusive=${RestoreQuiescenceGate.isExclusive()} serviceAlive=${AutoStartRecording.isServiceAlive(context)} " +
                "queueFactoryCalls=${queueFactoryCalls.get()} replacementInFlight=${replacementQueues.lastOrNull()?.snapshot()?.inFlight ?: 0} " +
                "fault=${RecorderStorageFaultStore.read(prefs).cause}/${RecorderStorageFaultStore.read(prefs).reason}",
                explicitStarted)
            assertFalse("explicit start clears recovery gate only after fresh session started",
                RecorderStorageRecoveryGate.isRequired(prefs))
            val generationAfter = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)
            assertTrue("fresh generation must differ from failed generation",
                generationAfter != null && generationAfter != generationBefore)
            assertEquals("fresh start does not reuse failed queue", 0, queue.snapshot().inFlight)
        } finally {
            executor.releaseFirst.countDown()
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            await(3_000) { !AutoStartRecording.isServiceAlive(context) }
            queue.shutdown()
            replacementQueues.forEach { it.shutdown() }
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
            RecorderStorageRecoveryGate.beginSession(prefs, clearRecoveryGate = true)
            RecorderStorageRecoveryGate.completeCleanClose(prefs)
        }
    }

    @Test
    fun uniqueSyntheticReadingPersistsExactlyOnceInSqliteAfterBlockedDrain() {
        val executor = PausingExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 8)
        val linkStarted = CountDownLatch(1)
        val markerBpm = 179
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        CirqaContinuousRecordingService.writerQueueFactory = { queue }
        CirqaContinuousRecordingService.linkFactory = {
            FakeLink(linkStarted, emitReading = true, bpm = markerBpm)
        }
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START),
            )
            assertTrue("blocked writer starts", executor.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue("synthetic link starts", linkStarted.await(3, TimeUnit.SECONDS))
            assertTrue("session, attempt and uniquely marked reading are admitted",
                await(3_000) { queue.snapshot().inFlight >= 3 })

            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            assertTrue("stop closes admission while writer is blocked",
                await(2_000) { !queue.snapshot().accepting })
            executor.releaseFirst.countDown()
            assertTrue("accepted writes and stop drain",
                await(5_000) {
                    !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        queue.snapshot().inFlight == 0 &&
                        RestoreQuiescenceGate.awaitWritersIdle(20L)
                })

            val storedLines = events()
            assertEquals("exactly one uniquely marked synthetic reading is stored in event lines",
                1, storedLines.count { it.optString("type") == "reading" && it.optInt("bpm") == markerBpm })
            val sqliteCount = CirqaDatabase(context).use { db ->
                db.writableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM events WHERE payload_json LIKE ?",
                    arrayOf("%\"bpm\":$markerBpm%"),
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else -1 }
            }
            assertEquals("direct SQLite row count for the unique reading marker is exactly one",
                1, sqliteCount)
            val totalReadingRows = CirqaDatabase(context).use { db ->
                db.writableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM events WHERE kind = 'reading'",
                    null,
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else -1 }
            }
            assertEquals("SQLite contains exactly one reading row for this isolated run",
                1, totalReadingRows)
        } finally {
            executor.releaseFirst.countDown()
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
            await(3_000) { !AutoStartRecording.isServiceAlive(context) }
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
}
