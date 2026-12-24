package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableObservation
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Quest 2: productive canonical integration layer (live appendOne, atomic history import, typed outcomes, cancel). */
@RunWith(AndroidJUnit4::class)
class WearableCanonicalIntegrationInstrumentedTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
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
            // Unsupported live capability is a skipped/rejected observation, not invented persistence.
            assertTrue(emitted.any { it is CanonicalWearableWriteEvent.Skipped })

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
            assertTrue(rows.all { it.genericProvenance != null && it.genericProvenance!!.sourceKind == GenericObservationSourceKind.HISTORY })
        } finally {
            context.filesDir.deleteRecursively()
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
            raw.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            assertTrue(raw.emitLive("heart_rate", WearableValue.Integer(73), "bpm"))
            val live = events.filterIsInstance<CanonicalWearableWriteEvent.Live>().single()
            assertTrue(live.outcome is CanonicalObservationWriteOutcome.PersistenceUncertain)
            assertEquals("adapter event is still forwarded for the established recorder path",
                1, forwarded.count { it is WearableEvent.Measurement })
            assertTrue("no row may be invented for uncertain outcome", count(context) == 0)
            session.close()
        } finally {
            context.filesDir.deleteRecursively()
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
            context.filesDir.deleteRecursively()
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
            context.filesDir.deleteRecursively()
        }
    }

    private fun count(context: Context): Int = CirqaDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getInt(0) }
    }
}
