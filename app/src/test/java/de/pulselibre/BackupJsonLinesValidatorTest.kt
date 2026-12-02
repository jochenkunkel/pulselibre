package de.pulselibre

import de.pulselibre.backup.BackupJsonLinesValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BackupJsonLinesValidatorTest {
    @Test fun streamsLinesToTheEntryValidatorAndReturnsTheirCount() = withFile("{\"a\":1}\n{\"b\":2}\n") { file ->
        val validated = mutableListOf<Pair<String, String>>()

        val count = BackupJsonLinesValidator({ name, line -> validated += name to line })
            .validate("events.jsonl", file)

        assertEquals(2L, count)
        assertEquals(listOf("events.jsonl" to "{\"a\":1}", "events.jsonl" to "{\"b\":2}"), validated)
    }

    @Test fun enforcesUtf8ByteLimitRatherThanCharacterCount() = withFile("ä") { file ->
        val validator = BackupJsonLinesValidator({ _, _ -> }, maxLineBytes = 1)

        assertThrows(IllegalArgumentException::class.java) { validator.validate("entry", file) }
    }

    @Test fun rejectsBlankLines() = withFile("\n") { blankFile ->
        assertThrows(IllegalArgumentException::class.java) {
            BackupJsonLinesValidator({ _, _ -> }).validate("entry", blankFile)
        }
    }

    @Test fun rejectsRecordCountOverflow() = withFile("a\nb\n") { file ->
        assertThrows(IllegalArgumentException::class.java) {
            BackupJsonLinesValidator({ _, _ -> }, maxRecords = 1).validate("entry", file)
        }
    }

    private fun withFile(contents: String, block: (File) -> Unit) {
        val directory = Files.createTempDirectory("backup-jsonl-validator-").toFile()
        val file = File(directory, "entry.jsonl").apply { writeText(contents, Charsets.UTF_8) }
        try {
            block(file)
        } finally {
            directory.deleteRecursively()
        }
    }
}
