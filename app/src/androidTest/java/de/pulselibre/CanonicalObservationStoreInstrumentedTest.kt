package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SQLite integration matrix for the separated canonical write contracts (Owner approval S1 C+B):
 * identity conflicts are reported and roll back atomically, exact duplicates stay idempotent, and no rolled-back
 * insert is ever confirmed as persisted.
 */
@RunWith(AndroidJUnit4::class)
class CanonicalObservationStoreInstrumentedTest {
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

    private fun withStore(block: (Context, DatabaseCanonicalObservationStore) -> Unit) {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "canonical-store-").toFile()
        val context = IsolatedContext(base, root)
        val store = DatabaseCanonicalObservationStore(context)
        try {
            block(context, store)
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            try { store.close() } catch (_: Throwable) {}
            root.deleteRecursively()
        }
    }

    @After fun clearCommitHook() {
        DatabaseCanonicalObservationStore.beforeCommitForTest = null
        DatabaseCanonicalObservationStore.endTransactionForTest = null
    }

    private fun rec(
        device: String = "virtual-synthetic-alpha",
        metric: String = "heart_rate",
        at: Long = 1_000L,
        value: Double = 72.0,
        unit: String = "bpm",
        sample: String = "sample-1",
        received: Long? = 1_500L,
    ) = CanonicalObservationRecord(device, metric, at, value, unit, sample, received)

    private fun rows(context: Context): List<String> =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery(
                """SELECT device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms
                   FROM observations ORDER BY device_id, metric, measured_at_ms, sample_id""", null
            ).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add("${c.getString(0)}|${c.getString(1)}|${c.getLong(2)}|${c.getDouble(3)}|" +
                            "${c.getString(4)}|${c.getString(5)}|${if (c.isNull(6)) "null" else c.getLong(6)}")
                    }
                }
            }
        }

    private fun count(context: Context): Int =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                it.moveToFirst(); it.getInt(0)
            }
        }

    @Test fun atomicHistoryImportPersistsTypedInsertsAndIdenticalDuplicates() = withStore { context, store ->
        val first = rec(sample = "s-1")
        val repeatedInBatch = first.copy()
        val report = store.appendAtomic(listOf(first, repeatedInBatch, rec(sample = "s-2", value = 73.0)))
        assertTrue(report.committed)
        assertFalse(report.cancelled)
        assertEquals(2, report.persistedCount)
        assertEquals(2, report.insertedCount)
        assertEquals(1, report.identicalDuplicateCount)
        assertEquals(0, report.conflictCount + report.invalidCount + report.storageFailureCount)
        assertTrue(report.outcomes[0] is CanonicalObservationWriteOutcome.Inserted)
        assertTrue(report.outcomes[1] is CanonicalObservationWriteOutcome.IdenticalDuplicate)
        assertEquals(2, count(context))

        val reimport = store.appendAtomic(listOf(first, repeatedInBatch))
        assertTrue(reimport.committed)
        assertEquals(0, reimport.persistedCount)
        assertEquals(0, reimport.insertedCount)
        assertEquals(2, reimport.identicalDuplicateCount)
        assertEquals(2, count(context))
    }

    @Test fun identityConflictsAgainstExistingAndWithinImportRollBackWholeHistoryImport() = withStore { context, store ->
        assertEquals(1, store.appendAtomic(listOf(rec(sample = "existing"))).persistedCount)
        val existingRows = rows(context)
        val conflict = store.appendAtomic(listOf(
            rec(sample = "new-before", at = 2_000L),
            rec(sample = "existing", value = 73.0),
            rec(sample = "new-after", at = 3_000L),
        ))
        assertFalse(conflict.committed)
        assertEquals(0, conflict.persistedCount)
        assertEquals(0, conflict.insertedCount)
        assertEquals(1, conflict.conflictCount)
        assertEquals(2, conflict.rolledBackCount)
        assertTrue(conflict.outcomes.none { it is CanonicalObservationWriteOutcome.Inserted })
        assertEquals("failed history import must leave no partial rows", existingRows, rows(context))

        val first = rec(sample = "in-import", value = 60.0, unit = "bpm")
        val batchConflict = store.appendAtomic(listOf(first, first.copy(), first.copy(value = 61.0)))
        assertFalse(batchConflict.committed)
        assertEquals(0, batchConflict.persistedCount)
        assertEquals(0, batchConflict.insertedCount)
        assertEquals(1, batchConflict.conflictCount)
        assertEquals("contradictory records within one import must not persist the first record",
            existingRows, rows(context))

        val unitConflict = store.appendAtomic(listOf(rec(sample = "existing", unit = "count")))
        assertFalse(unitConflict.committed)
        assertEquals(setOf(CanonicalConflictField.UNIT),
            (unitConflict.outcomes.single() as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        val receivedConflict = store.appendAtomic(listOf(rec(sample = "existing", received = 1_600L)))
        assertFalse(receivedConflict.committed)
        assertEquals(setOf(CanonicalConflictField.RECEIVED_AT),
            (receivedConflict.outcomes.single() as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        assertEquals(existingRows, rows(context))
    }

    @Test fun missingSampleIdUsesExistingBlankKeyIdentityWithoutNewRules() = withStore { context, store ->
        val first = rec(sample = "", value = 10.0, unit = "count")
        val report = store.appendAtomic(listOf(first))
        assertTrue(report.committed)
        assertEquals(1, report.persistedCount)
        val conflict = store.appendAtomic(listOf(rec(sample = "", value = 11.0, unit = "count")))
        assertFalse(conflict.committed)
        assertEquals(1, conflict.conflictCount)
        assertEquals("blank sample id is not silently overwritten", listOf(
            "virtual-synthetic-alpha|heart_rate|1000|10.0|count||1500"
        ), rows(context))
        val duplicate = store.appendAtomic(listOf(first.copy()))
        assertTrue(duplicate.committed && duplicate.persistedCount == 0 && duplicate.identicalDuplicateCount == 1)
        val separate = store.appendAtomic(listOf(rec(sample = "other-sample", value = 12.0, unit = "count")))
        assertTrue(separate.committed)
        assertEquals(2, count(context))
    }

    @Test fun simultaneousDevicesMetricsAndTimestampsRemainDistinctPrimaryKeys() = withStore { context, store ->
        val batch = listOf(
            rec(device = "virtual-synthetic-alpha", metric = "heart_rate", sample = "", value = 70.0, unit = "bpm"),
            rec(device = "virtual-synthetic-beta", metric = "heart_rate", sample = "", value = 80.0, unit = "bpm"),
            rec(device = "virtual-synthetic-alpha", metric = "steps", sample = "", value = 120.0, unit = "count"),
            rec(device = "virtual-synthetic-alpha", metric = "heart_rate", at = 2_000L, sample = "", value = 71.0),
        )
        val report = store.appendAtomic(batch)
        assertTrue(report.committed)
        assertEquals(4, report.persistedCount)
        assertEquals(4, count(context))
        val repeated = store.appendAtomic(batch)
        assertTrue(repeated.committed)
        assertEquals(0, repeated.persistedCount)
        assertEquals(4, repeated.identicalDuplicateCount)
        assertEquals(4, count(context))
    }

    @Test fun invalidRecordsReturnTypedOutcomeBeforeOpeningHelperOrWriting() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "canonical-invalid-").toFile()
        var opened = 0
        try {
            val context = IsolatedContext(base, root)
            val store = DatabaseCanonicalObservationStore(context) { ctx ->
                opened++
                CirqaDatabase(ctx)
            }
            val invalid = listOf(
                rec(device = " "),
                rec(metric = "\t"),
                rec(unit = " "),
                rec(at = -1L),
                rec(value = Double.NaN),
                rec(value = Double.POSITIVE_INFINITY),
                rec(received = -1L),
            )
            invalid.forEach { record ->
                val one = store.appendOne(record)
                assertTrue("invalid single write must be typed: $one", one is CanonicalObservationWriteOutcome.Invalid)
                val batch = store.appendAtomic(listOf(record))
                assertFalse(batch.committed)
                assertEquals(0, batch.persistedCount)
                assertEquals(1, batch.invalidCount)
                assertEquals(0, batch.insertedCount)
            }
            val mixed = store.appendAtomic(listOf(rec(), rec(at = -5L)))
            assertFalse(mixed.committed)
            assertEquals(0, mixed.persistedCount)
            assertEquals(0, mixed.insertedCount)
            assertEquals(1, mixed.invalidCount)
            assertEquals(1, mixed.rolledBackCount)
            assertEquals("validation happens before helper open", 0, opened)
            assertEquals(0, count(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sqliteFailureRollsBackWholeBatchAndClosesStatementForNextCall() = withStore { context, store ->
        assertEquals(1, store.appendAtomic(listOf(rec(sample = "existing"))).persistedCount)
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER canonical_fail_trigger BEFORE INSERT ON observations
                   WHEN NEW.sample_id = 'boom' BEGIN SELECT RAISE(ABORT, 'synthetic canonical failure'); END"""
            )
        }
        val failed = store.appendAtomic(listOf(
            rec(sample = "before-failure", at = 2_000L),
            rec(sample = "boom", at = 3_000L),
            rec(sample = "after-failure", at = 4_000L),
        ))
        assertFalse(failed.committed)
        assertEquals(0, failed.persistedCount)
        assertEquals(0, failed.insertedCount)
        assertTrue(failed.storageFailureCount >= 1)
        assertTrue(failed.rolledBackCount >= 1)
        assertTrue(failed.outcomes.none { it is CanonicalObservationWriteOutcome.Inserted })
        assertEquals("rolled back batch must not leave any new row", 1, count(context))
        assertNull(rows(context).firstOrNull { it.contains("before-failure") || it.contains("after-failure") })

        CirqaDatabase(context).use { db -> db.writableDatabase.execSQL("DROP TRIGGER canonical_fail_trigger") }
        val retry = store.appendAtomic(listOf(rec(sample = "after-failure", at = 4_000L)))
        assertTrue(retry.committed)
        assertEquals(1, retry.persistedCount)
        assertTrue(rows(context).any { it.contains("after-failure") })
        assertEquals(2, count(context))
    }

    @Test fun commitFailureRollsBackAllInsertsAndNeverConfirmsPersistence() = withStore { context, store ->
        DatabaseCanonicalObservationStore.beforeCommitForTest = {
            throw SQLiteException("synthetic commit failure")
        }
        val failed = store.appendAtomic(listOf(rec(sample = "a", at = 1_000L), rec(sample = "b", at = 2_000L)))
        assertFalse(failed.committed)
        assertEquals(0, failed.persistedCount)
        assertEquals(0, failed.insertedCount)
        assertTrue(failed.storageFailureCount >= 1)
        assertEquals(2, failed.rolledBackCount)
        assertTrue("rolled-back inserts must not be reported as Inserted",
            failed.outcomes.none { it is CanonicalObservationWriteOutcome.Inserted })
        assertEquals("commit failure must roll back every insert", 0, count(context))

        DatabaseCanonicalObservationStore.beforeCommitForTest = null
        val retry = store.appendAtomic(listOf(rec(sample = "a", at = 1_000L), rec(sample = "b", at = 2_000L)))
        assertTrue(retry.committed)
        assertEquals(2, retry.persistedCount)
        assertEquals(2, count(context))
    }

    @Test fun cancellationDuringHistoryImportRollsBackAndImmediateCancellationDoesNotOpenStore() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "canonical-cancel-").toFile()
        var opened = 0
        try {
            val context = IsolatedContext(base, root)
            val store = DatabaseCanonicalObservationStore(context) { ctx ->
                opened++
                CirqaDatabase(ctx)
            }
            val immediate = store.appendAtomic(listOf(rec(sample = "a"), rec(sample = "b"))) { true }
            assertFalse(immediate.committed)
            assertTrue(immediate.cancelled)
            assertEquals(0, immediate.persistedCount)
            assertEquals(0, immediate.insertedCount)
            assertEquals(2, immediate.rolledBackCount)
            assertTrue(immediate.outcomes.none { it is CanonicalObservationWriteOutcome.Inserted })
            assertEquals("immediate cancellation must not open helper", 0, opened)
            assertEquals(0, count(context))

            var checks = 0
            val batch = listOf(
                rec(sample = "a", at = 1_000L),
                rec(sample = "b", at = 2_000L),
                rec(sample = "c", at = 3_000L),
            )
            val cancelled = store.appendAtomic(batch) {
                checks++
                // checks: 1 before helper, 2 after classification, 3 before first insert, 4 before second insert
                checks >= 4
            }
            assertFalse(cancelled.committed)
            assertTrue(cancelled.cancelled)
            assertEquals(0, cancelled.persistedCount)
            assertEquals(0, cancelled.insertedCount)
            assertEquals(3, cancelled.rolledBackCount)
            assertTrue(cancelled.outcomes.none { it is CanonicalObservationWriteOutcome.Inserted })
            assertEquals("cancellation after first insert must roll back it too", 0, count(context))

            val retry = store.appendAtomic(batch)
            assertTrue(retry.committed)
            assertEquals(3, retry.persistedCount)
            assertEquals(3, count(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun liveSingleWriteIsAutocommitWithTypedDuplicateAndConflictResults() = withStore { context, store ->
        val first = rec(sample = "live-1")
        val inserted = store.appendOne(first)
        assertTrue(inserted is CanonicalObservationWriteOutcome.Inserted)
        assertEquals(1, count(context))

        val duplicate = store.appendOne(first.copy())
        assertTrue(duplicate is CanonicalObservationWriteOutcome.IdenticalDuplicate)
        assertEquals(1, count(context))

        val valueConflict = store.appendOne(first.copy(value = 73.0))
        assertTrue(valueConflict is CanonicalObservationWriteOutcome.IdentityConflict)
        assertEquals(setOf(CanonicalConflictField.VALUE),
            (valueConflict as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        assertEquals(listOf("virtual-synthetic-alpha|heart_rate|1000|72.0|bpm|live-1|1500"), rows(context))

        val invalid = store.appendOne(rec(device = " "))
        assertTrue(invalid is CanonicalObservationWriteOutcome.Invalid)
        assertEquals(1, count(context))
    }

    @Test fun parallelReaderSeesPreviousSnapshotUntilAtomicHistoryCommitThenAllRows() = withStore { context, store ->
        assertEquals(1, store.appendAtomic(listOf(rec(sample = "existing"))).persistedCount)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        DatabaseCanonicalObservationStore.beforeCommitForTest = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "timed out holding atomic history transaction" }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val batch = listOf(rec(sample = "parallel-a", at = 2_000L), rec(sample = "parallel-b", at = 3_000L))
            val future = executor.submit<CanonicalObservationWriteReport> { store.appendAtomic(batch) }
            assertTrue("writer must be paused before commit", entered.await(5, TimeUnit.SECONDS))
            val during = CirqaDatabase(context).use { db ->
                db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                    it.moveToFirst(); it.getInt(0)
                }
            }
            assertEquals("parallel reader must not see uncommitted history rows", 1, during)
            release.countDown()
            val report = future.get(5, TimeUnit.SECONDS)
            assertTrue(report.committed)
            assertEquals(2, report.persistedCount)
            assertEquals(3, count(context))
        } finally {
            release.countDown()
            executor.shutdownNow()
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
        }
    }

    private fun provenance(
        source: GenericObservationSourceKind = GenericObservationSourceKind.HISTORY,
        vendor: String = "acme-test",
        decoder: String = "decoder-9",
    ) = GenericObservationProvenance(
        vendor = vendor,
        protocol = "acme-protocol",
        decoderVersion = decoder,
        sourceKind = source,
        qualityCode = "UNATTESTED",
        timeBasis = "DEVICE_CLOCK",
        schemaVersion = 1,
    )

    private fun provenanceRows(context: Context): List<String> =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery(
                """SELECT device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                          source_kind, quality_code, time_basis, schema_version
                   FROM generic_observation_provenance ORDER BY sample_id""", null
            ).use { c -> buildList {
                while (c.moveToNext()) add((0..10).joinToString("|") {
                    when { c.isNull(it) -> "null"; it in setOf(2, 10) -> c.getLong(it).toString(); else -> c.getString(it) }
                })
            } }
        }

    @Test fun atomicHistoryImportStoresProvenanceWithObservationAndRejectsProvenanceConflicts() = withStore { context, store ->
        val withProv = rec(sample = "prov-1", value = 77.0).copy(provenance = provenance())
        val withoutProv = rec(sample = "plain-1", at = 2_000L, value = 78.0)
        val first = store.appendAtomic(listOf(withProv, withoutProv))
        assertTrue(first.committed)
        assertEquals(2, first.persistedCount)
        assertEquals(listOf(
            "virtual-synthetic-alpha|heart_rate|1000|prov-1|acme-test|acme-protocol|decoder-9|HISTORY|UNATTESTED|DEVICE_CLOCK|1"
        ), provenanceRows(context))

        val duplicate = store.appendAtomic(listOf(withProv.copy()))
        assertTrue(duplicate.committed)
        assertEquals(0, duplicate.persistedCount)
        assertEquals(1, duplicate.identicalDuplicateCount)
        assertEquals(1, provenanceRows(context).size)

        val changedProvenance = withProv.copy(provenance = provenance(decoder = "decoder-10"))
        val conflict = store.appendAtomic(listOf(changedProvenance))
        assertFalse(conflict.committed)
        assertEquals(0, conflict.persistedCount)
        assertEquals(0, conflict.insertedCount)
        assertEquals(1, conflict.conflictCount)
        assertEquals(setOf(CanonicalConflictField.PROVENANCE),
            (conflict.outcomes.single() as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        assertEquals("provenance conflict must not overwrite stored provenance", 1, provenanceRows(context).size)

        val missingProvenance = store.appendAtomic(listOf(withProv.copy(provenance = null)))
        assertFalse(missingProvenance.committed)
        assertEquals(1, missingProvenance.conflictCount)
        val noBackfill = store.appendAtomic(listOf(withoutProv.copy(provenance = provenance())))
        assertFalse(noBackfill.committed)
        assertEquals(1, noBackfill.conflictCount)
        assertTrue(noBackfill.outcomes.none { it is CanonicalObservationWriteOutcome.Inserted })
        assertEquals("existing unprovenanced row is not silently enriched", 1, provenanceRows(context).size)
    }

    @Test fun provenanceStorageFailureRollsBackObservationAndProvenanceTogether() = withStore { context, store ->
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER fail_generic_provenance BEFORE INSERT ON generic_observation_provenance
                   WHEN NEW.sample_id = 'prov-boom' BEGIN SELECT RAISE(ABORT, 'synthetic provenance failure'); END"""
            )
        }
        val good = rec(sample = "prov-good", at = 1_000L).copy(provenance = provenance())
        val boom = rec(sample = "prov-boom", at = 2_000L).copy(provenance = provenance(source = GenericObservationSourceKind.LIVE))
        val report = store.appendAtomic(listOf(good, boom))
        assertFalse(report.committed)
        assertEquals(0, report.persistedCount)
        assertEquals(0, report.insertedCount)
        assertTrue(report.storageFailureCount >= 1)
        assertTrue(report.rolledBackCount >= 1)
        assertEquals("observation insert must roll back when provenance insert fails", 0, count(context))
        assertEquals("no partial/orphan provenance row", 0, provenanceRows(context).size)

        CirqaDatabase(context).use { db -> db.writableDatabase.execSQL("DROP TRIGGER fail_generic_provenance") }
        val retry = store.appendAtomic(listOf(good, boom))
        assertTrue(retry.committed)
        assertEquals(2, retry.persistedCount)
        assertEquals(2, count(context))
        assertEquals(2, provenanceRows(context).size)
    }

    @Test fun liveSingleWritePersistsProvenanceAndRejectsProvenanceChange() = withStore { context, store ->
        val first = rec(sample = "live-prov", value = 81.0).copy(provenance = provenance(GenericObservationSourceKind.LIVE))
        assertTrue(store.appendOne(first) is CanonicalObservationWriteOutcome.Inserted)
        assertEquals(1, count(context))
        assertEquals(1, provenanceRows(context).size)
        assertTrue(store.appendOne(first.copy()) is CanonicalObservationWriteOutcome.IdenticalDuplicate)
        val conflict = store.appendOne(first.copy(provenance = provenance(GenericObservationSourceKind.LIVE, vendor = "other")))
        assertTrue(conflict is CanonicalObservationWriteOutcome.IdentityConflict)
        assertEquals(setOf(CanonicalConflictField.PROVENANCE),
            (conflict as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        assertEquals(1, provenanceRows(context).size)
        assertEquals(1, count(context))
    }

    /** Creates a real SQLite COMMIT failure: the trigger's child row violates a DEFERRABLE FK only at COMMIT. */
    private fun createDeferredCommitFailureTrigger(context: Context) {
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
    }

    @Test fun actualSqliteCommitFailureIsAttributedToCommitAndRollsBackWholeAtomicImport() = withStore { context, store ->
        createDeferredCommitFailureTrigger(context)
        val report = store.appendAtomic(listOf(
            rec(sample = "commit-a", at = 1_000L),
            rec(sample = "commit-b", at = 2_000L),
        ))
        val failures = report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>()
        println("L3_ACTUAL_COMMIT_FAILURE_ATOMIC committed=${report.committed} persisted=${report.persistedCount} outcomes=${report.outcomes}")
        assertFalse("failed COMMIT must not report committed", report.committed)
        assertEquals(0, report.persistedCount)
        assertEquals(0, report.insertedCount)
        assertEquals("no rows may survive a failed COMMIT", 0, count(context))
        assertEquals("actual COMMIT failure must be attributed to operation=commit",
            listOf("commit"), failures.map { it.operation })
        assertEquals("COMMIT failure must not blame an index", listOf<Int?>(null), failures.map { it.index })
    }

    @Test fun actualSqliteCommitFailureInLiveWriteWithProvenanceIsNeverDuplicateOrInserted() = withStore { context, store ->
        createDeferredCommitFailureTrigger(context)
        val record = rec(sample = "live-commit", at = 1_000L)
            .copy(provenance = provenance(GenericObservationSourceKind.LIVE))
        val outcome = store.appendOne(record)
        println("L3_ACTUAL_COMMIT_FAILURE_LIVE outcome=$outcome persistedRows=${count(context)}")
        assertEquals("failed COMMIT must not persist rows", 0, count(context))
        assertTrue("failed COMMIT must be reported as StorageFailure, was $outcome",
            outcome is CanonicalObservationWriteOutcome.StorageFailure)
        assertEquals("live COMMIT failure must be attributed to operation=commit",
            "commit", (outcome as CanonicalObservationWriteOutcome.StorageFailure).operation)
    }

    @Test fun ambiguousCommitStateIsReportedUncertainWithoutInventedRollback() = withStore { context, store ->
        DatabaseCanonicalObservationStore.endTransactionForTest = { db ->
            db.endTransaction() // actual commit succeeds
            throw SQLiteException("synthetic exception after actual commit")
        }
        val report = store.appendAtomic(listOf(rec(sample = "ambiguous-1"), rec(sample = "ambiguous-2", at = 2_000L)))
        DatabaseCanonicalObservationStore.endTransactionForTest = null
        assertFalse("ambiguous commit must not be confirmed as committed", report.committed)
        assertEquals(0, report.persistedCount)
        assertEquals(0, report.insertedCount)
        assertEquals("no invented RolledBack confirmation", 0, report.rolledBackCount)
        assertEquals(2, report.persistenceUncertainCount)
        assertEquals(listOf("commit"), report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().map { it.operation })
        assertEquals(2, count(context)) // state is truly uncertain, not hidden by fabricated rollback
    }

    private fun fitObservation(id: String, at: Long, value: Double, sha: String, ordinal: Int) =
        FitHistoricalObservations.Observation(
            metric = FitHistoricalObservations.Metric.HEART_RATE,
            timestampEpochMillis = at,
            value = value,
            unit = FitHistoricalObservations.Metric.HEART_RATE.unit,
            sourceFileSha256 = sha,
            recordOrdinal = ordinal,
            globalMessageNumber = 20,
            fieldNumber = 3,
            quality = FitHistoricalObservations.Quality.PROFILE_VALID,
            idempotencyKey = id,
            duplicateFingerprint = "fingerprint-$id",
            timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
        )

    @Test fun fitHistoryTypedReadMustNotIncludeGenericObservations() = withStore { context, _ ->
        val sha = "e".repeat(64)
        CirqaDatabase(context).use { db ->
            db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 128,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = 10_000,
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = listOf(fitObservation("l3-fit-a", 1_000L, 70.0, sha, 1)),
                deviceKey = "fit-device",
            )
        }
        val generic = CanonicalObservationRecord(
            "fit-device", "heart_rate", 1_500L, 99.0, "bpm", "generic-in-window", 1_600L,
            provenance(GenericObservationSourceKind.HISTORY),
        )
        assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(generic)) }.committed)
        val typed = FitHistoryReader(DatabaseFitHistoryReadPort(context))
            .readTyped(Instant.ofEpochMilli(1_000L), Instant.ofEpochMilli(3_000L))
        println("L3_FIT_TYPED sampleIds=${typed.observations.map { it.sampleId }} sources=${typed.observations.map { it.source }}")
        assertEquals("FitHistory.readTyped must contain FIT rows only",
            listOf("l3-fit-a"), typed.observations.map { it.sampleId })
    }


    @Test fun oldSchemaBuildCanReopenNewDatabaseAndRoundTripWithoutOrphans() = withStore { context, store ->
        val sha = "d".repeat(64)
        CirqaDatabase(context).use { db ->
            db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 128,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = 10_000,
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = listOf(fitObservation("l3-old-fit", 1_000L, 70.0, sha, 1)),
                deviceKey = "fit-device",
            )
            // Pre-#1339 schema 12 state: no generic provenance table, one plain observation.
            db.writableDatabase.execSQL("DROP TABLE generic_observation_provenance")
            db.writableDatabase.execSQL(
                """INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES('old-device', 'heart_rate', 2000, 60.0, 'bpm', 'old-plain', 2100)"""
            )
            assertEquals(12, db.writableDatabase.version)
        }
        // Neu: onOpen creates the additive table idempotently, no backfill, version remains 12.
        CirqaDatabase(context).use { db ->
            assertTrue(db.readableDatabase.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
            ).use { it.moveToFirst() })
            assertEquals(12, db.readableDatabase.version)
            assertEquals(0, db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM generic_observation_provenance", null
            ).use { it.moveToFirst(); it.getInt(0) })
        }
        val newRow = rec(sample = "new-prov", at = 3_000L).copy(provenance = provenance(GenericObservationSourceKind.HISTORY))
        assertTrue(store.appendAtomic(listOf(newRow)).committed)
        assertEquals(1, provenanceRows(context).size)
        // Altbuild reopen: same user_version 12, no knowledge of the additive table, FK enabled as in CirqaDatabase.
        val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { oldDb ->
            oldDb.execSQL("PRAGMA foreign_keys=ON")
            assertEquals(12, oldDb.version)
            assertEquals(3, oldDb.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getInt(0) })
            oldDb.execSQL(
                """INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES('old-device', 'steps', 4000, 10.0, 'count', 'old-after-new', 4100)"""
            )
            // Old INSERT OR IGNORE for an existing identity cannot overwrite the new build's row.
            oldDb.execSQL(
                """INSERT OR IGNORE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES('virtual-synthetic-alpha', 'heart_rate', 3000, 999.0, 'bpm', 'new-prov', 3100)"""
            )
            oldDb.rawQuery("PRAGMA foreign_key_check", null).use { c -> assertFalse(c.moveToFirst()) }
        }
        // Neu: the old build did not touch provenance; new row still GENERIC, old rows UNATTRIBUTED.
        val readings = HistoricalObservationRepository(context).read(
            HistoricalObservationQuery(Instant.ofEpochMilli(0L), Instant.ofEpochMilli(5_000L), limit = 100)
        ).observations.associateBy { it.sampleId }
        assertEquals(4, readings.size)
        assertEquals(HistoricalObservationSource.GENERIC, readings.getValue("new-prov").source)
        assertEquals(72.0, readings.getValue("new-prov").value, 0.0)
        assertEquals(provenance(GenericObservationSourceKind.HISTORY), readings.getValue("new-prov").genericProvenance)
        assertEquals(HistoricalObservationSource.UNATTRIBUTED, readings.getValue("old-plain").source)
        assertEquals(HistoricalObservationSource.UNATTRIBUTED, readings.getValue("old-after-new").source)
        assertEquals(HistoricalObservationSource.FIT, readings.getValue("l3-old-fit").source)
        // Old build reset/restore deletes main.observations; FK cascade must remove provenance and leave no orphan.
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { oldDb ->
            oldDb.execSQL("PRAGMA foreign_keys=ON")
            oldDb.execSQL("DELETE FROM observations")
            oldDb.execSQL(
                """INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES('old-device', 'heart_rate', 2000, 60.0, 'bpm', 'old-restored', 2100)"""
            )
            oldDb.rawQuery("PRAGMA foreign_key_check", null).use { c -> assertFalse(c.moveToFirst()) }
        }
        CirqaDatabase(context).use { db ->
            assertEquals("no orphan provenance after old build delete/restore", 0,
                db.readableDatabase.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null)
                    .use { it.moveToFirst(); it.getInt(0) })
            assertTrue("no FK violations after old build round trip",
                db.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() })
        }
        // Neu: writing provenance works again after the old build round trip.
        val again = rec(sample = "new-after-old", at = 5_000L)
            .copy(provenance = provenance(GenericObservationSourceKind.HISTORY))
        assertTrue(store.appendAtomic(listOf(again)).committed)
        assertEquals(1, provenanceRows(context).size)
    }

    @Test fun incompatibleGenericProvenanceSchemaShouldNotBeSilentlyAccepted() = withStore { context, _ ->
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.writableDatabase.execSQL("DROP TABLE generic_observation_provenance")
            db.writableDatabase.execSQL(
                """CREATE TABLE generic_observation_provenance (
                   device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
                   sample_id TEXT NOT NULL DEFAULT '', vendor TEXT, protocol TEXT NOT NULL,
                   decoder_version TEXT, source_kind TEXT NOT NULL, quality_code TEXT, time_basis TEXT,
                   schema_version INTEGER NOT NULL)"""
            )
        }
        val failure = runCatching { CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() } }.exceptionOrNull()
        assertTrue("incompatible generic provenance table must fail closed, was $failure",
            failure is IllegalArgumentException && failure.message!!.contains("incompatible schema"))
        val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.rawQuery("PRAGMA foreign_key_list(generic_observation_provenance)", null).use {
                assertEquals("incompatible table must not be silently accepted or auto-repaired", 0, it.count)
            }
            raw.rawQuery("PRAGMA table_info(generic_observation_provenance)", null).use { info ->
                val columns = buildList { while (info.moveToNext()) add(info.getString(1)) }
                assertEquals(11, columns.size)
            }
        }
    }

    private fun withRawDatabaseSchema(context: Context, ddl: String) {
        val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.execSQL("PRAGMA foreign_keys=OFF")
            raw.execSQL("DROP TABLE generic_observation_provenance")
            raw.execSQL(ddl)
        }
    }

    @Test fun incompatibleSchemaVariantsMissingIndexOrWrongChecksAreRejectedWithoutRepair() = withStore { context, _ ->
        CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
        val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP INDEX generic_provenance_by_vendor_protocol")
        }
        val missingIndex = runCatching { CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() } }.exceptionOrNull()
        assertTrue("missing index must fail closed, was $missingIndex",
            missingIndex is IllegalArgumentException && missingIndex.message!!.contains("incompatible schema"))
        withRawDatabaseSchema(context,
            """CREATE TABLE generic_observation_provenance (
               device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
               sample_id TEXT NOT NULL DEFAULT '', vendor TEXT, protocol TEXT,
               decoder_version TEXT, source_kind TEXT NOT NULL, quality_code TEXT, time_basis TEXT,
               schema_version INTEGER NOT NULL DEFAULT 1,
               PRIMARY KEY(device_id, metric, measured_at_ms, sample_id),
               FOREIGN KEY(device_id, metric, measured_at_ms, sample_id) REFERENCES observations(device_id, metric, measured_at_ms, sample_id)
            )"""
        )
        val wrongChecks = runCatching { CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() } }.exceptionOrNull()
        assertTrue("missing CHECK/CASCADE must fail closed, was $wrongChecks",
            wrongChecks is IllegalArgumentException && wrongChecks.message!!.contains("incompatible schema"))
    }

    @Test fun parallelHelperOpenAndMissingTableMigrationValidateOnceWithoutSqliteBusyOrDuplicateDdl() = withStore { context, _ ->
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.writableDatabase.execSQL("DROP TABLE generic_observation_provenance")
        }
        val threads = 6
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map {
                executor.submit<Boolean> {
                    start.await(5, TimeUnit.SECONDS)
                    CirqaDatabase(context).use { db ->
                        db.ensureHistoricalStoreCopied()
                        db.readableDatabase.rawQuery(
                            "SELECT COUNT(*) FROM generic_observation_provenance", null
                        ).use { c -> c.moveToFirst() && c.getInt(0) == 0 }
                    }
                }
            }
            start.countDown()
            futures.forEach { assertTrue(it.get(20, TimeUnit.SECONDS)) }
        } finally {
            executor.shutdownNow()
        }
        CirqaDatabase(context).use { db ->
            val dbRaw = db.readableDatabase
            assertEquals(1, dbRaw.rawQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
            ).use { it.moveToFirst(); it.getInt(0) })
            assertEquals(1, dbRaw.rawQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='generic_provenance_by_vendor_protocol'", null
            ).use { it.moveToFirst(); it.getInt(0) })
            val schemaVersion = dbRaw.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) }
            HistoricalObservationRepository(context).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(10_000L), limit = 100)
            )
            assertEquals("normal read path must not execute DDL", schemaVersion,
                dbRaw.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) })
        }
    }

    @Test fun genericProvenanceWithFitOverlappingSampleIdIsRejectedSoAcceptedDataKeepsBackupsRestorable() = withStore { context, store ->
        val fitSha = "f".repeat(64)
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val raw = db.writableDatabase
            raw.execSQL("""INSERT INTO fit_sources
                (source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                VALUES(?, 128, ?, 1000, 'decoder-1', 'profile-1')""", arrayOf(fitSha, "verified_fit/$fitSha.fit"))
            raw.execSQL("""INSERT INTO observations
                (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                VALUES('fit-device', 'heart_rate', 1000, 70.0, 'bpm', 'shared-sample', 1100)""")
            raw.execSQL("""INSERT INTO fit_observation_provenance
                (sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                 global_message_number, field_number, quality, decoder_version)
                VALUES('shared-sample', 'fit-device', 'heart_rate', 1000, ?, 1, 20, 3, 'PROFILE_VALID', 'decoder-1')""",
                arrayOf(fitSha))
        }
        val overlapping = rec(device = "generic-device", at = 2_000L, sample = "shared-sample")
            .copy(provenance = provenance())
        val atomic = store.appendAtomic(listOf(overlapping))
        assertFalse(atomic.committed)
        val invalid = atomic.outcomes.single()
        assertTrue("FIT overlap must be typed Invalid, was $invalid", invalid is CanonicalObservationWriteOutcome.Invalid)
        assertEquals("fit_sample_id_overlap", (invalid as CanonicalObservationWriteOutcome.Invalid).reason)
        assertEquals(0, atomic.insertedCount)
        assertEquals(1, count(context))
        val live = store.appendOne(overlapping)
        assertTrue(live is CanonicalObservationWriteOutcome.Invalid)
        assertEquals("fit_sample_id_overlap", (live as CanonicalObservationWriteOutcome.Invalid).reason)
        assertEquals(1, count(context))

        val accepted = rec(device = "generic-device", at = 3_000L, sample = "generic-sample")
            .copy(provenance = provenance())
        assertTrue(store.appendAtomic(listOf(accepted)).committed)
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        val targetBase = ApplicationProvider.getApplicationContext<Context>()
        val targetRoot = Files.createTempDirectory(targetBase.cacheDir.toPath(), "fit-overlap-target-").toFile()
        val target = IsolatedContext(targetBase, targetRoot)
        try {
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(1L, plan.genericProvenance)
                DatabaseBackup.restore(target, plan)
            }
            val restored = HistoricalObservationRepository(target).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(10_000L), limit = 100)
            ).observations
            assertTrue(restored.any { it.sampleId == "generic-sample" && it.source == HistoricalObservationSource.GENERIC })
        } finally {
            targetRoot.deleteRecursively()
        }
    }
    private class PrefIsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val diskName = "l3_${root.name}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPrefs() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    @Test fun measuresGenericProvenanceBackupRestoreAndRetentionAt10kSyntheticRows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(base.cacheDir.toPath(), "l3-measure-src-").toFile()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "l3-measure-tgt-").toFile()
        val source = PrefIsolatedContext(base, sourceRoot)
        val target = PrefIsolatedContext(base, targetRoot)
        val rowCount = 10_000
        val now = 1_800_000_000_000L
        val oldAt = now - 10L * 86_400_000L
        try {
            CirqaDatabase(source).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                db.beginTransaction()
                try {
                    val obs = db.compileStatement(
                        """INSERT INTO observations
                           (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                           VALUES('measure-device', 'sleep_level', ?, 2.0, 'profile_code', ?, ?)"""
                    )
                    val prov = db.compileStatement(
                        """INSERT INTO generic_observation_provenance
                           (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                            source_kind, quality_code, time_basis, schema_version)
                           VALUES('measure-device', 'sleep_level', ?, ?, 'measure-vendor', 'measure-protocol',
                                   'measure-1', 'HISTORY', 'UNATTESTED', 'SYNTHETIC_CLOCK', 1)"""
                    )
                    for (i in 0 until rowCount) {
                        val at = oldAt + i * 1_000L
                        val sid = "measure-$i"
                        obs.clearBindings()
                        obs.bindLong(1, at); obs.bindString(2, sid); obs.bindLong(3, at + 100)
                        obs.executeInsert()
                        prov.clearBindings()
                        prov.bindLong(1, at); prov.bindString(2, sid)
                        prov.executeInsert()
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            val archive = java.io.ByteArrayOutputStream()
            val t0 = System.nanoTime()
            DatabaseBackup.write(source, archive)
            val backupMs = (System.nanoTime() - t0) / 1_000_000.0
            val t1 = System.nanoTime()
            val plan = DatabaseBackup.prepareRestore(target, java.io.ByteArrayInputStream(archive.toByteArray()))
            val validateMs = (System.nanoTime() - t1) / 1_000_000.0
            assertEquals(rowCount.toLong(), plan.genericProvenance)
            val t2 = System.nanoTime()
            plan.use { DatabaseBackup.restore(target, it) }
            val restoreMs = (System.nanoTime() - t2) / 1_000_000.0
            assertEquals(rowCount, count(target))
            assertEquals(rowCount, provenanceRows(target).size)
            val t3 = System.nanoTime()
            val removed = CirqaDatabase(target).use { database ->
                database.ensureHistoricalStoreCopied()
                SleepPhaseRetention.apply(database.writableDatabase, java.time.ZoneOffset.UTC, now, days = 1)
            }
            val retentionMs = (System.nanoTime() - t3) / 1_000_000.0
            assertEquals(rowCount.toLong(), removed)
            assertEquals(0, count(target))
            assertEquals(0, provenanceRows(target).size)
            println(
                "L3_PROVENANCE_RESTORE_RETENTION_MEASURE count=$rowCount " +
                    "backupMs=${"%.1f".format(java.util.Locale.ROOT, backupMs)} " +
                    "validateMs=${"%.1f".format(java.util.Locale.ROOT, validateMs)} " +
                    "restoreMs=${"%.1f".format(java.util.Locale.ROOT, restoreMs)} " +
                    "retentionMs=${"%.1f".format(java.util.Locale.ROOT, retentionMs)} " +
                    "archiveBytes=${archive.size()} removed=$removed " +
                    "scope=synthetic_sqlite_no_hardware_no_energy"
            )
        } finally {
            source.clearPrefs()
            target.clearPrefs()
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

}
