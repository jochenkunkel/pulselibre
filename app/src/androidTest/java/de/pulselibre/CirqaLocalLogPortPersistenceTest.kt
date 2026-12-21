package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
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

    private fun isolatedContext(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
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
