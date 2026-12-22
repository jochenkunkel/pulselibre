package de.pulselibre.activities

import de.pulselibre.ProjectionPoint

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.CirqaDatabase
import de.pulselibre.UnifiedMeasurements
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseSportRecognitionSignalsReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private fun row(
        db: android.database.sqlite.SQLiteDatabase,
        origin: String,
        metric: String,
        at: Long,
        value: Double,
        unit: String,
        duplicate: Int = 0
    ) {
        db.execSQL(
            """INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,display_duplicate)
               VALUES(?,'band-a',?,?,?,?,?)""",
            arrayOf(origin, metric, at.toString(), value.toString(), unit, duplicate.toString())
        )
    }

    @Test fun readsBandHeartRateSpeedAndExtendedLiveStepsWindowOnOneHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "sport-signals-band-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                row(db, "band", "heart_rate", 110_000, 70.0, "bpm")
                row(db, "band", "heart_rate", 115_000, 130.0, "bpm", duplicate = 1)
                row(db, "band", "heart_rate", 120_000, 80.0, "bpm")
                row(db, "live", "bpm", 115_000, 90.0, "bpm") // hidden by non-empty BAND series
                row(db, "band", "speed", 130_000, 2.5, "m/s")
                row(db, "live", "speed", 131_000, 3.0, "m/s") // not an athlete signal
                row(db, "live", "steps", 39_999, 1.0, "count")
                row(db, "live", "steps", 40_000, 2.0, "count")
                row(db, "live", "steps", 219_999, 3.0, "count")
                row(db, "live", "steps", 220_000, 4.0, "count")
                row(db, "band", "steps", 50_000, 9.0, "count")
            }
            var helperCreations = 0
            var queries = 0
            val port = DatabaseSportRecognitionSignalsReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                queryObserver = { queries++ }
            )

            val signals = port.read(SportRecognitionSignalsRequest(100_000L, 160_000L))

            assertEquals(1, helperCreations)
            assertEquals(3, queries)
            assertEquals(
                listOf(ProjectionPoint(110_000L, 70.0, "bpm"), ProjectionPoint(120_000L, 80.0, "bpm")),
                signals.heartRate
            )
            assertEquals(listOf(ProjectionPoint(130_000L, 2.5, "m/s")), signals.speed)
            assertEquals(
                listOf(
                    ProjectionPoint(40_000L, 2.0, "count"),
                    ProjectionPoint(219_999L, 3.0, "count")
                ),
                signals.steps
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fallsBackToLiveBpmWhenBandHeartRateIsEmpty() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "sport-signals-live-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                row(db, "live", "bpm", 110_000, 65.0, "bpm")
            }
            var helperCreations = 0
            var queries = 0
            val port = DatabaseSportRecognitionSignalsReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                queryObserver = { queries++ }
            )

            val signals = port.read(SportRecognitionSignalsRequest(100_000L, 160_000L))

            assertEquals(1, helperCreations)
            assertEquals(4, queries)
            assertEquals(listOf(ProjectionPoint(110_000L, 65.0, "bpm")), signals.heartRate)
            assertTrue(signals.speed.isEmpty())
            assertTrue(signals.steps.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
