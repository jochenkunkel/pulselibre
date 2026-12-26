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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16F.3 Q5 (P2-16E-6, P3-16E-8/9): explicit input-record/outcome contract, typed technical failures and
 * diagnostics counting of submitted records only. Synthetic isolated SQLite/preferences only.
 */
@RunWith(AndroidJUnit4::class)
class Wave16f3OutcomeDiagnosticsInstrumentedTest {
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

    private class TogglePrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        @Volatile var allowCommit: Boolean = true
        val commits = AtomicInteger(0)
        override fun edit(): SharedPreferences.Editor = EditorDelegate(delegate.edit()) { inner ->
            if (allowCommit) { commits.incrementAndGet(); inner.commit() } else false
        }
    }

    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val transform: ((String, SharedPreferences) -> SharedPreferences)? = null,
    ) : ContextWrapper(base) {
        private val wrappers = LinkedHashMap<String, SharedPreferences>()
        private val diskNames = LinkedHashSet<String>()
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
            val diskName = "w16f3_q5_${root.name}_$name"
            diskNames += diskName
            val raw = base.getSharedPreferences(diskName, mode)
            val wrapped = transform?.invoke(name, raw) ?: raw
            wrappers[name] = wrapped
            return wrapped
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

    private fun isolated(
        label: String,
        transform: ((String, SharedPreferences) -> SharedPreferences)? = null,
    ): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16f3-q5-$label-").toFile()
        return IsolatedContext(base, root, transform)
    }

    private fun record(sample: String, at: Long = 1_000L, value: Double = 72.0) = CanonicalObservationRecord(
        deviceId = "w16f3-q5-device",
        metric = "heart_rate",
        measuredAtEpochMillis = at,
        value = value,
        unit = "bpm",
        sampleId = sample,
        receivedAtEpochMillis = at + 100L,
    )

    private fun countRows(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun installDeferredCommitFailure(context: Context) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL("CREATE TABLE w16f3_parent(id INTEGER PRIMARY KEY)")
            db.writableDatabase.execSQL(
                """CREATE TABLE w16f3_child(pid INTEGER NOT NULL,
                   FOREIGN KEY(pid) REFERENCES w16f3_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
            )
            db.writableDatabase.execSQL(
                """CREATE TRIGGER w16f3_deferred_failure AFTER INSERT ON observations
                   BEGIN INSERT INTO w16f3_child(pid) VALUES (NEW.measured_at_ms); END"""
            )
        }
    }

    private fun reportOf(context: Context, records: List<CanonicalObservationRecord>): CanonicalObservationWriteReport =
        CanonicalObservationWriteContract.rolledBackReport(
            CanonicalObservationWriteContract.classify(records), "storage_failure", failedOperation = "commit",
        )

    @Test fun helperRetireCombinedCommitFailureCountsTwoInputRecordsNotFourOutcomes() {
        val context = isolated("helper-retire")
        val closeFailure = IllegalStateException("w16f3-helper-close-failure")
        try {
            WearableCanonicalDiagnostics.clear(context)
            installDeferredCommitFailure(context)
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            val report = store.appendAtomic(listOf(
                record("q5-helper-1"), record("q5-helper-2", at = 2_000L),
            ))
            assertEquals(2, report.outcomes.count { it.record != null })
            assertEquals(4, report.outcomes.size)
            assertEquals(2, report.submittedRecordCount)
            assertEquals(2, report.recordOutcomeCount)
            assertEquals(0, report.persistedCount)
            assertEquals(2, report.rolledBackCount)
            assertEquals(0, report.persistenceUncertainCount)
            assertEquals(1, report.transactionFailureCount)
            assertEquals(1, report.helperLifecycleFailureCount)
            assertEquals(2, report.uncommittedRecordCount)
            assertEquals(0, report.unaccountedRecordCount)
            assertTrue(report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().any {
                it.operation == "commit" && it.category == CanonicalWriteFailureCategory.TRANSACTION && it.record == null
            })
            assertTrue(report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().any {
                it.operation == "helper_close_failure" &&
                    it.category == CanonicalWriteFailureCategory.HELPER_LIFECYCLE && it.record == null
            })
            WearableCanonicalDiagnostics.recordHistoryReport(context, report)
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals(2, snapshot.counts["history_uncommitted_records"])
            assertEquals(1, snapshot.counts["history_storage_failure"])
            assertEquals(0, snapshot.counts["history_committed"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun zeroOneTwoAndNInputRecordsAreCountedExplicitlyForDiagnostics() {
        val context = isolated("counts")
        try {
            WearableCanonicalDiagnostics.clear(context)
            WearableCanonicalDiagnostics.recordHistoryReport(
                context, CanonicalObservationWriteReport(emptyList(), committed = false, submittedRecordCount = 0),
            )
            assertEquals(0, WearableCanonicalDiagnostics.read(context).counts["history_uncommitted_records"])
            WearableCanonicalDiagnostics.recordHistoryReport(context, reportOf(context, listOf(record("count-1"))))
            assertEquals(1, WearableCanonicalDiagnostics.read(context).counts["history_uncommitted_records"])
            WearableCanonicalDiagnostics.recordHistoryReport(context, reportOf(context, listOf(
                record("count-2a"), record("count-2b", at = 2_000L),
            )))
            assertEquals(3, WearableCanonicalDiagnostics.read(context).counts["history_uncommitted_records"])
            val n = (0 until 5).map { record("count-5-$it", at = 10_000L + it) }
            WearableCanonicalDiagnostics.recordHistoryReport(context, reportOf(context, n))
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals(8, snapshot.counts["history_uncommitted_records"])
            assertEquals(3, snapshot.counts["history_storage_failure"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun successfulCommitAndIdenticalDuplicatesDoNotIncrementUncommittedCounter() {
        val context = isolated("commit-duplicates")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val store = DatabaseCanonicalObservationStore(context)
            val report = store.appendAtomic(listOf(record("q5-ok-1"), record("q5-ok-2", at = 2_000L)))
            assertTrue(report.committed)
            assertEquals(2, report.submittedRecordCount)
            assertEquals(2, report.persistedCount)
            assertEquals(0, report.uncommittedRecordCount)
            assertEquals(0, report.transactionFailureCount)
            assertEquals(0, report.helperLifecycleFailureCount)
            assertEquals(0, report.unaccountedRecordCount)
            WearableCanonicalDiagnostics.recordHistoryReport(context, report)
            val afterCommit = WearableCanonicalDiagnostics.read(context)
            assertEquals(0, afterCommit.counts["history_uncommitted_records"])
            assertEquals(1, afterCommit.counts["history_committed"])

            val duplicate = store.appendAtomic(listOf(record("q5-ok-1"), record("q5-ok-2", at = 2_000L)))
            assertTrue(duplicate.committed)
            assertEquals(2, duplicate.submittedRecordCount)
            assertEquals(2, duplicate.identicalDuplicateCount)
            assertEquals(0, duplicate.persistedCount)
            assertEquals(0, duplicate.uncommittedRecordCount)
            assertEquals(0, duplicate.unaccountedRecordCount)
            WearableCanonicalDiagnostics.recordHistoryReport(context, duplicate)
            val afterDuplicate = WearableCanonicalDiagnostics.read(context)
            assertEquals(0, afterDuplicate.counts["history_uncommitted_records"])
            assertEquals(1, afterDuplicate.counts["history_identical_duplicate"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun identityConflictInvalidAndCancelledReportsUseExplicitSubmittedRecords() {
        val context = isolated("conflict-invalid-cancel")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val store = DatabaseCanonicalObservationStore(context)
            store.appendAtomic(listOf(record("q5-existing")))
            WearableCanonicalDiagnostics.clear(context)

            val conflict = store.appendAtomic(listOf(
                record("q5-new"), record("q5-existing", value = 73.0),
            ))
            assertFalse(conflict.committed)
            assertEquals(2, conflict.submittedRecordCount)
            assertEquals(2, conflict.recordOutcomeCount)
            assertEquals(0, conflict.persistedCount)
            assertEquals(1, conflict.rolledBackCount)
            assertEquals(1, conflict.conflictCount)
            assertEquals(2, conflict.confirmedNotPersistedCount)
            assertEquals(2, conflict.uncommittedRecordCount)
            assertEquals(0, conflict.unaccountedRecordCount)
            wearableReport(context, conflict, "history_identity_conflict")

            val invalid = store.appendAtomic(listOf(record("q5-invalid").copy(deviceId = " ")))
            assertFalse(invalid.committed)
            assertEquals(1, invalid.submittedRecordCount)
            assertEquals(1, invalid.invalidCount)
            assertEquals(1, invalid.uncommittedRecordCount)
            assertEquals(0, invalid.unaccountedRecordCount)
            wearableReport(context, invalid, "history_invalid")

            val cancelled = store.appendAtomic(listOf(
                record("q5-cancel-1"), record("q5-cancel-2", at = 2_000L),
            )) { true }
            assertTrue(cancelled.cancelled)
            assertEquals(2, cancelled.submittedRecordCount)
            assertEquals(2, cancelled.rolledBackCount)
            assertEquals(0, cancelled.persistedCount)
            assertEquals(2, cancelled.uncommittedRecordCount)
            assertEquals(0, cancelled.unaccountedRecordCount)
            wearableReport(context, cancelled, "history_cancelled")

            assertEquals(5, WearableCanonicalDiagnostics.read(context).counts["history_uncommitted_records"])
            assertEquals(0L, countRows(context, "q5-new"))
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    private fun wearableReport(context: Context, report: CanonicalObservationWriteReport, expectedCode: String) {
        val before = WearableCanonicalDiagnostics.read(context)
        WearableCanonicalDiagnostics.recordHistoryReport(context, report)
        val after = WearableCanonicalDiagnostics.read(context)
        assertEquals("expected diagnostic code $expectedCode", expectedCode, after.lastErrorCode)
        val delta = (after.counts["history_uncommitted_records"] ?: 0) - (before.counts["history_uncommitted_records"] ?: 0)
        assertEquals(report.uncommittedRecordCount, delta)
    }

    @Test fun actualCommitFailureClosedAndOpenFailureKeepTechnicalFailuresSeparate() {
        val context = isolated("transaction-failures")
        val openContext = isolated("open-failure")
        try {
            WearableCanonicalDiagnostics.clear(context)
            installDeferredCommitFailure(context)
            val store = DatabaseCanonicalObservationStore(context)
            val commitFailure = store.appendAtomic(listOf(record("q5-commit-1"), record("q5-commit-2", at = 2_000L)))
            assertFalse(commitFailure.committed)
            assertEquals(2, commitFailure.submittedRecordCount)
            assertEquals(2, commitFailure.outcomes.count { it.record != null })
            assertEquals(3, commitFailure.outcomes.size)
            assertEquals(0, commitFailure.persistedCount)
            assertEquals(2, commitFailure.rolledBackCount)
            assertEquals(2, commitFailure.uncommittedRecordCount)
            assertEquals(1, commitFailure.transactionFailureCount)
            assertEquals(0, commitFailure.helperLifecycleFailureCount)
            assertEquals(0, commitFailure.unaccountedRecordCount)
            wearableReport(context, commitFailure, "history_storage_failure")

            val closedStore = DatabaseCanonicalObservationStore(context)
            closedStore.close()
            val closed = closedStore.appendAtomic(listOf(record("q5-closed-1"), record("q5-closed-2", at = 2_000L)))
            assertFalse(closed.committed)
            assertEquals(2, closed.submittedRecordCount)
            assertEquals(2, closed.outcomes.count { it.record != null })
            assertEquals(2, closed.rolledBackCount)
            assertEquals(0, closed.transactionFailureCount)
            assertEquals(1, closed.helperLifecycleFailureCount)
            assertEquals(CanonicalWriteFailureCategory.HELPER_LIFECYCLE, closed.helperLifecycleFailures.single().category)
            assertEquals(2, closed.uncommittedRecordCount)
            assertEquals(0, closed.unaccountedRecordCount)
            wearableReport(context, closed, "history_storage_failure")

            val failingOpen = DatabaseCanonicalObservationStore(openContext, helperFactory = {
                throw SQLiteException("synthetic open_or_migrate failure")
            })
            val openFailure = failingOpen.appendAtomic(listOf(
                record("q5-open-1"), record("q5-open-2", at = 2_000L),
            ))
            assertFalse(openFailure.committed)
            assertEquals(2, openFailure.submittedRecordCount)
            assertEquals(2, openFailure.outcomes.count { it.record != null })
            assertEquals(0, openFailure.persistedCount)
            assertEquals(1, openFailure.transactionFailureCount)
            assertEquals(0, openFailure.helperLifecycleFailureCount)
            assertEquals("open_or_migrate", openFailure.transactionFailures.single().operation)
            assertEquals(2, openFailure.uncommittedRecordCount)
            assertEquals(0, openFailure.unaccountedRecordCount)
            WearableCanonicalDiagnostics.clear(openContext)
            wearableReport(openContext, openFailure, "history_storage_failure")
            assertEquals(2, WearableCanonicalDiagnostics.read(openContext).counts["history_uncommitted_records"])
            assertEquals(4, WearableCanonicalDiagnostics.read(context).counts["history_uncommitted_records"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            WearableCanonicalDiagnostics.clear(openContext)
            context.cleanup()
            openContext.cleanup()
        }
    }

    @Test fun persistenceUncertainRemainsUncertainWithHelperFailureAndFourOutcomesForTwoRecords() {
        val context = isolated("uncertain-helper")
        val closeFailure = IllegalStateException("w16f3-uncertain-helper-close")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            DatabaseCanonicalObservationStore.endTransactionForTest = { db ->
                db.endTransaction()
                throw SQLiteException("synthetic ambiguity after commit")
            }
            val report = try {
                store.appendAtomic(listOf(record("q5-uncertain-1"), record("q5-uncertain-2", at = 2_000L)))
            } finally { DatabaseCanonicalObservationStore.endTransactionForTest = null }
            assertFalse(report.committed)
            assertEquals(2, report.submittedRecordCount)
            assertEquals(2, report.outcomes.count { it.record != null })
            assertEquals(4, report.outcomes.size)
            assertEquals(0, report.persistedCount)
            assertEquals(0, report.insertedCount)
            assertEquals(0, report.rolledBackCount)
            assertEquals(2, report.persistenceUncertainCount)
            assertEquals(0, report.confirmedNotPersistedCount)
            assertEquals(2, report.uncommittedRecordCount)
            assertEquals(1, report.transactionFailureCount)
            assertEquals(1, report.helperLifecycleFailureCount)
            assertEquals(0, report.unaccountedRecordCount)
            assertEquals("uncertainty must not become rollback/confirmed loss",
                0, report.rolledBackCount + report.insertedCount + report.persistedCount)
            WearableCanonicalDiagnostics.recordHistoryReport(context, report)
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals(1, snapshot.counts["history_persistence_uncertain"])
            assertEquals(2, snapshot.counts["history_uncommitted_records"])
            assertEquals(0, snapshot.counts["history_storage_failure"])
            assertEquals(2L, countRows(context, "q5-uncertain-1") + countRows(context, "q5-uncertain-2"))
        } finally {
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun parallelDiagnosticsCountingKeepsAtomicExplicitRecordAmounts() {
        val context = isolated("parallel-counts")
        val threads = 8
        val perThread = 250
        val pool = Executors.newFixedThreadPool(threads)
        try {
            WearableCanonicalDiagnostics.clear(context)
            val report = CanonicalObservationWriteContract.rolledBackReport(
                CanonicalObservationWriteContract.classify(listOf(
                    record("q5-par-a"), record("q5-par-b", at = 2_000L),
                )),
                "cancelled", cancelled = true,
            )
            val start = CountDownLatch(1)
            val failures = CopyOnWriteArrayList<Throwable>()
            val tasks = (0 until threads).map {
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(perThread) { WearableCanonicalDiagnostics.recordHistoryReport(context, report) }
                    } catch (t: Throwable) { failures += t }
                }
            }
            start.countDown()
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
            assertTrue(failures.isEmpty())
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertEquals(threads * perThread, snapshot.counts["history_cancelled"])
            assertEquals(threads * perThread * 2, snapshot.counts["history_uncommitted_records"])
            assertEquals(0, snapshot.counts["history_persistence_uncertain"])
        } finally {
            pool.shutdownNow()
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun retryExhaustionNewEventFlushAndProcessRestartKeepSubmittedRecordCounts() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val diskName = "w16f3_q5_toggle_${System.nanoTime()}"
        val raw = base.getSharedPreferences(diskName, Context.MODE_PRIVATE)
        val toggle = TogglePrefs(raw)
        val context = isolated("retry") { _, _ -> toggle }
        try {
            WearableCanonicalDiagnostics.clear(context)
            toggle.allowCommit = false
            val report2 = reportOf(context, listOf(record("q5-retry-1"), record("q5-retry-2", at = 2_000L)))
            WearableCanonicalDiagnostics.recordHistoryReport(context, report2)
            assertEquals(2, WearableCanonicalDiagnostics.read(context).counts["history_uncommitted_records"])

            // Fresh process state without a successful flush does not see the unflushed event.
            val unflushed = isolated("retry-unflushed") { _, _ -> toggle }
            try {
                assertEquals(0, WearableCanonicalDiagnostics.read(unflushed).counts["history_uncommitted_records"])
            } finally { unflushed.cleanup() }

            val expectedAfterFirst = 1 + WearableCanonicalDiagnostics.MAX_AUTO_RETRIES
            val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (System.nanoTime() < deadline1 &&
                WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures < expectedAfterFirst) {
                Thread.sleep(25)
            }
            assertEquals(expectedAfterFirst, WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures)
            Thread.sleep(1_200)
            assertEquals("retry chain stays exhausted without a new event",
                expectedAfterFirst, WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures)

            // New event after exhaustion starts a fresh bounded chain of 1 initial + MAX retries.
            val report1 = reportOf(context, listOf(record("q5-retry-3", at = 3_000L)))
            WearableCanonicalDiagnostics.recordHistoryReport(context, report1)
            val expectedAfterNewEvent = expectedAfterFirst + 1 + WearableCanonicalDiagnostics.MAX_AUTO_RETRIES
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (System.nanoTime() < deadline2 &&
                WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures < expectedAfterNewEvent) {
                Thread.sleep(25)
            }
            assertEquals(expectedAfterNewEvent, WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures)
            Thread.sleep(1_200)
            assertEquals(expectedAfterNewEvent, WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures)
            assertEquals(3, WearableCanonicalDiagnostics.read(context).counts["history_uncommitted_records"])

            toggle.allowCommit = true
            assertTrue("explicit flush persists held diagnostics", WearableCanonicalDiagnostics.flush(context))
            val snapshot = WearableCanonicalDiagnostics.read(context)
            assertFalse(snapshot.persistenceUncertain)
            assertEquals(3, snapshot.counts["history_uncommitted_records"])
            val reloaded = isolated("retry-flushed") { _, _ -> toggle }
            try {
                val fresh = WearableCanonicalDiagnostics.read(reloaded)
                assertEquals(3, fresh.counts["history_uncommitted_records"])
                assertEquals(expectedAfterNewEvent, fresh.diagnosticsPersistFailures)
            } finally { reloaded.cleanup() }
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            raw.edit().clear().commit()
            context.cleanup()
        }
    }
}
