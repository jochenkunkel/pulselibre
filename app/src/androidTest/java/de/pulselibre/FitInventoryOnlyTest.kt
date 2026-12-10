package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/**
 * S10 05.12.2026: the unknown-field inventory committed each source again with no observations, which conflicts with
 * the source's complete decoder generation (IllegalStateException) and aborted the maintenance run every time.
 */
@RunWith(AndroidJUnit4::class)
class FitInventoryOnlyTest {
    private fun isolated(): Pair<Context, File> {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-inv-").toFile()
        return object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                openOrCreateDatabase(name, mode, factory, null)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                              errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        } to root
    }

    private fun field(sha: String) = FitFieldInventoryRecord(
        sourceSha256 = sha, globalMessageNumber = 20, kind = StoredFitFieldKind.STANDARD, fieldNumber = 85,
        baseTypeCode = 0x84, fieldSize = 4, developerDataIndex = null, classification = "FIELD_NOT_DECODED_BY_APP",
        definitionCount = 1, observedMessageCount = 1, validElementCount = null, invalidElementCount = null,
        decoderVersion = FitHistoricalObservations.DECODER_VERSION, profileVersion = FitHistoricalObservations.PROFILE_VERSION)

    private fun count(db: CirqaDatabase, sql: String, vararg args: String): Long =
        db.readableDatabase.rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

    @Test fun inventoryOfAnImportedSourceKeepsItsGenerationAndObservations() {
        val (context, root) = isolated()
        try {
            val sha = "a".repeat(64)
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                db.commitFitFile(
                    sourceSha256 = sha, fileBytes = 100, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 1_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(FitHistoricalObservations.Observation(
                        metric = FitHistoricalObservations.Metric.HEART_RATE, timestampEpochMillis = 1_790_000_000_000L,
                        value = 61.0, unit = "bpm", sourceFileSha256 = sha, recordOrdinal = 1, globalMessageNumber = 20,
                        fieldNumber = 3, quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                        idempotencyKey = "hr-1", duplicateFingerprint = "fingerprint-hr-1")))
                val generations = count(db, "SELECT COUNT(*) FROM fit_decoder_generations WHERE source_sha256=?", sha)
                val observations = count(db, "SELECT COUNT(*) FROM fit_generation_observations")

                assertTrue(db.recordFitFieldInventory(sha, 100, "verified_fit/$sha.fit",
                    FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION, listOf(field(sha))))
                // Repeating the scan is idempotent.
                assertTrue(db.recordFitFieldInventory(sha, 100, "verified_fit/$sha.fit",
                    FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION, listOf(field(sha))))

                assertEquals(generations, count(db, "SELECT COUNT(*) FROM fit_decoder_generations WHERE source_sha256=?", sha))
                assertEquals(observations, count(db, "SELECT COUNT(*) FROM fit_generation_observations"))
                assertEquals(85, db.storedFitUnmappedFields().single().fieldNumber)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun inventoryOfAnUnregisteredSourceCreatesNothing() {
        val (context, root) = isolated()
        try {
            val sha = "b".repeat(64)
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                assertFalse(db.recordFitFieldInventory(sha, 100, "verified_fit/$sha.fit",
                    FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION, listOf(field(sha))))
                assertEquals(0L, count(db, "SELECT COUNT(*) FROM fit_sources WHERE source_sha256=?", sha))
                assertEquals(0L, count(db, "SELECT COUNT(*) FROM fit_decoder_generations WHERE source_sha256=?", sha))
                assertTrue(db.storedFitUnmappedFields().isEmpty())
            }
        } finally { root.deleteRecursively() }
    }

    /** #875: after a re-decode under a newer generation, fields that are now read no longer count as unknown. */
    @Test fun onlyTheNewestGenerationsInventoryIsListed() {
        val (context, root) = isolated()
        try {
            val sha = "c".repeat(64)
            fun rec(fieldNumber: Int, version: String) = field(sha).copy(fieldNumber = fieldNumber, decoderVersion = version)
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                fun commit(version: String, fields: List<FitFieldInventoryRecord>) = db.commitFitFile(
                    sourceSha256 = sha, fileBytes = 100, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 1_000, decoderVersion = version,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION, observations = emptyList(),
                    deviceMetadata = emptyList(), unmappedFields = fields, deviceKey = "test",
                    reviewCandidates = emptyList(), decodedFields = emptyList())
                commit("9", listOf(rec(85, "9"), rec(86, "9")))
                assertEquals(listOf(85, 86), db.storedFitUnmappedFields().map { it.fieldNumber })
                commit("10", listOf(rec(86, "10")))
                assertEquals(listOf(86), db.storedFitUnmappedFields().map { it.fieldNumber })
                // field 85 stays stored (nothing is deleted); 86 was updated in place
                assertEquals(2L, count(db, "SELECT COUNT(*) FROM fit_unmapped_fields WHERE source_sha256=?", sha))
            }
        } finally { root.deleteRecursively() }
    }
}
