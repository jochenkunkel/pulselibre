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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Welle 16D Q2: exact diagnostics classification, bounded persistence retries and helper-retire failure visibility. */
@RunWith(AndroidJUnit4::class)
class Wave16dDiagnosticsPersistenceInstrumentedTest {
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
            val diskName = "w16d_diag_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16d-diag-$label-").toFile()
        return IsolatedContext(base, root, transform)
    }

    private fun record(id: String) = CanonicalObservationRecord(
        deviceId = "w16d-diag-device",
        metric = "heart_rate",
        measuredAtEpochMillis = 1_800_000_000_000L,
        value = 72.0,
        unit = "bpm",
        sampleId = id,
        receivedAtEpochMillis = 1_800_000_000_100L,
    )

    private fun countRows(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId)
            ).use { it.moveToFirst(); it.getLong(0) }
        }

    @Test fun exactReasonClassificationSeparatesUnknownAndInvalidMetricAndUnknownText() {
        val context = isolated("classes")
        try {
            WearableCanonicalDiagnostics.clear(context)
            val cases = listOf(
                "UNKNOWN_METRIC" to "skip_unknown_metric",
                "INVALID_METRIC" to "skip_invalid_metric",
                "UNKNOWN_UNIT" to "skip_unknown_unit",
                "INVALID_UNIT" to "skip_invalid_unit",
                "MISSING_TIME_BASIS" to "skip_missing_time_basis",
                "INVALID_TIME" to "skip_invalid_time",
                "NON_FINITE" to "skip_non_finite",
                "OUT_OF_RANGE" to "skip_out_of_range",
                "UNSUPPORTED_VALUE" to "skip_unsupported_value",
            )
            for ((reason, _) in cases) WearableCanonicalDiagnostics.recordLiveSkipped(context, reason)
            // Free text containing "metric"/"unit" must not be guessed into a code bucket anymore.
            WearableCanonicalDiagnostics.recordLiveSkipped(context, "free text mentions metric and unit")
            val snapshot = WearableCanonicalDiagnostics.read(context)
            for ((_, expectedCounter) in cases) {
                assertEquals("counter $expectedCounter", 1, snapshot.counts[expectedCounter])
            }
            assertEquals("unclassifiable text must stay skip_other", 1, snapshot.counts["skip_other"])
            assertEquals(cases.size + 1, snapshot.counts["live_invalid"])
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun automaticDiagnosticRetriesAreBoundedAndExplicitFlushPersistsAfterFailure() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val toggle = TogglePrefs(base.getSharedPreferences("w16d_diag_toggle_${System.nanoTime()}", Context.MODE_PRIVATE))
        val context = isolated("bounded") { _, _ -> toggle }
        try {
            WearableCanonicalDiagnostics.clear(context)
            toggle.allowCommit = false
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.StorageFailure(0, "synthetic"))
            val freshBeforeFlush = IsolatedContext(base, File(context.filesDir.parentFile!!, "fresh-before")) { _, _ -> toggle }
            assertEquals("unflushed events are not durable in a fresh process state",
                0, WearableCanonicalDiagnostics.read(freshBeforeFlush).counts["live_storage_failure"])

            val expectedFailures = 1 + WearableCanonicalDiagnostics.MAX_AUTO_RETRIES
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline &&
                WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures < expectedFailures) {
                Thread.sleep(25)
            }
            val atLimit = WearableCanonicalDiagnostics.read(context)
            assertEquals("initial failure plus bounded automatic retries", expectedFailures, atLimit.diagnosticsPersistFailures)
            val failuresAtLimit = atLimit.diagnosticsPersistFailures
            Thread.sleep(1_600)
            assertEquals("no unbounded background retry after the limit",
                failuresAtLimit, WearableCanonicalDiagnostics.read(context).diagnosticsPersistFailures)
            assertTrue(atLimit.persistenceUncertain)
            assertEquals("live_storage_failure", atLimit.lastErrorCode)
            assertEquals(1, atLimit.counts["live_storage_failure"])

            toggle.allowCommit = true
            assertTrue("explicit flush must recover the held snapshot", WearableCanonicalDiagnostics.flush(context))
            val recovered = WearableCanonicalDiagnostics.read(context)
            assertFalse(recovered.persistenceUncertain)
            assertEquals(1, recovered.counts["live_storage_failure"])
            val reloadedContext = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = toggle
            }
            val reloaded = WearableCanonicalDiagnostics.read(reloadedContext)
            assertEquals(1, reloaded.counts["live_storage_failure"])
            assertEquals(expectedFailures, reloaded.diagnosticsPersistFailures)
            WearableCanonicalDiagnostics.clear(reloadedContext)
        } finally {
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    @Test fun diagnosticsCollectorIsProductionRetryPointForMigrationAndCanonicalPersistence() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val toggles = HashMap<String, TogglePrefs>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16d-collector-").toFile()
        val context = IsolatedContext(base, root) { name, raw ->
            if (name == "generic_provenance_migration_diagnostics" || name == "wearable_canonical_diagnostics") {
                toggles.getOrPut(name) { TogglePrefs(raw) }
            } else raw
        }
        try {
            val migration = context.getSharedPreferences("generic_provenance_migration_diagnostics", Context.MODE_PRIVATE) as TogglePrefs
            val canonical = context.getSharedPreferences("wearable_canonical_diagnostics", Context.MODE_PRIVATE) as TogglePrefs
            migration.allowCommit = false
            canonical.allowCommit = false
            val counts = mapOf("vendor" to 2, "protocol" to 1, "decoder_version" to 0, "quality_code" to 0, "time_basis" to 0)
            assertFalse(GenericProvenanceMigrationDiagnostics.recordSuccess(context, 1_234L, 7, counts))
            assertTrue(GenericProvenanceMigrationDiagnostics.read(context)!!.diagnosticPersistenceUncertain)
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.Inserted(record("collector-after-failure")))
            assertFalse(WearableCanonicalDiagnostics.flush(context))
            assertTrue(WearableCanonicalDiagnostics.read(context).persistenceUncertain)

            migration.allowCommit = true
            canonical.allowCommit = true
            // Real production worker-thread collect call: both pending diagnostics are flushed/retried here.
            DiagnosticsCollector.collect(context, nowMs = 1_800_000_001_000L)
            val migrationAfter = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertFalse("production collect must retry pending migration diagnostics",
                migrationAfter.diagnosticPersistenceUncertain)
            assertEquals("migrated", migrationAfter.status)
            assertEquals(7, migrationAfter.rowCount)
            val canonicalAfter = WearableCanonicalDiagnostics.read(context)
            assertFalse("production collect must flush canonical diagnostics", canonicalAfter.persistenceUncertain)
            assertEquals(1, canonicalAfter.counts["live_inserted"])
        } finally {
            toggles.values.forEach { it.allowCommit = true }
            WearableCanonicalDiagnostics.clear(context)
            context.cleanup()
        }
    }

    private fun installDeferredCommitFailure(context: Context) {
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL("CREATE TABLE w16d_parent(id INTEGER PRIMARY KEY)")
            db.writableDatabase.execSQL(
                """CREATE TABLE w16d_child(pid INTEGER NOT NULL,
                   FOREIGN KEY(pid) REFERENCES w16d_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
            )
            db.writableDatabase.execSQL(
                """CREATE TRIGGER w16d_deferred_failure AFTER INSERT ON observations
                   BEGIN INSERT INTO w16d_child(pid) VALUES (NEW.measured_at_ms); END"""
            )
        }
    }

    @Test fun provenCommitRollbackWithHelperRetireFailureReportsBothWithoutUncertainty() {
        val context = isolated("commit-retire")
        val closeFailure = IllegalStateException("w16d-retire-close-failure")
        try {
            installDeferredCommitFailure(context)
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            val records = listOf(
                record("commit-retire-1").copy(measuredAtEpochMillis = 1_000L),
                record("commit-retire-2").copy(measuredAtEpochMillis = 2_000L),
            )
            val report = store.appendAtomic(records)
            val failures = report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>()
            assertFalse(report.committed)
            assertEquals(0, report.persistedCount)
            assertTrue("planned inserts must be rolled back, not uncertain", report.outcomes.any {
                it is CanonicalObservationWriteOutcome.RolledBack
            })
            assertEquals(0, report.persistenceUncertainCount)
            assertTrue("commit failure must be attributed", failures.any { it.operation == "commit" })
            assertTrue("helper retire failure must be visible", failures.any { it.operation == "helper_close_failure" })
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            assertEquals(1, store.helperCloseFailureCount)
            assertEquals(0L, countRows(context, "commit-retire-1"))
            val next = store.appendAtomic(listOf(record("commit-retire-next").copy(measuredAtEpochMillis = 3_000L)))
            assertFalse(next.committed)
            assertTrue(next.outcomes.any {
                it is CanonicalObservationWriteOutcome.StorageFailure && it.operation == "closed"
            })
        } finally {
            context.cleanup()
        }
    }

    @Test fun ambiguousCommitWithHelperRetireFailureStaysUncertainAndHelperFailed() {
        val context = isolated("ambiguous-retire")
        val closeFailure = IllegalStateException("w16d-ambiguous-close-failure")
        try {
            val store = DatabaseCanonicalObservationStore(context, helperCloser = { throw closeFailure })
            DatabaseCanonicalObservationStore.endTransactionForTest = { db ->
                db.endTransaction()
                throw SQLiteException("synthetic exception after actual commit")
            }
            val records = listOf(
                record("ambiguous-retire-1").copy(measuredAtEpochMillis = 1_000L),
                record("ambiguous-retire-2").copy(measuredAtEpochMillis = 2_000L),
            )
            val report = try { store.appendAtomic(records) } finally {
                DatabaseCanonicalObservationStore.endTransactionForTest = null
            }
            val failures = report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>()
            assertFalse(report.committed)
            assertEquals(0, report.persistedCount)
            assertEquals("ambiguous commit must stay uncertain", 2, report.persistenceUncertainCount)
            assertTrue("commit failure must be attributed", failures.any { it.operation == "commit" })
            assertTrue("helper retire failure must be visible", failures.any { it.operation == "helper_close_failure" })
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            assertEquals(1, store.helperCloseFailureCount)
            assertEquals("committed rows remain visible", 2L,
                countRows(context, "ambiguous-retire-1") + countRows(context, "ambiguous-retire-2"))
            val next = store.appendOne(record("ambiguous-retire-next").copy(measuredAtEpochMillis = 3_000L))
            assertTrue("FAILED helper stays fail-closed without automatic retry",
                next is CanonicalObservationWriteOutcome.StorageFailure && next.operation == "closed")
            assertEquals("no automatic retry may add rows", 2L,
                countRows(context, "ambiguous-retire-1") + countRows(context, "ambiguous-retire-2"))
            assertNull(DatabaseCanonicalObservationStore.endTransactionForTest)
        } finally {
            DatabaseCanonicalObservationStore.endTransactionForTest = null
            context.cleanup()
        }
    }
}
