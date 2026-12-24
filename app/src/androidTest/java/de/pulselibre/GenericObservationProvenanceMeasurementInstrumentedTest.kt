package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * S2 size/performance measurement at 10,000 and 100,000 synthetic observations. Measures additive generic
 * provenance table overhead, bulk insert time, backup size/time, and latest/page read time on isolated SQLite;
 * no device, BLE, hardware or energy claim.
 */
@RunWith(AndroidJUnit4::class)
class GenericObservationProvenanceMeasurementInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        private val prefix = "s2-m-${root.name}"
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
            base.getSharedPreferences("${prefix}_$name", mode)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPrefs() {
            base.getSharedPreferences("${prefix}_local_personal_profile", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun measuresGenericProvenanceSizeAndPerformanceAt10kAnd100kSyntheticObservations() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        for (count in listOf(10_000, 100_000)) {
            val root = Files.createTempDirectory(base.cacheDir.toPath(), "s2-measure-$count-").toFile()
            val context = IsolatedContext(base, root)
            val device = "measure-device"
            val farFuture = Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
            val startMs = 1_700_000_000_000L
            try {
                val baselineStart = System.nanoTime()
                CirqaDatabase(context).use { database ->
                    database.ensureHistoricalStoreCopied()
                    val db = database.writableDatabase
                    db.beginTransaction()
                    try {
                        val insert = db.compileStatement(
                            """INSERT INTO observations
                               (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                               VALUES(?, 'heart_rate', ?, ?, 'bpm', ?, ?)"""
                        )
                        for (i in 0 until count) {
                            val at = startMs + i * 1_000L
                            insert.clearBindings()
                            insert.bindString(1, device)
                            insert.bindLong(2, at)
                            insert.bindDouble(3, 70.0 + (i % 20))
                            insert.bindString(4, "measure-$i")
                            insert.bindLong(5, at + 100L)
                            insert.executeInsert()
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                val baselineInsertMs = (System.nanoTime() - baselineStart) / 1_000_000.0
                val dbFile = context.getDatabasePath("cirqa_measurements.db")
                val baselineBytes = dbFile.length()

                val provenanceStart = System.nanoTime()
                CirqaDatabase(context).use { database ->
                    val db = database.writableDatabase
                    db.beginTransaction()
                    try {
                        val insert = db.compileStatement(
                            """INSERT INTO generic_observation_provenance
                               (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                                source_kind, quality_code, time_basis, schema_version)
                               VALUES(?, 'heart_rate', ?, ?, 'measure-vendor', 'measure-protocol', 'measure-1',
                                      ?, 'UNATTESTED', 'SYNTHETIC_CLOCK', 1)"""
                        )
                        for (i in 0 until count) {
                            val at = startMs + i * 1_000L
                            insert.clearBindings()
                            insert.bindString(1, device)
                            insert.bindLong(2, at)
                            insert.bindString(3, "measure-$i")
                            insert.bindString(4, if (i % 2 == 0) "HISTORY" else "LIVE")
                            insert.executeInsert()
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                val provenanceInsertMs = (System.nanoTime() - provenanceStart) / 1_000_000.0
                val withProvBytes = dbFile.length()
                val deltaBytes = withProvBytes - baselineBytes

                val latestStart = System.nanoTime()
                val latest = HistoricalObservationRepository(context).latest(
                    LatestHistoricalObservationQuery("heart_rate", deviceId = device,
                        source = HistoricalObservationSource.GENERIC)
                )
                val latestQueryMs = (System.nanoTime() - latestStart) / 1_000_000.0
                assertNotNull(latest)
                assertEquals(HistoricalObservationSource.GENERIC, latest!!.source)
                assertEquals("measure-vendor", latest.genericProvenance?.vendor)
                assertEquals("measure-protocol", latest.genericProvenance?.protocol)
                assertEquals("UNATTESTED", latest.genericProvenance?.qualityCode)
                assertEquals("SYNTHETIC_CLOCK", latest.genericProvenance?.timeBasis)

                val backupStart = System.nanoTime()
                val output = ByteArrayOutputStream()
                val report = DatabaseBackup.write(context, output)
                val backupMs = (System.nanoTime() - backupStart) / 1_000_000.0
                val backupBytes = output.size().toLong()
                assertEquals(count.toLong(), report.canonicalReadings)
                assertEquals(count.toLong(), report.genericProvenance)
                assertTrue("provenance table increases isolated database size", deltaBytes > 0L)
                assertTrue("backup archive is non-empty", backupBytes > 1_000L)

                println(
                    "S2_GENERIC_PROVENANCE_MEASURE count=$count baselineDbBytes=$baselineBytes " +
                        "withProvenanceDbBytes=$withProvBytes provenanceDeltaBytes=$deltaBytes " +
                        "provenanceBytesPerRow=${String.format(Locale.ROOT, "%.1f", deltaBytes.toDouble() / count)} " +
                        "baselineInsertMs=${String.format(Locale.ROOT, "%.1f", baselineInsertMs)} " +
                        "provenanceInsertMs=${String.format(Locale.ROOT, "%.1f", provenanceInsertMs)} " +
                        "latestQueryMs=${String.format(Locale.ROOT, "%.2f", latestQueryMs)} " +
                        "backupMs=${String.format(Locale.ROOT, "%.1f", backupMs)} backupBytes=$backupBytes " +
                        "scope=synthetic_sqlite_backup_query_no_hardware_no_energy"
                )
            } finally {
                context.clearPrefs()
                root.deleteRecursively()
                System.gc()
            }
        }
    }
}
