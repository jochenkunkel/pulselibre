package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.core.WearableAdapterRegistry
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic two-device boundary proof for Garmin/FIT rows and canonical readers (no hardware/data). */
@RunWith(AndroidJUnit4::class)
class GarminDeviceBoundaryInstrumentedTest {
    private class Isolated(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val prefs = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "garmin-boundary-${root.name}-$name"
            prefs += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            prefs.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun commitHeartRate(context: Context, deviceKey: String, sha: String, atMs: Long, value: Double, sample: String) {
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val written = db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 128,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = atMs + 50,
                decoderVersion = "garmin-boundary-decoder",
                profileVersion = "garmin-boundary-profile",
                observations = listOf(FitHistoricalObservations.Observation(
                    metric = FitHistoricalObservations.Metric.HEART_RATE,
                    timestampEpochMillis = atMs,
                    value = value,
                    unit = "bpm",
                    sourceFileSha256 = sha,
                    recordOrdinal = 1,
                    globalMessageNumber = 20,
                    fieldNumber = 3,
                    quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = sample,
                    duplicateFingerprint = "fp-$sample",
                )),
                deviceMetadata = emptyList(),
                unmappedFields = emptyList(),
                deviceKey = deviceKey,
                reviewCandidates = emptyList(),
                decodedFields = emptyList(),
            )
            assertEquals("synthetic FIT row must commit for $deviceKey", 1, written)
        }
    }

    private fun heartRate(summary: CirqaDashboardReader.Summary): String =
        summary.metrics.single { it.title == "Herzfrequenz" }.value

    @Test
    fun twoSyntheticGarminFitDevicesAreSelectableWithoutMixingAndLegacyCirqaFitStaysDefault() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "garmin-boundary-").toFile()
        val context = Isolated(base, root)
        val now = Instant.parse("2026-12-29T10:00:00Z")
        val at = now.minusSeconds(600).toEpochMilli()
        try {
            commitHeartRate(context, "garmin-device-a", "1".repeat(64), at, 72.0, "a-hr")
            commitHeartRate(context, "garmin-device-b", "2".repeat(64), at, 88.0, "b-hr")
            commitHeartRate(context, "cirqa-fit", "3".repeat(64), at, 60.0, "legacy-hr")

            val snapshot = MeasurementDeviceDirectory.snapshot(context, WearableAdapterRegistry(emptyList()))
            assertEquals(DeviceDirectoryLoadState.LOADED, snapshot.storedState)
            assertEquals(setOf("garmin-device-a", "garmin-device-b"), snapshot.choices.map { it.deviceId }.toSet())
            for (choice in snapshot.choices) {
                assertTrue(choice.stored)
                assertFalse(choice.registered)
                assertEquals(DeviceConnectionStatus.UNKNOWN, choice.connection)
                assertEquals(DeviceCapabilityState.UNKNOWN, choice.capabilities)
            }
            assertFalse("legacy CIRQA FIT key must not appear as a separate device",
                snapshot.choices.any { it.deviceId == "cirqa-fit" })

            assertTrue(MeasurementDeviceSelectionStore.select(context, "garmin-device-a"))
            val dashboardA = CirqaDashboardReader(context).read(now)
            assertEquals("garmin-device-a", dashboardA.canonicalDeviceId)
            assertEquals("72 bpm", heartRate(dashboardA))
            val historyA = CirqaHistoryReader(context).read(HistoryRange.DAY, now)
            assertEquals("garmin-device-a", historyA.selectedDeviceId)
            assertEquals(1, historyA.chartSeries?.get("heart_rate")?.count)
            assertEquals(72.0, historyA.chartSeries!!.getValue("heart_rate").buckets.single().median, 0.0)

            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val reader = CanonicalDeviceObservationReader(context)
                val rowsA = reader.readRange(db.readableDatabase, "garmin-device-a", "heart_rate", at - 1, at + 1)
                val rowsB = reader.readRange(db.readableDatabase, "garmin-device-b", "heart_rate", at - 1, at + 1)
                assertEquals(listOf("a-hr"), rowsA.map { it.sampleId })
                assertEquals(listOf(72.0), rowsA.map { it.normalizedValue })
                assertEquals(listOf("b-hr"), rowsB.map { it.sampleId })
                assertEquals(listOf(88.0), rowsB.map { it.normalizedValue })
            }

            assertTrue(MeasurementDeviceSelectionStore.select(context, "garmin-device-b"))
            val dashboardB = CirqaDashboardReader(context).read(now)
            assertEquals("garmin-device-b", dashboardB.canonicalDeviceId)
            assertEquals("88 bpm", heartRate(dashboardB))
            assertFalse(dashboardB.metrics.any { it.value.startsWith("72") || it.value.startsWith("60") })

            assertTrue(MeasurementDeviceSelectionStore.clear(context))
            val default = CirqaDashboardReader(context).read(now)
            assertNull(default.canonicalDeviceId)
            assertEquals("Keine Messdaten", heartRate(default))
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            context.cleanup()
        }
    }
}
