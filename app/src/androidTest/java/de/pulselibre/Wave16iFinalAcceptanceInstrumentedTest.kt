package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSessionCoordinator
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16I independent final-acceptance probes (review branch only, no production change):
 * W1/W2/W3 contract limitations, P1 rollback uncertainty, P3 technical-failure accounting, P2 terminal admission and
 * quiescence states, P3 terminal error visibility, and Q4 resource/ownership/concurrency properties.
 * All SQLite/preferences are synthetic and isolated; no hardware, productive DB or personal data.
 */
@RunWith(AndroidJUnit4::class)
class Wave16iFinalAcceptanceInstrumentedTest {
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
            val disk = "w16i_accept_${root.name}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16i-accept-$label-").toFile()
        return IsolatedContext(base, root)
    }

    @After fun resetSyntheticHooks() {
        DatabaseCanonicalObservationStore.beforeCommitForTest = null
        DatabaseCanonicalObservationStore.endTransactionForTest = null
        DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null
        DatabaseCanonicalObservationStore.atomicWritePhaseForTest = null
    }

    private fun record(sample: String, at: Long = 1_800_000_000_000L, value: Double = 72.0): CanonicalObservationRecord =
        CanonicalObservationRecord(
            deviceId = "w16i-accept-device",
            metric = "heart_rate",
            measuredAtEpochMillis = at,
            value = value,
            unit = "bpm",
            sampleId = sample,
            receivedAtEpochMillis = at + 100L,
        )

    private fun provenance(
        source: GenericObservationSourceKind = GenericObservationSourceKind.HISTORY,
    ): GenericObservationProvenance = GenericObservationProvenance(
        vendor = "w16i-accept-vendor",
        protocol = "w16i-accept-protocol",
        decoderVersion = "w16i-accept-1",
        sourceKind = source,
        qualityCode = "UNATTESTED",
        timeBasis = "TEST",
        schemaVersion = 1,
    )

    private fun observationCount(context: Context): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                it.moveToFirst()
                it.getLong(0)
            }
        }

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use {
                it.moveToFirst()
                it.getLong(0)
            }
        }

    private fun installProvenanceInsertFailure(context: Context, sampleId: String) {
        CirqaDatabase(context).use { helper ->
            helper.writableDatabase.execSQL(
                """CREATE TRIGGER w16i_fail_provenance_${sampleId.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")}
                   BEFORE INSERT ON generic_observation_provenance
                   WHEN NEW.sample_id = '$sampleId'
                   BEGIN SELECT RAISE(ABORT, 'synthetic w16i provenance insert failure'); END"""
            )
        }
    }

    private class ReviewSession(
        override val identity: WearableIdentity,
        private val closeFailure: Throwable? = null,
        private val deferredQuiescent: Boolean = false,
        private val callbackThenThrow: Throwable? = null,
    ) : WearableSession {
        override val profile = WearableProfile(
            "w16i-accept-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(
                WearableCapability.LIVE_METRICS,
                WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA,
                WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
            ),
        )
        val bindCalls = AtomicInteger(0)
        val startCalls = AtomicInteger(0)
        val syncCalls = AtomicInteger(0)
        val metadataCalls = AtomicInteger(0)
        val endCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)
        val quiescentCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        @Volatile var deferredCallback: (() -> Unit)? = null

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            startCalls.incrementAndGet()
            liveListener = listener
        }

        override fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation) {
            bindCalls.incrementAndGet()
        }

        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            syncCalls.incrementAndGet()
            historyListener = listener
            return WearableOperationHandle { cancelCalls.incrementAndGet() }
        }

        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
            metadataCalls.incrementAndGet()
            return WearableOperationHandle { cancelCalls.incrementAndGet() }
        }

        override fun requestEndActivity(): Boolean {
            endCalls.incrementAndGet()
            return true
        }

        override fun close() {
            closeCalls.incrementAndGet()
            closeFailure?.let { throw it }
        }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            quiescentCalls.incrementAndGet()
            if (deferredQuiescent) {
                deferredCallback = { onQuiescent() }
                return
            }
            onQuiescent()
            callbackThenThrow?.let { throw it }
        }

        fun invokeDeferred() {
            deferredCallback?.invoke()
        }

        fun emitLive(sampleId: String, metric: String = "heart_rate", value: Int = 72, unit: String = "bpm") {
            val eventTime = 1_800_000_000_000L
            liveListener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = metric,
                value = WearableValue.Integer(value.toLong()),
                unit = unit,
                measuredAtEpochMillis = eventTime,
                receivedAtEpochMillis = eventTime + 100L,
                provenance = WearableProvenance(
                    identity.id, "w16i-accept-protocol", "w16i-accept-1", sampleId,
                    vendor = "w16i-accept-vendor",
                    sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED",
                    timeBasis = "TEST",
                ),
            )))
        }
    }

    private class CountingAdapter(private val session: WearableSession) : WearableAdapter {
        override val id = "w16i-accept-adapter-${session.identity.id}"
        val openCalls = AtomicInteger(0)
        override fun supports(identity: WearableIdentity) = true
        override fun profile(identity: WearableIdentity) = session.profile
        override fun openSession(identity: WearableIdentity): WearableSession {
            openCalls.incrementAndGet()
            return session
        }
    }

    private fun registry(adapter: WearableAdapter) = WearableAdapterRegistry(listOf(adapter))

    private class TrackingPort : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
        val closeCount = AtomicInteger(0)
        val liveRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        val historyRecords = CopyOnWriteArrayList<CanonicalObservationRecord>()
        @Volatile var closed = false

        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
            if (closed) return CanonicalObservationWriteOutcome.StorageFailure(null, "closed")
            liveRecords += observation
            return CanonicalObservationWriteOutcome.Inserted(observation)
        }

        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport {
            val plan = CanonicalObservationWriteContract.classify(observations)
            if (closed) return CanonicalObservationWriteContract.rolledBackReport(
                plan, "storage_failure", failedOperation = "closed",
            )
            if (cancelled()) return CanonicalObservationWriteContract.rolledBackReport(
                plan, "cancelled", cancelled = true,
            )
            historyRecords += observations
            return plan
        }

        override fun close() {
            closeCount.incrementAndGet()
            closed = true
        }
    }

    private class ManualScheduler(private val clock: () -> Long) : QuiescenceScheduler {
        class Task(val dueAtMs: Long, val action: () -> Unit) {
            @Volatile var cancelled = false
            @Volatile var fired = false
        }
        val tasks = CopyOnWriteArrayList<Task>()
        override fun schedule(delayMs: Long, onTimeout: () -> Unit): QuiescenceScheduledTask {
            val task = Task(clock() + delayMs, onTimeout)
            tasks += task
            return QuiescenceScheduledTask { task.cancelled = true }
        }
        fun fireDue() {
            val now = clock()
            tasks.filter { !it.cancelled && !it.fired && it.dueAtMs <= now }.forEach { task ->
                synchronized(task) {
                    if (!task.cancelled && !task.fired && task.dueAtMs <= now) {
                        task.fired = true
                        task.action()
                    }
                }
            }
        }
    }

    private fun recorderField(recorder: WearableCanonicalRecorder, name: String): Any? {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder)
    }

    // W1: partition guard validates counts/categories, not record-identity correspondence with the input batch.
    @Test fun w1PartitionGuardDoesNotDetectDuplicateRecordIdentityWithMissingPeer() {
        val a = record("w1-a")
        val b = record("w1-b")
        val malformed = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.Inserted(a),
                CanonicalObservationWriteOutcome.Inserted(a.copy()),
            ),
            committed = true,
            submittedRecordCount = 2,
        )
        assertTrue(malformed.hasCompleteRecordPartition)
        assertTrue(malformed.hasConsistentResultPartition)
        assertEquals(0, malformed.unaccountedRecordCount)
        println("W16I_W1 malformedDuplicateIdentityAccepted=true submitted=${malformed.submittedRecordCount} " +
            "distinctSamples=${malformed.outcomes.mapNotNull { it.record?.sampleId }.toSet().size}")
        // The pure producer still preserves one outcome per input record; W1 is a consumer-side identity gap.
        val produced = CanonicalObservationWriteContract.classify(listOf(a, b))
        assertEquals(2, produced.recordOutcomeCount)
        assertEquals(listOf("w1-a", "w1-b"), produced.outcomes.map { it.record?.sampleId })
        assertTrue(produced.hasConsistentResultPartition)
    }

    @Test fun w1CountPartitionsDoNotBindOutcomeIdentityOrOrderButRealProducerPreservesInputPartition() {
        val a = record("w1-identity-a")
        val b = record("w1-identity-b", at = a.measuredAtEpochMillis + 1_000L)
        val duplicateInsteadOfB = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.Inserted(a),
                CanonicalObservationWriteOutcome.Inserted(a.copy()),
            ),
            committed = true,
            submittedRecordCount = 2,
        )
        val swapped = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.Inserted(b),
                CanonicalObservationWriteOutcome.Inserted(a),
            ),
            committed = true,
            submittedRecordCount = 2,
        )
        assertTrue(duplicateInsteadOfB.hasCompleteRecordPartition)
        assertTrue(duplicateInsteadOfB.hasConsistentResultPartition)
        assertEquals(2, duplicateInsteadOfB.submittedRecordCount)
        assertEquals(1, duplicateInsteadOfB.outcomes.mapNotNull { it.record?.sampleId }.toSet().size)
        assertTrue("outcome identity order is not represented in report contract", swapped.hasCompleteRecordPartition)
        assertTrue(swapped.hasConsistentResultPartition)
        assertEquals(listOf("w1-identity-b", "w1-identity-a"), swapped.outcomes.map { it.record?.sampleId })

        val technicalWithoutRecord = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.RolledBack(0, a, "storage_failure"),
                CanonicalObservationWriteOutcome.RolledBack(1, b, "storage_failure"),
                CanonicalObservationWriteOutcome.StorageFailure(
                    null, "rollback_failure", category = CanonicalWriteFailureCategory.TRANSACTION,
                ),
                CanonicalObservationWriteOutcome.StorageFailure(
                    null, "helper_close_failure", category = CanonicalWriteFailureCategory.HELPER_LIFECYCLE,
                ),
            ),
            committed = false,
            submittedRecordCount = 2,
        )
        assertTrue(technicalWithoutRecord.hasCompleteRecordPartition)
        assertTrue(technicalWithoutRecord.hasConsistentResultPartition)
        assertEquals(2, technicalWithoutRecord.recordOutcomeCount)
        assertEquals(2, technicalWithoutRecord.technicalFailures.size)
        assertEquals(0, technicalWithoutRecord.unaccountedRecordCount)

        val context = isolated("w1-real-mixed")
        try {
            val store = DatabaseCanonicalObservationStore(context)
            try {
                val existing = record("w1-real-existing", at = a.measuredAtEpochMillis + 2_000L)
                assertTrue(store.appendAtomic(listOf(existing)).committed)
                val inputs = listOf(
                    record("w1-real-new", at = a.measuredAtEpochMillis + 3_000L),
                    record("w1-real-duplicate", at = a.measuredAtEpochMillis + 4_000L),
                    record("w1-real-duplicate", at = a.measuredAtEpochMillis + 4_000L),
                    record("w1-real-conflict", at = a.measuredAtEpochMillis + 5_000L),
                    record("w1-real-conflict", at = a.measuredAtEpochMillis + 5_000L, value = 73.0),
                    record("w1-real-invalid", at = a.measuredAtEpochMillis + 6_000L).copy(metric = " "),
                )
                val result = store.appendAtomic(inputs)
                assertFalse(result.committed)
                assertTrue(result.hasCompleteRecordPartition)
                assertTrue(result.hasConsistentResultPartition)
                assertEquals(inputs.size, result.submittedRecordCount)
                assertEquals(inputs.map { it.sampleId }, result.outcomes.mapNotNull { it.record?.sampleId })
                assertEquals(3, result.rolledBackCount)
                assertEquals(1, result.identicalDuplicateCount)
                assertEquals(1, result.conflictCount)
                assertEquals(1, result.invalidCount)
                assertEquals(0, result.unaccountedRecordCount)
                assertEquals(0L, rowCount(context, "w1-real-new"))
            } finally {
                store.close()
            }
        } finally {
            context.cleanup()
        }
    }

    // W2: classify() returns a planning report typed as the same result type; the diagnostics consumer accepts it.
    @Test fun w2PlanningReportIsIndistinguishableFromResultAtConsumerBoundary() {
        val context = isolated("w2")
        try {
            val plan = CanonicalObservationWriteContract.classify(listOf(record("w2-plan")))
            assertTrue(plan.committed)
            assertTrue(plan.hasConsistentResultPartition)
            assertEquals(1, plan.persistedCount)
            WearableCanonicalDiagnostics.recordHistoryReport(context, plan)
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, snapshot.counts["history_committed"])
            println("W16I_W2 planReport committed=${plan.committed} consistent=${plan.hasConsistentResultPartition} " +
                "diagnosticsHistoryCommitted=${snapshot.counts["history_committed"]}")
            // Production report producer is the SQLite port; a failed real import never yields committed=true.
            val store = DatabaseCanonicalObservationStore(context)
            try {
                installProvenanceInsertFailure(context, "w2-fail")
                val real = store.appendAtomic(
                    listOf(record("w2-fail").copy(provenance = provenance())),
                ) { false }
                assertFalse(real.committed)
                assertTrue(real.hasConsistentResultPartition)
                assertEquals(0, real.rolledBackCount)
                assertEquals(1, real.recordStorageFailureCount)
            } finally {
                store.close()
            }
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun w2PlanningReportCanCrossInjectedHistoryPortConsumerButNoDatabaseWriteOccurred() {
        val context = isolated("w2-history-consumer")
        val observerEvents = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
        val forwarded = CopyOnWriteArrayList<WearableEvent>()
        val port = TrackingPort()
        val recorder = WearableCanonicalRecorder(context, livePort = port, historyPort = port)
        try {
            WearableCanonicalDiagnostics.clear(context)
            val delegate = ReviewSession(WearableIdentity("w2-history-plan-device"))
            val canonical = recorder.openSession(
                registry(CountingAdapter(delegate)), delegate.identity,
            ) { observerEvents += it } as CanonicalWearableSession
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            val listener = delegate.historyListener!!
            listener.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate",
                value = WearableValue.Integer(73L),
                unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_500L,
                receivedAtEpochMillis = 1_800_000_000_600L,
                provenance = WearableProvenance(
                    delegate.identity.id, "w16i-plan-protocol", "w16i-plan-1", "w2-history-plan",
                    vendor = "w16i-plan-vendor",
                    sourceKind = GenericObservationSourceKind.HISTORY,
                    qualityCode = "UNATTESTED",
                    timeBasis = "TEST",
                ),
            )))
            listener.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC))

            val historyEvent = observerEvents.filterIsInstance<CanonicalWearableWriteEvent.History>().single()
            assertTrue("the injected port returned classify(), not a DB result", historyEvent.report.committed)
            assertTrue(historyEvent.report.hasConsistentResultPartition)
            assertEquals(1, historyEvent.report.persistedCount)
            assertTrue(forwarded.any {
                it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC
            })
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["history_committed"])
            assertEquals("the report consumer did not verify physical persistence", 0L, rowCount(context, "w2-history-plan"))
            println("W16I1B_W2 injectedPlanningReportAccepted=true observerHistory=${historyEvent.report.committed} " +
                "forwardedCompleted=${forwarded.any { it is WearableEvent.Completed }} rows=" +
                rowCount(context, "w2-history-plan"))
            canonical.close()
        } finally {
            try { recorder.close() } catch (_: Throwable) { }
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // W3: generic live path keeps record-bound vs technical failure categories and diagnostics visibility.
    @Test fun w3GenericLiveFailuresKeepOperationCategoryRecordAndDiagnostics() {
        val context = isolated("w3")
        val observerEvents = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
        val recorder = WearableCanonicalRecorder(context)
        try {
            installProvenanceInsertFailure(context, "w3-prov")
            val observedSession = ReviewSession(WearableIdentity("w3-observed-device"))
            try {
                val wrapped = recorder.openSession(
                    registry(CountingAdapter(observedSession)), observedSession.identity
                ) { observerEvents += it } as CanonicalWearableSession
                wrapped.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                observedSession.emitLive("w3-prov")
                assertTrue(observerEvents.size == 1)
                val recordEvent = observerEvents[0] as CanonicalWearableWriteEvent.Live
                val recordFailure = recordEvent.outcome as CanonicalObservationWriteOutcome.StorageFailure
                assertEquals(0, recordFailure.index)
                assertEquals("insert_provenance", recordFailure.operation)
                assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, recordFailure.category)
                assertEquals("w3-prov", recordFailure.record?.sampleId)
                assertEquals("w3-prov", recordEvent.record.sampleId)
                assertEquals(0L, rowCount(context, "w3-prov"))

                DatabaseCanonicalObservationStore.endTransactionForTest = {
                    throw SQLiteException("synthetic w3 live commit failure")
                }
                observedSession.emitLive("w3-commit")
                assertEquals(2, observerEvents.size)
                val commitEvent = observerEvents[1] as CanonicalWearableWriteEvent.Live
                val technical = commitEvent.outcome as CanonicalObservationWriteOutcome.StorageFailure
                assertNull(technical.index)
                assertNull(technical.record)
                assertEquals("commit", technical.operation)
                assertEquals(CanonicalWriteFailureCategory.TRANSACTION, technical.category)
                assertEquals("w3-commit", commitEvent.record.sampleId)
                assertEquals(0L, rowCount(context, "w3-commit"))
                val snapshot = WearableCanonicalDiagnostics.read(context)
                assertEquals(2, snapshot.counts["live_storage_failure"])
                assertEquals(0, snapshot.counts["live_inserted"])
                println("W16I_W3 recordFailure=${recordFailure.index}/${recordFailure.operation}/${recordFailure.category} " +
                    "technical=${technical.index}/${technical.operation}/${technical.category} " +
                    "inputRecordRetained=${commitEvent.record.sampleId} liveStorageFailure=${snapshot.counts["live_storage_failure"]} " +
                    "observations=${observationCount(context)}")
                wrapped.close()
            } finally {
                DatabaseCanonicalObservationStore.endTransactionForTest = null
            }
        } finally {
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            try { recorder.close() } catch (_: Throwable) { }
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    private fun installDeferredCommitFailure(context: Context, label: String) {
        val safe = label.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
        CirqaDatabase(context).use { helper ->
            helper.writableDatabase.execSQL("CREATE TABLE w16i1b_${safe}_parent(id INTEGER PRIMARY KEY)")
            helper.writableDatabase.execSQL(
                """CREATE TABLE w16i1b_${safe}_child(pid INTEGER NOT NULL,
                   FOREIGN KEY(pid) REFERENCES w16i1b_${safe}_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
            )
            helper.writableDatabase.execSQL(
                """CREATE TRIGGER w16i1b_${safe}_deferred_failure AFTER INSERT ON observations
                   BEGIN INSERT INTO w16i1b_${safe}_child(pid) VALUES (NEW.measured_at_ms); END"""
            )
        }
    }

    @Test fun w3AppendOneRealCommitFailureReachesGenericLiveObserverAndDiagnostics() {
        val context = isolated("w3-real-commit")
        val observerEvents = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
        val recorder = WearableCanonicalRecorder(context)
        try {
            WearableCanonicalDiagnostics.clear(context)
            installDeferredCommitFailure(context, "live_commit")
            val delegate = ReviewSession(WearableIdentity("w3-real-commit-device"))
            val wrapped = recorder.openSession(
                registry(CountingAdapter(delegate)), delegate.identity,
            ) { observerEvents += it } as CanonicalWearableSession
            wrapped.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            delegate.emitLive("w3-real-commit")

            val event = observerEvents.filterIsInstance<CanonicalWearableWriteEvent.Live>().single()
            val outcome = event.outcome as CanonicalObservationWriteOutcome.StorageFailure
            assertNull(outcome.index)
            assertNull(outcome.record)
            assertEquals("commit", outcome.operation)
            assertEquals(CanonicalWriteFailureCategory.TRANSACTION, outcome.category)
            assertEquals("w3-real-commit", event.record.sampleId)
            assertEquals(0L, rowCount(context, "w3-real-commit"))
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, snapshot.counts["live_storage_failure"])
            assertEquals(0, snapshot.counts["live_persistence_uncertain"])
            assertEquals(0, snapshot.counts["live_inserted"])
            println("W16I1B_W3_REAL_COMMIT outcome=${outcome.operation}/${outcome.category} " +
                "observerRecord=${event.record.sampleId} diagStorage=${snapshot.counts["live_storage_failure"]} " +
                "rows=${rowCount(context, "w3-real-commit")}")
            wrapped.close()
        } finally {
            try { recorder.close() } catch (_: Throwable) { }
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun w3AppendOneSqliteLockFailureIsTechnicalAndNeverConfirmedAsInserted() {
        val context = isolated("w3-begin-transaction")
        val pool = Executors.newSingleThreadExecutor()
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val blocker = try {
            CirqaDatabase(context).use { it.writableDatabase.execSQL("CREATE TABLE w16i1b_begin_lock(id INTEGER PRIMARY KEY)") }
            SQLiteDatabase.openDatabase(path.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (failure: Throwable) {
            pool.shutdownNow()
            context.cleanup()
            throw failure
        }
        val store = DatabaseCanonicalObservationStore(context)
        try {
            assertTrue(
                store.appendOne(record("w3-begin-seed")) is CanonicalObservationWriteOutcome.Inserted,
            )
            blocker.beginTransaction()
            blocker.execSQL("INSERT INTO w16i1b_begin_lock(id) VALUES(1)")
            val future = pool.submit<CanonicalObservationWriteOutcome> {
                store.appendOne(record("w3-begin-lock").copy(provenance = provenance(GenericObservationSourceKind.LIVE)))
            }
            val outcome = future.get(30, TimeUnit.SECONDS)
            if (blocker.inTransaction()) blocker.endTransaction()
            val failure = outcome as CanonicalObservationWriteOutcome.StorageFailure
            println("W16I1B_W3_LOCK operation=${failure.operation} category=${failure.category} " +
                "index=${failure.index} record=${failure.record?.sampleId}")
            assertEquals("open_or_write", failure.operation)
            assertNull("SQLite lifecycle/lock failure must not masquerade as an indexed record insert", failure.index)
            assertNull(failure.record)
            assertEquals(CanonicalWriteFailureCategory.OTHER_TECHNICAL, failure.category)
            assertEquals(0L, rowCount(context, "w3-begin-lock"))
        } finally {
            try { if (blocker.inTransaction()) blocker.endTransaction() } catch (_: Throwable) { }
            blocker.close()
            try { store.close() } catch (_: Throwable) { }
            pool.shutdownNow()
            context.cleanup()
        }
    }

    @Test fun w3AppendOneRollbackFailureRemainsUncertainAndHelperCloseFailureRemainsTechnical() {
        val context = isolated("w3-rollback-helper")
        val closes = AtomicInteger(0)
        try {
            installProvenanceInsertFailure(context, "w3-rollback")
            val rollbackStore = DatabaseCanonicalObservationStore(context)
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = { db ->
                db.endTransaction()
                throw SQLiteException("synthetic rollback report failure after real SQLite rollback")
            }
            val rollback = rollbackStore.appendOne(
                record("w3-rollback").copy(provenance = provenance(GenericObservationSourceKind.LIVE))
            )
            val uncertain = rollback as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals("w3-rollback", uncertain.record?.sampleId)
            assertEquals("rollback_failure", uncertain.reason)
            assertEquals("insert_provenance", uncertain.causeOperation)
            assertEquals(0L, rowCount(context, "w3-rollback"))
            WearableCanonicalDiagnostics.recordLiveOutcome(context, uncertain)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["live_persistence_uncertain"])
            rollbackStore.close()
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null

            installDeferredCommitFailure(context, "helper_close")
            val closeFailure = IllegalStateException("synthetic helper close failed after commit exception")
            val closeStore = DatabaseCanonicalObservationStore(context, helperCloser = { helper ->
                closes.incrementAndGet()
                helper.close()
                throw closeFailure
            })
            val closeOutcome = closeStore.appendOne(
                record("w3-helper-close", at = 1_800_000_001_000L)
                    .copy(provenance = provenance(GenericObservationSourceKind.LIVE))
            )
            val closeUncertain = closeOutcome as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals("w3-helper-close", closeUncertain.record?.sampleId)
            assertEquals("helper_close_failure", closeUncertain.reason)
            assertEquals("commit", closeUncertain.causeOperation)
            assertEquals(1, closes.get())
            assertEquals(0L, rowCount(context, "w3-helper-close"))
            WearableCanonicalDiagnostics.recordLiveOutcome(context, closeUncertain)
            assertEquals(2, WearableCanonicalDiagnostics.read(context).counts["live_persistence_uncertain"])
            println("W16I1B_W3 rollback=${uncertain.reason}/${uncertain.causeOperation} " +
                "helperClose=${closeUncertain.reason}/${closeUncertain.causeOperation} closeCalls=${closes.get()}")
            try { closeStore.close() } catch (_: Throwable) { }
        } finally {
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // P1-16G-1: failed rollback after failed provenance insert must never confirm non-persistence/loss.
    @Test fun p1RollbackFailureAfterActualRollbackRemainsPersistenceUncertain() {
        val context = isolated("p1")
        val closes = AtomicInteger(0)
        val store = DatabaseCanonicalObservationStore(context, helperCloser = { helper ->
            closes.incrementAndGet()
            helper.close()
        })
        try {
            installProvenanceInsertFailure(context, "p1-b")
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = { db ->
                db.endTransaction()
                throw SQLiteException("synthetic p1 rollback failure after actual rollback")
            }
            val plan = listOf(
                record("p1-a").copy(provenance = provenance()),
                record("p1-b").copy(provenance = provenance()),
                record("p1-c").copy(provenance = provenance()),
            )
            val report = store.appendAtomic(plan) { false }
            assertFalse(report.committed)
            assertTrue(report.hasConsistentResultPartition)
            assertEquals(3, report.submittedRecordCount)
            assertEquals(3, report.recordOutcomeCount)
            assertEquals(0, report.persistedCount)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(1, report.rolledBackCount)
            assertEquals(3, report.uncommittedRecordCount)
            assertEquals(1, report.transactionFailureCount)
            assertEquals("rollback_failure", report.transactionFailures.single().operation)
            assertEquals(CanonicalWriteFailureCategory.TRANSACTION, report.transactionFailures.single().category)
            val uncertainB = report.outcomes[1] as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals("p1-b", uncertainB.record?.sampleId)
            assertEquals("insert_provenance", uncertainB.causeOperation)
            val uncertainA = report.outcomes[0] as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertNull(uncertainA.causeOperation)
            val rolledC = report.outcomes[2] as CanonicalObservationWriteOutcome.RolledBack
            assertEquals("p1-c", rolledC.record?.sampleId)
            assertEquals(1, closes.get())
            println("W16I_P1 committed=${report.committed} uncertain=${report.persistenceUncertainCount} " +
                "rolledBack=${report.rolledBackCount} transaction=${report.transactionFailureCount} " +
                "recordCount=${report.recordOutcomeCount} uncommitted=${report.uncommittedRecordCount} " +
                "helperCloses=${closes.get()} dbRows=${observationCount(context)}")
        } finally {
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null
            try { store.close() } catch (_: Throwable) { }
            context.cleanup()
        }
    }

    // P3-16G-6: technical failures are visible typed outcomes but never inflate submitted/uncommitted record counts.
    @Test fun p3TechnicalFailuresStayVisibleAndOutOfRecordCounts() {
        val context = isolated("p3")
        try {
            val report = CanonicalObservationWriteReport(
                outcomes = listOf(
                    CanonicalObservationWriteOutcome.RolledBack(0, record("p3-a"), "storage_failure"),
                    CanonicalObservationWriteOutcome.PersistenceUncertain(1, record("p3-b"), "commit_failure", "commit"),
                    CanonicalObservationWriteOutcome.RolledBack(2, record("p3-c"), "rollback_failure"),
                    CanonicalObservationWriteOutcome.StorageFailure(
                        null, "helper_close_failure", category = CanonicalWriteFailureCategory.HELPER_LIFECYCLE
                    ),
                    CanonicalObservationWriteOutcome.StorageFailure(
                        null, "rollback_failure", category = CanonicalWriteFailureCategory.TRANSACTION
                    ),
                ),
                committed = false,
                submittedRecordCount = 3,
            )
            assertTrue(report.hasConsistentResultPartition)
            assertEquals(3, report.recordOutcomeCount)
            assertEquals(3, report.accountedOutcomeRecordCount)
            assertEquals(0, report.unaccountedRecordCount)
            assertEquals(3, report.uncommittedRecordCount)
            assertEquals(1, report.persistenceUncertainCount)
            assertEquals(2, report.rolledBackCount)
            assertEquals(1, report.helperLifecycleFailureCount)
            assertEquals(1, report.transactionFailureCount)
            assertEquals(2, report.technicalFailures.size)
            WearableCanonicalDiagnostics.recordHistoryReport(context, report)
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, snapshot.counts["history_persistence_uncertain"])
            assertEquals(3, snapshot.counts["history_uncommitted_records"])
            assertEquals(0, snapshot.counts["history_committed"])
            val invalid = CanonicalObservationWriteReport(
                outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(record("p3-invalid"))),
                committed = true,
                submittedRecordCount = 2,
            )
            assertFalse(invalid.hasConsistentResultPartition)
            WearableCanonicalDiagnostics.recordHistoryReport(context, invalid)
            val afterInvalid = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, afterInvalid.counts["history_invalid_report"])
            assertEquals(3, afterInvalid.counts["history_uncommitted_records"])
            assertEquals(1, afterInvalid.counts["history_persistence_uncertain"])
            println("W16I_P3 recordOutcomes=${report.recordOutcomeCount} technical=${report.technicalFailures.size} " +
                "uncommittedCount=${snapshot.counts["history_uncommitted_records"]} " +
                "invalidReport=${afterInvalid.counts["history_invalid_report"]} " +
                "invalidDidNotIncreaseUncommitted=${afterInvalid.counts["history_uncommitted_records"] == 3}")
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // P2-16G-2 / P3-16G-5: terminal FAILED admits no delegate resource, rejected wrapper stays visible, close idempotent.
    @Test fun p2TerminalFailedRecorderRejectsOpenWithVisibleErrorsAndNoResourceReopen() {
        val context = isolated("p2-admission")
        val recorder = WearableCanonicalRecorder(context)
        val primary = IllegalStateException("w16i-p2-primary-secret")
        try {
            val first = ReviewSession(WearableIdentity("p2-first"), closeFailure = primary)
            val canonical = recorder.openSession(registry(CountingAdapter(first)), first.identity)
                as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            first.emitLive("p2-before")
            assertEquals(1L, rowCount(context, "p2-before"))
            val thrown = try {
                canonical.close()
                null
            } catch (t: Throwable) {
                t
            }
            assertSame(primary, thrown)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertSame(primary, recorder.terminalFailureOrNull())
            val liveStore = recorderField(recorder, "livePort") as DatabaseCanonicalObservationStore
            val historyStore = recorderField(recorder, "historyPort") as DatabaseCanonicalObservationStore
            assertEquals(1, liveStore.helperOpenCount)
            assertEquals(1, liveStore.helperCloseRequestedCount)
            assertEquals(1, liveStore.helperCloseCount)
            assertEquals(0, historyStore.helperOpenCount)
            assertEquals(1, historyStore.helperCloseRequestedCount)
            assertEquals(0, historyStore.helperCloseCount)

            val second = ReviewSession(WearableIdentity("p2-second"))
            val secondAdapter = CountingAdapter(second)
            val rejectedAny = recorder.openSession(registry(secondAdapter), second.identity)
            assertNotNull("terminal open returns an explicit non-null rejected wrapper", rejectedAny)
            val rejected = rejectedAny as CanonicalWearableSession
            assertTrue(rejected.isRejected)
            assertEquals(CanonicalSessionRejectionReason.TERMINAL_FAILURE, rejected.rejection?.reason)
            assertSame(primary, rejected.terminalFailureOrNull())
            assertEquals(0, secondAdapter.openCalls.get())
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)

            val reservation = WearableSessionCoordinator.reserve(WearableSessionCoordinator.JobKind.OTHER)!!
            val events = CopyOnWriteArrayList<WearableEvent>()
            val listener = WearableEventListener { events += it }
            try {
                rejected.bindTransportReservation(reservation)
                rejected.startCollection(WearableCollectionMode.FULL_RECORDING, listener)
                rejected.syncHistory(WearableSyncReason.MANUAL, listener)
                rejected.refreshMetadata(listener)
                assertFalse(rejected.requestEndActivity())
                var quiescent = false
                rejected.closeWhenQuiescent { quiescent = true }
                assertFalse(quiescent)
                assertEquals(QuiescenceCloseState.FAILED, rejected.quiescenceState)
                rejected.close()
            } finally {
                WearableSessionCoordinator.releaseReservation(reservation)
            }
            assertEquals(0, second.bindCalls.get())
            assertEquals(0, second.startCalls.get())
            assertEquals(0, second.syncCalls.get())
            assertEquals(0, second.metadataCalls.get())
            assertEquals(0, second.endCalls.get())
            assertEquals(0, second.closeCalls.get())
            assertEquals(0, second.quiescentCalls.get())
            assertNull(second.liveListener)
            val failures = events.filterIsInstance<WearableEvent.Failed>()
            assertTrue(failures.any {
                it.operation == WearableOperation.FULL_RECORDING &&
                    it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
            })
            assertTrue(failures.any {
                it.operation == WearableOperation.HISTORICAL_SYNC &&
                    it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
            })
            assertTrue(failures.any {
                it.operation == WearableOperation.METADATA_REFRESH &&
                    it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
            })
            assertTrue(failures.all { !it.failure.safeMessage.contains("primary-secret") })

            recorder.close()
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(1, liveStore.helperCloseRequestedCount)
            assertEquals(1, liveStore.helperCloseCount)
            assertEquals(1, historyStore.helperCloseRequestedCount)
            assertEquals(0, rowCount(context, "p2-second"))
            val thirdAdapter = CountingAdapter(ReviewSession(WearableIdentity("p2-third")))
            val third = recorder.openSession(registry(thirdAdapter), WearableIdentity("p2-third"))
                as CanonicalWearableSession
            assertTrue(third.isRejected)
            assertEquals(0, thirdAdapter.openCalls.get())
            println("W16I_P2_ADMISSION state=${recorder.technicalDiagnostics().state} rejectedOpens=2 " +
                "delegateCalls=0 liveCloses=${liveStore.helperCloseCount} visibleErrors=${failures.size}")
        } finally {
            try { recorder.close() } catch (_: Throwable) { }
            context.cleanup()
        }
    }

    // P2-16G-3: callback-then-delegate-exception stays terminal, keeps primary, never closes caller-owned ports.
    @Test fun p2CallbackThenDelegateExceptionIsTerminalAndExternalPortStaysOwned() {
        val context = isolated("p2-callback-throw")
        val primary = IllegalStateException("w16i-callback-then-delegate-failure")
        val external = TrackingPort()
        val recorder = WearableCanonicalRecorder(context, livePort = external, historyPort = external)
        try {
            val session = ReviewSession(
                WearableIdentity("p2-cb-device"),
                callbackThenThrow = primary,
            )
            val canonical = recorder.openSession(registry(CountingAdapter(session)), session.identity)
                as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emitLive("p2-cb-before")
            assertEquals(1, external.liveRecords.size)
            val delivered = AtomicInteger(0)
            val thrown = try {
                canonical.closeWhenQuiescent { delivered.incrementAndGet() }
                null
            } catch (t: Throwable) {
                t
            }
            assertSame(primary, thrown)
            assertEquals(1, delivered.get())
            assertEquals(1, session.quiescentCalls.get())
            assertEquals(QuiescenceCloseState.FAILED, canonical.quiescenceState)
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertSame(primary, recorder.terminalFailureOrNull())
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, external.closeCount.get())
            val rejectedAdapter = CountingAdapter(ReviewSession(WearableIdentity("p2-cb-after")))
            val rejected = recorder.openSession(registry(rejectedAdapter), WearableIdentity("p2-cb-after"))
                as CanonicalWearableSession
            assertTrue(rejected.isRejected)
            assertEquals(0, rejectedAdapter.openCalls.get())
            val direct = external.appendOne(record("p2-cb-direct"))
            assertTrue(direct is CanonicalObservationWriteOutcome.Inserted)
            recorder.close()
            assertEquals(0, external.closeCount.get())
            assertEquals(2, external.liveRecords.size)
            println("W16I_P2_CALLBACK_THROW delivered=${delivered.get()} state=${recorder.technicalDiagnostics().state} " +
                "externalCloseCount=${external.closeCount.get()} externalStillUsable=true")
        } finally {
            try { recorder.close() } catch (_: Throwable) { }
            context.cleanup()
        }
    }

    // P2-16G-4: timeout is diagnostic-only; late callback completes once; duplicate callbacks count only; no COMPLETED early.
    @Test fun p2QuiescenceTimeoutIsDiagnosticOnlyAndLateCallbackCompletesOnce() {
        val context = isolated("p2-quiesce")
        val clock = AtomicLong(1_000_000L)
        val scheduler = ManualScheduler { clock.get() }
        val external = TrackingPort()
        val recorder = WearableCanonicalRecorder(
            context,
            livePort = external,
            historyPort = external,
            quiescenceScheduler = scheduler,
            monotonicTimeMs = { clock.get() },
            quiescenceTimeoutMs = 100L,
        )
        try {
            val session = ReviewSession(WearableIdentity("p2-q-device"), deferredQuiescent = true)
            val canonical = recorder.openSession(registry(CountingAdapter(session)), session.identity)
                as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emitLive("p2-q-before")
            assertEquals(1, external.liveRecords.size)
            val delivered = AtomicInteger(0)
            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
            assertEquals(QuiescenceCloseState.AWAITING_QUIESCENCE, canonical.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, delivered.get())
            assertNull("no COMPLETED before timeout while callback absent", canonical.quiescenceState.takeIf {
                it == QuiescenceCloseState.COMPLETED
            })
            clock.addAndGet(102L)
            scheduler.fireDue()
            assertEquals(QuiescenceCloseState.TIMED_OUT, canonical.quiescenceState)
            assertEquals(1, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_timeout"])
            assertEquals(0, delivered.get())
            assertEquals(0, external.closeCount.get())
            assertEquals(1, recorder.technicalDiagnostics().pendingQuiescenceCloses)

            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(QuiescenceCloseState.COMPLETED, canonical.quiescenceState)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertEquals(0, recorder.technicalDiagnostics().timedOutQuiescenceCloses)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_late_callback"])
            session.invokeDeferred()
            assertEquals(1, delivered.get())
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["quiescence_duplicate_callback"])
            assertEquals(0, external.closeCount.get())
            assertEquals(1, external.liveRecords.size)
            val direct = external.appendOne(record("p2-q-after"))
            assertTrue(direct is CanonicalObservationWriteOutcome.Inserted)
            assertEquals(2, external.liveRecords.size)
            println("W16I_P2_QUIESCE timeoutDiagnostic=1 lateCallback=1 duplicateCallback=1 " +
                "state=${canonical.quiescenceState} delivered=${delivered.get()} externalCloses=${external.closeCount.get()}")
        } finally {
            try { recorder.close() } catch (_: Throwable) { }
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // Q4: concurrent writers, unique sample IDs and closed-store fail-closed without helper reopen/leak.
    @Test fun q4ConcurrentLiveWritesKeepUniqueSampleIdsAndClosedStoreNeverReopens() {
        val context = isolated("q4-concurrent")
        val store = DatabaseCanonicalObservationStore(context)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val perThread = 25
            val futures = (0 until 4).map { thread ->
                pool.submit<List<CanonicalObservationWriteOutcome>> {
                    start.await(5, TimeUnit.SECONDS)
                    (0 until perThread).map { index ->
                        store.appendOne(record("q4-$thread-$index", at = 1_800_000_000_000L, value = 60.0 + thread))
                    }
                }
            }
            start.countDown()
            val outcomes = futures.flatMap { it.get(30, TimeUnit.SECONDS) }
            assertEquals(100, outcomes.size)
            assertTrue(outcomes.all { it is CanonicalObservationWriteOutcome.Inserted })
            val (rows, distinct) = CirqaDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT COUNT(*), COUNT(DISTINCT sample_id) FROM observations", null
                ).use {
                    it.moveToFirst()
                    it.getLong(0) to it.getLong(1)
                }
            }
            assertEquals(100L, rows)
            assertEquals(100L, distinct)
            assertEquals(1, store.helperOpenCount)
            assertEquals(0, store.helperCloseCount)
            store.close()
            assertEquals(1, store.helperCloseRequestedCount)
            assertEquals(1, store.helperCloseCount)
            val closed = store.appendOne(record("q4-after-close")) as
                CanonicalObservationWriteOutcome.StorageFailure
            assertNull(closed.index)
            assertNull(closed.record)
            assertEquals("closed", closed.operation)
            assertEquals(CanonicalWriteFailureCategory.HELPER_LIFECYCLE, closed.category)
            assertEquals(1, store.helperOpenCount)
            assertEquals(1, store.helperCloseCount)
            assertEquals(100L, observationCount(context))
            println("W16I_Q4_CONCURRENT rows=$rows distinct=$distinct helperOpens=${store.helperOpenCount} " +
                "helperCloses=${store.helperCloseCount} closedOutcome=${closed.operation}/${closed.category} dbRowsAfter=${observationCount(context)}")
        } finally {
            pool.shutdownNow()
            try { store.close() } catch (_: Throwable) { }
            context.cleanup()
        }
    }
}
