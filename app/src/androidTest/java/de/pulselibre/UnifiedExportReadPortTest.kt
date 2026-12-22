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
    @Test fun sqliteBackedReaderMatchesCompleteCsvContractForRowsBoundsAndUnreadableCount() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "unified-export-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val isolated = object : ContextWrapper(base) {
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getApplicationContext(): Context = this
        }
        try {
            val measuredAt = System.currentTimeMillis()
            val window = ExportWindow(measuredAt - 1, measuredAt + 1)
            fun reading(at: Long, bpm: Int) =
                """{"schema":1,"type":"reading","service":6,"received_at_utc":"${Instant.ofEpochMilli(at)}","bpm":$bpm}"""
            val exportedEventIds = linkedMapOf<Long, Long>()
            CirqaDatabase(isolated).use { db ->
                for ((at, bpm) in listOf(
                    (measuredAt - 2) to 60, // before inclusive start
                    (measuredAt - 1) to 70, // exactly at inclusive start
                    measuredAt to 72,       // in the window
                    (measuredAt + 1) to 74  // exactly at exclusive end
                )) {
                    val payload = reading(at, bpm)
                    assertTrue(db.insertLine(payload))
                    if (at >= window.startInclusiveEpochMillis && at < window.endExclusiveEpochMillis) {
                        val id = db.readableDatabase.rawQuery("SELECT id FROM events WHERE payload_json = ?", arrayOf(payload)).use { cursor ->
                            assertTrue(cursor.moveToFirst())
                            cursor.getLong(0)
                        }
                        exportedEventIds[at] = id
                    }
                }
                assertTrue(db.insertLine(
                    """{"schema":1,"type":"reading","service":6,"received_at_utc":"not-a-time","bpm":90}"""
                ))
            }

            val output = ByteArrayOutputStream()
            val result = DatabaseUnifiedExportReadPort(isolated).write(output, window)

            val expectedRows = exportedEventIds.map { (at, id) ->
                val value = if (at == measuredAt - 1) 70.0 else 72.0
                RawExportRecord("CIRQA", "bpm", at, value, "bpm", "event-$id-bpm", at)
            }
            assertEquals(expectedRows.size, result.recordsWritten)
            assertEquals(1, result.unreadableRows)
            assertEquals(exportRawCsv(expectedRows, window), output.toString(Charsets.UTF_8.name()))
        } finally {
            root.deleteRecursively()
        }
    }
}
