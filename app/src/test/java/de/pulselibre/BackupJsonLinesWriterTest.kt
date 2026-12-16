package de.pulselibre

import de.pulselibre.backup.BackupJsonLinesWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupJsonLinesWriterTest {
    @Test fun streamsUtf8LinesAndReturnsMatchingCountBytesAndDigest() {
        val archive = ByteArrayOutputStream()
        val zip = ZipOutputStream(archive)
        val metadata = BackupJsonLinesWriter().write(zip, "records.jsonl") { emit ->
            emit("{\"name\":\"Anna\"}")
            emit("{\"name\":\"München\"}")
        }
        zip.close()

        val entryBytes = ZipInputStream(ByteArrayInputStream(archive.toByteArray())).use { input ->
            assertEquals("records.jsonl", input.nextEntry.name)
            input.readBytes()
        }
        assertEquals(2L, metadata.records)
        assertEquals(entryBytes.size.toLong(), metadata.bytes)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(entryBytes).lowerHex(), metadata.sha256)
        assertEquals("{\"name\":\"Anna\"}\n{\"name\":\"München\"}\n", entryBytes.toString(Charsets.UTF_8))
    }

    @Test fun rejectsBlankLinesAndEmbeddedLineBreaks() {
        assertInvalidLine("")
        assertInvalidLine("   ")
        assertInvalidLine("{\"a\":1}\n{\"b\":2}")
        assertInvalidLine("{\"a\":1}\r")
    }

    @Test fun enforcesUtf8LineAndRecordLimits() {
        assertInvalidLines(BackupJsonLinesWriter(maxLineBytes = 2), listOf("éé"))
        assertInvalidLines(BackupJsonLinesWriter(maxRecords = 1), listOf("one", "two"))
    }

    @Test fun enforcesEncodedEntryByteLimitIncludingNewlines() {
        assertInvalidLines(BackupJsonLinesWriter(maxEntryBytes = 2), listOf("ab"))
    }

    private fun assertInvalidLine(line: String) =
        assertInvalidLines(BackupJsonLinesWriter(), listOf(line))

    private fun assertInvalidLines(writer: BackupJsonLinesWriter, lines: List<String>) {
        val zip = ZipOutputStream(ByteArrayOutputStream())
        val result = runCatching {
            writer.write(zip, "invalid.jsonl") { emit -> lines.forEach(emit) }
        }
        try {
            zip.close()
        } catch (_: Exception) {
            // Preserve the assertion result; closing this in-memory ZIP is best effort.
        }
        assertTrue("Expected invalid JSONL input to be rejected", result.isFailure)
    }
}
