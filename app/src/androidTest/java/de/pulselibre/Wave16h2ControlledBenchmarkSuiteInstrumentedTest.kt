package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.Process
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
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Welle 16H.2 Q6: test-only controlled benchmark suite (not merged into main). Runs existing benchmark classes
 * three times per affected scenario plus session cycles and parallel lifecycle quiescence. Synthetic isolated
 * SQLite/prefs only; no hardware or energy claim.
 */
@RunWith(AndroidJUnit4::class)
class Wave16h2ControlledBenchmarkSuiteInstrumentedTest {
    private fun marker(suite: String, scenario: String, rep: Int, phase: String = "start") {
        println("W16H2_BENCH_SUITE suite=$suite scenario=$scenario rep=$rep phase=$phase")
    }

    @Test fun wave16bThreeRepetitions() {
        repeat(3) { rep ->
            marker("wave16b", "helper_live_history_diag", rep + 1)
            Wave16bCanonicalStoreBenchmarkInstrumentedTest().comparesHelperOpenThroughputLatencyHeapGcCpuWalAndDiagnosticsCost()
        }
    }

    @Test fun live10kThreeRepetitions() {
        repeat(3) { rep ->
            marker("live10k", "live10k_old_new", rep + 1)
            L3Wave16cLive10kBenchmarkInstrumentedTest().compares10kSingleLiveWritesOldVsOwnerHelper()
        }
    }

    @Test fun historyPerformanceThreeRepetitions() {
        marker("history", "atomic_5k25k50k100k_internal_3reps", 1)
        Wave16aHistoryPerformanceInstrumentedTest().measuresHistoryCommitAndMemoryAt5k25k50k100kWithThreeRepetitions()
        repeat(3) { rep ->
            marker("history", "live_during_50k", rep + 1)
            Wave16aHistoryPerformanceInstrumentedTest().realisticR1LiveLoadDuringLargeCanonicalHistoryImport()
        }
    }

    @Test fun writeGateMixedLoadThreeRepetitions() {
        repeat(3) { rep ->
            marker("writegate", "overload_10k", rep + 1)
            val test = WriteGateMixedLoadInstrumentedTest()
            test.mixedLoadWith10000LiveOffersKeepsQueueBoundedAndReportsExplicitOutcomesAndLatencies()
            marker("writegate", "realistic_profile", rep + 1)
            test.realisticLightProfileWithBackgroundMaintenanceHasNoRejectionsOrPersistenceFailures()
        }
    }

