package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FitImportDiagnosticsInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val files = File(root, "files").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getCacheDir(): File = cache
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun fingerprint(root: File): Map<String, String> = root.walkTopDown()
        .filter { it.isFile }
        .associate { file ->
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }
            file.relativeTo(root).path to "${file.length()}:$digest"
        }

    @Test fun collectorExposesJournalAndDatabaseOutcomesWithoutAnyMutationOrPayload() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-diag-android-").toFile()
        val context = IsolatedContext(base, root)
        try {
            val sha = "d".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) " +
                        "VALUES('device-secret','heart_rate',1000,70,'bpm','sample-secret')"
                )
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) " +
                        "VALUES(?,?,?,?,?,?)",
                    arrayOf(sha, "3", "verified_fit/$sha.fit", "1000", "17", "21.223.0")
                )
                db.execSQL(
                    "INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256," +
                        "record_ordinal,global_message_number,field_number,quality,decoder_version) " +
                        "VALUES('sample-secret','device-secret','heart_rate',1000,?,0,0,0,'PROFILE_VALID','17')",
                    arrayOf(sha)
                )
            }
            val journalDir = File(context.filesDir, "fit_import_queue").apply { mkdirs() }
            File(journalDir, "$sha.job").writeText("v2|COMPLETE|1|0|17|21.223.0|cirqa-fit|-\n")
            val originals = File(context.filesDir, "verified_fit").apply { mkdirs() }
            File(originals, "$sha.fit").writeBytes(byteArrayOf(1, 2, 3))
            val before = fingerprint(root)
            val journalPrefix = "files/fit_import_queue/"
            val originalsPrefix = "files/verified_fit/"
            val databaseName = CirqaDatabase.DATABASE_NAME

            val snapshot = DiagnosticsCollector.collect(context, nowMs = 1_800_000_000_000L)

            assertEquals(1_800_000_000_000L, snapshot.capturedAtMs)
            val diagnostics = snapshot.fitImport!!
            assertEquals(true, diagnostics.journal.available)
            assertEquals(1, diagnostics.journal.readableJobs)
            assertEquals(1, diagnostics.journal.states?.get(FitImportQueue.State.COMPLETE))
            assertEquals(1, diagnostics.correspondence.originals)
            assertEquals(1, diagnostics.correspondence.journalJobsWithOriginal)
            assertEquals(1, diagnostics.correspondence.completeJobsInDatabase)
            assertEquals(0, diagnostics.correspondence.completeJobsMissingInDatabase)
            assertEquals(1L, diagnostics.correspondence.databaseSources)
            assertEquals(1L, diagnostics.correspondence.databaseFitObservations)
            assertEquals(0L, diagnostics.correspondence.databaseInconsistentFitReferences)
            val report = DiagnosticsFormat.exportPackage(snapshot, "29.12.2026 19:00")
            assertTrue(report, report.contains("FIT-Import-Journal (Aufnahmezeit:"))
            assertTrue(report, report.contains("COMPLETE mit Quelle 1"))
            assertTrue(report, report.contains("Datenbank-FIT-Quellen: 1"))
            assertFalse(report, Regex("[0-9a-f]{64}").containsMatchIn(report))
            assertFalse(report, report.contains("sample-secret"))
            assertFalse(report, report.contains("device-secret"))
            assertFalse(report, report.contains(".fit"))
            val after = fingerprint(root)
            assertEquals(
                "read-only diagnostics must not alter journal files",
                before.filterKeys { it.startsWith(journalPrefix) },
                after.filterKeys { it.startsWith(journalPrefix) }
            )
            assertEquals(
                "read-only diagnostics must not alter FIT original files",
                before.filterKeys { it.startsWith(originalsPrefix) },
                after.filterKeys { it.startsWith(originalsPrefix) }
            )
            assertEquals(
                "read-only diagnostics must not alter the database file",
                before[databaseName],
                after[databaseName]
            )
            // SQLite may create/refresh read-only WAL index sidecars when opening a WAL database; no other file may appear.
            val sqliteSidecars = setOf("$databaseName-wal", "$databaseName-shm")
            assertEquals(
                "read-only diagnostics must not remove files",
                emptySet<String>(),
                before.keys - after.keys
            )
            assertEquals(
                "read-only diagnostics must not create unexpected files",
                emptySet<String>(),
                after.keys - before.keys - sqliteSidecars
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
