package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** #810 step 4: thinning keeps rollups, survives backup/restore and is not refilled by a re-import. */
@RunWith(AndroidJUnit4::class)
class ObservationThinningTest {
    private val sha = "%064x".format(810)
    private val zone = ZoneId.systemDefault()
    private val now = System.currentTimeMillis()
    // noon of a day 20 days ago: the hour of test data never crosses midnight (the CI once ran at 23:30 and got two days)
    private val old = java.time.Instant.ofEpochMilli(now - 20L * 86_400_000L).atZone(zone).toLocalDate().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun commit(db: CirqaDatabase) = db.commitFitFile(
        sourceSha256 = sha, fileBytes = 1_000, relativePath = "verified_fit/$sha.fit", validatedAtEpochMillis = old,
        decoderVersion = FitHistoricalObservations.DECODER_VERSION, profileVersion = FitHistoricalObservations.PROFILE_VERSION,
        observations = (0 until 60).map { i ->
            FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE, timestampEpochMillis = old + i * 60_000L,
                value = 60.0 + i % 20, unit = "bpm", sourceFileSha256 = sha, recordOrdinal = i + 1, globalMessageNumber = 55,
                fieldNumber = 27, quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT, idempotencyKey = "thin-$i", duplicateFingerprint = "thin-fp-$i")
        }, deviceMetadata = emptyList(), reviewCandidates = emptyList())

    private fun SQLiteDatabase.count(sql: String) = rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

    @Test fun thinningKeepsRollupsAndBackups() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "thin-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied(); commit(db)
                val w = db.writableDatabase
                ObservationRollups.update(w, zone, now)
                val dayMean = w.rawQuery("SELECT value_sum / value_count FROM observation_rollups WHERE tier_hours = 24", null).use { it.moveToFirst(); it.getDouble(0) }
                // no retention configured: nothing goes
                assertEquals(0L, ObservationRollups.thin(w, zone, now, ObservationRollups.Retention(0, 30, 365)))
                assertEquals(60L, w.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
                assertEquals(60L, ObservationRollups.thin(w, zone, now, ObservationRollups.Retention(7, 30, 365)))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM fit_generation_observations"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM fit_observation_provenance"))
                assertTrue(w.count("SELECT COUNT(*) FROM observation_rollups WHERE tier_hours = 24") == 1L)
                commit(db) // the same file again: thinned values stay out, no conflict
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric = 'heart_rate'"))
                ObservationRollups.update(w, zone, now + 1_000) // must not wipe the thinned day's rollups
                // #810 step 5: history/export get the finest tier for the thinned day, without overlapping buckets
                val shown = ObservationRollups.forDisplay(w, old - 86_400_000L, now)
                val describe = shown.joinToString { "${it.metric}/${it.tierHours}h@${it.startMs}-${it.endMs} n=${it.count}" }
                assertTrue("empty", shown.isNotEmpty())
                assertTrue("not finest tier: $describe", shown.all { it.tierHours == 1 })
                assertTrue("overlap: $describe", shown.zipWithNext().all { (a, b) -> a.endMs <= b.startMs || a.metric != b.metric })
                assertEquals(60L, shown.filter { it.metric == "heart_rate" }.sumOf { it.count })
                assertEquals(dayMean, w.rawQuery("SELECT value_sum / value_count FROM observation_rollups WHERE tier_hours = 24", null).use { it.moveToFirst(); it.getDouble(0) }, 1e-9)
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { db ->
                assertEquals(1L, db.readableDatabase.count("SELECT COUNT(*) FROM observation_rollups WHERE tier_hours = 24"))
                assertTrue(ObservationRollups.rawCutoff(db.readableDatabase) > 0)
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
