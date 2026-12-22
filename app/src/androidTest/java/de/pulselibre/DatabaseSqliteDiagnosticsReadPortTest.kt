package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseSqliteDiagnosticsReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun missingDatabaseReturnsReadableFailureDefaults() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-missing-").toFile()
        try {
            val data = DatabaseSqliteDiagnosticsReadPort(IsolatedContext(base, root)).read()
            assertEquals("Datenbank nicht lesbar", data.integrity)
            assertTrue(data.tableCounts.isEmpty())
            assertEquals(0L, data.databaseBytes)
            assertTrue(data.sampleIds.isEmpty())
            assertTrue(data.sourceHashes.isEmpty())
            assertFalse(data.databaseAvailable)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun readsIntegrityCountsIdsHashesAndSizesFromIsolatedDatabase() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val sha = "a".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('d','heart_rate',1000,70,'bpm','sample-1')"
                )
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sha, "1", "fit/a.fit", "1000", "1", "1")
                )
                assertTrue(helper.insertLine(
                    """{"schema":1,"type":"reading","received_at_utc":"2026-12-22T12:00:00Z","service":6,"bpm":70}"""
                ))
            }

            val data = DatabaseSqliteDiagnosticsReadPort(context).read()

            assertEquals("ok", data.integrity)
            assertEquals(1L, data.tableCounts["events"])
            assertEquals(1L, data.tableCounts["observations"])
            assertEquals(1L, data.tableCounts["fit_sources"])
            assertEquals(0L, data.tableCounts["fit_observation_provenance"])
            assertEquals(0L, data.tableCounts["fit_device_metadata"])
            assertEquals(0L, data.tableCounts["raw_device_metadata"])
            assertEquals(0L, data.tableCounts["fit_unmapped_fields"])
            assertEquals(setOf("sample-1"), data.sampleIds)
            assertEquals(setOf(sha), data.sourceHashes)
            assertTrue(data.databaseAvailable)
            assertTrue(data.databaseBytes > 0L)
            assertEquals(
                File(context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path).length(),
                data.databaseBytes
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun databaseFilesReportsMainAndWalByteSizes() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-files-").toFile()
        try {
            val context = IsolatedContext(base, root)
            assertEquals(DatabaseFileSizes(0L, 0L), DatabaseFiles.sizes(context))
            val databaseFile = DatabaseFiles.sqliteFile(context)
            databaseFile.parentFile?.mkdirs()
            databaseFile.writeBytes(ByteArray(12))
            File(databaseFile.path + "-wal").writeBytes(ByteArray(3))
            assertEquals(DatabaseFileSizes(12L, 3L), DatabaseFiles.sizes(context))
        } finally {
            root.deleteRecursively()
        }
    }
}
