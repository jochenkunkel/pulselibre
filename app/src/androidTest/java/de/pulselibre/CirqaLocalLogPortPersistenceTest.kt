package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CirqaLocalLogPortPersistenceTest {
    @Test
    fun contextConstructorPersistsDefaultJsonLineThroughEventStore() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "local-log-port-").toFile()
        val context = isolatedContext(base, root)
        try {
            assertTrue(CirqaLocalLog(context).append(
                "reading",
                mapOf("service" to 6, "bpm" to 72, "optional" to null),
            ))

            CirqaDatabase(context).use { database ->
                assertEquals(1L, database.eventCount())
                val stored = JSONObject(database.readingLines().single())
                assertEquals(1, stored.getInt("schema"))
                assertEquals("reading", stored.getString("type"))
                assertEquals(6, stored.getInt("service"))
                assertEquals(72, stored.getInt("bpm"))
                assertTrue(stored.isNull("optional"))
                assertFalse(stored.getString("received_at_utc").isBlank())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportReadsFromTheSuppliedIsolatedContextDatabase() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "local-log-export-").toFile()
        val applicationRoot = File(root, "application-context").apply { mkdirs() }
        val applicationContext = isolatedContext(base, applicationRoot)
        val context = isolatedContext(base, root, applicationContext)
        val exported = File(root, "events.jsonl")
        try {
            CirqaDatabase(context).use {
                assertTrue(it.insertLine("""{"schema":1,"type":"reading","received_at_utc":"2026-12-01T00:00:00Z","service":6,"bpm":71}"""))
            }
            CirqaDatabase(applicationContext).use {
                assertTrue(it.insertLine("""{"schema":1,"type":"reading","received_at_utc":"2026-12-01T00:00:00Z","service":6,"bpm":72}"""))
            }

            CirqaLocalLog(context).copyTo(context, Uri.fromFile(exported))

            val lines = exported.readLines()
            assertEquals(1, lines.size)
            assertTrue(lines.single().contains("\"bpm\":71"))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun isolatedContext(base: Context, root: File, applicationContext: Context? = null): Context =
        object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = applicationContext ?: super.getApplicationContext()
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: android.database.DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
