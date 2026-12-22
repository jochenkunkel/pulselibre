package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseFitSourceShaReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun readsFitSourceChecksumsWithOneHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-source-sha-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val first = "a".repeat(64)
            val second = "b".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                for ((index, sha) in listOf(first, second).withIndex()) {
                    db.execSQL(
                        "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                        arrayOf(sha, "1", "fit/$index.fit", "1000", "1", "1")
                    )
                }
            }
            var helperCreations = 0
            val port = DatabaseFitSourceShaReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )

            val sources = port.read()

            assertEquals(1, helperCreations)
            assertEquals(setOf(first, second), sources)
            val direct = CirqaDatabase(context).use { it.fitSourceSha256s() }
            assertEquals(direct, sources)
        } finally {
            root.deleteRecursively()
        }
    }
}
