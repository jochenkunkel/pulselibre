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
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent Welle-16C L3 probes for the canonical store/recorder lifecycle and diagnostics.
 * Synthetic isolated SQLite/preferences only; no hardware, production data or release evidence.
 * Tests asserting the required lifecycle contract fail on confirmed defects.
 */
@RunWith(AndroidJUnit4::class)
class L3Wave16cLifecycleAcceptanceInstrumentedTest {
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
        override fun close() { closeCalls.incrementAndGet() }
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
        @Volatile var closed = false
        override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome =
            if (closed) CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
            else CanonicalObservationWriteOutcome.Inserted(observation)
        override fun appendAtomic(
            observations: List<CanonicalObservationRecord>,
            cancelled: () -> Boolean,
        ): CanonicalObservationWriteReport =
            if (closed) CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(observations),
                "storage_failure", failedOperation = "closed",
            ) else CanonicalObservationWriteContract.classify(observations)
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
        val port = TrackingPort(live = true)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = port, historyPort = TrackingPort(live = false))
            val session1 = FakeSession(WearableIdentity("l3w16c-q1"), throwOnCloseWhenQuiescent = true)
            val canonical1 = recorder.openSession(registry(session1), session1.identity) as CanonicalWearableSession
            var thrown: Throwable? = null
            try { canonical1.closeWhenQuiescent { } } catch (t: Throwable) { thrown = t }
            assertTrue("delegate exception must propagate", thrown is IllegalStateException)

            // Open and close a second session. If the first session leaked its reference, the recorder never reaches 0.
            val session2 = FakeSession(WearableIdentity("l3w16c-q2"))
            val canonical2 = recorder.openSession(registry(session2), session2.identity) as CanonicalWearableSession
            canonical2.close()
            println("L3_16C_QUIESCENT_THROW portCloseCount=${port.closeCount.get()} portClosed=${port.closed}")
            assertEquals("failed closeWhenQuiescent must still release its session reference", 1, port.closeCount.get())
        } finally { context.cleanup() }
    }

    // --- Same port instance as live and history must be closed exactly once --------------------------------
    @Test fun sameExternalPortForLiveAndHistoryClosesExactlyOnce() {
        val context = isolated("same-port")
        val shared = TrackingPort(live = true)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = shared, historyPort = shared)
            recorder.close()
            println("L3_16C_SAME_PORT closeCount=${shared.closeCount.get()} closed=${shared.closed}")
            assertEquals("same live/history port must be physically closed exactly once", 1, shared.closeCount.get())
        } finally { context.cleanup() }
    }

    // --- Close failure retention: original failure kept, suppressed second, no reopen ----------------------
    @Test fun recorderCloseFailureIsRetainedAndBlocksReopen() {
        val context = isolated("close-failure")
        val first = IllegalStateException("l3w16c-first-close-failure")
        val second = IllegalStateException("l3w16c-second-close-failure")
        val live = TrackingPort(live = true, closeFailure = first)
        val history = TrackingPort(live = false, closeFailure = second)
        try {
            val recorder = WearableCanonicalRecorder(context, livePort = live, historyPort = history)
            val thrown1 = try { recorder.close(); null } catch (t: Throwable) { t }
            println("L3_16C_CLOSE_FAILURE first=$thrown1 suppressed=${thrown1?.suppressed?.toList()}")
            assertTrue(thrown1 === first)
            assertEquals(listOf(second), thrown1!!.suppressed.toList())
            val thrown2 = try { recorder.close(); null } catch (t: Throwable) { t }
            assertTrue("subsequent close must keep original failure", thrown2 === first)
            assertEquals(1, live.closeCount.get())
            assertEquals(1, history.closeCount.get())
            val adapterSession = FakeSession(WearableIdentity("l3w16c-after-failure"))
            val reopened = try {
                recorder.openSession(registry(adapterSession), adapterSession.identity)
                null
            } catch (t: Throwable) { t }
            assertTrue("openSession after close failure must fail-closed", reopened is IllegalStateException)
            assertTrue(reopened!!.cause === first)
            assertEquals("adapter session opened before acquire failure must be closed", 1, adapterSession.closeCalls.get())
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
}
