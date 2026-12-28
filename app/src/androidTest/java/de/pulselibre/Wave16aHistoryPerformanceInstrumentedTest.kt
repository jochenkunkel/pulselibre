package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Wave16aHistoryPerformanceInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val disk = "${prefix}_${root.name}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-$label-").toFile()
        return IsolatedContext(base, root, "w16a-$label-${System.nanoTime()}")
    }

    private class ProbeSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile("w16a-history-adapter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.HISTORICAL_SYNC))
        @Volatile private var listener: WearableEventListener? = null
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) = Unit
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            this.listener = listener
            return WearableOperationHandle { }
        }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() = Unit
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
        fun emit(index: Int) {
            listener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate",
                value = WearableValue.Integer(60L + (index % 40)),
                unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L + index * 1_000L,
                receivedAtEpochMillis = 1_800_000_000_100L + index * 1_000L,
                provenance = WearableProvenance(
                    deviceId = identity.id, protocolId = "w16a-history-protocol", decoderVersion = "w16a-1",
                    sampleId = "w16a-history-$index", vendor = "w16a-vendor",
                    sourceKind = GenericObservationSourceKind.HISTORY, qualityCode = "UNATTESTED", timeBasis = "TEST_CLOCK",
                ),
            )))
        }
        fun complete() { listener!!.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC)) }
    }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private fun forceGc() {
        Runtime.getRuntime().gc(); Thread.sleep(80)
        Runtime.getRuntime().gc(); Thread.sleep(80)
    }

    private fun runtimeStat(name: String): Long? =
        try { Debug.getRuntimeStat(name)?.toLongOrNull() } catch (_: Throwable) { null }

    private fun rowCount(context: Context, deviceId: String): Long =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE device_id = ?", arrayOf(deviceId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun measureRun(size: Int, repetition: Int) {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-mem-$size-$repetition-").toFile()
        val context = IsolatedContext(base, root, "w16a-mem-${System.nanoTime()}")
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val deviceId = "w16a-mem-$size-$repetition-${System.nanoTime()}"
            val identity = WearableIdentity(deviceId)
            val session = ProbeSession(identity)
            val adapter = object : WearableAdapter {
                override fun supports(identity: WearableIdentity) = true
                override fun profile(identity: WearableIdentity) = session.profile
                override fun openSession(identity: WearableIdentity): WearableSession = session
                override val id = "w16a-mem-adapter"
            }
            var committed = false
            var persisted = -1
            val canonical = WearableAdapters.openCanonicalSession(context, identity, { event ->
                if (event is CanonicalWearableWriteEvent.History) {
                    committed = event.report.committed
                    persisted = event.report.persistedCount
                }
            }, WearableAdapterRegistry(listOf(adapter))) as CanonicalWearableSession
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            forceGc()
            val baseline = usedHeap()
            val gcCountBefore = runtimeStat("art.gc.gc-count") ?: 0L
            val gcTimeBefore = runtimeStat("art.gc.gc-time") ?: 0L
            val blockingBefore = runtimeStat("art.gc.blocking-gc-count") ?: 0L
            val blockingTimeBefore = runtimeStat("art.gc.blocking-gc-time") ?: 0L
            val sampling = AtomicBoolean(true)
            val peak = AtomicLong(baseline)
            val sampler = Thread {
                while (sampling.get()) {
                    peak.accumulateAndGet(usedHeap()) { a, b -> maxOf(a, b) }
                    try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                }
            }
            sampler.start()
            val emitStart = System.nanoTime()
            for (i in 0 until size) session.emit(i)
            val emitMs = (System.nanoTime() - emitStart) / 1_000_000.0
            forceGc()
            val retainedBuffer = usedHeap() - baseline
            val preparedNs = AtomicLong(0L)
            val gateRequestedNs = AtomicLong(0L)
            val gateAcquiredNs = AtomicLong(0L)
            val gateReleasedNs = AtomicLong(0L)
            val beforeCommitNs = AtomicLong(0L)
            val commitPhaseStartNs = AtomicLong(0L)
            val commitPhaseEndNs = AtomicLong(0L)
            DatabaseCanonicalObservationStore.atomicWritePhaseForTest = { phase ->
                when (phase) {
                    DatabaseCanonicalObservationStore.AtomicWritePhase.PREPARED -> preparedNs.set(System.nanoTime())
                    DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_REQUESTED -> gateRequestedNs.set(System.nanoTime())
                    DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_ACQUIRED -> gateAcquiredNs.set(System.nanoTime())
                    DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_RELEASED -> gateReleasedNs.set(System.nanoTime())
                }
            }
            DatabaseCanonicalObservationStore.beforeCommitForTest = { beforeCommitNs.set(System.nanoTime()) }
            DatabaseCanonicalObservationStore.endTransactionForTest = { db ->
                commitPhaseStartNs.set(System.nanoTime())
                db.endTransaction()
                commitPhaseEndNs.set(System.nanoTime())
            }
            val commitStart = System.nanoTime()
            try {
                session.complete()
            } finally {
                val commitEnd = System.nanoTime()
                val peakDelta = peak.get() - baseline
                sampling.set(false)
                sampler.join(2_000)
                DatabaseCanonicalObservationStore.atomicWritePhaseForTest = null
                DatabaseCanonicalObservationStore.beforeCommitForTest = null
                DatabaseCanonicalObservationStore.endTransactionForTest = null
                val gcCount = (runtimeStat("art.gc.gc-count") ?: 0L) - gcCountBefore
                val gcTime = (runtimeStat("art.gc.gc-time") ?: 0L) - gcTimeBefore
                val blocking = (runtimeStat("art.gc.blocking-gc-count") ?: 0L) - blockingBefore
                val blockingTime = (runtimeStat("art.gc.blocking-gc-time") ?: 0L) - blockingTimeBefore
                val commitDone = commitPhaseEndNs.get().takeIf { it > 0L } ?: commitEnd
                forceGc()
                val residual = usedHeap() - baseline
                val rows = rowCount(context, deviceId)
                assertTrue("history commit must succeed for $size rep $repetition", committed)
                assertEquals(size, persisted)
                assertEquals(size.toLong(), rows)
                val fmt = { ns: Long -> "%.2f".format(Locale.ROOT, ns / 1_000_000.0) }
                println(
                    "W16A_HISTORY_PROFILE size=$size rep=$repetition " +
                        "completeMs=${fmt(commitEnd - commitStart)} emitMs=${"%.1f".format(Locale.ROOT, emitMs)} " +
                        "preparedBeforeGateMs=${fmt(preparedNs.get() - commitStart)} " +
                        "helperOpenMs=${fmt(gateRequestedNs.get() - preparedNs.get())} " +
                        "gateWaitMs=${fmt(gateAcquiredNs.get() - gateRequestedNs.get())} " +
                        "gateHeldMs=${fmt(gateReleasedNs.get() - gateAcquiredNs.get())} " +
                        "preCommitInsideGateMs=${fmt(beforeCommitNs.get() - gateAcquiredNs.get())} " +
                        "commitPhaseMs=${fmt(commitDone - beforeCommitNs.get())} " +
                        "endTransactionMs=${fmt(commitPhaseEndNs.get() - commitPhaseStartNs.get())} " +
                        "afterCommitToObserverMs=${fmt(commitEnd - commitDone)} " +
                        "retainedBufferBytes=$retainedBuffer sampledPeakDeltaBytes=$peakDelta " +
                        "afterCommitResidualBytes=$residual gcCountDelta=$gcCount gcTimeMsDelta=$gcTime " +
                        "blockingGcCountDelta=$blocking blockingGcTimeMsDelta=$blockingTime " +
                        "maxLimit=${WearableCanonicalRecorder.MAX_HISTORY_RECORDS} " +
                        "scope=synthetic_emulator_heap_no_hardware"
                )
            }
            canonical.close()
        } finally {
            DatabaseCanonicalObservationStore.atomicWritePhaseForTest = null
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            try { WearableCanonicalDiagnostics.clear(context) } catch (_: Throwable) { }
            context.cleanup()
        }
    }

    @Test fun measuresHistoryCommitAndMemoryAt5k25k50k100kWithThreeRepetitions() {
        for (size in listOf(5_000, 25_000, 50_000, 100_000)) {
            repeat(3) { repetition -> measureRun(size, repetition) }
        }
    }

    private fun historyRecord(deviceId: String, index: Int, atMs: Long): CanonicalObservationRecord =
        CanonicalObservationRecord(
            deviceId = deviceId, metric = "steps", measuredAtEpochMillis = atMs, value = 100.0 + index,
            unit = "count", sampleId = "w16a-mixed-$index", receivedAtEpochMillis = atMs + 50L,
            provenance = GenericObservationProvenance(
                vendor = "w16a-mixed-vendor", protocol = "w16a-mixed-protocol", decoderVersion = "w16a-1",
                sourceKind = GenericObservationSourceKind.HISTORY, qualityCode = "UNATTESTED",
                timeBasis = "DEVICE_CLOCK", schemaVersion = 1,
            ),
        )

    @Test fun realisticR1LiveLoadDuringLargeCanonicalHistoryImport() {
        val context = isolated("live-during-history")
        val historyRows = 50_000
        val offersTotal = 40
        val capacity = 64
        val liveStore = CirqaDatabaseEventLineStore(context)
        val liveLog = CirqaLocalLog(liveStore)
        val liveExecutor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = liveExecutor, capacity = capacity)
        val historyExecutor = Executors.newSingleThreadExecutor()
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(true)
        val drain = CountDownLatch(1)
        val accepted = AtomicInteger(0)
        val rejected = AtomicInteger(0)
        val persisted = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val now = System.currentTimeMillis()
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val records = (0 until historyRows).map { index ->
                historyRecord("w16a-mixed-history-device", index, now - 3_600_000L + index * 1_000L)
            }
            DatabaseCanonicalObservationStore.beforeCommitForTest = {
                if (pausedOnce.compareAndSet(true, false)) {
                    paused.countDown()
                    check(release.await(30, TimeUnit.SECONDS)) { "test did not release large history commit" }
                }
            }
            val historyStarted = System.nanoTime()
            val historyFuture = historyExecutor.submit<CanonicalObservationWriteReport> {
                DatabaseCanonicalObservationStore(context).use { it.appendAtomic(records) }
            }
            assertTrue("large history must reach held commit boundary", paused.await(30, TimeUnit.SECONDS))
            try {
                for (sequence in 0 until offersTotal) {
                    val result = queue.submit(
                        onComplete = { completion ->
                            completed.incrementAndGet()
                            when (completion) {
                                LiveWriteTaskResult.PERSISTED -> persisted.incrementAndGet()
                                LiveWriteTaskResult.NOT_PERSISTED, LiveWriteTaskResult.FAILED -> failed.incrementAndGet()
                                LiveWriteTaskResult.REJECTED -> failed.incrementAndGet()
                            }
                        }
                    ) {
                        val ok = liveLog.append("reading", mapOf(
                            "service" to 6, "bpm" to (60 + sequence % 35), "sequence" to sequence,
                            "synthetic" to true, "phase" to "w16a_live_during_history",
                        ))
                        if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                    }
                    if (result.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                    Thread.sleep(50)
                }
            } finally {
                DatabaseCanonicalObservationStore.beforeCommitForTest = null
                release.countDown()
            }
            val historyReport = historyFuture.get(60, TimeUnit.SECONDS)
            val historyMs = (System.nanoTime() - historyStarted) / 1_000_000.0
            queue.shutdown { drain.countDown() }
            assertTrue("live drain must finish", drain.await(30, TimeUnit.SECONDS))
            assertTrue("live executor must terminate", liveExecutor.awaitTermination(30, TimeUnit.SECONDS))
            val snapshot = queue.snapshot()
            assertEquals(historyRows, historyReport.persistedCount)
            assertTrue(historyReport.committed)
            assertEquals("all realistic live offers accepted", offersTotal, accepted.get())
            assertEquals("no overflow in realistic live load", 0, rejected.get())
            assertEquals("all accepted live writes persisted", offersTotal, persisted.get())
            assertEquals("no failed live writes", 0, failed.get())
            assertEquals(offersTotal, completed.get())
            assertEquals(0, snapshot.inFlight)
            CirqaDatabase(context).use { db ->
                assertEquals(offersTotal.toLong(), db.eventCount())
                assertEquals(historyRows.toLong(), db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM generic_observation_provenance WHERE device_id = 'w16a-mixed-history-device'", null
                ).use { it.moveToFirst(); it.getLong(0) })
                assertEquals("ok", db.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
            println(
                "W16A_LIVE_DURING_HISTORY historyRows=$historyRows accepted=${accepted.get()} " +
                    "rejected=${rejected.get()} persisted=${persisted.get()} failed=${failed.get()} " +
                    "completed=${completed.get()} historyElapsedMs=${"%.1f".format(Locale.ROOT, historyMs)} " +
                    "peakQueue=${snapshot.peakInFlight} maxQueue=$capacity scope=synthetic_sqlite_no_hardware"
            )
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            release.countDown()
            queue.shutdown()
            historyExecutor.shutdownNow()
            liveExecutor.shutdownNow()
            try { liveStore.close() } catch (_: Throwable) { }
            try { WearableCanonicalDiagnostics.clear(context) } catch (_: Throwable) { }
            context.cleanup()
        }
    }
}
