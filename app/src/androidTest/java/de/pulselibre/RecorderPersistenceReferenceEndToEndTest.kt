package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject

/**
 * AP17.9 end-to-end tests over the real recorder queue, CirqaLocalLog, CirqaDatabaseEventLineStore/CirqaDatabase
 * (isolated synthetic SQLite files) and the shared read-only DiagnosticsCollector worker.
 */
@RunWith(AndroidJUnit4::class)
class RecorderPersistenceReferenceEndToEndTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private val tracker = RecorderPersistenceReferenceTracker
    private val roots = mutableListOf<File>()
    private val cleanups = mutableListOf<() -> Unit>()

    @Before fun setUp() {
        tracker.resetForTest()
    }

    @After fun tearDown() {
        cleanups.asReversed().forEach { try { it() } catch (_: Throwable) { } }
        cleanups.clear()
        tracker.resetForTest()
        roots.forEach { try { it.deleteRecursively() } catch (_: Throwable) { } }
        roots.clear()
    }

    private fun isolatedContext(tag: String): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "ap17-ref-$tag-").toFile()
        roots += root
        return IsolatedContext(base, root)
    }

    private fun newStore(context: Context): CirqaDatabaseEventLineStore {
        val phases = RecorderWritePhaseTracker()
        val store = CirqaDatabaseEventLineStore(context, phases)
        cleanups += { try { store.close() } catch (_: Throwable) { } }
        return store
    }

    private fun await(timeoutMs: Long = 5_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            Thread.sleep(5)
        }
        return predicate()
    }

    private fun submitRecorderTask(
        queue: BoundedLiveWriteQueue,
        log: CirqaLocalLog,
        generation: String,
        kind: String,
        action: (() -> Boolean)? = null,
    ): Long? {
        // Match the service: disabled diagnostics and a full reference table must never skip the real task.
        val ref = if (tracker.isEnabled) tracker.beginTask(generation, kind) else null
        val result = queue.submit(onComplete = { completion ->
            if (ref != null) tracker.completeTask(ref, completion, log.lastFailureCode)
        }) {
            queue.beginStoreCall()
            try {
                val persisted = tracker.withTaskReference(ref) {
                    if (ref != null) tracker.markWriting(ref)
                    action?.invoke() ?: if (kind == "reading") {
                        log.append("reading", mapOf("bpm" to 71, "resting_bpm" to 60))
                    } else {
                        log.append("event", mapOf("step" to "synthetic"))
                    }
                }
                if (persisted) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
            } finally {
                queue.endStoreCall()
            }
        }
        if (ref != null) {
            if (result.accepted) {
                tracker.markAdmitted(ref)
            } else if (!result.completionReported) {
                tracker.markAdmissionRejected(
                    ref,
                    result.admissionRejection?.name ?: if (result.executorRejected) "EXECUTOR_REJECTED" else "REJECTED",
                )
            }
        }
        return ref
    }

    private fun viewOf(id: Long) = tracker.views().firstOrNull { it.referenceId == id }

    private fun countRows(context: Context): Int =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM events", null).use { rows ->
                assertTrue(rows.moveToFirst())
                rows.getInt(0)
            }
        }

    private class ServiceReadingLink(private val readings: List<Int>) : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
        val started = CountDownLatch(1)
        var continuous = false
        var watch = false
        var visibleRealtime = false

        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            continuous = true
            result("ML-Test: Verbinde")
            started.countDown()
            readings.forEach { bpm -> onReading?.invoke(6, GarminRealtime.Reading.HeartRate(bpm, null)) }
        }

        override fun startActivityWatcher(result: (String) -> Unit) {
            watch = true
            result("ML-Test: Verbinde")
            started.countDown()
        }

        override fun startVisibleRealtime(result: (String) -> Unit) {
            visibleRealtime = true
            result("ML-Test: Verbinde")
            started.countDown()
        }

        override fun close() = Unit
    }

    private fun recorderPrefs(context: Context) =
        context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)

    private fun resetServiceFixture(context: Context) {
        val prefs = recorderPrefs(context)
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.recorderLineStoreObserverForTest = null
        CirqaContinuousRecordingService.recorderStoreFactoryForTest = null
        CirqaContinuousRecordingService.storageFaultPostedForTest = null
        CirqaContinuousRecordingService.startRejectedForTest = null
        context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
        await(4_000L) { !AutoStartRecording.isServiceAlive(context) }
        RecorderStorageRecoveryGate.resetProcessStateForTest()
        RecorderStorageRecoveryGate.beginSession(prefs, clearRecoveryGate = true)
        RecorderStorageRecoveryGate.completeCleanClose(prefs)
        prefs.edit().clear().commit()
        context.getSharedPreferences(RecorderLiveQueueDiagnosticsStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
    }

    private fun stopRecorderService(context: Context) {
        context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        assertTrue("recorder stop must drain and release lease", await(8_000L) {
            !recorderPrefs(context).getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                RestoreQuiescenceGate.awaitWritersIdle(50L)
        })
    }

    private fun grantRecorderPermissions() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS).forEach {
            try { automation.grantRuntimePermission(
                ApplicationProvider.getApplicationContext<Context>().packageName, it,
            ) } catch (_: Exception) { }
        }
    }

    @Test fun serviceLifecycleWiresRegularTaskReferencesThroughConfirmationGenerationDrainAndLoss() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = recorderPrefs(context)
        grantRecorderPermissions()
        RecorderPersistenceReferenceTracker.resetForTest()
        resetServiceFixture(context)
        val link = ServiceReadingLink(listOf(77))
        CirqaContinuousRecordingService.linkFactory = { link }
        try {
            RecorderPersistenceReferenceTracker.enable()
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue("service starts synthetic reading link", link.started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("regular recorder reading task becomes CONFIRMED",
                await(6_000L) { RecorderPersistenceReferenceTracker.views().any {
                    it.kindLabel == "reading" && it.state == RecorderPersistenceReferenceState.CONFIRMED &&
                        it.hasValidReference
                } })
            val readingView = RecorderPersistenceReferenceTracker.views().first {
                it.kindLabel == "reading" && it.state == RecorderPersistenceReferenceState.CONFIRMED
            }
            assertTrue(readingView.hasValidReference)
            assertEquals("confirmed", readingView.reasonCode)
            val found = DiagnosticsCollector.lookupRecorderPersistenceReference(context, readingView.referenceId)
            assertEquals(EventPersistenceStatus.FOUND, found.status)
            assertEquals(RecorderPersistenceReferenceState.CONFIRMED,
                RecorderPersistenceReferenceTracker.views().first { it.referenceId == readingView.referenceId }.state)
            val readingRows = CirqaDatabase(context).use { db ->
                db.writableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM events WHERE kind = 'reading' AND payload_json LIKE ?",
                    arrayOf("%\"bpm\":77%"),
                ).use { rows -> assertTrue(rows.moveToFirst()); rows.getInt(0) }
            }
            assertEquals("service wiring persists exactly one regular reading row", 1, readingRows)
            // Event references (session_start, attempt_start, ...) follow the same confirmation/FOUND contract.
            val eventRefs = RecorderPersistenceReferenceTracker.views().filter {
                it.kindLabel == "event" && it.state == RecorderPersistenceReferenceState.CONFIRMED
            }
            assertTrue("service create/write tasks also create confirmed references", eventRefs.isNotEmpty())
            eventRefs.take(2).forEach { view ->
                assertTrue(view.hasValidReference)
                assertEquals(EventPersistenceStatus.FOUND,
                    DiagnosticsCollector.lookupRecorderPersistenceReference(context, view.referenceId).status)
            }
            val resolvedKey = requireNotNull(
                RecorderPersistenceReferenceTracker.resolveReference(readingView.referenceId).lineSha256,
            )
            assertFalse("UI-safe view never contains internal hash",
                readingView.toString().contains(resolvedKey))
            assertFalse("lookup format never contains internal hash",
                EventPersistenceDiagnosticsFormat.text(found).contains(resolvedKey))

            // Generation change (FULL -> ACTIVITY_WATCH): confirmed old reference stays bound to its own row.
            val firstGeneration = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)
            context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH))
            assertTrue("mode change creates new generation", await(6_000L) {
                prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) &&
                    prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null) != firstGeneration
            })
            val afterSwitch = RecorderPersistenceReferenceTracker.views()
                .first { it.referenceId == readingView.referenceId }
            assertEquals(RecorderPersistenceReferenceState.CONFIRMED, afterSwitch.state)
            assertTrue(afterSwitch.hasValidReference)
            assertEquals(EventPersistenceStatus.FOUND,
                DiagnosticsCollector.lookupRecorderPersistenceReference(context, readingView.referenceId).status)

            // STOP/drain completes accepted tasks and leaves no unresolved pending references.
            stopRecorderService(context)
            val afterStop = RecorderPersistenceReferenceTracker.views()
            assertTrue("all references terminal after stop/drain", afterStop.none {
                it.state == RecorderPersistenceReferenceState.SELECTED ||
                    it.state == RecorderPersistenceReferenceState.ADMITTED ||
                    it.state == RecorderPersistenceReferenceState.WRITING
            })
            assertEquals(RecorderPersistenceReferenceState.CONFIRMED,
                afterStop.first { it.referenceId == readingView.referenceId }.state)
            assertEquals(EventPersistenceStatus.FOUND,
                DiagnosticsCollector.lookupRecorderPersistenceReference(context, readingView.referenceId).status)

            // Volatile process/reference loss is modeled by the tracker's disable/enable reset (no real process kill).
            RecorderPersistenceReferenceTracker.disable()
            val disabledLookup = DiagnosticsCollector.lookupRecorderPersistenceReference(context, readingView.referenceId)
            assertEquals(EventPersistenceStatus.UNKNOWN, disabledLookup.status)
            assertEquals("diagnostics_disabled", disabledLookup.reasonCode)
            RecorderPersistenceReferenceTracker.enable()
            val lostLookup = DiagnosticsCollector.lookupRecorderPersistenceReference(context, readingView.referenceId)
            assertEquals(EventPersistenceStatus.UNKNOWN, lostLookup.status)
            assertEquals("reference_missing", lostLookup.reasonCode)
            assertTrue(RecorderPersistenceReferenceTracker.views().isEmpty())
        } finally {
            CirqaContinuousRecordingService.linkFactory = null
            RecorderPersistenceReferenceTracker.resetForTest()
            stopRecorderService(context)
            resetServiceFixture(context)
        }
    }

    private fun assertServiceReferenceFailure(run: (Context) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        grantRecorderPermissions()
        RecorderPersistenceReferenceTracker.resetForTest()
        resetServiceFixture(context)
        try {
            run(context)
        } finally {
            CirqaContinuousRecordingService.linkFactory = null
            CirqaContinuousRecordingService.logFactory = null
            RecorderPersistenceReferenceTracker.resetForTest()
            context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
            await(4_000L) { !AutoStartRecording.isServiceAlive(context) }
            resetServiceFixture(context)
        }
    }

    @Test fun serviceInsertFailureAndDuplicateCreateNoValidReferenceAndTriggerExpectedSafetyStop() {
        // (a) Insert failure: only reading writes return false, all other control writes succeed.
        assertServiceReferenceFailure({ context ->
            RecorderPersistenceReferenceTracker.enable()
            val link = ServiceReadingLink(listOf(89))
            CirqaContinuousRecordingService.linkFactory = { link }
            CirqaContinuousRecordingService.logFactory = {
                CirqaLocalLog(CirqaEventLineStore { line ->
                    JSONObject(line).optString("type") != "reading"
                })
            }
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue(link.started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("failed reading reference is FAILED", await(6_000L) {
                RecorderPersistenceReferenceTracker.views().any {
                    it.kindLabel == "reading" && it.state == RecorderPersistenceReferenceState.FAILED &&
                        !it.hasValidReference
                }
            })
            val failed = RecorderPersistenceReferenceTracker.views().first { it.kindLabel == "reading" }
            assertEquals(RecorderPersistenceReferenceState.FAILED, failed.state)
            assertEquals("store_returned_false", failed.reasonCode)
            assertFalse(failed.hasValidReference)
            assertEquals(EventPersistenceStatus.UNKNOWN,
                DiagnosticsCollector.lookupRecorderPersistenceReference(context, failed.referenceId).status)
            val prefs = recorderPrefs(context)
            assertTrue("failed reading write triggers expected safety stop", await(6_000L) {
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                    RecorderStorageRecoveryGate.isRequired(prefs)
            })
            assertTrue("failed reference never becomes a persisted reading row",
                CirqaDatabase(context).use { it.readingLines().isEmpty() })
        })

        // (b) Exact duplicate line with unchanged BOOLEAN semantics: first CONFIRMED/FOUND, duplicate FAILED/UNKNOWN.
        assertServiceReferenceFailure({ context ->
            RecorderPersistenceReferenceTracker.enable()
            val fixedReading = """{"schema":1,"type":"reading","received_at_utc":"2027-01-01T12:00:00Z","service":6,"bpm":88}"""
            val link = ServiceReadingLink(listOf(88, 88))
            CirqaContinuousRecordingService.linkFactory = { link }
            CirqaContinuousRecordingService.logFactory = {
                CirqaLocalLog(
                    CirqaEventLineStore { line -> CirqaDatabase(context).use { db -> db.insertLine(line) } },
                    lineBuilder = { type, fields ->
                        if (type == "reading") fixedReading else {
                            val item = JSONObject()
                                .put("schema", 1)
                                .put("received_at_utc", java.time.Instant.now().toString())
                                .put("type", type)
                            for ((key, value) in fields) item.put(key, value ?: JSONObject.NULL)
                            item.toString()
                        }
                    },
                )
            }
            ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java)
                    .setAction(CirqaContinuousRecordingService.ACTION_START))
            assertTrue(link.started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("one reading confirmed and duplicate failed", await(6_000L) {
                val readings = RecorderPersistenceReferenceTracker.views().filter { it.kindLabel == "reading" }
                readings.any { it.state == RecorderPersistenceReferenceState.CONFIRMED && it.hasValidReference } &&
                    readings.any { it.state == RecorderPersistenceReferenceState.FAILED && !it.hasValidReference }
            })
            val readings = RecorderPersistenceReferenceTracker.views().filter { it.kindLabel == "reading" }
            val confirmed = readings.first { it.state == RecorderPersistenceReferenceState.CONFIRMED }
            val duplicate = readings.first { it.state == RecorderPersistenceReferenceState.FAILED }
            assertEquals("confirmed", confirmed.reasonCode)
            assertEquals("store_returned_false", duplicate.reasonCode)
            assertTrue("duplicate failure triggers expected safety stop after drain",
                await(6_000L) {
                    !recorderPrefs(context).getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, true) &&
                        RecorderStorageRecoveryGate.isRequired(recorderPrefs(context)) &&
                        !AutoStartRecording.isServiceAlive(context) &&
                        RestoreQuiescenceGate.awaitWritersIdle(50L)
                })
            assertEquals(EventPersistenceStatus.FOUND,
                DiagnosticsCollector.lookupRecorderPersistenceReference(context, confirmed.referenceId).status)
            assertEquals(EventPersistenceStatus.UNKNOWN,
                DiagnosticsCollector.lookupRecorderPersistenceReference(context, duplicate.referenceId).status)
            assertEquals("duplicate leaves exactly one SQLite row", 1,
                CirqaDatabase(context).use { db -> db.readingLines().size })
        })
    }

    @Test fun successfulRecorderTaskGetsValidReferenceOnlyAfterCompletionAndLookupFindsExactRow() {
        val context = isolatedContext("success")
        val store = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val log = CirqaLocalLog(store, phases)
        val queue = BoundedLiveWriteQueue(capacity = 8)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-success")
        val ref = requireNotNull(submitRecorderTask(queue, log, "gen-success", "reading"))
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        val view = requireNotNull(viewOf(ref))
        assertEquals(RecorderPersistenceReferenceState.CONFIRMED, view.state)
        assertTrue(view.hasValidReference)
        val resolvedKey = requireNotNull(tracker.resolveReference(ref).lineSha256)
        val result = DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref)
        assertEquals(EventPersistenceStatus.FOUND, result.status)
        assertEquals("matched", result.reasonCode)
        assertEquals(1, countRows(context))
        SQLiteDatabase.openDatabase(DatabaseFiles.sqliteFile(context).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM events WHERE line_sha256 = ?", arrayOf(resolvedKey)).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(1, rows.getInt(0))
            }
        }
        // Privacy: neither the UI projection nor the formatted result contains the internal hash.
        assertFalse(view.toString().contains(resolvedKey))
        assertFalse(EventPersistenceDiagnosticsFormat.text(result).contains(resolvedKey))
        assertEquals(EventPersistenceStatus.FOUND, viewOf(ref)?.lastLookup?.status)
        assertFalse(viewOf(ref).toString().contains(resolvedKey))
    }

    @Test fun admissionRejectionAndClosedQueueNeverCreateValidReference() {
        val context = isolatedContext("rejection")
        val store = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val log = CirqaLocalLog(store, phases)
        val queue = BoundedLiveWriteQueue(capacity = 1)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-reject")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = queue.submit {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            LiveWriteOutcome.PERSISTED
        }
        assertTrue(blocker.accepted)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val rejectedRef = requireNotNull(tracker.beginTask("gen-reject", "reading"))
        val rejectedResult = queue.submit {
            log.append("reading", mapOf("bpm" to 75))
            LiveWriteOutcome.PERSISTED
        }
        assertFalse(rejectedResult.accepted)
        assertFalse(rejectedResult.completionReported)
        tracker.markAdmissionRejected(rejectedRef, rejectedResult.admissionRejection?.name ?: "REJECTED")
        release.countDown()
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        val rejectedView = requireNotNull(viewOf(rejectedRef))
        assertEquals(RecorderPersistenceReferenceState.REJECTED, rejectedView.state)
        assertFalse(rejectedView.hasValidReference)
        val lookup = DiagnosticsCollector.lookupRecorderPersistenceReference(context, rejectedRef)
        assertEquals(EventPersistenceStatus.UNKNOWN, lookup.status)
        assertEquals("reference_not_confirmed", lookup.reasonCode)
        assertEquals(0, countRows(context))

        val closedRef = requireNotNull(tracker.beginTask("gen-reject", "reading"))
        val closedResult = queue.submit { LiveWriteOutcome.PERSISTED }
        assertFalse(closedResult.accepted)
        tracker.markAdmissionRejected(closedRef, closedResult.admissionRejection?.name ?: "REJECTED")
        assertEquals(RecorderPersistenceReferenceState.REJECTED, viewOf(closedRef)?.state)
        assertFalse(viewOf(closedRef)?.hasValidReference ?: true)
    }

    @Test fun failedInsertAndDuplicateUnderUnchangedBooleanSemanticsNeverGetNewValidReference() {
        val context = isolatedContext("duplicate")
        val store = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val queue = BoundedLiveWriteQueue(capacity = 4)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-duplicate")

        // Insert failure: existing Boolean false outcome, no valid reference.
        val failedStore = CirqaEventLineStore { false }
        val failedLog = CirqaLocalLog(failedStore, phases)
        val failedRef = requireNotNull(submitRecorderTask(queue, failedLog, "gen-duplicate", "reading"))
        assertTrue(await { viewOf(failedRef)?.state != RecorderPersistenceReferenceState.SELECTED &&
            viewOf(failedRef)?.state != RecorderPersistenceReferenceState.ADMITTED &&
            viewOf(failedRef)?.state != RecorderPersistenceReferenceState.WRITING })
        assertEquals(RecorderPersistenceReferenceState.FAILED, viewOf(failedRef)?.state)
        assertFalse(viewOf(failedRef)?.hasValidReference ?: true)
        assertEquals(EventPersistenceStatus.UNKNOWN,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, failedRef).status)

        // Exact duplicate line: INSERT OR IGNORE result remains false (NOT_PERSISTED), no new success reference.
        val fixedLine = """{"schema":1,"type":"reading","received_at_utc":"2027-01-01T12:00:00Z","service":6,"bpm":70}"""
        assertTrue(store.appendLine(fixedLine))
        val duplicateLog = CirqaLocalLog(store, lineBuilder = { _, _ -> fixedLine })
        val duplicateRef = requireNotNull(submitRecorderTask(queue, duplicateLog, "gen-duplicate", "reading"))
        assertTrue(await { viewOf(duplicateRef)?.state == RecorderPersistenceReferenceState.FAILED })
        val duplicateView = requireNotNull(viewOf(duplicateRef))
        assertEquals(RecorderPersistenceReferenceState.FAILED, duplicateView.state)
        assertEquals("store_returned_false", duplicateView.reasonCode)
        assertFalse(duplicateView.hasValidReference)
        assertEquals(EventPersistenceStatus.UNKNOWN,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, duplicateRef).status)
        assertEquals("duplicate must not create a second row", 1, countRows(context))
    }

    @Test fun sqliteBusyRetrySucceedsOnceAndCreatesExactlyOneReference() {
        val context = isolatedContext("retry")
        val realStore = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val calls = AtomicInteger(0)
        val attempts = AtomicReference(0)
        val busyRetries = AtomicReference(0)
        val retryingStore = CirqaEventLineStore { line ->
            if (calls.getAndIncrement() == 0) throw SQLiteDatabaseLockedException("synthetic busy")
            realStore.appendLine(line)
        }
        val log = CirqaLocalLog(retryingStore, phases)
        log.onAppendMetrics = { metrics ->
            attempts.set(metrics.sqliteAttempts)
            busyRetries.set(metrics.busyRetries)
        }
        val queue = BoundedLiveWriteQueue(capacity = 4)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-retry")
        val ref = requireNotNull(submitRecorderTask(queue, log, "gen-retry", "reading"))
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue("retry task must drain after 250ms backoff", drained.await(5, TimeUnit.SECONDS))
        val view = requireNotNull(viewOf(ref))
        assertEquals(RecorderPersistenceReferenceState.CONFIRMED, view.state)
        assertTrue(view.hasValidReference)
        assertEquals(2, attempts.get())
        assertEquals(1, busyRetries.get())
        assertEquals(EventPersistenceStatus.FOUND,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref).status)
        assertEquals(1, countRows(context))
    }

    @Test fun runningTaskIsUnknownUntilCompletionAndConcurrentTasksGetUniqueReferences() {
        val context = isolatedContext("running")
        val realStore = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waitingStore = CirqaEventLineStore { line ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            realStore.appendLine(line)
        }
        val waitingLog = CirqaLocalLog(waitingStore, phases)
        val queue = BoundedLiveWriteQueue(capacity = 8)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-running")
        val ref = requireNotNull(submitRecorderTask(queue, waitingLog, "gen-running", "reading"))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(await { viewOf(ref)?.state == RecorderPersistenceReferenceState.WRITING })
        val runningView = requireNotNull(viewOf(ref))
        assertFalse(runningView.hasValidReference)
        val injectedCalls = AtomicInteger(0)
        val unknown = DiagnosticsCollector.lookupRecorderPersistenceReference(
            context, ref, read = EventPersistenceReadPort { _, _ ->
                injectedCalls.incrementAndGet()
                EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
            },
        )
        assertEquals(EventPersistenceStatus.UNKNOWN, unknown.status)
        assertEquals("reference_not_confirmed", unknown.reasonCode)
        assertEquals("pending task must not reach SQLite lookup", 0, injectedCalls.get())
        release.countDown()
        assertTrue(await { viewOf(ref)?.state == RecorderPersistenceReferenceState.CONFIRMED })
        assertEquals(EventPersistenceStatus.FOUND,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref).status)

        // Concurrent/ordered queue tasks with similar synthetic values remain distinct; finish all then drain.
        val log = CirqaLocalLog(realStore, phases)
        val refs = (1..4).map { index ->
            requireNotNull(submitRecorderTask(queue, log, "gen-running", "reading") {
                log.append("reading", mapOf("bpm" to 71, "resting_bpm" to 60, "n" to index))
            })
        }
        assertEquals(4, refs.distinct().size)
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        refs.forEach { id ->
            assertEquals(RecorderPersistenceReferenceState.CONFIRMED, viewOf(id)?.state)
            assertTrue(viewOf(id)?.hasValidReference == true)
            assertEquals(EventPersistenceStatus.FOUND,
                DiagnosticsCollector.lookupRecorderPersistenceReference(context, id).status)
        }
        assertEquals(5, countRows(context))
    }

    @Test fun generationChangeExpiresPendingReferenceAndLateCallbackCannotOverwriteNewGeneration() {
        val context = isolatedContext("generation")
        val realStore = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waitingStore = CirqaEventLineStore { line ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            realStore.appendLine(line)
        }
        val waitingLog = CirqaLocalLog(waitingStore, phases)
        val queue = BoundedLiveWriteQueue(capacity = 4)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-old")
        val oldRef = requireNotNull(submitRecorderTask(queue, waitingLog, "gen-old", "reading"))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        tracker.onGenerationStarted("gen-new")
        assertEquals(RecorderPersistenceReferenceState.EXPIRED, viewOf(oldRef)?.state)
        assertEquals("generation_changed", viewOf(oldRef)?.reasonCode)
        release.countDown()
        assertTrue(await { viewOf(oldRef)?.state == RecorderPersistenceReferenceState.EXPIRED })
        val oldLookup = DiagnosticsCollector.lookupRecorderPersistenceReference(context, oldRef)
        assertEquals(EventPersistenceStatus.UNKNOWN, oldLookup.status)
        assertEquals("generation_changed", oldLookup.reasonCode)
        // Real old row may have been inserted, but the expired reference stays UNKNOWN and never becomes valid.
        val log = CirqaLocalLog(realStore, phases)
        val newRef = requireNotNull(submitRecorderTask(queue, log, "gen-new", "reading"))
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        assertEquals(RecorderPersistenceReferenceState.CONFIRMED, viewOf(newRef)?.state)
        assertEquals(EventPersistenceStatus.FOUND,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, newRef).status)
        assertEquals(EventPersistenceStatus.UNKNOWN,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, oldRef).status)
        assertFalse(viewOf(oldRef)?.hasValidReference ?: true)
    }

    @Test fun stopAndDrainCompletesAcceptedTasksWhileClosedQueueRejectsNewTaskWithoutReference() {
        val context = isolatedContext("drain")
        val store = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val log = CirqaLocalLog(store, phases)
        val queue = BoundedLiveWriteQueue(capacity = 4)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-drain")
        val refs = (1..3).map {
            requireNotNull(submitRecorderTask(queue, log, "gen-drain", "reading") {
                log.append("reading", mapOf("bpm" to 70 + it))
            })
        }
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue("stop/drain must finish accepted tasks", drained.await(5, TimeUnit.SECONDS))
        refs.forEach { id ->
            assertEquals(RecorderPersistenceReferenceState.CONFIRMED, viewOf(id)?.state)
            assertEquals(EventPersistenceStatus.FOUND,
                DiagnosticsCollector.lookupRecorderPersistenceReference(context, id).status)
        }
        assertEquals(3, countRows(context))
        val rejected = requireNotNull(tracker.beginTask("gen-drain", "reading"))
        val result = queue.submit { LiveWriteOutcome.PERSISTED }
        assertFalse(result.accepted)
        tracker.markAdmissionRejected(rejected, result.admissionRejection?.name ?: "REJECTED")
        assertEquals(RecorderPersistenceReferenceState.REJECTED, viewOf(rejected)?.state)
        assertFalse(viewOf(rejected)?.hasValidReference ?: true)
        assertEquals(EventPersistenceStatus.UNKNOWN,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, rejected).status)
        assertEquals("rejected task after close adds no row", 3, countRows(context))
    }

    @Test fun independentLookupUsesSharedWorkerTimeoutBusyAndRecovers() {
        val context = isolatedContext("timeout-busy")
        val store = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val log = CirqaLocalLog(store, phases)
        val queue = BoundedLiveWriteQueue(capacity = 4)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-worker")
        val ref = requireNotNull(submitRecorderTask(queue, log, "gen-worker", "reading"))
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        assertEquals(EventPersistenceStatus.FOUND,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref).status)

        // Writer gate held: lookup must be BUSY, never NOT_FOUND.
        val gateEntered = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val holderFailure = AtomicReference<Throwable?>(null)
        val holder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
                    gateEntered.countDown()
                    releaseGate.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                holderFailure.set(t)
            }
        }, "ap17-ref-gate-holder")
        holder.start()
        try {
            assertTrue(gateEntered.await(2, TimeUnit.SECONDS))
            val busy = DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref)
            assertEquals(EventPersistenceStatus.BUSY, busy.status)
            assertEquals("writer_active", busy.reasonCode)
        } finally {
            releaseGate.countDown()
            holder.join(5_000)
        }
        assertNull(holderFailure.get())
        assertEquals(EventPersistenceStatus.FOUND,
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref).status)

        // Timeout through shared worker: reference lookup reports TIMEOUT, worker stays busy until real task end.
        val releaseRead = CountDownLatch(1)
        val enteredRead = CountDownLatch(1)
        val finishedRead = CountDownLatch(1)
        val blockingPort = EventPersistenceReadPort { _, _ ->
            enteredRead.countDown()
            try {
                releaseRead.await(10, TimeUnit.SECONDS)
            } finally {
                finishedRead.countDown()
            }
            EventPersistenceResult(EventPersistenceStatus.FOUND, "injected")
        }
        try {
            val timedOut = DiagnosticsCollector.lookupRecorderPersistenceReference(
                context, ref, timeoutMs = 120L, read = blockingPort,
            )
            assertEquals(EventPersistenceStatus.TIMEOUT, timedOut.status)
            assertTrue(enteredRead.await(1, TimeUnit.SECONDS))
            assertEquals(EventPersistenceStatus.TIMEOUT, viewOf(ref)?.lastLookup?.status)
            val busyWorker = DiagnosticsCollector.lookupRecorderPersistenceReference(
                context, ref, timeoutMs = 120L, read = blockingPort,
            )
            assertEquals(EventPersistenceStatus.BUSY, busyWorker.status)
            assertEquals("previous_read_active", busyWorker.reasonCode)
        } finally {
            releaseRead.countDown()
            assertTrue(finishedRead.await(5, TimeUnit.SECONDS))
        }
        assertTrue("worker recovers after real task ends", await {
            DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref).status == EventPersistenceStatus.FOUND
        })
    }

    @Test fun viewsAndDiagnosticExportNeverContainInternalHash() {
        val context = isolatedContext("privacy")
        val store = newStore(context)
        val phases = RecorderWritePhaseTracker()
        val log = CirqaLocalLog(store, phases)
        val queue = BoundedLiveWriteQueue(capacity = 4)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        tracker.enable()
        tracker.onGenerationStarted("gen-privacy")
        val ref = requireNotNull(submitRecorderTask(queue, log, "gen-privacy", "reading"))
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        val key = requireNotNull(tracker.resolveReference(ref).lineSha256)
        val result = DiagnosticsCollector.lookupRecorderPersistenceReference(context, ref)
        assertEquals(EventPersistenceStatus.FOUND, result.status)
        assertFalse(tracker.views().toString().contains(key))
        assertFalse(EventPersistenceDiagnosticsFormat.text(result).contains(key))
        val snapshot = DiagnosticsCollector.collect(context, nowMs = System.currentTimeMillis(), databaseReadTimeoutMs = 1_500L)
        val exported = DiagnosticsFormat.exportPackage(snapshot, "01.01.2027 12:00")
        assertFalse("diagnostic export must not contain the internal line hash", exported.contains(key))
    }


    private data class LoadRound(
        val wallMs: Long,
        val maxExecutionMs: Long,
        val maxStoreCallMs: Long,
        val maxGateWaitMs: Long,
        val totalGateWaitMs: Long,
        val tasks: Int,
    )

    private fun measureWriterRound(withTracker: Boolean, tag: String, tasks: Int = 16): LoadRound {
        tracker.resetForTest()
        val context = isolatedContext(tag)
        val phases = RecorderWritePhaseTracker()
        val store = newStore(context)
        val log = CirqaLocalLog(store, phases)
        val queue = BoundedLiveWriteQueue(capacity = 64)
        cleanups += { try { queue.shutdown() } catch (_: Throwable) { } }
        if (withTracker) {
            tracker.enable()
            tracker.onGenerationStarted("gen-$tag")
        }
        val startedNs = System.nanoTime()
        val refs = (1..tasks).map { index ->
            submitRecorderTask(queue, log, "gen-$tag", "reading") {
                log.append("reading", mapOf("bpm" to 70, "resting_bpm" to 60, "seq" to index))
            }
        }
        val drained = CountDownLatch(1)
        queue.shutdown { drained.countDown() }
        assertTrue("load round $tag must drain", drained.await(10, TimeUnit.SECONDS))
        val wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        val queueSnapshot = queue.snapshot()
        val phaseSnapshot = phases.snapshot()
        val gate = phaseSnapshot.durations[RecorderWritePhase.WRITE_GATE_WAIT]
        if (withTracker) {
            assertTrue(refs.all { it != null })
            assertTrue(tracker.views().count { it.state == RecorderPersistenceReferenceState.CONFIRMED } > 0)
        }
        return LoadRound(
            wallMs = wallMs,
            maxExecutionMs = queueSnapshot.maxExecutionMs,
            maxStoreCallMs = queueSnapshot.maxStoreCallMs,
            maxGateWaitMs = gate?.maxMs ?: 0L,
            totalGateWaitMs = gate?.totalMs ?: 0L,
            tasks = tasks,
        )
    }

    @Test fun enabledTrackerAddsOnlySmallBoundedWriterAndGateOverhead() {
        val disabled = measureWriterRound(withTracker = false, tag = "overhead-off")
        val enabled = measureWriterRound(withTracker = true, tag = "overhead-on")
        val disabledMean = disabled.wallMs.toDouble() / disabled.tasks
        val enabledMean = enabled.wallMs.toDouble() / enabled.tasks
        println(
            "AP17_RECORDER_REFERENCE_OVERHEAD disabled_wall_ms=${disabled.wallMs} enabled_wall_ms=${enabled.wallMs} " +
                "tasks=${disabled.tasks} disabled_mean_ms=${"%.3f".format(java.util.Locale.ROOT, disabledMean)} " +
                "enabled_mean_ms=${"%.3f".format(java.util.Locale.ROOT, enabledMean)} " +
                "disabled_max_exec_ms=${disabled.maxExecutionMs} enabled_max_exec_ms=${enabled.maxExecutionMs} " +
                "disabled_max_store_ms=${disabled.maxStoreCallMs} enabled_max_store_ms=${enabled.maxStoreCallMs} " +
                "disabled_gate_max_ms=${disabled.maxGateWaitMs} enabled_gate_max_ms=${enabled.maxGateWaitMs} " +
                "disabled_gate_total_ms=${disabled.totalGateWaitMs} enabled_gate_total_ms=${enabled.totalGateWaitMs}"
        )
        assertTrue("enabled tracker mean per task must stay bounded",
            enabledMean <= disabledMean + 25.0)
        assertTrue("enabled tracker must not add a large gate hold",
            enabled.maxGateWaitMs <= disabled.maxGateWaitMs + 500L)
    }
}
