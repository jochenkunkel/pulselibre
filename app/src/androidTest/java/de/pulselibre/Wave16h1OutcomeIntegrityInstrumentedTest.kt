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
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16H.1 Q4 (P1-16G-1/P3-16G-6): real SQLite tests for outcome integrity, rollback-failure classification,
 * technical failure retention and the explicit result-record partition. Injected failure boundaries are marked as
 * synthetic test seams; production keeps them null and unchanged.
 */
@RunWith(AndroidJUnit4::class)
class Wave16h1OutcomeIntegrityInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val prefs = LinkedHashMap<String, SharedPreferences>()
        private val diskNames = LinkedHashSet<String>()
        private val filesDir = File(root, "files").apply { mkdirs() }
        private val noBackupDir = File(root, "no_backup").apply { mkdirs() }
        private val cacheDir = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesDir
        override fun getNoBackupFilesDir(): File = noBackupDir
        override fun getCacheDir(): File = cacheDir
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            prefs[name]?.let { return it }
            val diskName = "w16h1_outcome_${root.name}_$name"
            diskNames += diskName
            return base.getSharedPreferences(diskName, mode).also { prefs[name] = it }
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
            diskNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16h1-outcome-$label-").toFile()
        return IsolatedContext(base, root)
    }

    @After fun resetSyntheticHooks() {
        DatabaseCanonicalObservationStore.beforeCommitForTest = null
        DatabaseCanonicalObservationStore.endTransactionForTest = null
        DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null
        DatabaseCanonicalObservationStore.atomicWritePhaseForTest = null
    }

    private fun record(sample: String, at: Long = 1_000L, value: Double = 72.0) = CanonicalObservationRecord(
        deviceId = "w16h1-outcome-device",
        metric = "heart_rate",
        measuredAtEpochMillis = at,
        value = value,
        unit = "bpm",
        sampleId = sample,
        receivedAtEpochMillis = at + 100L,
    )

    private fun provenance(
        source: GenericObservationSourceKind = GenericObservationSourceKind.HISTORY,
        vendor: String = "w16h1-vendor",
    ) = GenericObservationProvenance(
        vendor = vendor,
        protocol = "w16h1-protocol",
        decoderVersion = "w16h1-decoder",
        sourceKind = source,
        qualityCode = "UNATTESTED",
        timeBasis = "DEVICE_CLOCK",
        schemaVersion = 1,
    )

    private fun observationCount(context: Context): Long =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                it.moveToFirst(); it.getLong(0)
            }
        }

    private fun provenanceCount(context: Context): Long =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null).use {
                it.moveToFirst(); it.getLong(0)
            }
        }

    private fun triggerSuffix(sampleId: String): String =
        sampleId.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")

    private fun installObservationInsertFailure(context: Context, sampleId: String) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER w16h1_fail_observation_${triggerSuffix(sampleId)} BEFORE INSERT ON observations
                   WHEN NEW.sample_id = '$sampleId'
                   BEGIN SELECT RAISE(ABORT, 'synthetic observation insert failure'); END"""
            )
        }
    }

    private fun installProvenanceInsertFailure(context: Context, sampleId: String) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER w16h1_fail_provenance_${triggerSuffix(sampleId)} BEFORE INSERT ON generic_observation_provenance
                   WHEN NEW.sample_id = '$sampleId'
                   BEGIN SELECT RAISE(ABORT, 'synthetic provenance insert failure'); END"""
            )
        }
    }

    private fun installDeferredCommitFailure(context: Context) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL("CREATE TABLE w16h1_parent(id INTEGER PRIMARY KEY)")
            db.writableDatabase.execSQL(
                """CREATE TABLE w16h1_child(pid INTEGER NOT NULL,
                   FOREIGN KEY(pid) REFERENCES w16h1_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
            )
            db.writableDatabase.execSQL(
                """CREATE TRIGGER w16h1_deferred_failure AFTER INSERT ON observations
                   BEGIN INSERT INTO w16h1_child(pid) VALUES (NEW.measured_at_ms); END"""
            )
        }
    }

    private fun injectRollbackFailureAfterActualRollback() {
        DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = { db ->
            db.endTransaction()
            throw SQLiteException("synthetic rollback failure after actual rollback")
        }
    }

    private fun assertConsistentTestReport(report: CanonicalObservationWriteReport, submitted: Int) {
        assertEquals(submitted, report.submittedRecordCount)
        assertEquals(submitted, report.recordOutcomeCount)
        assertEquals(submitted, report.accountedOutcomeRecordCount)
        assertEquals(0, report.unaccountedRecordCount)
        assertEquals(
            report.submittedRecordCount,
            report.persistedCount + report.identicalDuplicateCount +
                report.confirmedNotPersistedCount + report.persistenceUncertainCount,
        )
    }

    // Matrix F/G/H: failed rollback after provenance insert failure, attempted vs never-started records.
    @Test fun provenanceFailureWithRollbackFailureKeepsAttemptedRecordsUncertainAndUnstartedRolledBack() {
        val context = isolated("prov-uncertain")
        val closes = AtomicInteger(0)
        try {
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { db ->
                closes.incrementAndGet(); db.close()
            })
            installProvenanceInsertFailure(context, "prov-boom")
            injectRollbackFailureAfterActualRollback()
            val report = store.appendAtomic(listOf(
                record("prov-good", 1_000L).copy(provenance = provenance()),
                record("prov-boom", 2_000L).copy(provenance = provenance()),
                record("prov-later", 3_000L).copy(provenance = provenance()),
            ))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 3)
            assertEquals(0, report.persistedCount)
            assertEquals(0, report.insertedCount)
            assertEquals(0, report.recordStorageFailureCount)
            assertEquals(1, report.rolledBackCount)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(1, report.confirmedNotPersistedCount)
            assertEquals(3, report.uncommittedRecordCount)
            val first = report.outcomes[0] as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals(0, first.index)
            assertEquals("prov-good", first.record?.sampleId)
            val failed = report.outcomes[1] as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals(1, failed.index)
            assertEquals("prov-boom", failed.record?.sampleId)
            assertEquals("insert_provenance", failed.causeOperation)
            assertTrue(report.outcomes[2] is CanonicalObservationWriteOutcome.RolledBack)
            assertEquals("never-started third record was not inserted", "prov-later",
                (report.outcomes[2] as CanonicalObservationWriteOutcome.RolledBack).record?.sampleId)
            val rollbackFailure = report.technicalFailures.single()
            assertEquals("rollback_failure", rollbackFailure.operation)
            assertEquals(CanonicalWriteFailureCategory.TRANSACTION, rollbackFailure.category)
            assertNull(rollbackFailure.record)
            assertEquals(1, closes.get())
            assertEquals(CanonicalObservationStoreLifecycle.State.OPEN, store.helperState)
            assertEquals("injected rollback exception follows an actual rollback", 0L, observationCount(context))
            assertEquals(0L, provenanceCount(context))
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // Matrix F/G: observation insert failure with uncertain rollback keeps the failed index uncertain, not loss.
    @Test fun observationInsertFailureWithRollbackFailureRetainsInsertCauseAndSkipsUnstartedRecords() {
        val context = isolated("obs-uncertain")
        try {
            val store = DatabaseCanonicalObservationStore(context)
            installObservationInsertFailure(context, "obs-boom")
            injectRollbackFailureAfterActualRollback()
            val report = store.appendAtomic(listOf(
                record("obs-good", 1_000L), record("obs-boom", 2_000L), record("obs-later", 3_000L),
            ))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 3)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(1, report.confirmedNotPersistedCount)
            assertEquals(0, report.recordStorageFailureCount)
            val failed = report.outcomes[1] as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals("insert", failed.causeOperation)
            assertTrue(report.outcomes[2] is CanonicalObservationWriteOutcome.RolledBack)
            assertEquals("rollback_failure", report.technicalFailures.single().operation)
            assertEquals(0L, observationCount(context))
        } finally {
            context.cleanup()
        }
    }

    // Matrix E/G: observation insert failure with confirmed rollback -> confirmed loss only for records, no uncertainty.
    @Test fun observationInsertFailureWithConfirmedRollbackClassifiesRecordFailureAndRolledBackRows() {
        val context = isolated("obs-rollback-ok")
        try {
            val store = DatabaseCanonicalObservationStore(context)
            installObservationInsertFailure(context, "obs-boom")
            val report = store.appendAtomic(listOf(
                record("obs-good", 1_000L), record("obs-boom", 2_000L), record("obs-later", 3_000L),
            ))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 3)
            assertEquals(0, report.persistenceUncertainCount)
            assertEquals(3, report.confirmedNotPersistedCount)
            assertEquals(1, report.recordStorageFailureCount)
            assertEquals(2, report.rolledBackCount)
            assertTrue(report.outcomes[0] is CanonicalObservationWriteOutcome.RolledBack)
            val failed = report.outcomes[1] as CanonicalObservationWriteOutcome.StorageFailure
            assertEquals("insert", failed.operation)
            assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, failed.category)
            assertEquals("obs-boom", failed.record?.sampleId)
            assertTrue(report.outcomes[2] is CanonicalObservationWriteOutcome.RolledBack)
            assertTrue(report.technicalFailures.isEmpty())
            assertEquals(0L, observationCount(context))
        } finally {
            context.cleanup()
        }
    }

    // Matrix E/H: provenance insert failure after successful observation insert with confirmed rollback.
    @Test fun provenanceInsertFailureAfterObservationInsertWithConfirmedRollbackHasNoPartialRows() {
        val context = isolated("prov-rollback-ok")
        try {
            val store = DatabaseCanonicalObservationStore(context)
            installProvenanceInsertFailure(context, "prov-boom")
            val report = store.appendAtomic(listOf(
                record("prov-good", 1_000L).copy(provenance = provenance()),
                record("prov-boom", 2_000L).copy(provenance = provenance()),
                record("prov-later", 3_000L).copy(provenance = provenance()),
            ))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 3)
            assertEquals(0, report.persistenceUncertainCount)
            assertEquals(3, report.confirmedNotPersistedCount)
            val failed = report.outcomes[1] as CanonicalObservationWriteOutcome.StorageFailure
            assertEquals("insert_provenance", failed.operation)
            assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, failed.category)
            assertEquals("prov-boom", failed.record?.sampleId)
            assertTrue(report.outcomes[0] is CanonicalObservationWriteOutcome.RolledBack)
            assertTrue(report.outcomes[2] is CanonicalObservationWriteOutcome.RolledBack)
            assertEquals(0L, observationCount(context))
            assertEquals(0L, provenanceCount(context))
        } finally {
            context.cleanup()
        }
    }

    // Matrix I: real SQLite deferred COMMIT failure with proven rollback stays confirmed not persisted.
    @Test fun commitFailureWithProvenRollbackReportsRolledBackAndSeparateTechnicalCommit() {
        val context = isolated("commit-rollback-ok")
        try {
            val store = DatabaseCanonicalObservationStore(context)
            installDeferredCommitFailure(context)
            val report = store.appendAtomic(listOf(record("commit-a", 1_000L), record("commit-b", 2_000L)))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 2)
            assertEquals(2, report.rolledBackCount)
            assertEquals(0, report.persistenceUncertainCount)
            assertEquals(2, report.confirmedNotPersistedCount)
            assertEquals(1, report.transactionFailureCount)
            assertEquals("commit", report.transactionFailures.single().operation)
            assertNull(report.transactionFailures.single().record)
            assertEquals(0L, observationCount(context))
        } finally {
            context.cleanup()
        }
    }

    // Matrix I: ambiguous commit (exception after actual commit) keeps every record uncertain with technical cause.
    @Test fun ambiguousCommitFailureKeepsEveryRecordUncertainAndRetainsCommitOperation() {
        val context = isolated("commit-uncertain")
        val closes = AtomicInteger(0)
        try {
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { db ->
                closes.incrementAndGet(); db.close()
            })
            DatabaseCanonicalObservationStore.endTransactionForTest = { db ->
                db.endTransaction()
                throw SQLiteException("synthetic exception after actual commit")
            }
            val report = store.appendAtomic(listOf(record("amb-a", 1_000L), record("amb-b", 2_000L)))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 2)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(0, report.confirmedNotPersistedCount)
            assertEquals(0, report.rolledBackCount)
            assertEquals(2, report.uncommittedRecordCount)
            report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.PersistenceUncertain>()
                .forEach { assertEquals("commit", it.causeOperation) }
            assertEquals("commit", report.transactionFailures.single().operation)
            assertEquals(1, closes.get())
            assertEquals("actual commit persisted rows, uncertainty is honest", 2L, observationCount(context))
        } finally {
            context.cleanup()
        }
    }

    // Matrix J/K: combined rollback + helper-close failures keep record count stable and technical failures separate.
    @Test fun combinedRollbackAndHelperCloseFailureKeepsRecordPartitionAndMultipleTechnicalCauses() {
        val context = isolated("combined-failures")
        try {
            val closeFailure = IllegalStateException("w16h1 synthetic helper close failure")
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            installProvenanceInsertFailure(context, "prov-boom")
            injectRollbackFailureAfterActualRollback()
            val report = store.appendAtomic(listOf(
                record("prov-good", 1_000L).copy(provenance = provenance()),
                record("prov-boom", 2_000L).copy(provenance = provenance()),
                record("prov-later", 3_000L).copy(provenance = provenance()),
            ))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 3)
            assertEquals(5, report.outcomes.size)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(1, report.rolledBackCount)
            assertEquals(0, report.recordStorageFailureCount)
            assertEquals(3, report.uncommittedRecordCount)
            assertEquals(listOf("rollback_failure", "helper_close_failure"),
                report.technicalFailures.map { it.operation })
            assertEquals(listOf(CanonicalWriteFailureCategory.TRANSACTION, CanonicalWriteFailureCategory.HELPER_LIFECYCLE),
                report.technicalFailures.map { it.category })
            assertTrue(report.technicalFailures.all { it.record == null })
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            assertEquals(1, store.helperCloseFailureCount)
            assertEquals("injected rollback failure followed by actual rollback", 0L, observationCount(context))

            val closed = store.appendAtomic(listOf(record("after-fail", 4_000L)))
            assertFalse(closed.committed)
            assertConsistentTestReport(closed, 1)
            assertEquals(1, closed.rolledBackCount)
            assertEquals(1, closed.helperLifecycleFailureCount)
            assertEquals("closed", closed.helperLifecycleFailures.single().operation)
            assertEquals(2, closed.outcomes.size)
            assertEquals(0L, observationCount(context))
        } finally {
            context.cleanup()
        }
    }

    private class HistorySessionFixture(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile("w16h1-history-fixture", emptySet(), setOf(
            de.pulselibre.wearable.core.WearableCapability.LIVE_METRICS,
            de.pulselibre.wearable.core.WearableCapability.HISTORICAL_SYNC,
        ))
        @Volatile private var historyListener: WearableEventListener? = null
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {}
        override fun bindTransportReservation(
            reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation,
        ) {}
        override fun syncHistory(
            reason: WearableSyncReason,
            listener: WearableEventListener,
        ): de.pulselibre.wearable.core.WearableOperationHandle {
            historyListener = listener
            return de.pulselibre.wearable.core.WearableOperationHandle { }
        }
        override fun refreshMetadata(listener: WearableEventListener): de.pulselibre.wearable.core.WearableOperationHandle =
            de.pulselibre.wearable.core.WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() {}
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
        fun emitHistory(sampleId: String, at: Long) {
            historyListener?.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(72), unit = "bpm",
                measuredAtEpochMillis = at, receivedAtEpochMillis = at + 100L,
                provenance = WearableProvenance(identity.id, "w16h1-history-protocol", "decoder-1", sampleId,
                    vendor = "w16h1-history-vendor", sourceKind = GenericObservationSourceKind.HISTORY,
                    qualityCode = "UNATTESTED", timeBasis = "DEVICE_CLOCK"),
            )))
        }
        fun complete() { historyListener?.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC)) }
    }

    private fun historyRegistry(session: HistorySessionFixture): WearableAdapterRegistry =
        WearableAdapterRegistry(listOf(object : WearableAdapter {
            override val id = "w16h1-history-adapter-${session.identity.id}"
            override fun supports(identity: WearableIdentity) = identity.id == session.identity.id
            override fun profile(identity: WearableIdentity) = session.profile
            override fun openSession(identity: WearableIdentity): WearableSession = session
        }))

    // Matrix A/B/C/D/H: success, identical duplicates, identity conflict, invalid and mixed batches.
    @Test fun successDuplicateConflictInvalidAndMixedBatchKeepContradictionFreePartitions() {
        val context = isolated("matrix-mixed")
        try {
            val store = DatabaseCanonicalObservationStore(context)
            val success = store.appendAtomic(listOf(
                record("mix-a", 1_000L), record("mix-a", 1_000L), record("mix-b", 2_000L),
            ))
            assertTrue(success.committed)
            assertConsistentTestReport(success, 3)
            assertEquals(2, success.persistedCount)
            assertEquals(1, success.identicalDuplicateCount)
            assertEquals(0, success.confirmedNotPersistedCount)
            assertEquals(0, success.persistenceUncertainCount)
            assertEquals(2L, observationCount(context))

            val reimport = store.appendAtomic(listOf(record("mix-a", 1_000L), record("mix-b", 2_000L)))
            assertTrue(reimport.committed)
            assertConsistentTestReport(reimport, 2)
            assertEquals(0, reimport.persistedCount)
            assertEquals(2, reimport.identicalDuplicateCount)
            assertEquals(0, reimport.uncommittedRecordCount)
            assertEquals(2L, observationCount(context))

            val conflict = store.appendAtomic(listOf(
                record("mix-c", 3_000L), record("mix-a", 1_000L, value = 99.0),
            ))
            assertFalse(conflict.committed)
            assertConsistentTestReport(conflict, 2)
            assertEquals(1, conflict.conflictCount)
            assertEquals(1, conflict.rolledBackCount)
            assertEquals(2, conflict.confirmedNotPersistedCount)
            assertEquals(0, conflict.persistenceUncertainCount)
            assertEquals(2L, observationCount(context))

            val invalid = store.appendAtomic(listOf(record("invalid-device", 4_000L).copy(deviceId = " ")))
            assertFalse(invalid.committed)
            assertConsistentTestReport(invalid, 1)
            assertEquals(1, invalid.invalidCount)
            assertEquals(1, invalid.confirmedNotPersistedCount)
            assertEquals(0, invalid.persistedCount)
            assertEquals(2L, observationCount(context))

            val mixed = store.appendAtomic(listOf(
                record("mix-d", 5_000L),
                record("mix-a", 1_000L, value = 88.0),
                record("mix-e", 7_000L),
            ))
            assertFalse(mixed.committed)
            assertConsistentTestReport(mixed, 3)
            assertEquals(1, mixed.conflictCount)
            assertEquals(0, mixed.invalidCount)
            assertEquals(2, mixed.rolledBackCount)
            assertEquals(0, mixed.persistedCount)
            assertEquals(3, mixed.confirmedNotPersistedCount)
            assertEquals(3, mixed.uncommittedRecordCount)
            assertEquals(0, mixed.persistenceUncertainCount)
            assertEquals(2L, observationCount(context))
            store.close()
        } finally {
            context.cleanup()
        }
    }

    // Matrix M: cancellation keeps complete partitions and never confirms planned inserts.
    @Test fun cancelledHistoryImportsKeepConfirmedRolledBackPartition() {
        val context = isolated("matrix-cancel")
        try {
            val store = DatabaseCanonicalObservationStore(context)
            val immediate = store.appendAtomic(listOf(record("cancel-a"), record("cancel-b", 2_000L))) { true }
            assertFalse(immediate.committed)
            assertTrue(immediate.cancelled)
            assertConsistentTestReport(immediate, 2)
            assertEquals(2, immediate.rolledBackCount)
            assertEquals(2, immediate.confirmedNotPersistedCount)
            assertEquals(0, immediate.persistedCount)
            assertEquals(0L, observationCount(context))

            var checks = 0
            val mid = store.appendAtomic(listOf(
                record("cancel-c", 3_000L), record("cancel-d", 4_000L), record("cancel-e", 5_000L),
            )) {
                checks++
                checks >= 4
            }
            assertFalse(mid.committed)
            assertTrue(mid.cancelled)
            assertConsistentTestReport(mid, 3)
            assertEquals(3, mid.rolledBackCount)
            assertEquals(3, mid.confirmedNotPersistedCount)
            assertEquals(0, mid.persistedCount)
            assertEquals(0L, observationCount(context))
            store.close()
        } finally {
            context.cleanup()
        }
    }

    // Matrix J/K: several technical failures never change record counts or leak into confirmed loss.
    @Test fun multipleTechnicalFailuresKeepRecordCountAndAreTypedSeparately() {
        val context = isolated("matrix-technical")
        try {
            val closeFailure = IllegalStateException("w16h1 synthetic technical close failure")
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            installDeferredCommitFailure(context)
            val report = store.appendAtomic(listOf(
                record("tech-a", 1_000L), record("tech-b", 2_000L), record("tech-c", 3_000L),
            ))
            assertFalse(report.committed)
            assertConsistentTestReport(report, 3)
            assertEquals(5, report.outcomes.size)
            assertEquals(3, report.recordOutcomeCount)
            assertEquals(3, report.rolledBackCount)
            assertEquals(3, report.confirmedNotPersistedCount)
            assertEquals(0, report.persistenceUncertainCount)
            assertEquals(2, report.technicalFailures.size)
            assertEquals(listOf("commit", "helper_close_failure"),
                report.technicalFailures.map { it.operation })
            assertEquals(listOf(CanonicalWriteFailureCategory.TRANSACTION, CanonicalWriteFailureCategory.HELPER_LIFECYCLE),
                report.technicalFailures.map { it.category })
            assertTrue(report.technicalFailures.all { it.record == null && it.index == null })
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            assertEquals(0L, observationCount(context))
        } finally {
            context.cleanup()
        }
    }

    // Matrix N/O: invalid partitions via constructor/copy are rejected fail-closed by diagnostics without record counts.
    @Test fun invalidReportPartitionsFromConstructorAndCopyAreRejectedByDiagnostics() {
        val context = isolated("matrix-invalid-report")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val store = DatabaseCanonicalObservationStore(context)
            val validSuccess = store.appendAtomic(listOf(record("diag-ok-1"), record("diag-ok-2", 2_000L)))
            assertTrue(validSuccess.hasConsistentResultPartition)
            val invalidReports = listOf(
                "incomplete" to CanonicalObservationWriteReport(
                    outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(record("diag-x"))),
                    submittedRecordCount = 2,
                ),
                "negativeUnaccounted" to CanonicalObservationWriteReport(
                    outcomes = listOf(
                        CanonicalObservationWriteOutcome.Inserted(record("diag-y")),
                        CanonicalObservationWriteOutcome.Inserted(record("diag-z", 2_000L)),
                    ),
                    submittedRecordCount = 1,
                ),
                "copiedMissing" to validSuccess.copy(outcomes = validSuccess.outcomes.dropLast(1)),
                "copiedPlannedInsert" to validSuccess.copy(committed = false),
                "recordlessRecordFailure" to CanonicalObservationWriteReport(
                    outcomes = listOf(
                        CanonicalObservationWriteOutcome.Inserted(record("diag-x")),
                        CanonicalObservationWriteOutcome.StorageFailure(0, "insert"),
                    ),
                    submittedRecordCount = 2, committed = false,
                ),
            )
            invalidReports.forEachIndexed { index, (label, invalid) ->
                assertFalse("$label must be detected", invalid.hasConsistentResultPartition)
                WearableCanonicalDiagnostics.recordHistoryReport(context, invalid)
                val snapshot = WearableCanonicalDiagnostics.read(context)
                assertEquals("invalid count after $label", index + 1, snapshot.counts["history_invalid_report"])
                assertEquals("invalid report must never count records", 0,
                    snapshot.counts["history_uncommitted_records"] ?: 0)
                assertEquals(0, snapshot.counts["history_committed"] ?: 0)
                assertEquals(0, snapshot.counts["history_storage_failure"] ?: 0)
                assertEquals(0, snapshot.counts["history_persistence_uncertain"] ?: 0)
                assertEquals("history_invalid_report", snapshot.lastErrorCode)
                assertEquals("InvalidReportPartition", snapshot.lastErrorType)
            }
            assertTrue(WearableCanonicalDiagnostics.summary(context)!!.contains("History ungültiger Report=5"))
            assertTrue("fixed counter map stays bounded", WearableCanonicalDiagnostics.read(context).counts.size <= 40)

            val validRollback = store.appendAtomic(listOf(
                record("diag-fail-1"), record("diag-fail-2", 2_000L),
            )) { true }
            assertConsistentTestReport(validRollback, 2)
            WearableCanonicalDiagnostics.recordHistoryReport(context, validRollback)
            val afterRollback = WearableCanonicalDiagnostics.read(context)
            assertEquals(5, afterRollback.counts["history_invalid_report"])
            assertEquals(1, afterRollback.counts["history_cancelled"])
            assertEquals(2, afterRollback.counts["history_uncommitted_records"])
            WearableCanonicalDiagnostics.recordHistoryReport(context, validSuccess)
            val afterSuccess = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, afterSuccess.counts["history_committed"])
            assertEquals(2, afterSuccess.counts["history_uncommitted_records"])
            assertEquals(5, afterSuccess.counts["history_invalid_report"])
            store.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // Matrix N/O/Q: invalid port report never reaches History observer or Completed; failure is forwarded/diagnosed.
    @Test fun invalidHistoryReportFromPortFailsClosedWithoutObserverSuccess() {
        val context = isolated("matrix-invalid-port")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val session = HistorySessionFixture(WearableIdentity("w16h1-invalid-history"))
            val invalidPort = object : CanonicalObservationHistoryWritePort {
                override fun appendAtomic(
                    observations: List<CanonicalObservationRecord>,
                    cancelled: () -> Boolean,
                ): CanonicalObservationWriteReport = CanonicalObservationWriteReport(
                    outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(observations.first())),
                    submittedRecordCount = observations.size,
                )
            }
            val recorder = WearableCanonicalRecorder(context, historyPort = invalidPort)
            val observed = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val canonical = recorder.openSession(
                historyRegistry(session), session.identity, { observed += it },
            ) as CanonicalWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emitHistory("w16h1-invalid-1", 1_000L)
            session.emitHistory("w16h1-invalid-2", 2_000L)
            session.complete()
            assertTrue("invalid report must never reach History observer",
                observed.filterIsInstance<CanonicalWearableWriteEvent.History>().isEmpty())
            val failure = forwarded.single {
                it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC
            } as WearableEvent.Failed
            assertEquals(WearableFailureKind.STORAGE, failure.failure.kind)
            assertEquals("canonical_history_result_invalid", failure.failure.safeMessage)
            assertTrue(forwarded.none {
                it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC
            })
            val diag = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, diag.counts["history_invalid_report"])
            assertEquals(0, diag.counts["history_uncommitted_records"] ?: 0)
            assertEquals(0, diag.counts["history_committed"] ?: 0)
            assertEquals(2, diag.counts["history_pending_discarded_records"])
            assertEquals(1, diag.counts["history_pending_discarded_batches"])
            assertEquals("history_invalid_report", diag.lastErrorCode)
            assertEquals("InvalidReportPartition", diag.lastErrorType)
            assertTrue(WearableCanonicalDiagnostics.summary(context)!!.contains("History ungültiger Report=1"))
            canonical.close()
            recorder.close()
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    // Matrix Q: live-write contract separates confirmed record failures, technical failures and uncertainty.
    @Test fun liveWriteContractSeparatesRecordFailuresTechnicalFailuresAndUncertainty() {
        val context = isolated("matrix-live")
        val closes = AtomicInteger(0)
        try {
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { db ->
                closes.incrementAndGet(); db.close()
            })
            val first = record("live-1")
            assertTrue(store.appendOne(first) is CanonicalObservationWriteOutcome.Inserted)
            assertTrue(store.appendOne(first.copy()) is CanonicalObservationWriteOutcome.IdenticalDuplicate)
            val conflict = store.appendOne(first.copy(value = 80.0))
            assertTrue(conflict is CanonicalObservationWriteOutcome.IdentityConflict)
            assertEquals(setOf(CanonicalConflictField.VALUE),
                (conflict as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
            assertTrue(store.appendOne(record("live-invalid").copy(deviceId = " ")) is CanonicalObservationWriteOutcome.Invalid)
            assertEquals(1L, observationCount(context))

            installProvenanceInsertFailure(context, "live-prov-boom")
            installProvenanceInsertFailure(context, "live-prov-roll-boom")
            val recordFailure = store.appendOne(
                record("live-prov-boom", 2_000L).copy(provenance = provenance(GenericObservationSourceKind.LIVE)),
            ) as CanonicalObservationWriteOutcome.StorageFailure
            assertEquals(0, recordFailure.index)
            assertEquals("insert_provenance", recordFailure.operation)
            assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, recordFailure.category)
            assertEquals("live-prov-boom", recordFailure.record?.sampleId)
            assertEquals("failed provenance insert must roll back its observation row", 1L, observationCount(context))
            assertEquals(0L, provenanceCount(context))

            // Inject the uncertain rollback before the simulated commit exception (whose leaked uncommitted handle
            // must not be followed by further schema/write helpers in this fixture).
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = { db ->
                db.endTransaction()
                throw SQLiteException("synthetic live rollback failure")
            }
            try {
                val uncertain = store.appendOne(
                    record("live-prov-roll-boom", 4_000L).copy(provenance = provenance(GenericObservationSourceKind.LIVE)),
                ) as CanonicalObservationWriteOutcome.PersistenceUncertain
                assertEquals(0, uncertain.index)
                assertEquals("rollback_failure", uncertain.reason)
                assertEquals("insert_provenance", uncertain.causeOperation)
                assertEquals("live-prov-roll-boom", uncertain.record?.sampleId)
                assertEquals("failed rollback must not become confirmed loss", 1L, observationCount(context))
                assertEquals(1, closes.get())
            } finally {
                DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null
            }

            DatabaseCanonicalObservationStore.endTransactionForTest = { throw SQLiteException("synthetic live commit failure") }
            try {
                val technical = store.appendOne(
                    record("live-commit-boom", 3_000L).copy(provenance = provenance(GenericObservationSourceKind.LIVE)),
                ) as CanonicalObservationWriteOutcome.StorageFailure
                assertEquals("commit", technical.operation)
                assertEquals(CanonicalWriteFailureCategory.TRANSACTION, technical.category)
                assertNull(technical.record)
                assertNull(technical.index)
                assertEquals("failed COMMIT must not persist the live record", 1L, observationCount(context))
                assertEquals(2, closes.get())
            } finally {
                DatabaseCanonicalObservationStore.endTransactionForTest = null
            }
            store.close()
        } finally {
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null
            context.cleanup()
        }
    }

    @Test fun appendOneRollbackAndHelperCloseFailuresRemainUncertainAndObservable() {
        val context = isolated("w3-append-one-rollback-helper-close")
        val helperCloseCalls = AtomicInteger(0)
        try {
            installProvenanceInsertFailure(context, "w3-append-one-rollback")
            val rollbackStore = DatabaseCanonicalObservationStore(context)
            injectRollbackFailureAfterActualRollback()
            val rollback = rollbackStore.appendOne(
                record("w3-append-one-rollback", 10_000L)
                    .copy(provenance = provenance(GenericObservationSourceKind.LIVE)),
            ) as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals(0, rollback.index)
            assertEquals("w3-append-one-rollback", rollback.record?.sampleId)
            assertEquals("rollback_failure", rollback.reason)
            assertEquals("insert_provenance", rollback.causeOperation)
            assertEquals(0L, observationCount(context))
            WearableCanonicalDiagnostics.recordLiveOutcome(context, rollback)
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["live_persistence_uncertain"])
            rollbackStore.close()
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null

            installDeferredCommitFailure(context)
            val helperCloseFailure = IllegalStateException("synthetic appendOne helper-close failure")
            val closeStore = DatabaseCanonicalObservationStore(context, helperCloser = { db ->
                helperCloseCalls.incrementAndGet()
                db.close()
                throw helperCloseFailure
            })
            val closeOutcome = closeStore.appendOne(
                record("w3-append-one-helper-close", 11_000L)
                    .copy(provenance = provenance(GenericObservationSourceKind.LIVE)),
            ) as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals(0, closeOutcome.index)
            assertEquals("w3-append-one-helper-close", closeOutcome.record?.sampleId)
            assertEquals("helper_close_failure", closeOutcome.reason)
            assertEquals("commit", closeOutcome.causeOperation)
            assertEquals(1, helperCloseCalls.get())
            assertEquals(0L, observationCount(context))
            WearableCanonicalDiagnostics.recordLiveOutcome(context, closeOutcome)
            assertEquals(2, WearableCanonicalDiagnostics.read(context).counts["live_persistence_uncertain"])
            try {
                closeStore.close()
            } catch (_: Throwable) {
                // The injected helper-close failure is already the outcome under test.
            }
        } finally {
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            DatabaseCanonicalObservationStore.rollbackEndTransactionForTest = null
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }
}
