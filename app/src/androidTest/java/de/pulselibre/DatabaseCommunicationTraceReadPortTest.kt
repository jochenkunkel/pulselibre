package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseCommunicationTraceReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun portMatchesDirectTraceReadAndKeepsPayloadOptIn() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "communication-trace-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val t0 = 1_790_000_000_000L
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                CirqaRawNotificationArchive.archive(db, byteArrayOf(0x05, 0x01, 0x02), t0 - 1)
                CirqaRawNotificationArchive.archive(db, byteArrayOf(0x07, 0x11), t0 + 1_000)
                CirqaRawNotificationArchive.archive(db, ByteArray(200) { 0x09 }, t0 + 2_000)
                DownloadedFileArchive.store(db, byteArrayOf(0x7f), byteArrayOf(1), "fit_file", t0 + 3_000)
            }
            var helperCreations = 0
            val port = DatabaseCommunicationTraceReadPort(context) { dbContext ->
                helperCreations++; CirqaDatabase(dbContext)
            }
            val direct = CirqaDatabase(context).use { helper ->
                CommunicationTrace.read(helper.readableDatabase, t0, t0 + 10_000, withPayloads = false)
            }

            val hidden = port.read(CommunicationTraceReadRequest(t0, t0 + 10_000, withPayloads = false))
            val shown = port.read(CommunicationTraceReadRequest(t0, t0 + 10_000, withPayloads = true))

            assertEquals(2, helperCreations)
            assertEquals(direct.total, hidden.total)
            assertEquals(direct.totalBytes, hidden.totalBytes)
            assertEquals(direct.entries.map { Triple(it.atMs, it.bytes, it.channel) },
                hidden.entries.map { Triple(it.atMs, it.bytes, it.channel) })
            hidden.entries.forEach { assertNull(it.payload) }
            assertTrue(shown.entries[0].payload!!.contentEquals(byteArrayOf(0x07, 0x11)))
            assertEquals(BleSafetyPolicy.maximumDiagnosticBytes, shown.entries[1].payload!!.size)
        } finally {
            root.deleteRecursively()
        }
    }
}
