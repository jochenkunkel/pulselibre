package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.cirqa.protocol.CirqaConfirmedProtocolTimestamp
import de.pulselibre.wearable.cirqa.protocol.CirqaDeviceClockEvidence
import de.pulselibre.wearable.cirqa.protocol.CirqaDeviceClockField
import de.pulselibre.wearable.cirqa.protocol.CirqaDeviceClockProtocol
import de.pulselibre.wearable.cirqa.protocol.CirqaObservationTimeEvidence
import de.pulselibre.wearable.cirqa.protocol.CirqaSessionSequencePrototype
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent Welle-16E (16D re-check) probes:
 * - external Closeable port ownership on explicit recorder close,
 * - strong retention of closed default ports across cycles,
 * - reentrant recorder.close() from a live observer (self-deadlock risk of awaitUninterruptibly),
 * - concurrency of CirqaSessionSequencePrototype.issueSampleId(),
 * - FIT_FILE_CREATION_TIME as measurement-time evidence,
 * - exact UNKNOWN_METRIC diagnostics and helper_close_failure report accounting.
 * Synthetic isolated SQLite/preferences only; no hardware or production data.
 */
@RunWith(AndroidJUnit4::class)
class L3Wave16eAcceptanceSuccessorInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val diskName = "l3w16e_${root.name}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16e-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
    ) : WearableSession {
        override val profile = WearableProfile("l3w16e-adapter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC))
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) { liveListener = listener }
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            historyListener = listener
            return WearableOperationHandle { }
        }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() { closeFailure?.let { throw it } }
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
        fun emit(sampleId: String, metric: String = "heart_rate", unit: String = "bpm") {
            liveListener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = metric, value = WearableValue.Integer(72), unit = unit,
                measuredAtEpochMillis = 1_800_000_000_000L, receivedAtEpochMillis = 1_800_000_000_100L,
                provenance = WearableProvenance(identity.id, "l3w16e-protocol", "l3w16e-1", sampleId,
                    vendor = "l3w16e-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
        }
    }

    private fun registry(session: FakeSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "l3w16e-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private class TrackingPort(
        private val live: Boolean = true,
        private val closeFailure: Throwable? = null,
    ) : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val closeCount = AtomicInteger(0)
        val liveRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        val historyRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        @Volatile var closed = false
        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome =
            if (closed) CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            else { liveRecords += observation; CanonicalObservationWriteOutcome.Inserted(observation) }
        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport =
            if (closed) CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations), "storage_failure", failedOperation = "closed",
            ) else {
                historyRecords += observations
                CanonicalObservationWriteContract.classify(observations)
            }
        override fun close() {
            closeCount.incrementAndGet(); closed = true; closeFailure?.let { throw it }
        }
    }

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    // --- Q2 A: explicit recorder close and caller-owned external ports -------------------------------
    @Test fun explicitRecorderCloseKeepsCallerOwnedExternalPortsOpen() {
        val context = isolated("owner-explicit")
        val live = TrackingPort(live = true)
        val history = TrackingPort(live = false)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            recorder.close()
            println("L3_16E_EXPLICIT_EXTERNAL liveClose=${live.closeCount.get()} liveClosed=${live.closed} " +
                "historyClose=${history.closeCount.get()} historyClosed=${history.closed}")
            assertEquals("explicit recorder close must not close caller-owned live port", 0, live.closeCount.get())
            assertEquals("explicit recorder close must not close caller-owned history port", 0, history.closeCount.get())
            assertFalse("caller-owned live port must stay open", live.closed)
            assertFalse("caller-owned history port must stay open", history.closed)
            // The same external ports must remain usable by another recorder/session.
            val recorder2 = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val s = FakeSession(WearableIdentity("l3w16e-owner-2"))
            val c = recorder2.openSession(registry(s), s.identity) as CanonicalWearableSession
            c.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s.emit("owner-2")
            assertEquals(1, live.liveRecords.count { it.sampleId == "owner-2" })
            c.close()
        } finally { context.cleanup() }
    }

    // --- Q2 B: closedPorts retains every closed default port -----------------------------------------
    @Test fun closedPortsRegistryRetainsEveryClosedDefaultPortAcrossCycles() {
        val context = isolated("closed-ports")
        val recorder = WearableCanonicalRecorder(context)
        try {
            val field = WearableCanonicalRecorder::class.java.getDeclaredField("closedPorts")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val map = field.get(recorder) as Map<Closeable, Boolean>
            fun cycle(index: Int, write: Boolean) {
                val s = FakeSession(WearableIdentity("l3w16e-cycle-$index"))
                val c = recorder.openSession(registry(s), s.identity) as CanonicalWearableSession
                if (write) {
                    c.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                    s.emit("cycle-$index")
                }
                c.close()
            }
            repeat(20) { cycle(it, write = true) }
            val size20 = map.size
            val totalRows = CirqaDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getInt(0) }
            }
            assertEquals("20 real write cycles persisted", 20, totalRows)
            repeat(80) { cycle(20 + it, write = false) }
            val size100 = map.size
            repeat(900) { cycle(100 + it, write = false) }
            val size1000 = map.size
            Runtime.getRuntime().gc(); Thread.sleep(80); Runtime.getRuntime().gc()
            val retainedHeap = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            println("L3_16E_CLOSED_PORTS mapSize20=$size20 mapSize100=$size100 mapSize1000=$size1000 " +
                "heapAfterGc=$retainedHeap closedPortEntriesAreDatabaseStores=" +
                map.keys.count { it is DatabaseCanonicalObservationStore })
            assertTrue("closed ports must not be retained unboundedly (mapSize=$size1000)",
                size1000 <= 4)
        } finally { context.cleanup() }
    }

    // --- Q2: reentrant close from live observer must not self-deadlock --------------------------------
    @Test fun reentrantRecorderCloseFromLiveObserverDoesNotSelfDeadlock() {
        val context = isolated("reentrant-close")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("l3w16e-reentrant"))
            val observerEntered = AtomicBoolean(false)
            val closeReturned = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>()
            val canonical = recorder.openSession(registry(session), session.identity, { event ->
                if (event is CanonicalWearableWriteEvent.Live && observerEntered.compareAndSet(false, true)) {
                    recorder.close()
                    closeReturned.set(true)
                }
            }) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val worker = Thread({
                try { session.emit("reentrant") } catch (t: Throwable) { failure.set(t) }
            }, "l3w16e-reentrant-close").apply { isDaemon = true }
            worker.start()
            worker.join(2_000)
            println("L3_16E_REENTRANT alive=${worker.isAlive} closeReturned=${closeReturned.get()} " +
                "failure=${failure.get()}")
            assertFalse("recorder.close() called from a live observer must not wait on its own in-flight operation",
                worker.isAlive)
            assertTrue("close must return", closeReturned.get())
            assertNull(failure.get())
        } finally {
            // Do not delete DB while the intentionally deadlocked daemon may still hold it; cleanup is best effort.
            try { context.cleanup() } catch (_: Throwable) { }
        }
    }

    // --- Q5 C: parallel issueSampleId must not duplicate or lose sequence values ----------------------
    @Test fun sessionSequencePrototypeIssuesUniqueIdsForParallelProducers() {
        val sequence = CirqaSessionSequencePrototype("l3w16e-device", "l3w16e-session")
        val threads = 8
        val perThread = 1_250
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val ids = ConcurrentLinkedQueue<String>()
        val nulls = AtomicInteger(0)
        val failures = CopyOnWriteArrayList<Throwable>()
        val futures = (0 until threads).map {
            pool.submit {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(perThread) {
                        val id = sequence.issueSampleId()
                        if (id == null) nulls.incrementAndGet() else ids += id
                    }
                } catch (t: Throwable) { failures += t }
            }
        }
        start.countDown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdownNow()
        val distinct = ids.toSet().size
        val ordinals = ids.mapNotNull { it.substringAfterLast(':').toLongOrNull() }.toSet()
        val missingOrdinals = (0 until threads * perThread).count { it.toLong() !in ordinals }
        println("L3_16E_SEQUENCE issued=${ids.size} distinct=$distinct nulls=${nulls.get()} " +
            "distinctOrdinals=${ordinals.size} missingOrdinals=$missingOrdinals failures=${failures.size}")
        assertTrue(failures.isEmpty())
        assertEquals(0, nulls.get())
        assertEquals("all 10000 IDs must be unique", threads * perThread, distinct)
        assertEquals("no sequence value may be lost", 0, missingOrdinals)
    }

    // --- Q5 D: FIT_FILE_CREATION_TIME is not a measurement timestamp ---------------------------------
    @Test fun fitFileCreationTimeIsNotAcceptedAsMeasurementTime() {
        val evidence = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L,
            processedAtEpochMillis = 10_100L,
            deviceMeasuredEpochMillis = 9_000L,
            deviceClockEvidence = CirqaConfirmedProtocolTimestamp(
                CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
                CirqaDeviceClockField.FIT_FILE_CREATION_TIME,
            ),
        )
        println("L3_16E_TIME basis=${evidence.timeBasisKind} measured=${evidence.canonicalMeasuredAtEpochMillisOrNull()}")
        assertEquals(CirqaObservationTimeEvidence(receivedAtEpochMillis = 10_000L).timeBasisKind,
            evidence.timeBasisKind)
        assertNull("FIT_FILE_CREATION_TIME must not be accepted as measurement time",
            evidence.canonicalMeasuredAtEpochMillisOrNull())
    }

    // --- Q3: UNKNOWN_METRIC is exact and separate from INVALID_METRIC -------------------------------
    @Test fun unknownMetricIsClassifiedExactly() {
        val context = isolated("unknown-metric")
        try {
            WearableCanonicalDiagnostics.clear(context)
            WearableCanonicalDiagnostics.recordLiveSkipped(context, "UNKNOWN_METRIC")
            WearableCanonicalDiagnostics.recordLiveSkipped(context, "INVALID_METRIC")
            val snapshot = WearableCanonicalDiagnostics.read(context)
            println("L3_16E_UNKNOWN_METRIC counts=${snapshot.counts.filterValues { it > 0 }}")
            assertEquals(1, snapshot.counts["skip_unknown_metric"])
            assertEquals(1, snapshot.counts["skip_invalid_metric"])
        } finally { WearableCanonicalDiagnostics.clear(context); context.cleanup() }
    }

    // --- Q3: helper_close_failure must not inflate history_uncommitted_records ------------------------
    @Test fun helperCloseFailureDoesNotInflateUncommittedRecordCount() {
        val context = isolated("uncommitted-count")
        try {
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("CREATE TABLE l3w16e_parent(id INTEGER PRIMARY KEY)")
                db.writableDatabase.execSQL(
                    """CREATE TABLE l3w16e_child(pid INTEGER NOT NULL,
                       FOREIGN KEY(pid) REFERENCES l3w16e_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
                )
                db.writableDatabase.execSQL(
                    """CREATE TRIGGER l3w16e_deferred_failure AFTER INSERT ON observations
                       BEGIN INSERT INTO l3w16e_child(pid) VALUES (NEW.measured_at_ms); END"""
                )
            }
            val closeFailure = IllegalStateException("l3w16e-retire-close-failure")
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            val report = store.appendAtomic(listOf(
                CanonicalObservationRecord("l3w16e-diag", "heart_rate", 1_000L, 72.0, "bpm", "u-1", 1_100L),
                CanonicalObservationRecord("l3w16e-diag", "heart_rate", 2_000L, 73.0, "bpm", "u-2", 2_100L),
            ))
            WearableCanonicalDiagnostics.clear(context)
            WearableCanonicalDiagnostics.recordHistoryReport(context, report)
            val snapshot = WearableCanonicalDiagnostics.read(context)
            val recordOutcomes = report.outcomes.count { it.record != null }
            println("L3_16E_UNCOMMITTED outcomes=${report.outcomes.size} recordOutcomes=$recordOutcomes " +
                "uncommittedCounter=${snapshot.counts["history_uncommitted_records"]} " +
                "operations=${report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().map { it.operation }}")
            assertEquals("report must expose exactly the two input records", 2, recordOutcomes)
            assertEquals("diagnostic counter must count input observations, not synthetic outcome entries",
                2, snapshot.counts["history_uncommitted_records"])
        } finally { WearableCanonicalDiagnostics.clear(context); context.cleanup() }
    }
    // --- Q2: delegate close failure must stay non-reopenable after an explicit close --------------------
    @Test fun delegateCloseFailureMustRemainNonReopenableEvenAfterExplicitClose() {
        val context = isolated("delegate-reopen")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val delegateFailure = IllegalStateException("l3w16e-delegate-close")
            val s1 = FakeSession(WearableIdentity("l3w16e-dfr-1"), closeFailure = delegateFailure)
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit("dfr-before")
            assertEquals(1L, rowCount(context, "dfr-before"))
            val thrown = try { c1.close(); null } catch (t: Throwable) { t }
            assertTrue("delegate failure must be thrown", thrown === delegateFailure)

            // Controlled 16I fixture successor (I1 Option B): H2/V2 requires terminal FAILED to open no adapter/
            // delegate resource, so a fresh rejected wrapper never installs a delegate liveListener. Preserve the
            // original intent/assertions: direct reopen and post-explicit-close session must remain fail-closed.
            val s2 = FakeSession(WearableIdentity("l3w16e-dfr-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            assertTrue("direct reopen after delegate failure must be rejected", c2.isRejected)
            assertTrue("rejected wrapper must retain the delegate failure", c2.terminalFailureOrNull() === delegateFailure)
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            assertNull("rejected session must not install a delegate listener", s2.liveListener)
            val directRows = rowCount(context, "dfr-direct")
            c2.close()

            // Explicit close followed by a new session must still not reopen after the failed close.
            recorder.close()
            val s3 = FakeSession(WearableIdentity("l3w16e-dfr-3"))
            val c3 = recorder.openSession(registry(s3), s3.identity) as CanonicalWearableSession
            assertTrue("post-explicit-close open must still be rejected", c3.isRejected)
            c3.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            assertNull("rejected session must not install a delegate listener", s3.liveListener)
            val afterExplicitRows = rowCount(context, "dfr-after-explicit-close")
            println("L3_16E_DELEGATE_FAILURE_REOPEN directRows=$directRows afterExplicitCloseRows=$afterExplicitRows " +
                "rejected=${c2.isRejected}/${c3.isRejected}")
            assertEquals("direct reopen must not write", 0L, directRows)
            assertEquals("failed delegate close must stay non-reopenable", 0L, afterExplicitRows)
            c3.close()
        } finally { context.cleanup() }
    }

}
