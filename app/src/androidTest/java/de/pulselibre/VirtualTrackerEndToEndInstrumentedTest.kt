package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPort
import de.pulselibre.activities.HistoricalObservationSportSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.activities.recognition.SportSignalAnalyzer
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableOperation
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end generic virtual tracker through productive canonical storage and read ports.
 * Uses only an isolated temporary SQLite file; no Cirqa/Garmin adapter implementation, no BLE, no production DB.
 */
@RunWith(AndroidJUnit4::class)
class VirtualTrackerEndToEndInstrumentedTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun measurements(events: List<WearableEvent>) =
        events.filterIsInstance<WearableEvent.Measurement>().map { it.observation }

    @Test fun virtualTrackerRunsDiscoverLiveHistoryPersistReadAnalyzeReconnectAndShutdown() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "virtual-tracker-e2e-").toFile()
        val context = IsolatedContext(base, root)
        val clock = VirtualClock(VirtualWearableAdapter.BASE_MS)
        val tracker = VirtualWearableAdapter(clock = clock)
        val registry = WearableAdapterRegistry(listOf(tracker))
        try {
            // 1-3: discover, select, start sessions through the common adapter registry.
            val discovered = tracker.discover()
            assertEquals(listOf(VirtualWearableAdapter.ALPHA_ID, VirtualWearableAdapter.BETA_ID),
                discovered.map { it.identity.id })
            val alphaIdentity = discovered[0].identity
            val betaIdentity = discovered[1].identity
            assertEquals(tracker, registry.adapterFor(alphaIdentity))
            assertEquals(tracker, registry.adapterFor(betaIdentity))
            assertTrue(WearableCapability.HISTORICAL_SYNC in discovered[0].profile.capabilities)
            assertTrue(WearableCapability.DEVICE_METADATA !in discovered[1].profile.capabilities)

            val alphaEvents = CopyOnWriteArrayList<WearableEvent>()
            val betaEvents = CopyOnWriteArrayList<WearableEvent>()
            val alphaSession = tracker.openSession(alphaIdentity) as VirtualWearableSession
            val betaSession = tracker.openSession(betaIdentity) as VirtualWearableSession
            val alphaListener = WearableEventListener { alphaEvents += it }
            val betaListener = WearableEventListener { betaEvents += it }
            alphaSession.startCollection(WearableCollectionMode.FULL_RECORDING, alphaListener)
            betaSession.startCollection(WearableCollectionMode.FULL_RECORDING, betaListener)

            // 4: live events; missing capability must not invent metrics.
            clock.advance(100)
            assertTrue(alphaSession.emitLive("heart_rate", WearableValue.Integer(72), "bpm"))
            assertTrue(alphaSession.emitLive("steps", WearableValue.Integer(120), "count"))
            assertFalse(alphaSession.emitLive("sleep_level", WearableValue.Integer(2), "profile_code"))
            assertTrue(betaSession.emitLive("heart_rate", WearableValue.Integer(85), "bpm"))
            assertTrue(betaSession.emitLive("speed", WearableValue.Scalar(3.5), "m/s"))
            assertFalse(betaSession.emitLive("steps", WearableValue.Integer(1), "count"))
            assertEquals(2, measurements(alphaEvents).size)
            assertEquals(2, measurements(betaEvents).size)
            assertTrue(alphaEvents.any { it is WearableEvent.Failed && it.failure.kind == WearableFailureKind.UNAVAILABLE })
            assertTrue(betaEvents.any { it is WearableEvent.Failed && it.failure.kind == WearableFailureKind.UNAVAILABLE })

            // 5: history; alpha full; beta interrupted after first observation, then refetched after reconnect.
            alphaSession.syncHistory(WearableSyncReason.MANUAL, alphaListener)
            alphaSession.pumpHistory()
            val alphaCompleted = alphaEvents.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC }
            assertEquals(1, alphaCompleted)
            assertEquals(13, measurements(alphaEvents).size) // 2 live + 11 history

            betaSession.syncHistory(WearableSyncReason.MANUAL, betaListener)
            assertTrue(betaSession.advanceHistory()) // beta-hr-0 emitted
            assertEquals(3, measurements(betaEvents).size) // 2 live + first history observation
            val partialBetaRecords = measurements(betaEvents).mapNotNull { it.toCanonicalObservationRecord() }
            assertEquals(3, partialBetaRecords.size)
            betaSession.loseConnection()
            assertFalse(betaSession.advanceHistory())
            assertTrue(betaEvents.any {
                it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC &&
                    it.failure.kind == WearableFailureKind.CONNECTION && it.failure.retryable
            })
            assertFalse("interrupted history must not report completed",
                betaEvents.any { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertTrue(betaEvents.any { it is WearableEvent.SessionEnded })
            assertTrue(betaSession.reconnect())
            betaSession.syncHistory(WearableSyncReason.AUTOMATIC, betaListener)
            betaSession.pumpHistory()
            assertTrue(betaEvents.any { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            val fullBetaRecords = measurements(betaEvents).mapNotNull { it.toCanonicalObservationRecord() }
            assertEquals("full refetch contains the duplicate first sample too", 11, fullBetaRecords.size)

            // 6-7: generic conversion + productive canonical storage adapter (existing observations table; idempotent).
            val alphaRecords = measurements(alphaEvents).mapNotNull { it.toCanonicalObservationRecord() }
            assertTrue(alphaRecords.any { it.metric == "sleep_level" })
            assertFalse(fullBetaRecords.any { it.metric == "sleep_level" || it.metric == "steps" })
            val store = DatabaseCanonicalObservationStore(context)
            assertEquals(13, store.appendAtomic(alphaRecords).persistedCount)
            assertEquals(3, store.appendAtomic(partialBetaRecords).persistedCount)
            assertEquals("refetch inserts only the seven missing rows", 7,
                store.appendAtomic(fullBetaRecords).persistedCount)
            val repeated = store.appendAtomic(alphaRecords + fullBetaRecords)
            assertTrue(repeated.committed && repeated.persistedCount == 0)
            assertEquals(0, repeated.conflictCount + repeated.invalidCount + repeated.storageFailureCount)

            // 8: existing canonical read ports see both synthetic devices and all observations.
            val repository = HistoricalObservationRepository(context)
            val start = Instant.ofEpochMilli(VirtualWearableAdapter.BASE_MS - 1_000L)
            val end = Instant.ofEpochMilli(VirtualWearableAdapter.BASE_MS + 4 * 3_600_000L)
            val query = HistoricalObservationQuery(start, end, limit = 5_000)
            val page = repository.read(query)
            assertEquals(23, page.observations.size)
            assertNull(page.next)
            assertNull("canonical storage adapter does not claim a pinned snapshot", page.snapshotVersion)
            assertEquals(23L, repository.count(HistoricalObservationCountQuery(start, end)))
            assertEquals(setOf(alphaIdentity.id, betaIdentity.id), page.observations.map { it.deviceId }.toSet())
            assertTrue(page.observations.all {
                it.provenance == null && it.source == HistoricalObservationSource.GENERIC &&
                    it.genericProvenance != null
            })
            assertTrue(page.observations.all {
                val p = it.genericProvenance!!
                p.vendor == "virtual-synthetic" && p.protocol == "virtual-synthetic-protocol" &&
                    p.decoderVersion == "virtual-1" && p.qualityCode == "UNATTESTED" &&
                    p.timeBasis == "SYNTHETIC_CLOCK" && p.schemaVersion == 1
            })
            assertTrue(page.observations.any { it.genericProvenance!!.sourceKind == GenericObservationSourceKind.LIVE })
            assertTrue(page.observations.any { it.genericProvenance!!.sourceKind == GenericObservationSourceKind.HISTORY })
            assertTrue(page.observations.all { it.qualityKind == HistoricalObservationQuality.UNKNOWN })
            assertEquals(ObservationMetadataAvailability.PROVEN, page.observations.first().provenanceAvailability)
            assertEquals(ObservationMetadataAvailability.UNKNOWN, page.observations.first().qualityAvailability)
            assertEquals(ObservationMetadataAvailability.PROVEN, page.observations.first().sampleIdAvailability)
            assertTrue(repository.read(query.copy(source = HistoricalObservationSource.FIT)).observations.isEmpty())
            assertTrue(repository.read(query.copy(source = HistoricalObservationSource.UNATTRIBUTED)).observations.isEmpty())
            assertEquals(23, repository.read(query.copy(source = HistoricalObservationSource.GENERIC)).observations.size)
            val alphaOnly = repository.read(HistoricalObservationQuery(start, end, deviceId = alphaIdentity.id, limit = 5_000))
            assertEquals(13, alphaOnly.observations.size)
            val betaOnly = repository.read(HistoricalObservationQuery(start, end, deviceId = betaIdentity.id, limit = 5_000))
            assertEquals(10, betaOnly.observations.size) // 2 live + 8 unique history, duplicate ignored

            // 9: productive derived projection and legacy-path gap are explicit.
            CirqaDatabase(context).use { database ->
                val unified = UnifiedMeasurements(database.writableDatabase)
                assertTrue(unified.refreshForRead())
                val importedHeartRate = unified.points(
                    MeasurementOrigin.IMPORT, "heart_rate", VirtualWearableAdapter.BASE_MS - 1_000L,
                    VirtualWearableAdapter.BASE_MS + 4 * 3_600_000L,
                )
                assertEquals(12, importedHeartRate.size)
                assertTrue(unified.points(MeasurementOrigin.BAND, "heart_rate",
                    VirtualWearableAdapter.BASE_MS - 1_000L, VirtualWearableAdapter.BASE_MS + 4 * 3_600_000L).isEmpty())
                assertTrue(unified.points(MeasurementOrigin.LIVE, "heart_rate",
                    VirtualWearableAdapter.BASE_MS - 1_000L, VirtualWearableAdapter.BASE_MS + 4 * 3_600_000L).isEmpty())
            }
            val legacySportPort = DatabaseSportRecognitionSignalsReadPort(context)
            val window = SportRecognitionSignalsRequest(VirtualWearableAdapter.BASE_MS, VirtualWearableAdapter.BASE_MS + 60_000L)
            val legacySignals = legacySportPort.read(window)
            assertTrue("CIRQA-specific sport port filters only BAND/LIVE and cannot see generic vendor rows",
                legacySignals.heartRate.isEmpty() && legacySignals.speed.isEmpty() && legacySignals.steps.isEmpty())

            // 10: generic analysis works through canonical read port and existing sport analyzer.
            val genericAlphaPort = HistoricalObservationSportSignalsReadPort(repository, de.pulselibre.activities.SportSignalDeviceSelection.Single(alphaIdentity.id))
            val alphaSignals = genericAlphaPort.read(window)
            assertEquals(7, alphaSignals.heartRate.size) // 6 history + 1 live
            assertEquals(3, alphaSignals.steps.size) // 2 history + 1 live
            assertTrue(alphaSignals.speed.isEmpty())
            val alphaVector = SportSignalAnalyzer.vector(VirtualWearableAdapter.BASE_MS,
                VirtualWearableAdapter.BASE_MS + 60_000L, emptyList(), genericAlphaPort)
            assertNotNull(alphaVector)
            assertNotNull(alphaVector!!.get(SportRecognition.Feature.HR_IQR))
            assertNull("alpha has no speed capability/value", alphaVector.get(SportRecognition.Feature.SPEED_MEDIAN))
            val genericBetaPort = HistoricalObservationSportSignalsReadPort(repository, de.pulselibre.activities.SportSignalDeviceSelection.Single(betaIdentity.id))
            val betaSignals = genericBetaPort.read(window)
            assertEquals(5, betaSignals.heartRate.size) // 4 history + 1 live
            assertEquals(5, betaSignals.speed.size)
            assertTrue(betaSignals.steps.isEmpty())
            val betaVector = SportSignalAnalyzer.vector(VirtualWearableAdapter.BASE_MS,
                VirtualWearableAdapter.BASE_MS + 60_000L, emptyList(), genericBetaPort)
            assertNotNull(betaVector)
            assertNotNull(betaVector!!.get(SportRecognition.Feature.HR_IQR))
            assertNotNull(betaVector.get(SportRecognition.Feature.SPEED_MEDIAN))

            // 11: metadata only from devices that report it.
            alphaEvents.clear()
            alphaSession.refreshMetadata(alphaListener)
            assertEquals(3, alphaEvents.filterIsInstance<WearableEvent.Metadata>().single().values.size)
            assertEquals(1, alphaEvents.count { it is WearableEvent.Completed && it.operation == WearableOperation.METADATA_REFRESH })
            betaEvents.clear()
            betaSession.refreshMetadata(betaListener)
            assertEquals(WearableFailureKind.UNAVAILABLE, betaEvents.filterIsInstance<WearableEvent.Failed>().single().failure.kind)

            // 12: ordered shutdown invokes quiescence callbacks only after active operations are finished.
            var alphaQuiescent = 0
            var betaQuiescent = 0
            alphaSession.closeWhenQuiescent { alphaQuiescent++ }
            betaSession.closeWhenQuiescent { betaQuiescent++ }
            assertEquals(1, alphaQuiescent)
            assertEquals(1, betaQuiescent)
            assertFalse(alphaSession.emitLive("heart_rate", WearableValue.Integer(70), "bpm"))
            assertFalse(betaSession.emitLive("heart_rate", WearableValue.Integer(70), "bpm"))
        } finally {
            root.deleteRecursively()
        }
    }
}
