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
                    ProjectionPoint(1_000L, 2.0, "profile_code"),
                    ProjectionPoint(2_000L, 5.0, "percent"),
                    ProjectionPoint(2_500L, 3.0, "profile_code"),
                    ProjectionPoint(3_000L, 4.0, "profile_code")
                ),
                points
            )
            val mapped = SleepStages.of(points)
            assertEquals(listOf(2, 3, 4), mapped.events.map { it.code })
        } finally {
            root.deleteRecursively()
        }
    }
}
