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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/** Owner 29.11.2026: discarding FIT raw fields / originals keeps the values, backups and re-imports consistent. */
@RunWith(AndroidJUnit4::class)
class FitStorageDiscardTest {
    private val sha = "%064x".format(77)

    private fun commit(db: CirqaDatabase) {
        val t0 = 1_790_000_000_000L
        val observations = (0 until 20).map { i ->
            FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE, timestampEpochMillis = t0 + i * 15_000L,
                value = 60.0 + i, unit = "bpm", sourceFileSha256 = sha, recordOrdinal = i + 1,
                globalMessageNumber = 55, fieldNumber = 27, quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                idempotencyKey = "discard-$i", duplicateFingerprint = "discard-fp-$i"
            )
        }
        val fields = (0 until 50).map { i ->
            FitHistoricalObservations.DecodedField(
                sourceFileSha256 = sha, recordOrdinal = i / 5 + 1, globalMessageNumber = 55, fieldNumber = i % 5,
                fieldKind = "STANDARD", baseTypeCode = 2, fieldSize = 4, developerDataIndex = null, bigEndian = false,
                rawBytes = byteArrayOf(i.toByte(), 1, 2, 3), timestampEpochMillis = t0 + (i / 5) * 60_000L,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
            )
        }
        db.commitFitFile(
            sourceSha256 = sha, fileBytes = 1_000, relativePath = "verified_fit/$sha.fit", validatedAtEpochMillis = t0,
            decoderVersion = FitHistoricalObservations.DECODER_VERSION, profileVersion = FitHistoricalObservations.PROFILE_VERSION,
            observations = observations, deviceMetadata = emptyList(), reviewCandidates = emptyList(), decodedFields = fields
        )
    }

    @Test fun discardedRawFieldsKeepValuesBackupAndReimport() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-discard-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                commit(db)
                assertEquals(50L, db.fitRawFieldSize().first)
                assertEquals(50L, db.discardFitRawFields())
                assertEquals(0L, db.fitRawFieldSize().first)
                commit(db) // the same file again: accepted, fields stay discarded
                assertEquals(0L, db.fitRawFieldSize().first)
                val values = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM fit_generation_observations", null)
                    .use { it.moveToFirst(); it.getLong(0) }
                assertEquals(20L, values)
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }
            CirqaDatabase(context).use { db -> assertEquals(0L, db.fitRawFieldSize().first) }
        } finally { root.deleteRecursively() }
    }

    @Test fun discardedOriginalLeavesMarkerAndValues() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-orig-").toFile()
        val context = isolated(base, root)
        try {
            val fitRoot = File(root, "verified_fit").apply { mkdirs() }
            File(fitRoot, "$sha.fit").writeBytes(ByteArray(1_000) { 7 })
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                commit(db)
                assertEquals(1, db.fitOriginalSize(fitRoot).first)
                assertEquals(1, db.discardFitOriginals(fitRoot))
                assertFalse(File(fitRoot, "$sha.fit").exists())
                assertEquals("1000", File(fitRoot, "$sha.fit.discarded").readText())
                assertEquals(0, db.fitOriginalSize(fitRoot).first)
                assertTrue(db.readableDatabase.rawQuery("SELECT COUNT(*) FROM fit_generation_observations", null)
                    .use { it.moveToFirst(); it.getLong(0) } == 20L)
            }
        } finally { root.deleteRecursively() }
    }

    private fun isolated(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
