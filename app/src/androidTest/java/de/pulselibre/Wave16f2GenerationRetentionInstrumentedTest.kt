package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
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
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.Closeable
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16F.2 Q3 (P2-16E-3): generation-scoped default-port resources. The recorder keeps no unbounded history of
 * closed stores/tokens/exceptions, closes owned ports exactly once, never closes caller-owned external ports and
 * never reuses closed default stores. Synthetic isolated SQLite/preferences only.
 */
@RunWith(AndroidJUnit4::class)
class Wave16f2GenerationRetentionInstrumentedTest {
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
            val disk = "w16f2_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16f2-q3-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile(
            "w16f2-q3-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            liveListener = listener
        }
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            historyListener = listener
            return WearableOperationHandle { }
        }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() = Unit
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()

        fun emit(live: Boolean, sampleId: String, sourceKind: GenericObservationSourceKind =
            if (live) GenericObservationSourceKind.LIVE else GenericObservationSourceKind.HISTORY) {
            val event = WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate",
                value = WearableValue.Integer(72),
                unit = "bpm",
                measuredAtEpochMillis = 1_800_000_000_000L + (sampleId.hashCode().toLong() and 0xffffL),
                receivedAtEpochMillis = 1_800_000_000_100L + (sampleId.hashCode().toLong() and 0xffffL),
                provenance = WearableProvenance(
                    identity.id, "w16f2-q3-protocol", "w16f2-q3-1", sampleId,
                    vendor = "w16f2-q3-vendor", sourceKind = sourceKind,
                    qualityCode = "UNATTESTED", timeBasis = "TEST",
                ),
            ))
            if (live) liveListener!!.onEvent(event) else historyListener!!.onEvent(event)
        }
    }

    private fun registry(session: FakeSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "w16f2-q3-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private class TrackingPort : CanonicalObservationLiveWritePort, CanonicalObservationHistoryWritePort, Closeable {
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
            ) else { historyRecords += observations; CanonicalObservationWriteContract.classify(observations) }
        override fun close() {
            closeCount.incrementAndGet()
            closed = true
        }
    }

    private fun recorderField(recorder: WearableCanonicalRecorder, name: String): Any? {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder)
    }

    private fun storeField(recorder: WearableCanonicalRecorder, name: String): DatabaseCanonicalObservationStore =
        recorderField(recorder, name) as DatabaseCanonicalObservationStore

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun totalRows(context: Context): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                it.moveToFirst(); it.getLong(0)
            }
        }

    private fun distinctSampleIds(context: Context): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(DISTINCT sample_id) FROM observations", null
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private fun forceGc() {
        Runtime.getRuntime().gc()
        Thread.sleep(60)
        Runtime.getRuntime().gc()
        Thread.sleep(60)
    }

    /** Deterministic structure-independent assertion: no recorder field holds a closed store or a growing map. */
    private fun assertNoClosedStoreReferences(recorder: WearableCanonicalRecorder) {
        var mapFields = 0
        for (field in WearableCanonicalRecorder::class.java.declaredFields) {
            field.isAccessible = true
            val value = field.get(recorder) ?: continue
            if (value is DatabaseCanonicalObservationStore) {
                assertFalse(
                    "recorder field ${field.name} must reference a fresh, non-closed generation store",
                    value.helperState == CanonicalObservationStoreLifecycle.State.CLOSED ||
                        value.helperState == CanonicalObservationStoreLifecycle.State.FAILED,
                )
            }
            if (value is Map<*, *>) {
                mapFields++
                assertTrue(
                    "map field ${field.name} must stay generation-bounded, was ${value.size}",
                    value.size <= 2,
                )
                assertTrue("map field ${field.name} must not retain stores", value.keys.none { it is DatabaseCanonicalObservationStore })
            }
            if (value is Collection<*>) {
                assertTrue(
                    "collection field ${field.name} must stay bounded, was ${value.size}",
                    value.size <= 2,
                )
            }
        }
        assertTrue("expected generation-local closed-port map field", mapFields >= 1)
    }

    /** One complete session generation; returns weak references to stores only (no strong retention in test). */
    private fun runCycle(
        context: Context,
        recorder: WearableCanonicalRecorder,
        index: Int,
        write: Boolean,
        weakStores: MutableList<WeakReference<DatabaseCanonicalObservationStore>>?,
        stats: MutableList<Int>?,
    ) {
        val session = FakeSession(WearableIdentity("w16f2-q3-$index"))
        val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
        canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
        val live = storeField(recorder, "livePort")
        val history = storeField(recorder, "historyPort")
        weakStores?.add(WeakReference(live))
        weakStores?.add(WeakReference(history))
        if (write) {
            session.emit(live = true, sampleId = "w16f2-q3-$index")
            assertEquals(1L, rowCount(context, "w16f2-q3-$index"))
        }
        canonical.close()

        assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, live.helperState)
        assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, history.helperState)
        assertEquals(1, live.helperCloseRequestedCount)
        assertEquals(1, history.helperCloseRequestedCount)
        val freshLive = storeField(recorder, "livePort")
        val freshHistory = storeField(recorder, "historyPort")
        assertNotSame("closed default live store must never be reused", live, freshLive)
        assertNotSame("closed default history store must never be reused", history, freshHistory)
        stats?.let {
            it[0] += live.helperOpenCount
            it[1] += live.helperCloseCount
            it[2] += history.helperOpenCount
            it[3] += history.helperCloseCount
        }
        assertNoClosedStoreReferences(recorder)
    }

    @Test fun reuseCycles20_100_1000KeepResourcesBoundedAndReleaseOldGenerations() {
        val context = isolated("cycles-1000")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val weakStores = ArrayList<WeakReference<DatabaseCanonicalObservationStore>>(2000)
            val stats = MutableList(4) { 0 }
            forceGc()
            val baselineHeap = usedHeap()
            repeat(20) { runCycle(context, recorder, it, write = true, weakStores, stats) }
            assertEquals(20L, totalRows(context))
            assertEquals(20L, distinctSampleIds(context))
            assertEquals("20 written cycles open/close one live helper each", 20, stats[0])
            assertEquals(20, stats[1])
            assertEquals("history helper is not opened for live-only writes", 0, stats[2])
            assertEquals(0, stats[3])
            forceGc()
            val heapAfter20 = usedHeap()

            repeat(80) { runCycle(context, recorder, 20 + it, write = false, weakStores, stats) }
            forceGc()
            val heapAfter100 = usedHeap()
            repeat(900) { runCycle(context, recorder, 100 + it, write = false, weakStores, stats) }
            forceGc()
            val heapAfter1000 = usedHeap()

            // No writes/duplicates were added by the no-write cycles.
            assertEquals(20L, totalRows(context))
            assertEquals(20L, distinctSampleIds(context))
            assertEquals(20, stats[0])
            assertEquals(20, stats[1])
            assertEquals(0, stats[2])
            assertEquals(0, stats[3])
            assertNoClosedStoreReferences(recorder)

            // No helper file descriptor from the terminated generations remains open.
            val dbPath = context.getDatabasePath("cirqa_measurements.db").absolutePath
            val openFds = File("/proc/self/fd").listFiles()?.mapNotNull { fd ->
                runCatching { fd.canonicalPath }.getOrNull()
            }?.count { it.contains(dbPath) } ?: 0
            assertEquals("no helper file descriptor may remain open", 0, openFds)
            val wal = File(context.getDatabasePath("cirqa_measurements.db").parentFile, "cirqa_measurements.db-wal")
            val walBytes = if (wal.exists()) wal.length() else 0L
            val heapDelta100to1000 = heapAfter1000 - heapAfter100

            println(
                "W16F2_GENERATION_RETENTION cycles20=20 cycles100=100 cycles1000=1000 " +
                    "rows=20 distinct=20 weakRefs=${weakStores.size} " +
                    "heapBaseline=$baselineHeap heapAfter20=$heapAfter20 heapAfter100=$heapAfter100 " +
                    "heapAfter1000=$heapAfter1000 heapAfter20Delta=${heapAfter20 - baselineHeap} " +
                    "heapDelta100to1000=$heapDelta100to1000 walBytesAfterClose=$walBytes openFds=$openFds " +
                    "helperLiveOpens=${stats[0]} helperLiveCloses=${stats[1]} " +
                    "scope=synthetic_sqlite_emulator_no_hardware"
            )
            assertTrue("no persistent retained heap growth from 100 to 1000 cycles", heapDelta100to1000 < 4L * 1024L * 1024L)
            assertTrue("WAL must stay bounded and closed", walBytes <= 2L * 1024L * 1024L)

            // Old generation stores are not strongly reachable from the recorder and must be GC-collectible.
            var remaining = weakStores.count { it.get() != null }
            var attempt = 0
            while (remaining > 0 && attempt < 12) {
                forceGc()
                try { ByteArray(512 * 1024).fill(1) } catch (_: Throwable) { }
                remaining = weakStores.count { it.get() != null }
                attempt++
            }
            println("W16F2_GENERATION_GC weakStores=${weakStores.size} remainingAfterGc=$remaining attempts=$attempt")
            assertEquals("closed store generations must be garbage-collectible", 0, remaining)
        } finally {
            context.cleanup()
        }
    }

    @Test fun parallelReadersStayConsistentDuringGenerationRotations() {
        val context = isolated("parallel-readers")
        val recorder = WearableCanonicalRecorder(context)
        // Initialize schema once before starting readers so they only perform read-only queries.
        CirqaDatabase(context).use { it.readableDatabase }
        val dbPath = context.getDatabasePath("cirqa_measurements.db").absolutePath
        val running = AtomicBoolean(true)
        val readersDone = CopyOnWriteArrayList<Throwable>()
        val reads = AtomicInteger(0)
        val threads = (0 until 2).map { index ->
            Thread({
                try {
                    val reader = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
                    try {
                        while (running.get()) {
                            reader.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                                if (it.moveToFirst()) it.getLong(0)
                            }
                            reads.incrementAndGet()
                        }
                    } finally { reader.close() }
                } catch (t: Throwable) {
                    readersDone += t
                }
            }, "w16f2-q3-reader-$index").apply { isDaemon = true; start() }
        }
        try {
            repeat(50) { runCycle(context, recorder, it, write = true, weakStores = null, stats = null) }
            running.set(false)
            threads.forEach { it.join(5_000) }
            assertTrue("parallel readers must not fail: ${readersDone.map { it.javaClass.simpleName }}", readersDone.isEmpty())
            assertTrue("readers must have observed the database", reads.get() > 0)
            assertTrue("readers must have terminated", threads.none { it.isAlive })
            assertEquals(50L, totalRows(context))
            assertEquals(50L, distinctSampleIds(context))
        } finally {
            running.set(false)
            threads.forEach { it.interrupt(); it.join(2_000) }
            context.cleanup()
        }
    }

    @Test fun mixedOwnershipCyclesKeepExternalPortsOpenAndCloseOwnedDefaultsOnce() {
        val context = isolated("mixed-ownership")
        val externalLive = TrackingPort()
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = externalLive)
            repeat(100) { index ->
                val session = FakeSession(WearableIdentity("w16f2-q3-mixed-$index"))
                val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
                canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
                val ownedHistory = storeField(recorder, "historyPort")
                session.emit(live = true, sampleId = "w16f2-q3-mixed-live-$index")
                session.emit(live = false, sampleId = "w16f2-q3-mixed-hist-$index")
                session.historyListener!!.onEvent(WearableEvent.Completed(de.pulselibre.wearable.core.WearableOperation.HISTORICAL_SYNC))
                canonical.close()
                assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, ownedHistory.helperState)
                assertEquals(1, ownedHistory.helperCloseRequestedCount)
                assertNotSame(ownedHistory, storeField(recorder, "historyPort"))
                assertEquals("caller-owned external live port must never be closed", 0, externalLive.closeCount.get())
                assertFalse(externalLive.closed)
                assertNoClosedStoreReferences(recorder)
            }
            recorder.close()
            assertEquals(0, externalLive.closeCount.get())
            assertFalse(externalLive.closed)
            assertEquals(100, externalLive.liveRecords.size)
            assertEquals(100L, totalRows(context))
            assertEquals(100L, distinctSampleIds(context))
            // Caller-owned port remains reusable by a fresh recorder after all cycles/close.
            val recorder2 = WearableCanonicalRecorder(context, livePort = externalLive, historyPort = TrackingPort())
            val s = FakeSession(WearableIdentity("w16f2-q3-mixed-after"))
            val c = recorder2.openSession(registry(s), s.identity) as CanonicalWearableSession
            c.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s.emit(live = true, sampleId = "w16f2-q3-mixed-after")
            assertEquals(listOf("w16f2-q3-mixed-after"),
                externalLive.liveRecords.map { it.sampleId }.filter { it == "w16f2-q3-mixed-after" })
            c.close()
            recorder2.close()
            assertEquals(0, externalLive.closeCount.get())
        } finally { context.cleanup() }
    }

    @Test fun ownedCloseFailureDuringGenerationTransitionDoesNotRotateOrRetainHistory() {
        val context = isolated("failed-rotation")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val failing = DatabaseCanonicalObservationStore(context, helperCloser = { db ->
                db.close()
                throw IllegalStateException("w16f2-q3-helper-close-failure")
            })
            val liveField = WearableCanonicalRecorder::class.java.getDeclaredField("livePort")
            liveField.isAccessible = true
            liveField.set(recorder, failing)
            val session = FakeSession(WearableIdentity("w16f2-q3-failed-rotation"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "w16f2-q3-failed-rotation-row")
            assertEquals(1L, rowCount(context, "w16f2-q3-failed-rotation-row"))
            val thrown = try { canonical.close(); null } catch (t: Throwable) { t }
            assertTrue("owned helper close failure must propagate", thrown is IllegalStateException)
            assertEquals("w16f2-q3-helper-close-failure", thrown!!.message)
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, failing.helperState)
            assertEquals(1, failing.helperCloseFailureCount)
            assertTrue("failing store generation must not be rotated to a fresh store", liveField.get(recorder) === failing)
            val closedMap = recorderField(recorder, "closedPorts") as Map<*, *>
            assertTrue("closed-port registry stays bounded", closedMap.size <= 2)
            assertTrue("failed generation must not create further rows", totalRows(context) == 1L)
            assertNoClosedStoreReferencesAllowingFailed(recorder, failing)
        } finally { context.cleanup() }
    }

    private fun assertNoClosedStoreReferencesAllowingFailed(
        recorder: WearableCanonicalRecorder,
        expectedFailedStore: DatabaseCanonicalObservationStore,
    ) {
        var mapFields = 0
        var closedStoreFields = 0
        for (field in WearableCanonicalRecorder::class.java.declaredFields) {
            field.isAccessible = true
            val value = field.get(recorder) ?: continue
            if (value is DatabaseCanonicalObservationStore) {
                if (value === expectedFailedStore) {
                    assertTrue(value.helperState == CanonicalObservationStoreLifecycle.State.FAILED)
                } else if (value.helperState == CanonicalObservationStoreLifecycle.State.CLOSED ||
                    value.helperState == CanonicalObservationStoreLifecycle.State.FAILED) {
                    closedStoreFields++
                }
            }
            if (value is Map<*, *>) {
                mapFields++
                assertTrue("map field ${field.name} must stay bounded", value.size <= 2)
            }
            if (value is Collection<*>) assertTrue("collection field ${field.name} must stay bounded", value.size <= 2)
        }
        assertTrue("failed generation may keep only its bounded closed stores, was $closedStoreFields", closedStoreFields <= 2)
        assertTrue("expected closed-port map", mapFields >= 1)
    }
}
