package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableFailure
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSessionCoordinator
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import java.lang.reflect.InvocationTargetException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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

/**
 * Campaign-06 review #40 integration gap: executes the actual MainActivity history admission/retry
 * callback path (pause, BLE reservation, retry timer, owner wait timeout, destroy, recovery gate)
 * with the productive runtime coordinator and a test adapter injected only through internal seams.
 * No external model, no hardware, no production/private data.
 */
@RunWith(AndroidJUnit4::class)
class Campaign06HistoryRetryBehaviorInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val prefs get() = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
    private val schedulerLog = Collections.synchronizedList(mutableListOf<ScheduledAction>())
    private val recorderStarts = AtomicInteger(0)
    private val adapter = TestWearableAdapter()
    private var scenario: ActivityScenario<MainActivity>? = null

    private data class ScheduledAction(val delayMs: Long, val action: () -> Unit)

    private class TestWearableAdapter : WearableAdapter {
        override val id = "campaign06-history-behavior-adapter"
        val sessions = CopyOnWriteArrayList<FakeHistorySession>()
        private val profile = WearableProfile(
            id,
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        override fun supports(identity: WearableIdentity) = true
        override fun profile(identity: WearableIdentity) = profile
        override fun openSession(identity: WearableIdentity): WearableSession =
            FakeHistorySession(identity, profile).also { sessions += it }
    }

    private class FakeHistorySession(
        override val identity: WearableIdentity,
        override val profile: WearableProfile,
    ) : WearableSession {
        val boundReservations = CopyOnWriteArrayList<WearableSessionCoordinator.Reservation>()
        @Volatile var listener: WearableEventListener? = null
        @Volatile var lastReason: WearableSyncReason? = null
        val syncCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val closed = AtomicInteger(0)
        fun emit(event: WearableEvent) = requireNotNull(listener).onEvent(event)
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) = Unit
        override fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation) {
            boundReservations += reservation
        }
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            this.listener = listener
            this.lastReason = reason
            syncCalls.incrementAndGet()
            return WearableOperationHandle { cancelCalls.incrementAndGet() }
        }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity() = false
        override fun close() {
            closed.incrementAndGet()
        }
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
    }

    private fun grantPermissions() {
        val automation = instrumentation.uiAutomation
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS).forEach {
            try { automation.grantRuntimePermission(context.packageName, it) } catch (_: Exception) { }
        }
    }

    private fun await(message: String, timeoutMs: Long = 20_000L, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(25)
        }
        assertTrue(message, condition())
    }

    /** The live recorder also opens canonical sessions on the same adapter; only syncHistory marks a history session. */
    private fun historySessions(): List<FakeHistorySession> = adapter.sessions.filter { it.listener != null }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else instrumentation.runOnMainSync(block)
    }

    private fun fieldOnMain(activity: MainActivity, name: String): Any? {
        var value: Any? = null
        runOnMain {
            val field = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
            value = field.get(activity)
        }
        return value
    }

    private fun setFieldOnMain(activity: MainActivity, name: String, value: Any?) {
        runOnMain {
            val field = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
            field.set(activity, value)
        }
    }

    private fun launchActivity(): MainActivity {
        // Keep onResume's mode controller from auto-starting visible realtime before the recorder under test starts.
        prefs.edit().putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, true).commit()
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        var activity: MainActivity? = null
        launched.onActivity { activity = it }
        val current = requireNotNull(activity)
        await("MainActivity must be foregrounded") { fieldOnMain(current, "activityInForeground") == true }
        return current
    }

    private fun startRecorder() {
        instrumentation.runOnMainSync {
            ContextCompat.startForegroundService(context, Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START))
        }
        await("recorder service did not start") {
            AutoStartRecording.isServiceAlive(context) && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) &&
                recorderStarts.get() >= 1
        }
        assertEquals("the test recorder must start exactly one generation", 1, recorderStarts.get())
    }

    private fun awaitRecorderStopped(message: String) {
        await(message, 8_000L) { !AutoStartRecording.isServiceAlive(context) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun startHistory(
        activity: MainActivity,
        progress: MutableList<HistorySyncProgress>,
        onResult: (String) -> Unit,
    ) {
        setFieldOnMain(activity, "manualHistoricalSyncActive", true)
        setFieldOnMain(activity, "automaticHistoricalSyncActive", false)
        val method = MainActivity::class.java.declaredMethods.first {
            it.name == "runHistoricalDownload" && it.parameterCount == 11
        }.apply { isAccessible = true }
        instrumentation.runOnMainSync {
            try {
                method.invoke(
                    activity,
                    { update: HistorySyncProgress -> progress += update },
                    1, false, false, false, null, null, null, null, null,
                    onResult,
                )
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        }
    }

    private fun awaitScheduled(delayMs: Long, timeoutMs: Long = 10_000L): ScheduledAction {
        await("no scheduled callback with delay $delayMs; have=${schedulerLog.map { it.delayMs }}", timeoutMs) {
            schedulerLog.any { it.delayMs == delayMs }
        }
        val entry = schedulerLog.first { it.delayMs == delayMs }
        schedulerLog.remove(entry)
        return entry
    }

    private fun invokeScheduled(entry: ScheduledAction) {
        runOnMain { entry.action() }
    }

    private fun emitOnMain(session: FakeHistorySession, event: WearableEvent) {
        runOnMain { session.emit(event) }
    }

    private fun statusText(activity: MainActivity): String {
        val view = fieldOnMain(activity, "historicalSyncStatusView") as? TextView
        return view?.text?.toString().orEmpty()
    }

    private fun manualResult(
        activity: MainActivity,
        target: MutableList<String>,
    ): (String) -> Unit = { message ->
        target += message
        // Mirrors the real manual caller's terminal callback clearing its active flag.
        setFieldOnMain(activity, "manualHistoricalSyncActive", false)
    }

    private val shortRetryMessage =
        "CIRQA historical sync: terminal=failed; incompleteReason=sync-not-accepted itemListSent=false (GATT 133"
    private val longBusyMessage =
        "CIRQA historical sync: terminal=failed files=[successful=0,notSuccessful=1] pull-rejected(result=3); 3 Ablehnungen in Folge"
    private val successMessage =
        "CIRQA historical sync: runDrained=true incompleteReason=none files=[successful=1,notSuccessful=0,selected=1]"

    @Before
    fun setUp() {
        grantPermissions()
        RecorderStorageRecoveryGate.resetProcessStateForTest()
        prefs.edit().clear().commit()
        context.getSharedPreferences("historical_sync_energy_policy", Context.MODE_PRIVATE).edit().clear().commit()
        instrumentation.runOnMainSync {
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        }
        await("recorder from previous test must stop", 5_000L) { !AutoStartRecording.isServiceAlive(context) }
        schedulerLog.clear()
        recorderStarts.set(0)
        adapter.sessions.clear()
        CirqaContinuousRecordingService.linkFactory = {
            object : RecorderLink {
                override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
                override fun startContinuousAllMetrics(result: (String) -> Unit) {
                    recorderStarts.incrementAndGet()
                    result("connected")
                }
                override fun close() = Unit
            }
        }
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
        WearableAdapters.registryFactoryForTest = { WearableAdapterRegistry(listOf(adapter)) }
        MainActivity.skipBackgroundMaintenanceForTest = true
        MainActivity.handlerScheduleForTest = { delay, action ->
            schedulerLog += ScheduledAction(delay, action)
            val cancel: () -> Unit = { }
            cancel
        }
        MainActivity.historyRetrySchedulerForTest = { delay, action ->
            schedulerLog += ScheduledAction(delay, action)
        }
    }

    @After
    fun tearDown() {
        try { scenario?.close() } catch (_: Exception) { }
        scenario = null
        MainActivity.handlerScheduleForTest = null
        MainActivity.historyRetrySchedulerForTest = null
        MainActivity.skipBackgroundMaintenanceForTest = false
        WearableAdapters.registryFactoryForTest = null
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
        instrumentation.runOnMainSync {
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        }
        await("recorder must stop in teardown", 5_000L) { !AutoStartRecording.isServiceAlive(context) }
        prefs.edit().clear().commit()
        RecorderStorageRecoveryGate.resetProcessStateForTest()
    }

    @Test
    fun shortRetryKeepsPauseAndReservationThenSuccessResumesRecorder() {
        val activity = launchActivity()
        startRecorder()
        val initialStarts = recorderStarts.get()
        val progress = mutableListOf<HistorySyncProgress>()
        val results = mutableListOf<String>()
        startHistory(activity, progress, manualResult(activity, results))
        await("first history session must open after pausing the recorder") {
            historySessions().size == 1 && historySessions().first().listener != null
        }
        val first = historySessions()[0]
        val reservation = first.boundReservations.single()
        assertEquals(WearableSessionCoordinator.JobKind.MANUAL_SYNC,
            WearableSessionCoordinator.snapshot().reservedKind)
        awaitRecorderStopped("short retry setup must pause the recorder")
        assertTrue(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false))

        emitOnMain(first, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
            WearableFailure(WearableFailureKind.CONNECTION, true, shortRetryMessage)))
        val timer = awaitScheduled(8_000L)
        assertTrue("quick retry must not clear the active flag yet", results.isEmpty())
        assertEquals("quick retry must retain the BLE reservation", reservation.id,
            WearableSessionCoordinator.snapshot().reservationId)
        assertFalse("quick retry keeps the recorder paused", AutoStartRecording.isServiceAlive(context))
        assertEquals(initialStarts, recorderStarts.get())

        invokeScheduled(timer)
        await("second attempt must reuse the retained reservation and open a session") {
            historySessions().size == 2 && historySessions()[1].listener != null
        }
        val second = historySessions()[1]
        assertEquals("retry must bind the same retained reservation", reservation.id,
            second.boundReservations.single().id)
        assertEquals("retry must preserve why the request started", WearableSyncReason.MANUAL, second.lastReason)
        assertFalse("second attempt still keeps the recorder paused", AutoStartRecording.isServiceAlive(context))
        assertEquals(initialStarts, recorderStarts.get())

        emitOnMain(second, WearableEvent.SessionEnded(successMessage))
        await("terminal success must reach the caller") { results.size == 1 }
        assertEquals(successMessage, results.single())
        assertNull("terminal success must release the reservation",
            WearableSessionCoordinator.snapshot().reservationId)
        await("terminal success must restart the paused recorder") {
            AutoStartRecording.isServiceAlive(context) && recorderStarts.get() == initialStarts + 1
        }
        await("resume markers must be cleared by the restarted recorder") {
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false) &&
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
        }
    }

    @Test
    fun longRetryReleasesReservationAndNewRequestIgnoresOldTimerAndCallbacks() {
        val activity = launchActivity()
        startRecorder()
        val initialStarts = recorderStarts.get()
        val progress1 = mutableListOf<HistorySyncProgress>()
        val results1 = mutableListOf<String>()
        startHistory(activity, progress1, manualResult(activity, results1))
        await("first session") { historySessions().size == 1 && historySessions()[0].listener != null }
        val first = historySessions()[0]
        emitOnMain(first, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
            WearableFailure(WearableFailureKind.CONNECTION, true, longBusyMessage)))
        val oldTimer = awaitScheduled(HistorySyncRetryPolicy.BUSY_DELAY_MS)
        await("long retry must deliver the interim report") { results1.size == 1 }
        assertEquals(longBusyMessage, results1.single())
        await("long retry must release the reservation") {
            WearableSessionCoordinator.snapshot().reservationId == null
        }
        await("long retry must resume live recording") {
            AutoStartRecording.isServiceAlive(context) && recorderStarts.get() == initialStarts + 1
        }

        val progress2 = mutableListOf<HistorySyncProgress>()
        val results2 = mutableListOf<String>()
        startHistory(activity, progress2, manualResult(activity, results2))
        await("new request must open a fresh session") {
            historySessions().size == 2 && historySessions()[1].listener != null
        }
        val second = historySessions()[1]
        val freshReservation = second.boundReservations.single()
        assertNotEquals(first.boundReservations.single().id, freshReservation.id)
        assertEquals(freshReservation.id, WearableSessionCoordinator.snapshot().reservationId)

        // Old retry timer fires while the newer request is active: it must not reserve, bind, release or emit.
        invokeScheduled(oldTimer)
        assertEquals("stale retry timer must not open another session", 2, historySessions().size)
        assertEquals("stale retry timer must not release the newer reservation", freshReservation.id,
            WearableSessionCoordinator.snapshot().reservationId)
        assertTrue("stale retry timer must not deliver a result", results2.isEmpty())
        assertFalse("stale retry timer must not restart the new paused request", AutoStartRecording.isServiceAlive(context))

        val statusBefore = statusText(activity)
        // Late progress from the superseded generation must not touch status/progress/header of the new one.
        emitOnMain(first, WearableEvent.Progress(WearableOperation.HISTORICAL_SYNC, 1, 2,
            HistorySyncStage.CONNECTING.name))
        assertEquals("stale progress must not change status", statusBefore, statusText(activity))
        assertTrue("stale progress must not reach the old or new progress callback",
            progress1.isEmpty() && progress2.isEmpty())
        assertTrue("stale progress must not deliver a result", results2.isEmpty())
        // Duplicate terminal from the old session must be swallowed by the canonical one-shot layer.
        emitOnMain(first, WearableEvent.SessionEnded(shortRetryMessage))
        assertEquals(freshReservation.id, WearableSessionCoordinator.snapshot().reservationId)
        assertTrue(results2.isEmpty())
        assertEquals(statusBefore, statusText(activity))

        emitOnMain(second, WearableEvent.SessionEnded(successMessage))
        await("new request terminal result") { results2.size == 1 }
        assertEquals(successMessage, results2.single())
        assertNull(WearableSessionCoordinator.snapshot().reservationId)
    }

    @Test
    fun ownerWaitTimeoutKeepsForeignOwnerAndLateReleaseOrDestroyCannotResumeOldRequest() {
        val activity = launchActivity()
        startRecorder()
        val foreignOwner = Any()
        assertTrue(WearableSessionCoordinator.acquire(foreignOwner, kind = WearableSessionCoordinator.JobKind.DEVICE_STATUS))
        try {
            val progress = mutableListOf<HistorySyncProgress>()
            val results = mutableListOf<String>()
            startHistory(activity, progress, manualResult(activity, results))
            val timeout = awaitScheduled(MainActivity.HISTORY_TRANSPORT_WAIT_TIMEOUT_MS)
            assertTrue("no history session may open while a foreign owner is held",
                adapter.sessions.none { it.syncCalls.get() > 0 || it.listener != null })
            val retainedReservation = WearableSessionCoordinator.snapshot().reservationId
            assertNotNull("history must hold its own reservation while waiting", retainedReservation)
            // F1470-3 decision: a second request while the admitted request is waiting must not supersede it,
            // must not create a parallel session and must explain the existing request instead of a BLE error.
            val duplicateProgress = mutableListOf<HistorySyncProgress>()
            val duplicateResults = mutableListOf<String>()
            startHistory(activity, duplicateProgress, manualResult(activity, duplicateResults))
            assertEquals("duplicate request must receive one clear message", 1, duplicateResults.size)
            assertEquals(activity.getString(R.string.main_hist_already_requested), duplicateResults.single())
            assertFalse("no technical BLE reservation error may be shown",
                duplicateResults.single().contains("bluetooth-job-already-reserved"))
            assertEquals("existing admitted request keeps its reservation", retainedReservation,
                WearableSessionCoordinator.snapshot().reservationId)
            assertTrue("no parallel history session may start for the duplicate request",
                adapter.sessions.none { it.syncCalls.get() > 0 || it.listener != null })
            assertTrue("existing request must still be pending", results.isEmpty())
            invokeScheduled(timeout)
            await("owner timeout must terminate the request") { results.any { it.contains("bluetooth-transport-busy") } }
            assertNull("owner timeout must release only the history reservation",
                WearableSessionCoordinator.snapshot().reservationId)
            assertEquals("owner timeout must not release the foreign owner",
                WearableSessionCoordinator.JobKind.DEVICE_STATUS,
                WearableSessionCoordinator.snapshot().ownerKind)
            assertTrue("owner timeout must not open a history session",
                adapter.sessions.none { it.syncCalls.get() > 0 || it.listener != null })
            assertEquals("owner timeout delivers only the existing request result", 1, results.size)
            assertTrue("existing request terminal timeout is reported",
                results.single().contains("bluetooth-transport-busy"))
            assertTrue("owner timeout before pause leaves live recording untouched", AutoStartRecording.isServiceAlive(context))

            val resultsAfterTimeout = results.toList()
            WearableSessionCoordinator.release(foreignOwner)
            instrumentation.waitForIdleSync()
            assertEquals("late foreign release must not revive the expired request", resultsAfterTimeout, results)
            assertTrue("late foreign release must not open a history session",
                adapter.sessions.none { it.syncCalls.get() > 0 || it.listener != null })

            // Destroy during a fresh owner wait must release the pending reservation and swallow the late timeout.
            val secondOwner = Any()
            assertTrue(WearableSessionCoordinator.acquire(secondOwner, kind = WearableSessionCoordinator.JobKind.DEVICE_STATUS))
            try {
                val progress2 = mutableListOf<HistorySyncProgress>()
                val results2 = mutableListOf<String>()
                startHistory(activity, progress2, manualResult(activity, results2))
                val timeout2 = awaitScheduled(MainActivity.HISTORY_TRANSPORT_WAIT_TIMEOUT_MS)
                assertNotNull(WearableSessionCoordinator.snapshot().reservationId)
                scenario?.close()
                scenario = null
                await("destroy must release the pending history reservation") {
                    WearableSessionCoordinator.snapshot().reservationId == null
                }
                assertEquals("destroy must not release a foreign owner",
                    WearableSessionCoordinator.JobKind.DEVICE_STATUS,
                    WearableSessionCoordinator.snapshot().ownerKind)
                // onDestroy ends the pending request through its regular terminal path (persisting the report).
                await("destroy must deliver exactly one screen-closed terminal result") { results2.size == 1 }
                assertEquals("CIRQA historical sync: terminal=failed,reason=screen-closed-before-connect", results2.single())
                invokeScheduled(timeout2)
                instrumentation.waitForIdleSync()
                assertEquals("late timeout after destroy must not deliver another result", 1, results2.size)
                assertTrue("late timeout after destroy must not open a history session",
                    adapter.sessions.none { it.syncCalls.get() > 0 || it.listener != null })
            } finally {
                WearableSessionCoordinator.release(secondOwner)
            }
        } finally {
            if (WearableSessionCoordinator.snapshot().ownerKind == WearableSessionCoordinator.JobKind.DEVICE_STATUS) {
                WearableSessionCoordinator.release(foreignOwner)
            }
        }
    }

    @Test
    fun recoveryGateBlocksHistoryResumeAndExplicitUserStopStaysFailClosed() {
        val activity = launchActivity()
        startRecorder()
        val initialStarts = recorderStarts.get()
        val progress = mutableListOf<HistorySyncProgress>()
        val results = mutableListOf<String>()
        startHistory(activity, progress, manualResult(activity, results))
        await("history session must open after recorder pause") {
            historySessions().size == 1 && historySessions()[0].listener != null
        }
        awaitRecorderStopped("history must have paused the recorder before the gate is set")
        assertTrue("recovery gate fixture must commit", RecorderStorageRecoveryGate.require(prefs))
        assertTrue("recovery gate must be required before terminal result",
            RecorderStorageRecoveryGate.isRequired(prefs))
        emitOnMain(historySessions()[0], WearableEvent.SessionEnded(successMessage))
        await("terminal result must still be delivered") { results.size == 1 }
        assertNull(WearableSessionCoordinator.snapshot().reservationId)
        instrumentation.waitForIdleSync()
        assertFalse("recovery gate must block restarting the recorder after history",
            AutoStartRecording.isServiceAlive(context))
        assertEquals("recovery gate must not start a new recorder generation", initialStarts, recorderStarts.get())
        assertTrue("recovery gate must stay required after the blocked resume",
            RecorderStorageRecoveryGate.isRequired(prefs))
        await("resume markers must be cleared fail-closed by the blocked restart") {
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false) &&
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
        }
        assertFalse("blocked restart must still not revive the recorder",
            AutoStartRecording.isServiceAlive(context))
        assertEquals("blocked restart must not create a recorder generation", initialStarts, recorderStarts.get())
        assertTrue("recovery gate must remain required after the blocked restart",
            RecorderStorageRecoveryGate.isRequired(prefs))
        assertFalse("explicit user stop blocks automatic resume",
            AutoStartRecording.shouldResume(
                enabled = true, interruptedFull = true, userStopped = true, resumeAfterSync = false,
                restoreExclusive = false, permissionsGranted = true, bluetoothOn = true, serviceAlive = false,
                storageRecoveryRequired = true,
            ))
    }
}
