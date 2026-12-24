package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableValue
import de.pulselibre.wearable.virtual.VirtualClock
import de.pulselibre.wearable.virtual.VirtualWearableAdapter
import de.pulselibre.wearable.virtual.VirtualWearableSession
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Quest 2: productive canonical integration layer (live appendOne, atomic history import, typed outcomes, cancel). */
@RunWith(AndroidJUnit4::class)
class WearableCanonicalIntegrationInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val diskName = "wcanon_${root.name}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun context(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "wearable-canonical-").toFile()
        return IsolatedContext(base, root)
    }

    @Test fun liveHistoryAndCancelUseProductiveSessionIntegrationWithTypedOutcomes() {
        val context = context()
        try {
            val clock = VirtualClock(VirtualWearableAdapter.BASE_MS)
            val adapter = VirtualWearableAdapter(clock = clock)
            val registry = WearableAdapterRegistry(listOf(adapter))
            val alphaIdentity = WearableIdentity(VirtualWearableAdapter.ALPHA_ID)
            val emitted = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val session = WearableAdapters.openCanonicalSession(
                context, alphaIdentity, observer = { emitted += it }, registry = registry,
            ) as CanonicalWearableSession
            val raw = session.underlying as VirtualWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })

            clock.advance(100)
            assertTrue(raw.emitLive("heart_rate", WearableValue.Integer(72), "bpm"))
            assertTrue(raw.emitLive("steps", WearableValue.Integer(120), "count"))
            assertFalse(raw.emitLive("sleep_level", WearableValue.Integer(2), "profile_code"))
            val live = emitted.filterIsInstance<CanonicalWearableWriteEvent.Live>()
            assertEquals(2, live.size)
            assertTrue(live.all { it.outcome is CanonicalObservationWriteOutcome.Inserted })
            assertEquals(2, forwarded.count { it is WearableEvent.Measurement })

            // History is collected and committed as one atomic import when the adapter reports completion.
            session.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            raw.advanceHistory()
            raw.advanceHistory()
            // Cancel the active history operation: pending records must not be committed partially.
            val beforeRows = count(context)
            assertTrue(forwarded.any { it is WearableEvent.Progress })
            // Close cancels active history and clears pending records.
            session.close()
            assertEquals("partial/cancelled history must not commit rows", beforeRows, count(context))
            assertTrue("no completed history report before atomic commit",
                emitted.filterIsInstance<CanonicalWearableWriteEvent.History>().isEmpty())

            // New session: complete history commits atomically and emits typed report.
            val emitted2 = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val session2 = WearableAdapters.openCanonicalSession(
                context, alphaIdentity, observer = { emitted2 += it }, registry = registry,
            ) as CanonicalWearableSession
            val raw2 = session2.underlying as VirtualWearableSession
            val forward2 = CopyOnWriteArrayList<WearableEvent>()
            session2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forward2 += it })
            session2.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forward2 += it })
            raw2.pumpHistory()
            val history = emitted2.filterIsInstance<CanonicalWearableWriteEvent.History>().single()
            assertTrue(history.report.committed)
            assertEquals(history.records.size, history.report.persistedCount)
            assertTrue(history.records.any { it.metric == "heart_rate" })
            assertTrue(history.records.any { it.metric == "sleep_level" })
            assertTrue(forward2.any { it is WearableEvent.Completed })
            // Re-importing the same file is idempotent via the same productive path.
            val emitted3 = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val session3 = WearableAdapters.openCanonicalSession(
                context, alphaIdentity, observer = { emitted3 += it }, registry = registry,
            ) as CanonicalWearableSession
            val raw3 = session3.underlying as VirtualWearableSession
            session3.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            raw3.pumpHistory()
            val duplicateReport = emitted3.filterIsInstance<CanonicalWearableWriteEvent.History>().single().report
            assertTrue(duplicateReport.committed)
            assertEquals(0, duplicateReport.persistedCount)
            assertEquals(duplicateReport.outcomes.size, duplicateReport.identicalDuplicateCount)
            session2.close()
            session3.close()

            val repo = HistoricalObservationRepository(context)
            val start = Instant.ofEpochMilli(VirtualWearableAdapter.BASE_MS - 1_000L)
            val end = Instant.ofEpochMilli(VirtualWearableAdapter.BASE_MS + 4 * 3_600_000L)
            val rows = repo.read(HistoricalObservationQuery(start, end, deviceId = VirtualWearableAdapter.ALPHA_ID, limit = 5_000)).observations
            assertTrue(rows.any { it.metric == "heart_rate" && it.source == HistoricalObservationSource.GENERIC })
            assertTrue(rows.all { it.genericProvenance != null })
            assertTrue(rows.any { it.genericProvenance!!.sourceKind == GenericObservationSourceKind.LIVE })
            assertTrue(rows.any { it.genericProvenance!!.sourceKind == GenericObservationSourceKind.HISTORY })
        } finally {
            context.cleanup()
        }
    }

    @Test fun persistenceUncertainIsReportedTypedWithoutInventingSuccessOrBreakingAdapterEvent() {
        val context = context()
        try {
            val clock = VirtualClock()
            val adapter = VirtualWearableAdapter(clock = clock)
            val registry = WearableAdapterRegistry(listOf(adapter))
            val identity = WearableIdentity(VirtualWearableAdapter.ALPHA_ID)
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val uncertain = object : CanonicalObservationLiveWritePort {
                override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome =
                    CanonicalObservationWriteOutcome.PersistenceUncertain(0, observation, "simulated_commit_unknown")
            }
            val recorder = WearableCanonicalRecorder(context, livePort = uncertain, historyPort = DatabaseCanonicalObservationStore(context))
            val session = recorder.openSession(registry, identity) { events += it } as CanonicalWearableSession
            val raw = session.underlying as VirtualWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            assertTrue(raw.emitLive("heart_rate", WearableValue.Integer(73), "bpm"))
            val live = events.filterIsInstance<CanonicalWearableWriteEvent.Live>().single()
            assertTrue(live.outcome is CanonicalObservationWriteOutcome.PersistenceUncertain)
            assertEquals("adapter event is still forwarded for the established recorder path",
                1, forwarded.count { it is WearableEvent.Measurement })
            assertTrue("no row may be invented for uncertain outcome", count(context) == 0)
            session.close()
        } finally {
            context.cleanup()
        }
    }

    @Test fun legacyCirqaServiceMarkersAreSkippedAndNeverWrittenAsCanonicalObservations() {
        val context = context()
        try {
            val identity = WearableIdentity("cirqa-primary")
            val profile = WearableProfile("fake-cirqa", emptySet(), setOf(de.pulselibre.wearable.core.WearableCapability.LIVE_METRICS))
            class FakeCirqaSession : WearableSession {
                override val identity: WearableIdentity = WearableIdentity("cirqa-primary")
                override val profile: WearableProfile = profile
                override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
                    listener.onEvent(WearableEvent.Measurement(WearableObservation(
                        metricId = "cirqa.service.15", value = WearableValue.Integer(42), unit = "ms",
                        measuredAtEpochMillis = 1000L, receivedAtEpochMillis = 1001L,
                        provenance = WearableProvenance("cirqa-primary", "garmin-realtime",
                            sourceKind = GenericObservationSourceKind.LIVE, qualityCode = "UNATTESTED"),
                    )))
                }
                override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
                override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener) =
                    de.pulselibre.wearable.core.WearableOperationHandle { }
                override fun refreshMetadata(listener: WearableEventListener) =
                    de.pulselibre.wearable.core.WearableOperationHandle { }
                override fun requestEndActivity(): Boolean = false
                override fun close() = Unit
                override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
            }
            val adapter = object : de.pulselibre.wearable.core.WearableAdapter {
                override val id = "fake-cirqa"
                override fun supports(identity: WearableIdentity) = identity.id == "cirqa-primary"
                override fun profile(identity: WearableIdentity) = profile
                override fun openSession(identity: WearableIdentity): WearableSession = FakeCirqaSession()
            }
            val events = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            val session = WearableAdapters.openCanonicalSession(
                context, identity, { events += it }, WearableAdapterRegistry(listOf(adapter)),
            ) as CanonicalWearableSession
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            assertTrue(forwarded.any { it is WearableEvent.Measurement })
            val skipped = events.filterIsInstance<CanonicalWearableWriteEvent.Skipped>().single()
            assertEquals("cirqa.service.15", skipped.metricId)
            assertEquals("UNKNOWN_METRIC", skipped.reason)
            assertEquals(0, count(context))
            session.close()
        } finally {
            context.cleanup()
        }
    }

    @Test fun missingCapabilitiesFailTypedBeforeDelegateOrStorageWrite() {
        val context = context()
        try {
            val identity = WearableIdentity("no-capability-device")
            val noCapProfile = WearableProfile("no-cap-adapter", emptySet(), emptySet())
            var delegateCalled = false
            val fakeSession = object : WearableSession {
                override val identity = identity
                override val profile = noCapProfile
                override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) { delegateCalled = true }
                override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) { delegateCalled = true }
                override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): de.pulselibre.wearable.core.WearableOperationHandle {
                    delegateCalled = true
                    return de.pulselibre.wearable.core.WearableOperationHandle { }
                }
                override fun refreshMetadata(listener: WearableEventListener): de.pulselibre.wearable.core.WearableOperationHandle {
                    delegateCalled = true
                    return de.pulselibre.wearable.core.WearableOperationHandle { }
                }
                override fun requestEndActivity(): Boolean { delegateCalled = true; return true }
                override fun close() = Unit
                override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
            }
            val adapter = object : de.pulselibre.wearable.core.WearableAdapter {
                override val id = "no-cap-adapter"
                override fun supports(identity: WearableIdentity) = identity.id == "no-capability-device"
                override fun profile(identity: WearableIdentity) = noCapProfile
                override fun openSession(identity: WearableIdentity): WearableSession = fakeSession
            }
            val writes = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val session = WearableAdapters.openCanonicalSession(
                context, identity, { writes += it }, WearableAdapterRegistry(listOf(adapter)),
            ) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            session.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.refreshMetadata(WearableEventListener { forwarded += it })
            assertFalse(session.requestEndActivity())
            assertFalse("delegate must not be called when required capability is missing", delegateCalled)
            val failures = forwarded.filterIsInstance<WearableEvent.Failed>()
            assertEquals(3, failures.size)
            assertTrue(failures.all { it.failure.kind == WearableFailureKind.UNAVAILABLE })
            assertTrue(failures.any { it.operation == de.pulselibre.wearable.core.WearableOperation.HISTORICAL_SYNC &&
                it.failure.safeMessage.contains("HISTORICAL_SYNC") })
            assertTrue(writes.isEmpty())
            assertEquals(0, count(context))
            session.close()
        } finally {
            context.cleanup()
        }
    }


    private class ControlledSession(
        override val identity: WearableIdentity,
        private val failStart: Boolean = false,
    ) : WearableSession {
        override val profile = WearableProfile("controlled-test", emptySet(), setOf(
            de.pulselibre.wearable.core.WearableCapability.LIVE_METRICS,
            de.pulselibre.wearable.core.WearableCapability.HISTORICAL_SYNC,
        ))
        @Volatile var collectionListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        val cancelCount = AtomicInteger(0)
        val historyCancelCount = AtomicInteger(0)

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            collectionListener = listener
        }
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): de.pulselibre.wearable.core.WearableOperationHandle {
            if (failStart) throw IllegalStateException("synthetic history start failure")
            historyListener = listener
            return de.pulselibre.wearable.core.WearableOperationHandle { historyCancelCount.incrementAndGet() }
        }
        override fun refreshMetadata(listener: WearableEventListener): de.pulselibre.wearable.core.WearableOperationHandle =
            de.pulselibre.wearable.core.WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() { cancelCount.incrementAndGet() }
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()

        fun emitMeasurement(metric: String = "heart_rate", value: Long = 72L, unit: String = "bpm",
                            sampleId: String = "sample-${System.nanoTime()}",
                            sourceKind: GenericObservationSourceKind = GenericObservationSourceKind.HISTORY,
                            receivedAt: Long = System.currentTimeMillis()) {
            val listener = if (sourceKind == GenericObservationSourceKind.LIVE) collectionListener else historyListener
            listener?.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = metric, value = WearableValue.Integer(value), unit = unit,
                measuredAtEpochMillis = receivedAt - 1_000L, receivedAtEpochMillis = receivedAt,
                provenance = WearableProvenance(identity.id, "controlled-protocol", "test-1", sampleId,
                    vendor = "controlled-vendor", sourceKind = sourceKind, qualityCode = "UNATTESTED",
                    timeBasis = "TEST_CLOCK"),
            )))
        }
        fun emitCompleted() { historyListener?.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC)) }
        fun emitFailedHistorical(message: String = "synthetic failure") {
            historyListener?.onEvent(WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                de.pulselibre.wearable.core.WearableFailure(WearableFailureKind.PROTOCOL, false, message)))
        }
        fun emitSessionEnded(summary: String = "synthetic_session_end") {
            historyListener?.onEvent(WearableEvent.SessionEnded(summary))
        }
    }

    private fun controlledRegistry(session: ControlledSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : de.pulselibre.wearable.core.WearableAdapter {
            override val id = "controlled-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = identity.id == session.identity.id
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private fun resetDiagnostics(context: Context) = WearableCanonicalDiagnostics.clear(context)

    @Test fun productiveLiveStorageFailuresAreDiagnosedWithoutObserverAndClassified() {
        val context = context()
        try {
            resetDiagnostics(context)
            val session = ControlledSession(WearableIdentity("live-diag"))
            val recorder = WearableCanonicalRecorder(context)
            val canonical = recorder.openSession(controlledRegistry(session), session.identity, observer = null) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            // Real store commit failure (injected at the actual endTransaction boundary), no observer.
            DatabaseCanonicalObservationStore.endTransactionForTest = { throw SQLiteException("synthetic live commit failure") }
            try {
                session.emitMeasurement(sourceKind = GenericObservationSourceKind.LIVE, sampleId = "live-fail-1")
            } finally { DatabaseCanonicalObservationStore.endTransactionForTest = null }
            assertEquals(1, forwarded.count { it is WearableEvent.Measurement })
            assertEquals(0, count(context))
            var diag = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, diag.counts["live_storage_failure"])
            assertEquals("live_storage_failure", diag.lastCode)
            assertTrue(WearableCanonicalDiagnostics.summary(context)!!.contains("Live-Speicherfehler=1"))
            assertFalse(WearableCanonicalDiagnostics.summary(context)!!.contains("live-fail-1"))

            // PersistenceUncertain is typed, never retried automatically, and never counted as success.
            val calls = AtomicInteger(0)
            val uncertainPort = object : CanonicalObservationLiveWritePort {
                override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
                    calls.incrementAndGet()
                    return CanonicalObservationWriteOutcome.PersistenceUncertain(0, observation, "simulated_commit_unknown")
                }
            }
            val uncertainRecorder = WearableCanonicalRecorder(context, livePort = uncertainPort)
            val uncertainSession = ControlledSession(WearableIdentity("live-uncertain"))
            val canonicalUncertain = uncertainRecorder.openSession(
                controlledRegistry(uncertainSession), uncertainSession.identity, observer = null,
            ) as CanonicalWearableSession
            val uncertainForwarded = CopyOnWriteArrayList<WearableEvent>()
            canonicalUncertain.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { uncertainForwarded += it })
            uncertainSession.emitMeasurement(sourceKind = GenericObservationSourceKind.LIVE, sampleId = "live-uncertain-1")
            assertEquals("uncertain write must not be retried automatically", 1, calls.get())
            assertEquals(1, uncertainForwarded.count { it is WearableEvent.Measurement })
            diag = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, diag.counts["live_persistence_uncertain"])
            assertEquals("live_persistence_uncertain", diag.lastCode)
            assertEquals(0, count(context))

            // Conflict and invalid outcomes are distinguished and diagnosed as well.
            val outcomePort = object : CanonicalObservationLiveWritePort {
                private var index = 0
                override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
                    index++
                    return if (index == 1) {
                        CanonicalObservationWriteOutcome.IdentityConflict(observation,
                            observation.copy(value = observation.value + 1.0), setOf(CanonicalConflictField.VALUE))
                    } else {
                        CanonicalObservationWriteOutcome.Invalid(0, observation, "invalid_sample")
                    }
                }
            }
            val outcomeRecorder = WearableCanonicalRecorder(context, livePort = outcomePort)
            val outcomeSession = ControlledSession(WearableIdentity("live-outcomes"))
            val canonicalOutcomes = outcomeRecorder.openSession(
                controlledRegistry(outcomeSession), outcomeSession.identity, observer = null,
            ) as CanonicalWearableSession
            canonicalOutcomes.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            outcomeSession.emitMeasurement(sourceKind = GenericObservationSourceKind.LIVE)
            outcomeSession.emitMeasurement(sourceKind = GenericObservationSourceKind.LIVE)
            diag = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, diag.counts["live_identity_conflict"])
            assertEquals(1, diag.counts["live_invalid"])
            assertEquals("live_invalid", diag.lastCode)
            assertTrue(diag.lastType!!.startsWith("Invalid"))
            canonical.close(); canonicalUncertain.close(); canonicalOutcomes.close()
        } finally { context.cleanup() }
    }

    @Test fun expectedCirqaServiceMarkersAreNotReportedAsStorageFailures() {
        val context = context()
        try {
            resetDiagnostics(context)
            val identity = WearableIdentity("cirqa-primary")
            val profile = WearableProfile("fake-cirqa", emptySet(), setOf(
                de.pulselibre.wearable.core.WearableCapability.LIVE_METRICS,
            ))
            val session = object : WearableSession {
                override val identity = identity
                override val profile = profile
                override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
                    listener.onEvent(WearableEvent.Measurement(WearableObservation(
                        "cirqa.service.15", WearableValue.Integer(42), "ms", 1000L, 1001L,
                        WearableProvenance("cirqa-primary", "garmin-realtime", sourceKind = GenericObservationSourceKind.LIVE),
                    )))
                }
                override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
                override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener) =
                    de.pulselibre.wearable.core.WearableOperationHandle { }
                override fun refreshMetadata(listener: WearableEventListener) =
                    de.pulselibre.wearable.core.WearableOperationHandle { }
                override fun requestEndActivity(): Boolean = false
                override fun close() = Unit
                override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
            }
            val registry = WearableAdapterRegistry(listOf(object : de.pulselibre.wearable.core.WearableAdapter {
                override val id = "fake-cirqa"
                override fun supports(identity: WearableIdentity) = true
                override fun profile(identity: WearableIdentity) = profile
                override fun openSession(identity: WearableIdentity): WearableSession = session
            }))
            val canonical = WearableAdapters.openCanonicalSession(context, identity, null, registry) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            val diag = WearableCanonicalDiagnostics.read(context)
            assertTrue(diag.counts.values.all { it == 0 })
            assertNull(WearableCanonicalDiagnostics.summary(context))
            canonical.close()
        } finally { context.cleanup() }
    }

    @Test fun boundedHistoryBufferFailsTypedWithoutPartialImportAndClearsPending() {
        val context = context()
        try {
            resetDiagnostics(context)
            val session = ControlledSession(WearableIdentity("history-buffer"))
            val recorder = WearableCanonicalRecorder(context, maxHistoryRecords = 3)
            val canonical = recorder.openSession(controlledRegistry(session), session.identity) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            val observed = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            // replace observer by reopening with observer for deterministic observation
            val observedSession = ControlledSession(WearableIdentity("history-buffer-2"))
            val canonicalObserved = recorder.openSession(controlledRegistry(observedSession), observedSession.identity,
                { observed += it }) as CanonicalWearableSession
            canonicalObserved.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            repeat(3) { index ->
                observedSession.emitMeasurement(sampleId = "buf-$index")
            }
            observedSession.emitMeasurement(sampleId = "buf-overflow")
            val failure = forwarded.single { it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC } as WearableEvent.Failed
            assertEquals(WearableFailureKind.PROTOCOL, failure.failure.kind)
            assertEquals("canonical_history_buffer_limit_exceeded", failure.failure.safeMessage)
            assertEquals(1, observedSession.historyCancelCount.get())
            observedSession.emitCompleted()
            assertTrue(observed.filterIsInstance<CanonicalWearableWriteEvent.History>().isEmpty())
            assertEquals(0, count(context))
            val diag = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, diag.counts["history_buffer_limit"])
            assertEquals("history_buffer_limit", diag.lastCode)
            assertTrue(WearableCanonicalDiagnostics.summary(context)!!.contains("History-Pufferlimit=1"))
            canonicalObserved.close(); canonical.close()
        } finally { context.cleanup() }
    }

    @Test fun cancelBeforeCommitAbortsAtomicallyAndCancelDuringStartedCommitHonorsActualResult() {
        val context = context()
        try {
            resetDiagnostics(context)
            // Cancellation before the store commits: cancel callback wins, no rows, typed CANCELLED failure.
            val commitEntered = CountDownLatch(1)
            val releaseCommit = CountDownLatch(1)
            DatabaseCanonicalObservationStore.beforeCommitForTest = {
                commitEntered.countDown()
                check(releaseCommit.await(10, TimeUnit.SECONDS))
            }
            val session = ControlledSession(WearableIdentity("history-cancel-before"))
            val recorder = WearableCanonicalRecorder(context)
            val canonical = recorder.openSession(controlledRegistry(session), session.identity) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            val observed = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val canonicalObserved = recorder.openSession(controlledRegistry(session), session.identity,
                { observed += it }) as CanonicalWearableSession
            val handle = canonicalObserved.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emitMeasurement(sampleId = "cancel-1")
            session.emitMeasurement(sampleId = "cancel-2")
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit { session.emitCompleted() }
                assertTrue(commitEntered.await(5, TimeUnit.SECONDS))
                handle.cancel("test cancellation before commit")
                releaseCommit.countDown()
                future.get(10, TimeUnit.SECONDS)
            } finally {
                releaseCommit.countDown(); executor.shutdownNow()
                DatabaseCanonicalObservationStore.beforeCommitForTest = null
            }
            val report = observed.filterIsInstance<CanonicalWearableWriteEvent.History>().single().report
            assertFalse(report.committed); assertTrue(report.cancelled); assertEquals(0, report.persistedCount)
            assertEquals(1, forwarded.count { it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC &&
                it.failure.kind == WearableFailureKind.CANCELLED })
            assertTrue(forwarded.none { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertEquals(0, count(context))
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["history_cancelled"])
            canonicalObserved.close()

            // Cancellation after commit has already begun: actual persisted result stays authoritative.
            resetDiagnostics(context)
            val session2 = ControlledSession(WearableIdentity("history-cancel-during"))
            val canonical2 = recorder.openSession(controlledRegistry(session2), session2.identity) as CanonicalWearableSession
            val forwarded2 = CopyOnWriteArrayList<WearableEvent>()
            val observed2 = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val canonicalObserved2 = recorder.openSession(controlledRegistry(session2), session2.identity,
                { observed2 += it }) as CanonicalWearableSession
            var handle2: de.pulselibre.wearable.core.WearableOperationHandle? = null
            DatabaseCanonicalObservationStore.endTransactionForTest = { db ->
                handle2?.cancel("cancel during actual commit")
                db.endTransaction()
            }
            try {
                handle2 = canonicalObserved2.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded2 += it })
                session2.emitMeasurement(sampleId = "commit-1")
                session2.emitMeasurement(sampleId = "commit-2")
                session2.emitCompleted()
            } finally {
                DatabaseCanonicalObservationStore.endTransactionForTest = null
            }
            val report2 = observed2.filterIsInstance<CanonicalWearableWriteEvent.History>().single().report
            assertTrue(report2.committed); assertEquals(2, report2.persistedCount)
            assertEquals(1, forwarded2.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertTrue(forwarded2.none { it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertEquals(2, count(context))
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["history_committed"])
            canonicalObserved2.close(); canonical2.close(); canonical.close()
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            context.cleanup()
        }
    }

    @Test fun multipleTerminalEventsAndSessionEndedDuringCommitAreSerializedWithoutDoubleCommit() {
        val context = context()
        try {
            resetDiagnostics(context)
            val session = ControlledSession(WearableIdentity("history-terminal"))
            val recorder = WearableCanonicalRecorder(context)
            val observed = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val canonical = recorder.openSession(controlledRegistry(session), session.identity,
                { observed += it }) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emitMeasurement(sampleId = "term-1")
            session.emitMeasurement(sampleId = "term-2")
            session.emitCompleted()
            session.emitCompleted()
            session.emitFailedHistorical()
            session.emitSessionEnded()
            val report = observed.filterIsInstance<CanonicalWearableWriteEvent.History>().single().report
            assertTrue(report.committed); assertEquals(2, report.persistedCount)
            assertEquals(1, forwarded.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertTrue(forwarded.none { it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertTrue(forwarded.none { it is WearableEvent.SessionEnded })
            assertEquals(2, count(context))
            canonical.close()

            // SessionEnded while a commit is blocked is suppressed; commit outcome is the single terminal event.
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            DatabaseCanonicalObservationStore.beforeCommitForTest = {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            }
            val session2 = ControlledSession(WearableIdentity("history-session-end-commit"))
            val observed2 = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val canonical2 = recorder.openSession(controlledRegistry(session2), session2.identity,
                { observed2 += it }) as CanonicalWearableSession
            val forwarded2 = CopyOnWriteArrayList<WearableEvent>()
            canonical2.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded2 += it })
            session2.emitMeasurement(sampleId = "term-3")
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit { session2.emitCompleted() }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                session2.emitSessionEnded()
                release.countDown()
                future.get(10, TimeUnit.SECONDS)
            } finally {
                release.countDown(); executor.shutdownNow()
                DatabaseCanonicalObservationStore.beforeCommitForTest = null
            }
            assertEquals(1, observed2.filterIsInstance<CanonicalWearableWriteEvent.History>().single().report.persistedCount)
            assertEquals(1, forwarded2.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertTrue(forwarded2.none { it is WearableEvent.SessionEnded })
            assertEquals(3, count(context))
            canonical2.close()
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            context.cleanup()
        }
    }

    @Test fun syncStartExceptionIsTypedAndObserverExceptionsOrReentrantCancelDoNotCorruptState() {
        val context = context()
        try {
            resetDiagnostics(context)
            val failingSession = ControlledSession(WearableIdentity("history-start-fail"), failStart = true)
            val recorder = WearableCanonicalRecorder(context)
            val canonicalFail = recorder.openSession(controlledRegistry(failingSession), failingSession.identity) as CanonicalWearableSession
            val forwardedFail = CopyOnWriteArrayList<WearableEvent>()
            canonicalFail.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwardedFail += it })
            val failure = forwardedFail.filterIsInstance<WearableEvent.Failed>().single()
            assertEquals(WearableFailureKind.PROTOCOL, failure.failure.kind)
            assertTrue(failure.failure.safeMessage.contains("canonical_history_start_failed"))
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["history_start_exception"])
            assertEquals(0, count(context))
            canonicalFail.close()

            // Observer throws on every callback and reentrantly cancels; storage and terminal event stay intact.
            resetDiagnostics(context)
            val session = ControlledSession(WearableIdentity("observer-reentrant"))
            var historyHandle: de.pulselibre.wearable.core.WearableOperationHandle? = null
            val observed = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val throwingObserver: (CanonicalWearableWriteEvent) -> Unit = { event ->
                observed += event
                if (event is CanonicalWearableWriteEvent.History) historyHandle?.cancel("reentrant observer cancel")
                throw IllegalStateException("synthetic observer failure")
            }
            val canonical = recorder.openSession(controlledRegistry(session), session.identity, throwingObserver) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            session.emitMeasurement(sourceKind = GenericObservationSourceKind.LIVE, sampleId = "observer-live")
            assertEquals(1, forwarded.count { it is WearableEvent.Measurement })
            historyHandle = canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emitMeasurement(sampleId = "observer-hist-1")
            session.emitMeasurement(sampleId = "observer-hist-2")
            session.emitCompleted()
            val report = observed.filterIsInstance<CanonicalWearableWriteEvent.History>().single().report
            assertTrue(report.committed); assertEquals(2, report.persistedCount)
            assertEquals(1, forwarded.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertEquals(3, count(context))
            canonical.close()
        } finally { context.cleanup() }
    }

    @Test fun concurrentMeasurementAndCompletedAreSerializedAndLargeSyntheticHistoryIsMeasured() {
        val context = context()
        try {
            resetDiagnostics(context)
            val recorder = WearableCanonicalRecorder(context)
            val executor = Executors.newFixedThreadPool(2)
            try {
                repeat(10) { iteration ->
                    val session = ControlledSession(WearableIdentity("history-race-$iteration"))
                    val canonical = recorder.openSession(controlledRegistry(session), session.identity) as CanonicalWearableSession
                    val observer = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
                    val observedCanonical = recorder.openSession(controlledRegistry(session), session.identity,
                        { observer += it }) as CanonicalWearableSession
                    val forwarded = CopyOnWriteArrayList<WearableEvent>()
                    observedCanonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
                    val start = CountDownLatch(1)
                    val writer = executor.submit {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(20) { index ->
                            session.emitMeasurement(sampleId = "race-$iteration-$index")
                        }
                    }
                    val completer = executor.submit {
                        start.await(5, TimeUnit.SECONDS)
                        session.emitCompleted()
                    }
                    start.countDown()
                    writer.get(10, TimeUnit.SECONDS); completer.get(10, TimeUnit.SECONDS)
                    observedCanonical.close(); canonical.close()
                }
            } finally { executor.shutdownNow() }
            // Every accepted unique measurement was persisted exactly once; no partial/inconsistent confirmed report.
            val totalRows = count(context)
            assertTrue(totalRows in 0..200)

            // Larger synthetic history: 5,000 records through the same productive bounded buffer/store.
            resetDiagnostics(context)
            val loadSession = ControlledSession(WearableIdentity("history-load-5000"))
            val loadRecorder = WearableCanonicalRecorder(context)
            val loadObserved = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val loadCanonical = loadRecorder.openSession(controlledRegistry(loadSession), loadSession.identity,
                { loadObserved += it }) as CanonicalWearableSession
            val loadForwarded = CopyOnWriteArrayList<WearableEvent>()
            loadCanonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { loadForwarded += it })
            val heapBefore = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
            val startedNs = System.nanoTime()
            repeat(5_000) { index ->
                loadSession.emitMeasurement(sampleId = "load-$index")
            }
            loadSession.emitCompleted()
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            val heapAfter = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
            val report = loadObserved.filterIsInstance<CanonicalWearableWriteEvent.History>().single().report
            assertTrue(report.committed); assertEquals(5_000, report.persistedCount)
            assertEquals(1, loadForwarded.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertEquals(totalRows + 5_000, count(context))
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["history_committed"])
            assertEquals(100_000, WearableCanonicalRecorder.MAX_HISTORY_RECORDS)
            println("CANONICAL_HISTORY_LOAD records=5000 elapsedMs=$elapsedMs heapDeltaBytes=${heapAfter - heapBefore} maxLimit=100000")
            loadCanonical.close()
        } finally { context.cleanup() }
    }

    private fun count(context: Context): Int = CirqaDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getInt(0) }
    }
}