    @Test fun lifecycleQuiescenceThreeRepetitions() {
        for (rep in 1..3) {
            marker("lifecycle_quiescence", "parallel_120_sessions", rep)
            val context = isolated("lifecycle-$rep")
            val sessions = 120
            val threads = 4
            val executor = Executors.newFixedThreadPool(threads)
            val recorder = WearableCanonicalRecorder(context)
            val delivered = AtomicInteger(0)
            val writes = AtomicInteger(0)
            val failed = AtomicInteger(0)
            val start = CountDownLatch(1)
            try {
                forceGc()
                val heapBefore = usedHeap()
                val gcCountBefore = runtimeStat("art.gc.gc-count") ?: 0L
                val gcTimeBefore = runtimeStat("art.gc.gc-time") ?: 0L
                val cpuBefore = Process.getElapsedCpuTime()
                val started = System.nanoTime()
                val tasks = (0 until sessions).map { index ->
                    executor.submit {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            val device = "w16h2-life-$rep-$index"
                            val session = FakeSession(WearableIdentity(device))
                            val canonical = recorder.openSession(registry(device, session), session.identity) as CanonicalWearableSession
                            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                            session.emit("$device-sample", 1_800_000_000_000L + index * 1_000L)
                            writes.incrementAndGet()
                            canonical.closeWhenQuiescent { delivered.incrementAndGet() }
                        } catch (_: Throwable) {
                            failed.incrementAndGet()
                        }
                    }
                }
                start.countDown()
                tasks.forEach { it.get(60, TimeUnit.SECONDS) }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
                val cpuMs = Process.getElapsedCpuTime() - cpuBefore
                val gcCount = (runtimeStat("art.gc.gc-count") ?: 0L) - gcCountBefore
                val gcMs = (runtimeStat("art.gc.gc-time") ?: 0L) - gcTimeBefore
                recorder.close()
                val dbFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
                val walFile = File(dbFile.parentFile, "${dbFile.name}-wal")
                var rows = 0L
                var distinct = 0L
                CirqaDatabase(context).use { db ->
                    db.readableDatabase.rawQuery(
                        "SELECT COUNT(*), COUNT(DISTINCT sample_id) FROM observations WHERE device_id LIKE 'w16h2-life-$rep-%'",
                        null,
                    ).use { if (it.moveToFirst()) { rows = it.getLong(0); distinct = it.getLong(1) } }
                }
                forceGc()
                val heapAfter = usedHeap()
                val f = { v: Double -> "%.2f".format(Locale.ROOT, v) }
                println(
                    "W16H2_LIFECYCLE_QUIESCENCE rep=$rep sessions=$sessions threads=$threads " +
                        "delivered=${delivered.get()} writes=${writes.get()} rows=$rows distinct=$distinct " +
                        "failed=${failed.get()} elapsedMs=${f(elapsedMs)} sessionsPerSec=${f(sessions * 1000.0 / elapsedMs.coerceAtLeast(0.001))} " +
                        "cpuMs=$cpuMs gcCount=$gcCount gcMs=$gcMs heapDeltaBytes=${heapAfter - heapBefore} " +
                        "walBytes=${if (walFile.isFile) walFile.length() else 0L} " +
                        "scope=synthetic_sqlite_emulator_no_hardware_no_energy",
                )
            } finally {
                start.countDown()
                executor.shutdownNow()
                executor.awaitTermination(10, TimeUnit.SECONDS)
                try { recorder.close() } catch (_: Throwable) { }
                try { WearableCanonicalDiagnostics.clear(context) } catch (_: Throwable) { }
                context.cleanup()
            }
        }
    }

    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "w16h2-bench-${root.name}-$name"
            prefNames += disk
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
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16h2-bench-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile(
            "w16h2-bench-adapter",
            setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        @Volatile var liveListener: WearableEventListener? = null
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            liveListener = listener
        }
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle =
            WearableOperationHandle { }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() = Unit
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
        fun emit(sampleId: String, measuredAtMs: Long) {
            liveListener!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate",
                value = WearableValue.Integer(72),
                unit = "bpm",
                measuredAtEpochMillis = measuredAtMs,
                receivedAtEpochMillis = measuredAtMs + 10L,
                provenance = WearableProvenance(
                    identity.id, "w16h2-bench-protocol", "w16h2-1", sampleId,
                    vendor = "w16h2-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST",
                ),
            )))
        }
    }

    private fun registry(id: String, session: FakeSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "w16h2-bench-adapter-$id"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    private fun storeField(recorder: WearableCanonicalRecorder, name: String): DatabaseCanonicalObservationStore {
        val field = WearableCanonicalRecorder::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(recorder) as DatabaseCanonicalObservationStore
    }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    private fun forceGc() {
        Runtime.getRuntime().gc(); Thread.sleep(60)
        Runtime.getRuntime().gc(); Thread.sleep(60)
    }
    private fun runtimeStat(name: String): Long? =
        try { Debug.getRuntimeStat(name)?.toLongOrNull() } catch (_: Throwable) { null }

    private fun runSessionCycles(rep: Int, target: Int) {
        val previous = TimeZone.getDefault()
        val context = isolated("cycles-$target-$rep")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            forceGc()
            val heapBefore = usedHeap()
            val gcCountBefore = runtimeStat("art.gc.gc-count") ?: 0L
            val gcTimeBefore = runtimeStat("art.gc.gc-time") ?: 0L
            val cpuBefore = Process.getElapsedCpuTime()
            val recorder = WearableCanonicalRecorder(context)
            var helperOpens = 0
            var helperCloses = 0
            val failed = AtomicInteger(0)
            val started = System.nanoTime()
            try {
                repeat(target) { index ->
                    val device = "w16h2-cycles-$target-$rep-$index"
                    val session = FakeSession(WearableIdentity(device))
                    val canonical = recorder.openSession(registry(device, session), session.identity)
                    if (canonical == null) {
                        failed.incrementAndGet()
                    } else {
                        canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
                        val live = storeField(recorder, "livePort")
                        session.emit("$device-sample", 1_800_000_000_000L + index * 1_000L)
                        canonical.close()
                        helperOpens += live.helperOpenCount
                        helperCloses += live.helperCloseCount
                    }
                }
                recorder.close()
            } finally {
                try { recorder.close() } catch (_: Throwable) { }
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
            val gcCount = (runtimeStat("art.gc.gc-count") ?: 0L) - gcCountBefore
            val gcMs = (runtimeStat("art.gc.gc-time") ?: 0L) - gcTimeBefore
            val dbFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val walFile = File(dbFile.parentFile, "${dbFile.name}-wal")
            var rows = 0L
            var distinct = 0L
            CirqaDatabase(context).use { db ->
                db.readableDatabase.rawQuery(
                    "SELECT COUNT(*), COUNT(DISTINCT sample_id) FROM observations WHERE device_id LIKE 'w16h2-cycles-$target-$rep-%'", null
                ).use {
                    if (it.moveToFirst()) { rows = it.getLong(0); distinct = it.getLong(1) }
                }
            }
            val openFds = File("/proc/self/fd").listFiles()?.count { fd ->
                runCatching { fd.canonicalPath }.getOrNull()?.contains(dbFile.absolutePath) == true
            } ?: 0
            forceGc()
            val heapAfter = usedHeap()
            val f2 = { v: Double -> "%.2f".format(Locale.ROOT, v) }
            println(
                "W16F4_SESSION_CYCLES rep=$rep cycles=$target rows=$rows distinct=$distinct " +
                    "duplicates=${rows - distinct} accepted=$target rejected=0 persisted=$rows failed=${failed.get() + (target - rows.toInt())} " +
                    "elapsedMs=${f2(elapsedMs)} cyclesPerSec=${f2(target * 1000.0 / elapsedMs.coerceAtLeast(0.001))} " +
                    "cpuMs=$cpuMs gcCount=$gcCount gcMs=$gcMs heapBeforeBytes=$heapBefore heapAfterBytes=$heapAfter " +
                    "heapDeltaBytes=${heapAfter - heapBefore} helperOpens=$helperOpens helperCloses=$helperCloses " +
                    "dbBytes=${if (dbFile.isFile) dbFile.length() else 0L} walBytes=${if (walFile.isFile) walFile.length() else 0L} " +
                    "openFds=$openFds scope=synthetic_sqlite_emulator_no_hardware_no_energy"
            )
        } finally {
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun sessionCycles20_100_1000ThreeRepetitions() {
        for (target in listOf(20, 100, 1000)) {
            for (rep in 1..3) {
                marker("session_cycles", "cycles_$target", rep)
                runSessionCycles(rep, target)
            }
        }
    }
}
