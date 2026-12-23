package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseFitHistoryReadPortTest {
    private fun isolatedContext(base: Context, root: File) = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun observation(id: String, timestamp: Long, value: Double, ordinal: Int) =
        FitHistoricalObservations.Observation(
            metric = FitHistoricalObservations.Metric.HEART_RATE,
            timestampEpochMillis = timestamp,
            value = value,
            unit = FitHistoricalObservations.Metric.HEART_RATE.unit,
            sourceFileSha256 = sha,
            recordOrdinal = ordinal,
            globalMessageNumber = 20,
            fieldNumber = 3,
            quality = FitHistoricalObservations.Quality.PROFILE_VALID,
            idempotencyKey = id,
            duplicateFingerprint = "fingerprint-$id",
            timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
        )

    private val sha = "f".repeat(64)

    @Test fun windowReadUsesOneHelperAndLatestUsesRepositorySemantics() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-history-port-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sha,
                    fileBytes = 128,
                    relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 10_000,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        observation("a", 1_000, 70.0, 1),
                        observation("b", 2_000, 72.0, 2),
                        observation("c", 9_000, 75.0, 3)
                    ),
                    deviceKey = "fit-history-port-device"
                )
                db.writableDatabase.execSQL(
                    "INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>("fit-history-port-device", "heart_rate", 19_000L, 82.0, "bpm", "unattributed-later")
                )
            }
            var helperCreations = 0
            val port = DatabaseFitHistoryReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )
            val reader = FitHistoryReader(port)

            val snapshot = port.read(FitHistorySeriesReadRequest(
                BandSeries.HEART_RATE, Instant.ofEpochMilli(1_000), Instant.ofEpochMilli(3_000)
            ))

            assertEquals(1, helperCreations)
            assertEquals(listOf(1_000L to 70.0, 2_000L to 72.0), snapshot.rows.map { it.measuredAtMs to it.value })
            assertTrue(snapshot.available)
            assertFalse(snapshot.truncated)
            assertEquals(Instant.ofEpochMilli(9_000), snapshot.newest)
            assertTrue(snapshot.kinds.isNotEmpty())
            assertEquals(0, snapshot.duplicates)

            val window = reader.read(Instant.ofEpochMilli(1_000), Instant.ofEpochMilli(3_000))
            assertEquals(2, helperCreations)
            assertEquals(listOf(70, 72), window.points.map { it.value })

            val typed = reader.readTyped(Instant.ofEpochMilli(1_000), Instant.ofEpochMilli(3_000))
            assertEquals(3, helperCreations)
            assertEquals(listOf("a", "b"), typed.observations.map { it.sampleId })
            assertTrue(typed.observations.all { it.deviceId == "fit-history-port-device" })
            assertTrue(typed.observations.all { it.metric == "heart_rate" && it.unit == "bpm" })
            assertTrue(typed.observations.all { it.sampleId.isNotBlank() })
            assertTrue("stored validatedAt reception time is preserved, not invented",
                typed.observations.all { it.receivedAt == Instant.ofEpochMilli(10_000L) })
            assertTrue(typed.observations.all { it.provenance?.sourceFileSha256 == sha })
            assertTrue(typed.observations.all { it.provenance?.quality == "PROFILE_VALID" })
            assertTrue(typed.observations.all { it.provenance?.decoderVersion == FitHistoricalObservations.DECODER_VERSION })
            assertTrue(typed.observations.all { it.provenance?.timestampOrigin == "DIRECT" })
            assertEquals(
                listOf(1_000L to 70.0, 2_000L to 72.0),
                typed.rows.map { it.measuredAtMs to it.value },
            )
            assertEquals(typed.rows, snapshot.rows)
            assertTrue(typed.available)
            assertFalse(typed.truncated)
            assertEquals(Instant.ofEpochMilli(9_000), typed.newest)
            assertTrue(typed.kinds.isNotEmpty())
            assertEquals(0, typed.duplicates)
            assertNull(typed.snapshotVersion)
            assertEquals(FitHistoryWindowCompleteness.COMPLETE_UNPINNED, typed.completeness)

            val summary = CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val unified = UnifiedMeasurements(db.writableDatabase)
                unified.refreshForRead()
                reader.summary(unified, Instant.ofEpochMilli(1_000), Instant.ofEpochMilli(3_000))
            }
            assertEquals(4, helperCreations)
            assertTrue(summary.points.isEmpty())
            assertTrue(summary.available)
            assertEquals(Instant.ofEpochMilli(9_000), summary.newest)

            assertEquals(Instant.ofEpochMilli(9_000), port.latest(FitHistoryLatestRequest("heart_rate", Instant.ofEpochMilli(20_000))))
            assertEquals(5, helperCreations)
            assertEquals(Instant.ofEpochMilli(2_000), port.latest(FitHistoryLatestRequest("heart_rate", Instant.ofEpochMilli(8_000))))
            assertEquals(6, helperCreations)
            assertNull(port.latest(FitHistoryLatestRequest("heart_rate", Instant.ofEpochMilli(500))))
            assertEquals(7, helperCreations)
        } finally {
            root.deleteRecursively()
        }
    }
}
