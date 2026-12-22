package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseHrvSummaryProjectionReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun readsHalfOpenOrderedSeriesAcrossOriginsWithoutDuplicates() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "hrv-summary-projection-").toFile()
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
                row("band", HrvBandSummary.LAST_NIGHT, 999, 40.0) // before the half-open start
                row("band", HrvBandSummary.LAST_NIGHT, 1_000, 50.0)
                row("band", HrvBandSummary.WEEKLY, 1_010, 45.0)
                row("live", HrvBandSummary.LAST_NIGHT, 1_020, 55.0) // seriesRows has no origin filter
                row("band", HrvBandSummary.WEEKLY, 1_030, 49.0, duplicate = 1) // display duplicate is hidden
                row("band", "heart_rate", 1_040, 70.0) // not requested
                row("band", HrvBandSummary.LAST_NIGHT, 2_000, 60.0) // exactly at the exclusive end
            }
            var helperCreations = 0
            var refreshes = 0
            val port = DatabaseHrvSummaryProjectionReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                refreshProjection = { refreshes++ }
            )

            val rows = port.read(
                HrvSummaryProjectionReadRequest(1_000, 2_000, HrvBandSummary.METRICS)
            )

            assertEquals(1, helperCreations)
            assertEquals(1, refreshes)
            assertEquals(
                listOf(
                    HrvProjectionRow(HrvBandSummary.LAST_NIGHT, 1_000, 50.0),
                    HrvProjectionRow(HrvBandSummary.WEEKLY, 1_010, 45.0),
                    HrvProjectionRow(HrvBandSummary.LAST_NIGHT, 1_020, 55.0)
                ),
                rows
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
