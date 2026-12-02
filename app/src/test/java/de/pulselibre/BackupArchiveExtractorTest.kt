package de.pulselibre

import de.pulselibre.backup.BackupArchiveExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupArchiveExtractorTest {
    @Test fun extractsOnlyAllowedEntriesAndReturnsFiles() = withDirectory { directory ->
        val result = extractor().extract(archive("manifest.json" to "{}", "events.jsonl" to "event"), directory)

        assertEquals(setOf("manifest.json", "events.jsonl"), result.keys)
        assertEquals("{}", result.getValue("manifest.json").readText())
        assertEquals("event", result.getValue("events.jsonl").readText())
    }

    @Test fun rejectsUnknownAndDirectoryEntries() = withDirectory { directory ->
        assertThrows(IllegalArgumentException::class.java) {
            extractor().extract(archive("manifest.json" to "{}", "outside.txt" to "x"), directory)
        }
        assertThrows(IllegalArgumentException::class.java) {
            extractor().extract(archive("manifest.json" to "{}", "events.jsonl/" to ""), directory)
        }
    }

    @Test fun requiresManifestAndRejectsManifestOverLimit() = withDirectory { directory ->
        assertThrows(IllegalArgumentException::class.java) {
            extractor().extract(archive("events.jsonl" to "event"), directory)
        }
        assertThrows(IllegalArgumentException::class.java) {
            extractor(maxManifestBytes = 1).extract(archive("manifest.json" to "{}"), directory)
        }
    }

    @Test fun rejectsAnEntryAndArchiveThatExceedTheirSizeLimits() = withDirectory { directory ->
        assertThrows(IllegalArgumentException::class.java) {
            extractor(maxEntryBytes = 4).extract(archive("manifest.json" to "{}", "events.jsonl" to "12345"), directory)
        }
        assertThrows(IllegalArgumentException::class.java) {
            extractor(maxUncompressedBytes = 5).extract(archive("manifest.json" to "{}", "events.jsonl" to "1234"), directory)
        }
    }

    private fun extractor(
        maxEntryBytes: Long = 64,
        maxUncompressedBytes: Long = 128,
        maxManifestBytes: Long = 16
    ) = BackupArchiveExtractor(setOf("events.jsonl"), "manifest.json", maxEntryBytes,
        maxUncompressedBytes, maxManifestBytes)

    private fun archive(vararg entries: Pair<String, String>): ByteArrayInputStream {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, value) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return ByteArrayInputStream(output.toByteArray())
    }

    private fun withDirectory(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("backup-archive-extractor-").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}
