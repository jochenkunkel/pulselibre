package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.backup.BackupFitReferenceValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class BackupFitReferenceValidatorTest {
    @Test fun acceptsMatchingSourceReadingAndProvenanceReferences() = withDirectory { directory ->
        writeFiles(directory, source = "source-a", reading = "reading-a", provenance = "reading-a|source-a")

        validator().validate(directory, READINGS, SOURCES, PROVENANCE)

        assertStagingFilesRemoved(directory)
    }

    @Test fun rejectsProvenanceWithMissingSourceAndCleansStagingFiles() = withDirectory { directory ->
        writeFiles(directory, source = "source-a", reading = "reading-a", provenance = "reading-a|missing-source")

        assertThrows(SQLiteConstraintException::class.java) {
            validator().validate(directory, READINGS, SOURCES, PROVENANCE)
        }

        assertStagingFilesRemoved(directory)
    }

    @Test fun rejectsProvenanceWithMissingCanonicalReading() = withDirectory { directory ->
        writeFiles(directory, source = "source-a", reading = "", provenance = "missing-reading|source-a")

        assertThrows(SQLiteConstraintException::class.java) {
            validator().validate(directory, READINGS, SOURCES, PROVENANCE)
        }

        assertStagingFilesRemoved(directory)
    }

    private fun validator() = BackupFitReferenceValidator(
        parseReading = {
            RawExportRecord("device-a", "heart_rate", 1_000L, 70.0, "bpm", sampleId = it)
        },
        parseSource = {
            StoredFitSource(it, 0L, "synthetic.fit", 1L, "test", "test")
        },
        parseProvenance = {
            val (sampleId, sourceSha256) = it.split('|')
            StoredFitProvenance(sampleId, "device-a", "heart_rate", 1_000L, sourceSha256,
                1, 20, 3, "VALID", "test")
        }
    )

    private fun writeFiles(directory: File, source: String, reading: String, provenance: String) {
        File(directory, SOURCES).writeText(if (source.isEmpty()) "" else "$source\n")
        File(directory, READINGS).writeText(if (reading.isEmpty()) "" else "$reading\n")
        File(directory, PROVENANCE).writeText(if (provenance.isEmpty()) "" else "$provenance\n")
    }

    private fun assertStagingFilesRemoved(directory: File) {
        assertFalse(File(directory, ".fit-reference-validation.db").exists())
        assertFalse(File(directory, ".fit-reference-validation.db-journal").exists())
    }

    private fun withDirectory(block: (File) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "fit-reference-").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val READINGS = "readings.jsonl"
        const val SOURCES = "sources.jsonl"
        const val PROVENANCE = "provenance.jsonl"
    }
}
