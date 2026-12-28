package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent W16K probe for the combined appendOne rollback + helper-close failure path. */
@RunWith(AndroidJUnit4::class)
class Wave16kW3RollbackAndHelperCloseFailureInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val preferenceNames = LinkedHashSet<String>()

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int) =
            base.getSharedPreferences("w16k_${root.name}_$name", mode).also {
                preferenceNames += "w16k_${root.name}_$name"
            }

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            openOrCreateDatabase(name, mode, factory, null)

        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            preferenceNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    @Test
    fun rollbackAndHelperCloseFailureRemainUncertainAndDoNotPersistTheObservation() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16k-w3-rollback-close-").toFile()
        val context = IsolatedContext(base, root)
        val sampleId = "w16k-rollback-close"
        val at = 1_800_000_100_000L
        val observation = CanonicalObservationRecord(
            deviceId = "w16k-w3-device",
            metric = "heart_rate",
            measuredAtEpochMillis = at,
            value = 72.0,
            unit = "bpm",
            sampleId = sampleId,
            receivedAtEpochMillis = at + 10L,
            provenance = GenericObservationProvenance(
                vendor = "w16k-vendor",
                protocol = "w16k-protocol",
                decoderVersion = "w16k-1",
                sourceKind = GenericObservationSourceKind.LIVE,
                qualityCode = "UNATTESTED",
                timeBasis = "TEST",
                schemaVersion = 1,
            ),
        )
        val rollbackFailure = SQLiteException("synthetic rollback-close probe")
        val helperCloseFailure = SQLiteException("synthetic helper-close probe")
        try {
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    """CREATE TRIGGER w16k_reject_provenance
                       BEFORE INSERT ON generic_observation_provenance
                       WHEN NEW.sample_id = '$sampleId'
                       BEGIN SELECT RAISE(ABORT, 'synthetic provenance failure'); END"""
                )
            }
            DatabaseCanonicalObservationStore.Companion.rollbackEndTransactionForTest = { database ->
                database.endTransaction()
                throw rollbackFailure
            }
            val store = DatabaseCanonicalObservationStore(
                context = context,
                helperCloser = { database ->
                    database.close()
                    throw helperCloseFailure
                },
            )

            val outcome = store.appendOne(observation)

            val uncertain = outcome as CanonicalObservationWriteOutcome.PersistenceUncertain
            assertEquals("helper_close_failure", uncertain.reason)
            assertEquals("insert_provenance", uncertain.causeOperation)
            assertEquals(sampleId, uncertain.record?.sampleId)
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            val afterFailure = store.appendOne(observation.copy(sampleId = "$sampleId-after-failure"))
            assertTrue(afterFailure is CanonicalObservationWriteOutcome.StorageFailure)
            assertEquals("closed", (afterFailure as CanonicalObservationWriteOutcome.StorageFailure).operation)
            CirqaDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE sample_id = ?", arrayOf(sampleId),
                ).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(0L, cursor.getLong(0))
                }
            }
            try {
                store.close()
                throw AssertionError("failed helper owner must remain terminal")
            } catch (failure: SQLiteException) {
                assertTrue(failure === helperCloseFailure)
            }
        } finally {
            DatabaseCanonicalObservationStore.Companion.rollbackEndTransactionForTest = null
            context.cleanup()
        }
    }
}
