package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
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

    private fun installObservationInsertFailure(context: Context, sampleId: String) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER w16h1_fail_observation BEFORE INSERT ON observations
                   WHEN NEW.sample_id = '$sampleId'
                   BEGIN SELECT RAISE(ABORT, 'synthetic observation insert failure'); END"""
            )
        }
    }

    private fun installProvenanceInsertFailure(context: Context, sampleId: String) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER w16h1_fail_provenance BEFORE INSERT ON generic_observation_provenance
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
}
