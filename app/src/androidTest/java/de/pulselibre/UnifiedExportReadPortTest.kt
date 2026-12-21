package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class UnifiedExportReadPortTest {
    @Test fun sqliteBackedReaderExportsCanonicalLiveValueAndReportsUnreadableCount() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "unified-export-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val isolated = object : ContextWrapper(base) {
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getApplicationContext(): Context = this
        }
        try {
            val measuredAt = 1_800_000_000_000L
            CirqaDatabase(isolated).use { db ->
                assertTrue(db.insertLine(
                    """{"schema":1,"type":"reading","service":6,"received_at_utc":"${Instant.ofEpochMilli(measuredAt)}","bpm":72}"""
                ))
            }

            val output = ByteArrayOutputStream()
            val result = DatabaseUnifiedExportReadPort(isolated).write(
                output,
                ExportWindow(measuredAt - 1, measuredAt + 1)
            )

            assertTrue(result.recordsWritten >= 1)
            assertEquals(0, result.unreadableRows)
            val csv = output.toString(Charsets.UTF_8.name())
            assertTrue(csv.contains("72.0"))
            assertTrue(csv.contains("bpm"))
        } finally {
            root.deleteRecursively()
        }
    }
}
