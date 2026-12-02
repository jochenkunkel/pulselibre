package de.pulselibre.backup

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.RawExportRecord
import de.pulselibre.StoredFitProvenance
import de.pulselibre.StoredFitSource
import java.io.File

/** Validates the FIT source, reading, and provenance foreign-key contract in an isolated staging database. */
internal class BackupFitReferenceValidator(
    private val parseReading: (String) -> RawExportRecord,
    private val parseSource: (String) -> StoredFitSource,
    private val parseProvenance: (String) -> StoredFitProvenance
) {
    fun validate(directory: File, readingsEntry: String, sourcesEntry: String, provenanceEntry: String) {
        val stagingFile = File(directory, ".fit-reference-validation.db")
        val db = SQLiteDatabase.openOrCreateDatabase(stagingFile, null)
        try {
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL(
                """CREATE TABLE sources (
                   source_sha256 TEXT PRIMARY KEY NOT NULL
                )"""
            )
            db.execSQL(
                """CREATE TABLE readings (
                   device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
                   sample_id TEXT NOT NULL, PRIMARY KEY(device_id, metric, measured_at_ms, sample_id)
                )"""
            )
            db.execSQL(
                """CREATE TABLE provenance (
                   sample_id TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL, metric TEXT NOT NULL,
                   measured_at_ms INTEGER NOT NULL, source_sha256 TEXT NOT NULL,
                   FOREIGN KEY(source_sha256) REFERENCES sources(source_sha256),
                   FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                       REFERENCES readings(device_id, metric, measured_at_ms, sample_id)
                )"""
            )
            db.beginTransaction()
            try {
                File(directory, sourcesEntry).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        val source = parseSource(line)
                        db.execSQL("INSERT INTO sources(source_sha256) VALUES(?)", arrayOf(source.sha256))
                    }
                }
                File(directory, readingsEntry).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        val reading = parseReading(line)
                        db.execSQL(
                            """INSERT INTO readings(device_id, metric, measured_at_ms, sample_id)
                               VALUES(?, ?, ?, ?)""",
                            arrayOf<Any?>(reading.deviceId, reading.metric, reading.measuredAtEpochMillis,
                                reading.sampleId ?: "")
                        )
                    }
                }
                File(directory, provenanceEntry).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        val item = parseProvenance(line)
                        db.execSQL(
                            """INSERT INTO provenance
                               (sample_id, device_id, metric, measured_at_ms, source_sha256)
                               VALUES(?, ?, ?, ?, ?)""",
                            arrayOf<Any?>(item.sampleId, item.deviceId, item.metric, item.measuredAtEpochMillis,
                                item.sourceSha256)
                        )
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            db.close()
            stagingFile.delete()
            File(stagingFile.path + "-journal").delete()
        }
    }
}
