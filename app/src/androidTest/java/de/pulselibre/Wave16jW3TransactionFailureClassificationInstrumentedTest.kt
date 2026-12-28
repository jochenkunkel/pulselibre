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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Wave16jW3TransactionFailureClassificationInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val preferenceNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "w16j_${root.name}_$name"
            preferenceNames += isolatedName
            return base.getSharedPreferences(isolatedName, mode)
        }
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
        ): SQLiteDatabase = openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            preferenceNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16j-w3-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private fun record(sampleId: String): CanonicalObservationRecord {
        val at = 1_800_000_000_000L
        return CanonicalObservationRecord(
            deviceId = "w16j-w3-device",
            metric = "heart_rate",
            measuredAtEpochMillis = at,
            value = 72.0,
            unit = "bpm",
            sampleId = sampleId,
            receivedAtEpochMillis = at + 100L,
        )
    }

    private fun provenance() = GenericObservationProvenance(
        vendor = "w16j-vendor",
        protocol = "w16j-protocol",
        decoderVersion = "w16j-1",
        sourceKind = GenericObservationSourceKind.LIVE,
        qualityCode = "UNATTESTED",
        timeBasis = "TEST",
        schemaVersion = 1,
    )

    private fun rowCount(context: Context, sampleId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId),
            ).use { cursor ->
                cursor.moveToFirst()
                cursor.getLong(0)
            }
        }

    @Test
    fun transactionBeginLockFailureHasNoRecordIdentity() {
        val context = isolated("begin-lock")
        val executor = Executors.newSingleThreadExecutor()
        val databasePath = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val blocker = try {
            CirqaDatabase(context).use {
                it.writableDatabase.execSQL("CREATE TABLE w16j_begin_lock(id INTEGER PRIMARY KEY)")
            }
            SQLiteDatabase.openDatabase(databasePath.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (failure: Throwable) {
            executor.shutdownNow()
            context.cleanup()
            throw failure
        }
        val store = DatabaseCanonicalObservationStore(context)
        try {
            assertTrue(store.appendOne(record("w16j-seed")) is CanonicalObservationWriteOutcome.Inserted)
            blocker.beginTransaction()
            blocker.execSQL("INSERT INTO w16j_begin_lock(id) VALUES(1)")
            val outcome = executor.submit<CanonicalObservationWriteOutcome> {
                store.appendOne(record("w16j-begin-lock").copy(provenance = provenance()))
            }.get(30, TimeUnit.SECONDS)

            val failure = outcome as CanonicalObservationWriteOutcome.StorageFailure
            assertNull(failure.index)
            assertNull(failure.record)
            assertEquals("begin_transaction", failure.operation)
            assertEquals(CanonicalWriteFailureCategory.TRANSACTION, failure.category)
            assertEquals(0L, rowCount(context, "w16j-begin-lock"))
        } finally {
            try { if (blocker.inTransaction()) blocker.endTransaction() } catch (_: Throwable) { }
            blocker.close()
            try { store.close() } catch (_: Throwable) { }
            executor.shutdownNow()
            context.cleanup()
        }
    }

    @Test
    fun provenanceInsertFailureRemainsBoundToItsRecord() {
        val context = isolated("insert")
        val sampleId = "w16j-insert-failure"
        try {
            val safeSampleId = sampleId.replace('-', '_')
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    """CREATE TRIGGER w16j_fail_provenance_$safeSampleId
                       BEFORE INSERT ON generic_observation_provenance
                       WHEN NEW.sample_id = '$sampleId'
                       BEGIN SELECT RAISE(ABORT, 'synthetic provenance insert failure'); END"""
                )
            }
            val outcome = DatabaseCanonicalObservationStore(context).use {
                it.appendOne(record(sampleId).copy(provenance = provenance()))
            } as CanonicalObservationWriteOutcome.StorageFailure

            assertEquals(0, outcome.index)
            assertEquals(sampleId, outcome.record?.sampleId)
            assertEquals("insert_provenance", outcome.operation)
            assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, outcome.category)
            assertEquals(0L, rowCount(context, sampleId))
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun deferredForeignKeyCommitFailureIsTechnicalAndRecordless() {
        val context = isolated("commit")
        val sampleId = "w16j-commit-failure"
        try {
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("CREATE TABLE w16j_parent(id INTEGER PRIMARY KEY)")
                helper.writableDatabase.execSQL(
                    """CREATE TABLE w16j_child(pid INTEGER NOT NULL,
                       FOREIGN KEY(pid) REFERENCES w16j_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
                )
                helper.writableDatabase.execSQL(
                    """CREATE TRIGGER w16j_deferred_failure AFTER INSERT ON observations
                       BEGIN INSERT INTO w16j_child(pid) VALUES (NEW.measured_at_ms); END"""
                )
            }
            val outcome = DatabaseCanonicalObservationStore(context).use {
                it.appendOne(record(sampleId).copy(provenance = provenance()))
            } as CanonicalObservationWriteOutcome.StorageFailure

            assertNull(outcome.index)
            assertNull(outcome.record)
            assertEquals("commit", outcome.operation)
            assertEquals(CanonicalWriteFailureCategory.TRANSACTION, outcome.category)
            assertEquals(0L, rowCount(context, sampleId))
        } finally {
            context.cleanup()
        }
    }
}
