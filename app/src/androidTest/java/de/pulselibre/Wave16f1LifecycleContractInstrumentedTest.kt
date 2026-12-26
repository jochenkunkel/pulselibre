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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16F.1 contract-corrected active lifecycle acceptance suite. It succeeds the archived byte-identical
 * independent Welle-16C probe file (docs/architecture/evidence/16f1/L3Wave16cLifecycleAcceptanceInstrumentedTest.kt,
 * SHA-256 922a7d12ee0be0d80da8d01743d1f96185f8429f7680b64e8501e96d17a7928d) after the explicit Owner decision that
 * caller-injected ports stay caller-owned and are never closed by the recorder. All non-conflicting scenarios are
 * unchanged; the conflicting port-ownership assertions are explicitly corrected and documented in the 16F.1 handoff.
 * Synthetic isolated SQLite/preferences only; no hardware, production data or release evidence.
 */
@RunWith(AndroidJUnit4::class)
class Wave16f1LifecycleContractInstrumentedTest {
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
            val diskName = "l3w16c_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private class FakeSession(
        override val identity: WearableIdentity,
        private val throwOnCloseWhenQuiescent: Boolean = false,
        private val closeFailure: Throwable? = null,
    ) : WearableSession {
        override val profile = WearableProfile("l3w16c-adapter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC))
        @Volatile var liveListener: WearableEventListener? = null
        @Volatile var historyListener: WearableEventListener? = null
        val closeCalls = AtomicInteger(0)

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
        override fun close() {
            closeCalls.incrementAndGet()
            closeFailure?.let { throw it }
        }
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            if (throwOnCloseWhenQuiescent) throw IllegalStateException("synthetic closeWhenQuiescent failure")
            onQuiescent()
        }
        fun emit(live: Boolean, sampleId: String, metric: String = "heart_rate", unit: String = "bpm",
                 sourceKind: GenericObservationSourceKind = GenericObservationSourceKind.LIVE) {
            val event = WearableEvent.Measurement(WearableObservation(
                metricId = metric,
                value = WearableValue.Integer(72),
                unit = unit,
                measuredAtEpochMillis = 1_800_000_000_000L,
                receivedAtEpochMillis = 1_800_000_000_100L,
                provenance = WearableProvenance(identity.id, "l3w16c-protocol", "l3w16c-1", sampleId,
                    vendor = "l3w16c-vendor", sourceKind = sourceKind, qualityCode = "UNATTESTED", timeBasis = "TEST"),
            ))
            if (live) liveListener!!.onEvent(event) else historyListener!!.onEvent(event)
        }
    }

    private fun registry(session: FakeSession): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "l3w16c-adapter-${session.identity.id}"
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
                CanonicalObservationWriteContract.classify(observations),
                "storage_failure", failedOperation = "closed",
            ) else { historyRecords += observations; CanonicalObservationWriteContract.classify(observations) }
        override fun close() {
            closeCount.incrementAndGet()
            closed = true
            closeFailure?.let { throw it }
        }
    }

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun diagRecord(id: String) = CanonicalObservationRecord(
        "l3w16c-diag-device", "heart_rate", 1_000L, 72.0, "bpm", id, 1_100L,
    )

    // --- A: ownership of externally injected Closeable ports ------------------------------------------------
    @Test fun externalCloseablePortsAreNotOwnedByRecorder() {
        val context = isolated("external-port")
        val live = TrackingPort(live = true)
        val history = TrackingPort(live = false)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val session1 = recorder.openSession(registry(FakeSession(WearableIdentity("l3w16c-ext"))),
                WearableIdentity("l3w16c-ext")) as CanonicalWearableSession
            session1.close()
            println("L3_16C_EXTERNAL_PORTS liveCloseCount=${live.closeCount.get()} liveClosed=${live.closed} " +
                "historyCloseCount=${history.closeCount.get()} historyClosed=${history.closed}")
            assertEquals("externally injected live port must not be closed by recorder", 0, live.closeCount.get())
            assertEquals("externally injected history port must not be closed by recorder", 0, history.closeCount.get())

            // A second session must still be able to use the external ports.
            val session2 = recorder.openSession(registry(FakeSession(WearableIdentity("l3w16c-ext2"))),
                WearableIdentity("l3w16c-ext2")) as CanonicalWearableSession
            assertFalse("external live port must remain usable", live.closed)
            assertFalse("external history port must remain usable", history.closed)
            session2.close()
        } finally { context.cleanup() }
    }

    // --- B: explicit recorder.close while a session is active ------------------------------------------------
    @Test fun explicitRecorderCloseWhileSessionActiveMustNotCloseUnderSession() {
        val context = isolated("active-close")
        val port = TrackingPort(live = true)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = port, historyPort = TrackingPort(live = false))
            val session = recorder.openSession(registry(FakeSession(WearableIdentity("l3w16c-active"))),
                WearableIdentity("l3w16c-active")) as CanonicalWearableSession
            var thrown: Throwable? = null
            try { recorder.close() } catch (t: Throwable) { thrown = t }
            println("L3_16C_CLOSE_WITH_ACTIVE thrown=$thrown portClosed=${port.closed} closeCount=${port.closeCount.get()}")
            assertFalse("recorder.close() must not close a port while a session is still active (thrown=$thrown)", port.closed)
            session.close()
        } finally { context.cleanup() }
    }

    // --- C: late live callbacks after session close must not write into a re-opened recorder ----------------
    @Test fun lateLiveCallbackAfterSessionCloseMustNotWriteIntoReopenedRecorder() {
        val context = isolated("late-callback")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session1 = FakeSession(WearableIdentity("l3w16c-late-device"))
            val canonical1 = recorder.openSession(registry(session1), session1.identity) as CanonicalWearableSession
            canonical1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session1.emit(live = true, sampleId = "early")
            assertEquals(1L, rowCount(context, "early"))
            val oldListener = session1.liveListener!!
            canonical1.close()

            val session2 = FakeSession(WearableIdentity("l3w16c-new-device"))
            val canonical2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
            canonical2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            // A late callback from the closed session arrives while session 2 is active.
            oldListener.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(73), unit = "bpm",
                measuredAtEpochMillis = 1_800_000_001_000L, receivedAtEpochMillis = 1_800_000_001_100L,
                provenance = WearableProvenance(session1.identity.id, "l3w16c-protocol", "l3w16c-1", "late",
                    vendor = "l3w16c-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
            val lateRows = rowCount(context, "late")
            println("L3_16C_LATE_CALLBACK lateRows=$lateRows")
            assertEquals("late callback from closed session must not persist", 0L, lateRows)
            canonical2.close()
        } finally { context.cleanup() }
    }

    // --- B/C: delegate closeWhenQuiescent throws synchronously -----------------------------------------------
    @Test fun closeWhenQuiescentDelegateThrowMustStillReleaseSession() {
        val context = isolated("quiescent-throw")
        val live = TrackingPort(live = true)
        val history = TrackingPort(live = false)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val session1 = FakeSession(WearableIdentity("l3w16c-q1"), throwOnCloseWhenQuiescent = true)
            val canonical1 = recorder.openSession(registry(session1), session1.identity) as CanonicalWearableSession
            val thrown = try { canonical1.closeWhenQuiescent { }; null } catch (t: Throwable) { t }
            assertTrue("delegate exception must propagate", thrown is IllegalStateException)
            // Welle 16F.2 Q4: failed closeWhenQuiescent is a terminal recorder failure; the session reference was
            // released (activeSessions=0, no pending quiescence timer) but no reopen/new write is possible.
            assertEquals("FAILED", recorder.technicalDiagnostics().state)
            assertEquals(0, recorder.technicalDiagnostics().activeSessions)
            assertEquals(0, recorder.technicalDiagnostics().pendingQuiescenceCloses)
            assertTrue(recorder.terminalFailureOrNull() === thrown)
            recorder.close() // terminal no-op
            val session2 = FakeSession(WearableIdentity("l3w16c-q2"))
            val canonical2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
            assertTrue("post-failure open must be an explicit rejected wrapper", canonical2.isRejected)
            assertTrue(canonical2.terminalFailureOrNull() === thrown)
            val rejectedEvents = ArrayList<WearableEvent>()
            canonical2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { rejectedEvents += it })
            assertTrue("quarantine must not start delegate collection", session2.liveListener == null)
            assertTrue("quarantine start must be explicitly rejected with typed failure",
                rejectedEvents.any {
                    it is WearableEvent.Failed && it.operation == WearableOperation.FULL_RECORDING &&
                        it.failure.safeMessage.startsWith("canonical_recorder_terminal_failure")
                })
            canonical2.close()
            assertEquals("rejected close must not invoke delegate close", 0, session2.closeCalls.get())
            assertEquals("terminal FAILED must reject new writes even with usable external ports",
                emptyList<String>(), live.liveRecords.map { it.sampleId })
            recorder.close()
            println("W16F1_QUIESCENT_THROW liveClose=${live.closeCount.get()} liveClosed=${live.closed} " +
                "historyClose=${history.closeCount.get()} historyClosed=${history.closed}")
            assertEquals("caller-owned live port must never be closed", 0, live.closeCount.get())
            assertEquals("caller-owned history port must never be closed", 0, history.closeCount.get())
            assertFalse(live.closed)
            assertFalse(history.closed)
        } finally { context.cleanup() }
    }

    // --- Same port instance as live and history must be closed exactly once --------------------------------
    @Test fun sameExternalPortForLiveAndHistoryIsNeverClosedByRecorder() {
        val context = isolated("same-port")
        val shared = TrackingPort(live = true)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = shared, historyPort = shared)
            recorder.close()
            println("W16F1_SAME_PORT closeCount=${shared.closeCount.get()} closed=${shared.closed}")
            assertEquals("caller-owned shared live/history port must never be closed by recorder", 0, shared.closeCount.get())
            assertFalse("caller-owned shared port must stay open", shared.closed)
            val session = FakeSession(WearableIdentity("w16f1-same-port-reuse"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "same-port-reuse")
            assertEquals(listOf("same-port-reuse"), shared.liveRecords.map { it.sampleId })
            canonical.close()
            recorder.close()
            assertEquals(0, shared.closeCount.get())
        } finally { context.cleanup() }
    }

    // --- Close failure retention: original failure kept, suppressed second, no reopen ----------------------
    @Test fun callerOwnedPortCloseFailuresAreNotInvokedAndRecorderStaysUsable() {
        val context = isolated("close-failure")
        val first = IllegalStateException("l3w16c-first-close-failure")
        val second = IllegalStateException("l3w16c-second-close-failure")
        val live = TrackingPort(live = true, closeFailure = first)
        val history = TrackingPort(live = false, closeFailure = second)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val thrown1 = try { recorder.close(); null } catch (t: Throwable) { t }
            println("W16F1_CLOSE_FAILURE first=$thrown1")
            assertNull("caller-owned close failures must not affect recorder close", thrown1)
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
            assertFalse(live.closed)
            assertFalse(history.closed)
            val adapterSession = FakeSession(WearableIdentity("l3w16c-after-failure"))
            val reopened = recorder.openSession(registry(adapterSession), adapterSession.identity) as CanonicalWearableSession
            reopened.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            adapterSession.emit(live = true, sampleId = "after-caller-owned-close-failure")
            assertEquals(listOf("after-caller-owned-close-failure"),
                live.liveRecords.map { it.sampleId }.filter { it == "after-caller-owned-close-failure" })
            reopened.close()
            val thrown2 = try { recorder.close(); null } catch (t: Throwable) { t }
            assertNull("subsequent close remains clean", thrown2)
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
        } finally { context.cleanup() }
    }

    // --- Default recorder reuse across sequential sessions (#1371) -----------------------------------------
    @Test fun defaultRecorderReopensFreshDefaultStoresForSecondSession() {
        val context = isolated("default-reuse")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val s1 = FakeSession(WearableIdentity("l3w16c-default-1"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "default-1")
            c1.close()
            assertEquals(1L, rowCount(context, "default-1"))

            val s2 = FakeSession(WearableIdentity("l3w16c-default-2"))
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s2.emit(live = true, sampleId = "default-2")
            c2.close()
            assertEquals("second session after automatic close must write into fresh default stores",
                1L, rowCount(context, "default-2"))
            assertEquals(2L, rowCount(context, "default-1") + rowCount(context, "default-2"))
        } finally { context.cleanup() }
    }

    // --- Diagnostics skip classification: UNKNOWN_METRIC must not become INVALID_METRIC ---------------------
    @Test fun unknownMetricDiagnosticReasonIsClassifiedAsUnknownMetric() {
        val context = isolated("unknown-metric")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val session = FakeSession(WearableIdentity("l3w16c-unknown-metric"))
            val canonical = WearableAdapters.openCanonicalSession(
                context, session.identity, null, registry(session)
            ) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "unknown-metric-1", metric = "completely_unknown_metric", unit = "bpm")
            val snapshot = WearableCanonicalDiagnostics.read(context)
            println("L3_16C_UNKNOWN_METRIC_DIAG counts=${snapshot.counts.filterValues { it > 0 }}")
            assertEquals("unknown catalog metric must increment skip_unknown_metric",
                1, snapshot.counts["skip_unknown_metric"])
            assertEquals(0, snapshot.counts["skip_invalid_metric"])
            canonical.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context); context.cleanup()
        }
    }

    // --- A2 dependency guard from 15C is now fail-closed before DDL ---------------------------------------
    private val legacyDdl = """CREATE TABLE generic_observation_provenance (
        device_id TEXT NOT NULL,
        metric TEXT NOT NULL,
        measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
        sample_id TEXT NOT NULL DEFAULT '',
        vendor TEXT,
        protocol TEXT NOT NULL CHECK(length(protocol) > 0),
        decoder_version TEXT,
        source_kind TEXT NOT NULL CHECK(source_kind IN ('LIVE', 'HISTORY')),
        quality_code TEXT,
        time_basis TEXT,
        schema_version INTEGER NOT NULL DEFAULT 1 CHECK(schema_version >= 1),
        PRIMARY KEY(device_id, metric, measured_at_ms, sample_id),
        FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
            REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE
    )"""

    private fun schemaSnapshot(context: Context): List<String> {
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        return SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name", null)
                .use { c -> buildList { while (c.moveToNext()) add((0..3).joinToString("|") { c.getString(it) ?: "" }) } }
        }
    }

    @Test fun a2DependentSchemaObjectsAreRejectedWithoutMutation() {
        val context = isolated("a2-deps")
        try {
            CirqaDatabase(context).use { db ->
                val sql = db.writableDatabase
                sql.execSQL("DROP INDEX IF EXISTS generic_provenance_by_vendor_protocol")
                sql.execSQL("DROP TABLE generic_observation_provenance")
                sql.execSQL(legacyDdl)
                sql.execSQL("""CREATE INDEX generic_provenance_by_vendor_protocol
                    ON generic_observation_provenance(vendor, protocol, measured_at_ms)""")
                sql.execSQL("""INSERT INTO observations
                    (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                    VALUES('l3w16c-a2-device', 'heart_rate', 10000, 72.0, 'bpm', 'l3w16c-a2', 10100)""")
                sql.execSQL("""INSERT INTO generic_observation_provenance
                    (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                     source_kind, quality_code, time_basis, schema_version)
                    VALUES('l3w16c-a2-device', 'heart_rate', 10000, 'l3w16c-a2', 'v', 'p', 'd', 'HISTORY',
                     'UNATTESTED', 'DEVICE_CLOCK', 1)""")
                sql.execSQL("CREATE INDEX l3_extra_index ON generic_observation_provenance(sample_id)")
                sql.execSQL("CREATE TRIGGER l3_extra_trigger AFTER INSERT ON generic_observation_provenance BEGIN SELECT 1; END")
                sql.execSQL("CREATE VIEW l3_extra_view AS SELECT sample_id FROM generic_observation_provenance")
                sql.execSQL("""CREATE TABLE l3_external_child(id INTEGER PRIMARY KEY, dev TEXT, met TEXT, at INTEGER, sid TEXT,
                    FOREIGN KEY(dev, met, at, sid) REFERENCES generic_observation_provenance(device_id, metric, measured_at_ms, sample_id))""")
            }
            val before = schemaSnapshot(context)
            val thrown = try { CirqaDatabase(context).use { it.readableDatabase }; null } catch (t: Throwable) { t }
            println("L3_16C_A2_DEPENDENCY failure=$thrown")
            assertTrue("A2 migration must fail closed on unknown dependent objects", thrown is IllegalArgumentException)
            assertTrue(thrown!!.message!!.contains("unknown dependent schema objects"))
            assertEquals("schema and extras must stay untouched", before, schemaSnapshot(context))
            assertEquals("l3w16c-a2", SQLiteDatabase.openDatabase(
                context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath, null, SQLiteDatabase.OPEN_READONLY
            ).use { db -> db.rawQuery("SELECT sample_id FROM generic_observation_provenance", null).use {
                it.moveToNext(); it.getString(0)
            } })
        } finally { context.cleanup() }
    }
    // --- Explicit close on default recorder while a session is active -----------------------------------------
    @Test fun explicitRecorderCloseWhileDefaultSessionActiveMustNotBreakIt() {
        val context = isolated("default-close-active")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("l3w16c-active-default"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            session.emit(live = true, sampleId = "before-recorder-close")
            assertEquals(1L, rowCount(context, "before-recorder-close"))
            val thrown = try { recorder.close(); null } catch (t: Throwable) { t }
            if (thrown == null) {
                session.emit(live = true, sampleId = "after-recorder-close")
                println("L3_16C_DEFAULT_CLOSE_ACTIVE thrown=null afterRows=${rowCount(context, "after-recorder-close")} " +
                    "diag=${WearableCanonicalDiagnostics.read(context).counts.filterValues { it > 0 }}")
                assertEquals("recorder.close() must not close default stores under an active session",
                    1L, rowCount(context, "after-recorder-close"))
            } else {
                println("L3_16C_DEFAULT_CLOSE_ACTIVE thrown=$thrown")
                assertTrue("recorder.close() may reject while active, but must not silently mutate stores",
                    thrown is IllegalStateException)
            }
            canonical.close()
        } finally { WearableCanonicalDiagnostics.clear(context); context.cleanup() }
    }

    // --- Two parallel sessions keep default stores open until the last session closes ------------------------
    @Test fun twoParallelSessionsKeepDefaultStoreOpenUntilLastCloses() {
        val context = isolated("two-sessions")
        try {
            val recorder = WearableCanonicalRecorder(context)
            val s1 = FakeSession(WearableIdentity("l3w16c-par-1"))
            val s2 = FakeSession(WearableIdentity("l3w16c-par-2"))
            val c1 = recorder.openSession(registry(s1), s1.identity) as CanonicalWearableSession
            val c2 = recorder.openSession(registry(s2), s2.identity) as CanonicalWearableSession
            c1.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            c2.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { })
            s1.emit(live = true, sampleId = "par-1-a")
            s2.emit(live = true, sampleId = "par-2-a")
            c1.close()
            s2.emit(live = true, sampleId = "par-2-after-s1-close")
            println("L3_16C_TWO_SESSIONS s2AfterS1=${rowCount(context, "par-2-after-s1-close")}")
            assertEquals("second active session must keep default stores open",
                1L, rowCount(context, "par-2-after-s1-close"))
            c2.close()
            assertEquals(3L, rowCount(context, "par-1-a") + rowCount(context, "par-2-a") +
                rowCount(context, "par-2-after-s1-close"))
        } finally { context.cleanup() }
    }

    // --- Diagnostics atomic counters and persisted reload ----------------------------------------------------
    @Test fun diagnosticCountersStayAtomicAndPersistAfterFlush() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = java.nio.file.Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-diag-atomic-").toFile()
        val context = IsolatedContext(base, root)
        try {
            WearableCanonicalDiagnostics.clear(context)
            val threads = 8
            val perThread = 500
            val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
            val start = java.util.concurrent.CountDownLatch(1)
            val tasks = (0 until threads).map { thread ->
                pool.submit {
                    start.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    repeat(perThread) { index ->
                        WearableCanonicalDiagnostics.recordLiveOutcome(context,
                            CanonicalObservationWriteOutcome.Inserted(diagRecord("atomic-$thread-$index")))
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
            pool.shutdownNow()
            val snapshot = WearableCanonicalDiagnostics.read(context)
            println("L3_16C_DIAG_ATOMIC counts=${snapshot.counts.filterValues { it > 0 }} pendingFlush=${snapshot.pendingFlush}")
            assertEquals(threads * perThread, snapshot.counts["live_inserted"])
            assertTrue("explicit flush must persist", WearableCanonicalDiagnostics.flush(context))
            // Fresh context wrapper with the same disk-backed prefs reloads the persisted snapshot.
            val fresh = IsolatedContext(base, root)
            val reloaded = WearableCanonicalDiagnostics.read(fresh)
            println("L3_16C_DIAG_RELOADED counts=${reloaded.counts.filterValues { it > 0 }}")
            assertEquals(threads * perThread, reloaded.counts["live_inserted"])
        } finally { WearableCanonicalDiagnostics.clear(context); context.cleanup() }
    }

    // --- appendAtomic retire failure after COMMIT error vs appendOne asymmetry --------------------------------
    @Test fun appendAtomicRetireFailureAfterCommitErrorIsNotSilentlyTreatedAsSuccess() {
        val context = isolated("atomic-retire-failure")
        try {
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("CREATE TABLE l3_parent(id INTEGER PRIMARY KEY)")
                db.writableDatabase.execSQL(
                    """CREATE TABLE l3_child(pid INTEGER NOT NULL,
                       FOREIGN KEY(pid) REFERENCES l3_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
                )
                db.writableDatabase.execSQL(
                    """CREATE TRIGGER l3_deferred_commit_failure AFTER INSERT ON observations
                       BEGIN INSERT INTO l3_child(pid) VALUES (NEW.measured_at_ms); END"""
                )
            }
            val closeFailure = IllegalStateException("synthetic retire close failure")
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            val report = store.appendAtomic(listOf(
                CanonicalObservationRecord("l3w16c-retire", "heart_rate", 1_000L, 72.0, "bpm", "retire-1", 1_100L),
                CanonicalObservationRecord("l3w16c-retire", "heart_rate", 2_000L, 73.0, "bpm", "retire-2", 2_100L),
            ))
            println("L3_16C_ATOMIC_RETIRE_FAILURE report=$report state=${store.helperState} closeFailureCount=${store.helperCloseFailureCount}")
            assertFalse(report.committed)
            assertEquals(0, report.persistedCount)
            assertTrue("no Inserted outcome on failed commit", report.outcomes.none {
                it is CanonicalObservationWriteOutcome.Inserted
            })
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            assertEquals(1, store.helperCloseFailureCount)
            assertEquals("no row may be visible after failed commit", 0L, rowCount(context, "retire-1"))
            // Any later write is fail-closed without touching SQLite.
            val after = store.appendAtomic(listOf(
                CanonicalObservationRecord("l3w16c-retire", "heart_rate", 3_000L, 74.0, "bpm", "retire-3", 3_100L),
            ))
            assertFalse(after.committed)
            assertTrue(after.outcomes.any {
                it is CanonicalObservationWriteOutcome.StorageFailure && it.operation == "closed"
            })
        } finally { context.cleanup() }
    }

    @Test fun ambiguousCommitRetiresHelperAndNextWriteUsesFreshHelper() {
        val context = isolated("ambiguous-retire")
        val store = DatabaseCanonicalObservationStore(context)
        try {
            DatabaseCanonicalObservationStore.endTransactionForTest = { db ->
                db.endTransaction()
                throw SQLiteException("synthetic exception after successful commit")
            }
            val report = try {
                store.appendAtomic(listOf(
                    CanonicalObservationRecord("l3w16c-amb", "heart_rate", 1_000L, 72.0, "bpm", "amb-1", 1_100L),
                    CanonicalObservationRecord("l3w16c-amb", "heart_rate", 2_000L, 73.0, "bpm", "amb-2", 2_100L),
                ))
            } finally { DatabaseCanonicalObservationStore.endTransactionForTest = null }
            println("L3_16C_AMBIGUOUS_RETIRE committed=${report.committed} uncertain=${report.persistenceUncertainCount} " +
                "opens=${store.helperOpenCount} closes=${store.helperCloseCount} open=${store.helperIsOpen} state=${store.helperState}")
            assertFalse(report.committed)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(1, store.helperOpenCount)
            assertEquals(1, store.helperCloseCount)
            assertFalse("helper must be retired after ambiguous commit", store.helperIsOpen)
            assertEquals(CanonicalObservationStoreLifecycle.State.OPEN, store.helperState)
            assertEquals("actual commit persisted rows are visible, not hidden", 2L, rowCount(context, "amb-1") + rowCount(context, "amb-2"))
            val next = store.appendOne(
                CanonicalObservationRecord("l3w16c-amb", "heart_rate", 3_000L, 74.0, "bpm", "amb-3", 3_100L)
            )
            assertTrue(next is CanonicalObservationWriteOutcome.Inserted)
            assertEquals("next write opens a fresh helper", 2, store.helperOpenCount)
        } finally {
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            context.cleanup()
        }
    }

    // --- Recorder-close during in-flight history commit waits, then closes ---------
    @Test fun recorderCloseWaitsForInFlightHistoryCommit() {
        val context = isolated("close-during-history-commit")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val recorder = WearableCanonicalRecorder(context)
            val session = FakeSession(WearableIdentity("l3w16c-close-during-history"))
            val canonical = recorder.openSession(registry(session), session.identity) as CanonicalWearableSession
            val forward = ArrayList<WearableEvent>()
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forward += it })
            session.emit(live = false, sampleId = "hist-close-1", sourceKind = GenericObservationSourceKind.HISTORY)
            session.emit(live = false, sampleId = "hist-close-2", sourceKind = GenericObservationSourceKind.HISTORY)
            DatabaseCanonicalObservationStore.beforeCommitForTest = {
                entered.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "test did not release commit" }
            }
            val commitFuture = executor.submit {
                session.historyListener!!.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC))
            }
            assertTrue("history commit must reach commit boundary", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val closeFuture = executor.submit { recorder.close() }
            Thread.sleep(150L)
            val closeFinishedWhileCommitHeld = closeFuture.isDone
            println("L3_16C_CLOSE_DURING_HISTORY_COMMIT closeFinishedWhileHeld=$closeFinishedWhileCommitHeld")
            assertFalse("recorder.close() must wait for in-flight history commit", closeFinishedWhileCommitHeld)
            release.countDown()
            commitFuture.get(10, java.util.concurrent.TimeUnit.SECONDS)
            closeFuture.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(2L, rowCount(context, "hist-close-1") + rowCount(context, "hist-close-2"))
            assertTrue("commit outcome was forwarded as Completed", forward.any {
                it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC
            })
            canonical.close()
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            release.countDown()
            executor.shutdownNow()
            context.cleanup()
        }
    }

    // --- Session close error preservation when port close also fails -----------------
    @Test fun delegateCloseFailureIsPreservedAndCallerOwnedPortFailureIsNotInvoked() {
        val context = isolated("delegate-close-failure")
        val delegateFailure = IllegalStateException("l3w16c-delegate-close-failure")
        val portFailure = IllegalStateException("l3w16c-port-close-failure")
        val live = TrackingPort(live = true, closeFailure = portFailure)
        val history = TrackingPort(live = false, closeFailure = portFailure)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val fake = FakeSession(WearableIdentity("l3w16c-delegate-close"), closeFailure = delegateFailure)
            val session = recorder.openSession(registry(fake), fake.identity) as CanonicalWearableSession
            val thrown = try { session.close(); null } catch (t: Throwable) { t }
            println("W16F1_DELEGATE_CLOSE_FAILURE thrown=$thrown suppressed=${thrown?.suppressed?.toList()} " +
                "delegateCloseCalls=${fake.closeCalls.get()} liveClose=${live.closeCount.get()} historyClose=${history.closeCount.get()}")
            assertTrue("original delegate close failure must be preserved", thrown === delegateFailure)
            assertTrue("caller-owned port failure must not be invoked or suppressed", thrown!!.suppressed.isEmpty())
            assertEquals(0, live.closeCount.get())
            assertEquals(0, history.closeCount.get())
            assertFalse(live.closed)
            assertFalse(history.closed)
        } finally { context.cleanup() }
    }

}
