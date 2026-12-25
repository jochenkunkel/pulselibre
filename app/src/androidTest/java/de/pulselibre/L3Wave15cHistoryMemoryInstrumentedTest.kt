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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent Welle-15C Quest-5 memory measurements of the bounded history buffer. Synthetic isolated data only. */
internal object L3HistoryMemoryProbe {
    const val BASE_MS = 1_800_000_000_000L

    class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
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
            val diskName = "l3h_${root.name}_$name"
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

    class ProbeSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile("l3-mem-adapter", setOf(WearableTransport.SYNTHETIC),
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
                measuredAtEpochMillis = BASE_MS + index * 1_000L,
                receivedAtEpochMillis = BASE_MS + index * 1_000L + 100L,
                provenance = WearableProvenance(
                    deviceId = identity.id,
                    protocolId = "l3-mem-protocol",
                    decoderVersion = "l3-mem-1",
                    sampleId = "l3-mem-$index",
                    vendor = "l3-mem-vendor",
                    sourceKind = GenericObservationSourceKind.HISTORY,
                    qualityCode = "UNATTESTED",
                    timeBasis = "TEST_CLOCK",
                ),
            )))
        }
        fun complete() { listener!!.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC)) }
    }

    fun usedHeap(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    fun forceGc() {
        Runtime.getRuntime().gc()
        Thread.sleep(80)
        Runtime.getRuntime().gc()
        Thread.sleep(80)
    }

    fun stat(name: String): Long? = try { Debug.getRuntimeStat(name)?.toLongOrNull() } catch (_: Throwable) { null }

    fun rowCount(context: Context, deviceId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE device_id = ?", arrayOf(deviceId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    fun run(size: Int, includeCancellation: Boolean = true) {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3-mem-$size-").toFile()
        val context = IsolatedContext(base, root)
        try {
            // Warm up the schema so first-open DDL is not part of the buffer heap measurement.
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val deviceId = "l3-mem-device-$size-${System.nanoTime()}"
            val identity = WearableIdentity(deviceId)
            val session = ProbeSession(identity)
            val adapter = object : WearableAdapter {
                override val id = "l3-mem-adapter"
                override fun supports(identity: WearableIdentity) = true
                override fun profile(identity: WearableIdentity) = session.profile
                override fun openSession(identity: WearableIdentity): WearableSession = session
            }
            val registry = WearableAdapterRegistry(listOf(adapter))
            var committed = false
            var persisted = -1
            val canonical = WearableAdapters.openCanonicalSession(context, identity, { event ->
                if (event is CanonicalWearableWriteEvent.History) {
                    committed = event.report.committed
                    persisted = event.report.persistedCount
                }
            }, registry) as CanonicalWearableSession
            val handle = canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            forceGc()
            val baseline = usedHeap()
            val gcCountBefore = stat("art.gc.gc-count") ?: 0L
            val gcTimeBefore = stat("art.gc.gc-time") ?: 0L
            val blockingGcCountBefore = stat("art.gc.blocking-gc-count") ?: 0L
            val blockingGcTimeBefore = stat("art.gc.blocking-gc-time") ?: 0L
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
            val commitStart = System.nanoTime()
            session.complete()
            val commitMs = (System.nanoTime() - commitStart) / 1_000_000.0
            val peakDelta = peak.get() - baseline
            sampling.set(false)
            sampler.join(2_000)
            val gcCount = (stat("art.gc.gc-count") ?: 0L) - gcCountBefore
            val gcTime = (stat("art.gc.gc-time") ?: 0L) - gcTimeBefore
            val blockingGcCount = (stat("art.gc.blocking-gc-count") ?: 0L) - blockingGcCountBefore
            val blockingGcTime = (stat("art.gc.blocking-gc-time") ?: 0L) - blockingGcTimeBefore
            forceGc()
            val afterCommitResidual = usedHeap() - baseline
            val rows = rowCount(context, deviceId)
            assertTrue("history commit must succeed for $size", committed)
            assertEquals(size, persisted)
            assertEquals(size.toLong(), rows)

            var cancelRetained = -1L
            var cancelResidual = -1L
            var cancelRows = -1L
            if (includeCancellation) {
                val cancelDevice = "l3-mem-cancel-$size-${System.nanoTime()}"
                val cancelIdentity = WearableIdentity(cancelDevice)
                val cancelSession = ProbeSession(cancelIdentity)
                val cancelAdapter = object : WearableAdapter {
                    override val id = "l3-mem-cancel-adapter"
                    override fun supports(identity: WearableIdentity) = true
                    override fun profile(identity: WearableIdentity) = cancelSession.profile
                    override fun openSession(identity: WearableIdentity): WearableSession = cancelSession
                }
                val cancelCanonical = WearableAdapters.openCanonicalSession(
                    context, cancelIdentity, null, WearableAdapterRegistry(listOf(cancelAdapter))
                ) as CanonicalWearableSession
                val cancelHandle = cancelCanonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
                forceGc()
                val cancelBaseline = usedHeap()
                for (i in 0 until size) cancelSession.emit(i)
                forceGc()
                cancelRetained = usedHeap() - cancelBaseline
                cancelHandle.cancel("l3-measure-cancel")
                forceGc()
                cancelResidual = usedHeap() - cancelBaseline
                cancelRows = rowCount(context, cancelDevice)
                assertEquals("cancelled history must persist nothing", 0L, cancelRows)
                cancelCanonical.close()
            }
            println(
                "L3_HISTORY_MEMORY records=$size emitMs=${"%.1f".format(Locale.ROOT, emitMs)} " +
                    "commitMs=${"%.1f".format(Locale.ROOT, commitMs)} retainedBufferBytes=$retainedBuffer " +
                    "sampledPeakDeltaBytes=$peakDelta afterCommitResidualBytes=$afterCommitResidual " +
                    "gcCountDelta=$gcCount gcTimeMsDelta=$gcTime " +
                    "blockingGcCountDelta=$blockingGcCount blockingGcTimeMsDelta=$blockingGcTime " +
                    "cancelRetainedBytes=$cancelRetained cancelResidualBytes=$cancelResidual " +
                    "maxLimit=${WearableCanonicalRecorder.MAX_HISTORY_RECORDS} " +
                    "scope=synthetic_emulator_heap_no_hardware"
            )
            canonical.close()
        } finally {
            context.cleanup()
        }
    }
}

@RunWith(AndroidJUnit4::class)
class L3Wave15cHistoryMemoryInstrumentedTest {
    @Test fun measuresHistoryBufferAt5k25kAnd50k() {
        L3HistoryMemoryProbe.run(5_000)
        L3HistoryMemoryProbe.run(25_000)
        L3HistoryMemoryProbe.run(50_000)
    }
}

@RunWith(AndroidJUnit4::class)
class L3Wave15cHistory100kInstrumentedTest {
    @Test fun measuresHistoryBufferAt100k() {
        L3HistoryMemoryProbe.run(100_000)
    }
}
