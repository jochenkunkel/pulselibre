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
class DatabaseBandProjectionReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun readsHalfOpenOrderedBandSeriesWithoutDuplicates() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "band-projection-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                fun row(origin: String, metric: String, at: Long, value: Double, duplicate: Int = 0) {
                    db.execSQL(
                        """INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,display_duplicate)
                           VALUES(?, 'band-a', ?, ?, ?, 'unit', ?)""",
                        arrayOf(origin, metric, at.toString(), value.toString(), duplicate.toString())
                    )
                }
                row("band", "spo2", 999, 90.0) // before the half-open start
                row("band", "spo2", 1_000, 95.0)
                row("band", "spo2", 1_500, 97.5)
                row("band", "spo2", 2_000, 91.0) // exactly at the exclusive end
                row("band", "spo2", 1_200, 98.0, duplicate = 1) // display duplicate is hidden
                row("live", "spo2", 1_300, 80.0) // other origin
                row("band", "heart_rate", 1_100, 60.0)
                row("band", "heart_rate", 1_900, 62.0)
                row("band", "respiration", 1_400, 14.0) // not requested
            }
            var helperCreations = 0
            var queries = 0
            val port = DatabaseBandProjectionReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                queryObserver = { queries++ }
            )

            val actual = port.read(
                BandProjectionReadRequest(1_000, 2_000, setOf("spo2", "heart_rate", "skin_temperature_deviation"))
            )

            assertEquals(1, helperCreations)
            assertEquals(1, queries)
            assertEquals(
                mapOf(
                    "spo2" to listOf(1_000L to 95.0, 1_500L to 97.5),
                    "heart_rate" to listOf(1_100L to 60.0, 1_900L to 62.0),
                    "skin_temperature_deviation" to emptyList()
                ),
                actual
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun emptyMetricRequestSkipsDatabase() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "band-projection-empty-").toFile()
        try {
            var helperCreations = 0
            val port = DatabaseBandProjectionReadPort(
                IsolatedContext(base, root),
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )
            val actual = port.read(BandProjectionReadRequest(1_000, 2_000, emptySet()))
            assertTrue(actual.isEmpty())
            assertEquals(0, helperCreations)
        } finally {
            root.deleteRecursively()
        }
    }
}
