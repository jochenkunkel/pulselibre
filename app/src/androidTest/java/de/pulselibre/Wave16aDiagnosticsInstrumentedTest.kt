package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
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
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.File
import java.nio.file.Files
import java.util.Locale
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

@RunWith(AndroidJUnit4::class)
class Wave16aDiagnosticsInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val transform: ((String, SharedPreferences) -> SharedPreferences)? = null,
    ) : ContextWrapper(base) {
        private val wrappers = LinkedHashMap<String, SharedPreferences>()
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
            wrappers[name]?.let { return it }
            val diskName = "w16a_${root.name}_$name"
            names += diskName
            val raw = base.getSharedPreferences(diskName, mode)
            val wrapped = transform?.invoke(name, raw) ?: raw
            wrappers[name] = wrapped
            return wrapped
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

    private fun isolated(
        label: String,
        transform: ((String, SharedPreferences) -> SharedPreferences)? = null,
    ): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-$label-").toFile()
        return IsolatedContext(base, root, transform)
    }

    private class EditorDelegate(
        private val delegate: SharedPreferences.Editor,
        private val onCommit: (SharedPreferences.Editor) -> Boolean,
    ) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor { delegate.putString(key, value); return this }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { delegate.putStringSet(key, values); return this }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor { delegate.putInt(key, value); return this }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor { delegate.putLong(key, value); return this }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor { delegate.putFloat(key, value); return this }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { delegate.putBoolean(key, value); return this }
        override fun remove(key: String): SharedPreferences.Editor { delegate.remove(key); return this }
        override fun clear(): SharedPreferences.Editor { delegate.clear(); return this }
        override fun commit(): Boolean = onCommit(delegate)
        override fun apply() { delegate.apply() }
    }

    private class CountingPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        val commits = AtomicInteger(0)
        override fun edit(): SharedPreferences.Editor = EditorDelegate(delegate.edit()) { inner ->
            commits.incrementAndGet()
            inner.commit()
        }
    }

    private class ToggleCommitPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        @Volatile var allowCommit: Boolean = false
        override fun edit(): SharedPreferences.Editor = EditorDelegate(delegate.edit()) { inner ->
            if (allowCommit) inner.commit() else false
        }
    }

    private class SlowReadPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        override fun getInt(key: String, defValue: Int): Int {
            val value = delegate.getInt(key, defValue)
            if (key.startsWith("count_")) Thread.sleep(3)
            return value
        }
    }

    private fun record(id: String) = CanonicalObservationRecord(
        "w16a-device", "heart_rate", 1_000L, 72.0, "bpm", id, 1_100L,
    )

    @Test fun concurrentIncrementsAreAtomicUnderDeterministicSlowReadsAndHighLoad() {
        val realBase = ApplicationProvider.getApplicationContext<Context>()
        val real = realBase.getSharedPreferences("w16a_slow_${System.nanoTime()}", Context.MODE_PRIVATE)
        real.edit().clear().commit()
        val slow = SlowReadPrefs(real)
        val context = object : ContextWrapper(realBase) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = slow
        }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val pool = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            val futures = (1..2).map { index ->
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    WearableCanonicalDiagnostics.recordLiveOutcome(context,
                        CanonicalObservationWriteOutcome.Inserted(record("race-$index")))
                }
            }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            pool.shutdownNow()
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals("parallel increments must not lose updates", 2, snapshot.counts["live_inserted"])
            assertEquals("live_inserted", snapshot.lastSuccessCode)
            assertNull("no error for successes", snapshot.lastErrorCode)

            val root = Files.createTempDirectory(realBase.cacheDir.toPath(), "w16a-highload-").toFile()
            val highContext = IsolatedContext(realBase, root)
            try {
                val threads = 8
                val perThread = 500
                val loadPool = Executors.newFixedThreadPool(threads)
                val gate = CountDownLatch(1)
                val tasks = (0 until threads).map { thread ->
                    loadPool.submit {
                        gate.await(5, TimeUnit.SECONDS)
                        repeat(perThread) { index ->
                            WearableCanonicalDiagnostics.recordLiveOutcome(highContext,
                                CanonicalObservationWriteOutcome.Inserted(record("load-$thread-$index")))
                        }
                    }
                }
                gate.countDown()
                tasks.forEach { it.get(30, TimeUnit.SECONDS) }
                loadPool.shutdownNow()
                val loaded = WearableCanonicalDiagnostics.read(highContext)
                assertEquals(threads * perThread, loaded.counts["live_inserted"])
                assertTrue("fixed bounded counter map", loaded.counts.size <= 40)
                assertTrue("explicit flush must persist", WearableCanonicalDiagnostics.flush(highContext))
                val persisted = WearableCanonicalDiagnostics.read(highContext)
                assertFalse(persisted.persistenceUncertain)
                assertFalse(persisted.pendingFlush)
            } finally {
                WearableCanonicalDiagnostics.clear(highContext)
                root.deleteRecursively()
            }
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            real.edit().clear().commit()
        }
    }

    @Test fun coalescedAsyncFlushAvoidsOneCommitPerObservationAndMeasuresCost() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-coalesce-").toFile()
        val counting = CountingPrefs(base.getSharedPreferences("w16a_counting_${System.nanoTime()}", Context.MODE_PRIVATE))
        val context = IsolatedContext(base, root) { _, raw -> counting }
        try {
            WearableCanonicalDiagnostics.clear(context)
            counting.commits.set(0)
            val runs = 200
            val started = System.nanoTime()
            repeat(runs) { index ->
                WearableCanonicalDiagnostics.recordLiveOutcome(context,
                    CanonicalObservationWriteOutcome.Inserted(record("coalesce-$index")))
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            val snapshotBeforeFlush = WearableCanonicalDiagnostics.read(context)
            assertEquals(runs, snapshotBeforeFlush.counts["live_inserted"])
            val afterEventsCommits = counting.commits.get()
            assertTrue("no synchronous commit per observation (commits=$afterEventsCommits)", afterEventsCommits < 10)
            assertTrue("explicit flush persists coalesced snapshot", WearableCanonicalDiagnostics.flush(context))
            val commits = counting.commits.get()
            println("W16A_DIAG_COALESCE runs=$runs commits=$commits elapsedMs=${"%.2f".format(Locale.ROOT, elapsedMs)} perEventUs=${"%.1f".format(Locale.ROOT, elapsedMs * 1000.0 / runs)}")
            assertTrue("one coalesced flush instead of per-event commits (commits=$commits)", commits in 1..3)
            val persisted = WearableCanonicalDiagnostics.read(context)
            assertEquals(runs, persisted.counts["live_inserted"])
            assertFalse(persisted.persistenceUncertain)
            assertTrue(persisted.lastFlushedAtMs > 0L)
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            root.deleteRecursively()
        }
    }

    @Test fun failedPersistenceIsVisibleRetriedAndRecoversWithoutLosingInMemoryCountersOrLastError() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-recover-").toFile()
        val toggle = ToggleCommitPrefs(base.getSharedPreferences("w16a_toggle_${System.nanoTime()}", Context.MODE_PRIVATE))
        val context = IsolatedContext(base, root) { _, _ -> toggle }
        try {
            WearableCanonicalDiagnostics.clear(context)
            toggle.allowCommit = false
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.StorageFailure(0, "synthetic"))
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.Inserted(record("after-failure")))
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["live_storage_failure"])
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["live_inserted"])
            assertFalse("failed commit must not report persisted", WearableCanonicalDiagnostics.flush(context))
            val failed = WearableCanonicalDiagnostics.read(context)
            assertTrue(failed.persistenceUncertain)
            assertEquals(1, failed.diagnosticsPersistFailures)
            assertEquals("CommitReturnedFalse", failed.lastDiagnosticsPersistFailureType)
            assertEquals("live_storage_failure", failed.lastErrorCode)
            assertEquals("live_inserted", failed.lastSuccessCode)
            assertEquals("last error must not be overwritten by success", "live_storage_failure", failed.lastCode)
            assertTrue(WearableCanonicalDiagnostics.summary(context)!!.contains("Diagnose-Persistenz unsicher"))
            // Retry while still failing stays counted and keeps in-memory outcomes.
            assertFalse(WearableCanonicalDiagnostics.flush(context))
            val failedAgain = WearableCanonicalDiagnostics.read(context)
            assertEquals(2, failedAgain.diagnosticsPersistFailures)
            assertEquals(1, failedAgain.counts["live_inserted"])

            // Recovery: a later successful full-snapshot commit persists current counters and the failure count.
            toggle.allowCommit = true
            assertTrue(WearableCanonicalDiagnostics.flush(context))
            val recovered = WearableCanonicalDiagnostics.read(context)
            assertFalse(recovered.persistenceUncertain)
            assertEquals(2, recovered.diagnosticsPersistFailures)
            assertEquals(1, recovered.counts["live_inserted"])
            assertEquals("live_storage_failure", recovered.lastErrorCode)
            assertEquals("live_inserted", recovered.lastSuccessCode)

            // A fresh state over the same persisted prefs reloads the recovered snapshot.
            val reloadedContext = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = toggle
            }
            val reloaded = WearableCanonicalDiagnostics.read(reloadedContext)
            assertEquals(1, reloaded.counts["live_storage_failure"])
            assertEquals(1, reloaded.counts["live_inserted"])
            assertEquals(2, reloaded.diagnosticsPersistFailures)
            assertEquals("live_storage_failure", reloaded.lastErrorCode)
            assertEquals("live_inserted", reloaded.lastSuccessCode)
            assertTrue(reloaded.lastFlushedAtMs > 0L)
            WearableCanonicalDiagnostics.clear(reloadedContext)
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            root.deleteRecursively()
        }
    }

    @Test fun unflushedWindowIsExplicitlyNonDurableAcrossFreshState() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-window-").toFile()
        val raw = base.getSharedPreferences("w16a_window_${System.nanoTime()}", Context.MODE_PRIVATE)
        val toggle = ToggleCommitPrefs(raw)
        val context = IsolatedContext(base, root) { _, _ -> toggle }
        try {
            toggle.allowCommit = true
            WearableCanonicalDiagnostics.clear(context)
            toggle.allowCommit = false
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.Inserted(record("unpersisted")))
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["live_inserted"])
            // A second state/process reading the same not-yet-flushed backing store sees the previous snapshot only.
            val otherContext = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = toggle
            }
            assertEquals("events before flush are not durable across a fresh process state",
                0, WearableCanonicalDiagnostics.read(otherContext).counts["live_inserted"])
            toggle.allowCommit = true
            assertTrue(WearableCanonicalDiagnostics.flush(context))
            val reloaded = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = toggle
            }
            assertEquals(1, WearableCanonicalDiagnostics.read(reloaded).counts["live_inserted"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            root.deleteRecursively()
        }
    }

    private class ControlledSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile("w16a-emitter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC))
        @Volatile var live: WearableEventListener? = null
        @Volatile var history: WearableEventListener? = null
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) { live = listener }
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            history = listener
            return WearableOperationHandle { }
        }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() = Unit
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()

        fun observation(
            metric: String = "heart_rate",
            unit: String = "furlong",
            value: WearableValue = WearableValue.Integer(72),
            measuredAt: Long? = 1_000L,
            source: GenericObservationSourceKind = GenericObservationSourceKind.LIVE,
            sample: String = "w16a-${System.nanoTime()}",
        ) = WearableObservation(
            metricId = metric, value = value, unit = unit, measuredAtEpochMillis = measuredAt,
            receivedAtEpochMillis = 1_100L,
            provenance = WearableProvenance(identity.id, "w16a-protocol", "w16a-1", sample,
                vendor = "w16a-vendor", sourceKind = source, qualityCode = "UNATTESTED", timeBasis = "TEST_CLOCK"),
        )
        fun emitLive(observation: WearableObservation) { live!!.onEvent(WearableEvent.Measurement(observation)) }
        fun emitHistory(observation: WearableObservation) { history!!.onEvent(WearableEvent.Measurement(observation)) }
        fun completeHistory() { history!!.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC)) }
        fun failHistory() {
            history!!.onEvent(WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                de.pulselibre.wearable.core.WearableFailure(WearableFailureKind.STORAGE, false, "synthetic")))
        }
        fun endSession() { history!!.onEvent(WearableEvent.SessionEnded("synthetic-end")) }
    }

    private fun canonical(context: Context, session: ControlledSession): CanonicalWearableSession {
        val registry = WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "w16a-emitter-adapter"
            override fun supports(identity: WearableIdentity) = true
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))
        return WearableAdapters.openCanonicalSession(context, session.identity, null, registry) as CanonicalWearableSession
    }

    @Test fun invalidGenericObservationsAreDiagnosedWithoutObserverAndClassified() {
        val context = isolated("invalid")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val session = ControlledSession(WearableIdentity("w16a-invalid-device"))
            val canonical = canonical(context, session)
            val forwarded = ArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            session.emitLive(session.observation(unit = "furlong"))
            session.emitLive(session.observation(measuredAt = null))
            session.emitLive(session.observation(value = WearableValue.Pair(70, 0)))
            session.emitLive(session.observation(metric = "cirqa.service.15", unit = "ms",
                value = WearableValue.Pair(42, 0)))
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emitHistory(session.observation(unit = "furlong", source = GenericObservationSourceKind.HISTORY))
            session.completeHistory()
            val diag = WearableCanonicalDiagnostics.read(context)
            assertEquals("3 real invalid live observations (expected CIRQA marker excluded)", 3, diag.counts["live_invalid"])
            assertEquals(1, diag.counts["history_invalid"])
            assertEquals(2, diag.counts["skip_unknown_unit"])
            assertEquals(1, diag.counts["skip_missing_time_basis"])
            assertEquals(1, diag.counts["skip_unsupported_value"])
            assertEquals(0, diag.counts["live_storage_failure"])
            assertEquals("history_invalid", diag.lastErrorCode)
            assertEquals("UNKNOWN_UNIT", diag.lastErrorType)
            val summary = WearableCanonicalDiagnostics.summary(context)!!
            assertTrue(summary, summary.contains("Live-ungültig=3"))
            assertTrue(summary, summary.contains("History-ungültig=1"))
            assertTrue(summary, summary.contains("UNKNOWN_UNIT=2"))
            assertTrue(summary, summary.contains("MISSING_TIME_BASIS=1"))
            assertTrue(summary, summary.contains("UNSUPPORTED_VALUE=1"))
            assertFalse("no measurement values in summary", summary.contains("72"))
            assertEquals(0, count(context))
            canonical.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    private fun count(context: Context): Int = CirqaDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getInt(0) }
    }

    @Test fun expectedCirqaMarkersAreDistinctFromInvalidGenericObservations() {
        val context = isolated("markers")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val session = ControlledSession(WearableIdentity("w16a-marker-device"))
            val canonical = canonical(context, session)
            val forwarded = ArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            session.emitLive(session.observation(metric = "cirqa.service.15", unit = "ms",
                value = WearableValue.Pair(42, 0)))
            val marker = WearableCanonicalDiagnostics.read(context)
            assertTrue("expected CIRQA marker is not an invalid/storage diagnostic", marker.counts.values.all { it == 0 })
            assertNull(WearableCanonicalDiagnostics.summary(context))
            assertEquals(1, forwarded.count { it is WearableEvent.Measurement })
            canonical.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun lastErrorIsSeparateFromSuccessAndHistoryDiscardsAreTransparent() {
        val context = isolated("history-discard")
        try {
            WearableCanonicalDiagnostics.clear(context)
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.StorageFailure(0, "synthetic"))
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.Inserted(record("success-after-error")))
            val afterSuccess = WearableCanonicalDiagnostics.read(context)
            assertEquals("live_storage_failure", afterSuccess.lastErrorCode)
            assertEquals("StorageFailure", afterSuccess.lastErrorType)
            assertEquals("live_inserted", afterSuccess.lastSuccessCode)
            assertTrue(afterSuccess.lastSuccessAtMs >= afterSuccess.lastErrorAtMs)
            assertEquals("live_storage_failure", afterSuccess.lastCode)

            val discardSession = ControlledSession(WearableIdentity("w16a-discard-device"))
            val discardCanonical = canonical(context, discardSession)
            discardCanonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            discardSession.emitHistory(discardSession.observation(unit = "bpm", value = WearableValue.Integer(72),
                source = GenericObservationSourceKind.HISTORY, sample = "discard-1"))
            discardSession.failHistory()
            val afterFail = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, afterFail.counts["history_adapter_failed"])
            assertEquals(1, afterFail.counts["history_pending_discarded_batches"])
            assertEquals(1, afterFail.counts["history_pending_discarded_records"])
            assertEquals("history_adapter_failed", afterFail.lastErrorCode)
            assertEquals("live_inserted", afterFail.lastSuccessCode)
            discardCanonical.close()

            val endSession = ControlledSession(WearableIdentity("w16a-session-end-device"))
            val endCanonical = canonical(context, endSession)
            endCanonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { })
            endSession.emitHistory(endSession.observation(unit = "bpm", value = WearableValue.Integer(73),
                source = GenericObservationSourceKind.HISTORY, sample = "discard-2"))
            endSession.endSession()
            val afterEnd = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, afterEnd.counts["history_session_ended"])
            assertEquals(2, afterEnd.counts["history_pending_discarded_batches"])
            assertEquals(2, afterEnd.counts["history_pending_discarded_records"])
            assertEquals("history_session_ended", afterEnd.lastErrorCode)
            assertEquals(0, count(context))
            endCanonical.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    private class DynamicFailurePrefs(
        private val delegate: SharedPreferences,
        private val shouldThrow: () -> Boolean,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor = EditorDelegate(delegate.edit()) { inner ->
            if (shouldThrow()) throw IllegalStateException("synthetic diagnostic prefs failure")
            inner.commit()
        }
    }

    @Test fun diagnosticsPersistenceExceptionNeverChangesStoreOutcomeOrObserverStream() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        var throwPrefs = false
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-store-safe-").toFile()
        val context = IsolatedContext(base, root) { name, raw ->
            if (name == "wearable_canonical_diagnostics") DynamicFailurePrefs(raw) { throwPrefs } else raw
        }
        try {
            WearableCanonicalDiagnostics.clear(context)
            val session = ControlledSession(WearableIdentity("w16a-store-safe-device"))
            throwPrefs = true
            val events = ArrayList<CanonicalWearableWriteEvent>()
            val registry = WearableAdapterRegistry(listOf(object : WearableAdapter {
                override val id = "w16a-store-safe-adapter"
                override fun supports(identity: WearableIdentity) = true
                override fun profile(identity: WearableIdentity) = session.profile
                override fun openSession(identity: WearableIdentity): WearableSession = session
            }))
            val canonical = WearableAdapters.openCanonicalSession(context, session.identity,
                { events += it }, registry) as CanonicalWearableSession
            val forwarded = ArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            session.emitLive(session.observation(unit = "bpm", value = WearableValue.Integer(72),
                sample = "store-safe-1"))
            val live = events.filterIsInstance<CanonicalWearableWriteEvent.Live>().single()
            assertTrue(live.outcome is CanonicalObservationWriteOutcome.Inserted)
            assertEquals(1, count(context))
            assertEquals(1, forwarded.count { it is WearableEvent.Measurement })
            // Explicit flush hits the throwing persistence layer but must not alter the already confirmed outcome.
            assertFalse(WearableCanonicalDiagnostics.flush(context))
            val failed = WearableCanonicalDiagnostics.read(context)
            assertTrue(failed.persistenceUncertain)
            assertEquals(1, failed.counts["live_inserted"])
            assertTrue(failed.lastDiagnosticsPersistFailureType!!.contains("IllegalStateException"))
            canonical.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }
}
