package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseSleepStageReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getApplicationContext(): Context = this
    }

    @Test fun readsBoundedSleepStagePointsAsTypedRowsOnOneHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "sleep-stage-read-port-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                fun row(at: Long, value: Double, unit: String = "profile_code") {
                    db.execSQL(
                        """INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit)
                           VALUES('band','band-a','sleep_level',?,?,?)""",
                        arrayOf(at.toString(), value.toString(), unit)
                    )
                }
                row(999, 2.0)
                row(1_000, 2.0)
                row(2_500, 3.0)
                row(3_000, 4.0)
                row(3_001, 1.0)
                row(2_000, 5.0, "percent")
            }
            var helperCreations = 0
            var refreshes = 0
            val port = DatabaseSleepStageReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                refreshProjection = { refreshes++ }
            )

            val points = port.read(SleepStageReadRequest(startInclusiveMs = 1_000L, endExclusiveMs = 3_001L))

            assertEquals(1, helperCreations)
            assertEquals(1, refreshes)
            assertEquals(
                listOf(
                    ProjectionPoint(1_000L, 2.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
                    ProjectionPoint(2_000L, 5.0, "percent", origin = ProjectionOrigin.BAND_FIT),
                    ProjectionPoint(2_500L, 3.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
                    ProjectionPoint(3_000L, 4.0, "profile_code", origin = ProjectionOrigin.BAND_FIT)
                ),
                points
            )
            val mapped = SleepStages.of(points)
            assertEquals(listOf(2, 3, 4), mapped.events.map { it.code })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun canonicalDeviceSleepReadKeepsStoredOriginQualityAndDoesNotLabelGenericAsBandFit() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "sleep-stage-provenance-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val device = "canonical-sleep-device"
            val at = System.currentTimeMillis() - 3_600_000L
            val records = listOf(
                CanonicalObservationRecord(
                    deviceId = device, metric = "sleep_level", measuredAtEpochMillis = at,
                    value = 2.0, unit = "profile_code", sampleId = "sleep-1", receivedAtEpochMillis = at + 10L,
                    provenance = GenericObservationProvenance(
                        vendor = "acme", protocol = "generic-hr", sourceKind = GenericObservationSourceKind.HISTORY,
                        qualityCode = "UNATTESTED",
                    ),
                ),
                CanonicalObservationRecord(
                    deviceId = device, metric = "sleep_level", measuredAtEpochMillis = at + 1_800_000L,
                    value = 3.0, unit = "profile_code", sampleId = "sleep-2", receivedAtEpochMillis = at + 1_800_010L,
                    provenance = GenericObservationProvenance(
                        vendor = "acme", protocol = "generic-hr", sourceKind = GenericObservationSourceKind.HISTORY,
                        qualityCode = "UNATTESTED",
                    ),
                ),
            )
            assertEquals(2, DatabaseCanonicalObservationStore(context).use { it.appendAtomic(records) }.persistedCount)
            MeasurementDeviceSelectionStore.clear(context)
            assertTrue(MeasurementDeviceSelectionStore.select(context, device))
            try {
                val points = DatabaseSleepStageReadPort(context).read(
                    SleepStageReadRequest(at - 1_000L, at + 3_600_000L)
                )
                assertEquals(2, points.size)
                assertEquals(setOf(ProjectionOrigin.GENERIC_IMPORT), points.map { it.origin }.toSet())
                assertEquals(setOf("UNATTESTED"), points.map { it.qualityCode }.toSet())
                assertTrue(points.all { it.originDetail!!.contains("IMPORT (acme · generic-hr · HISTORY)") })
                val night = SleepStages.of(points)
                assertTrue(night.events.all { it.origin == ProjectionOrigin.GENERIC_IMPORT })
                assertTrue(night.events.all { it.qualityCode == "UNATTESTED" })
                assertEquals(2, night.events.size)
                assertEquals(1, SleepStages.segments(night.events).size)
            } finally {
                MeasurementDeviceSelectionStore.clear(context)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
