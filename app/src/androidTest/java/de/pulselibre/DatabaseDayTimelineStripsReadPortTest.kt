package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseDayTimelineStripsReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun readsOverlappingSleepAndActivitiesWithOneHelperAndOneRefresh() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "day-timeline-strips-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val dayStart = Instant.parse("2026-12-21T00:00:00Z").toEpochMilli()
            val dayEnd = dayStart + 24L * 3_600_000L
            val minute = 60_000L
            val hour = 60L * minute
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                fun sleep(at: Long, code: Int) {
                    db.execSQL(
                        "INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit) VALUES('band','band-a','sleep_level',?,?,'profile_code')",
                        arrayOf(at.toString(), code.toString())
                    )
                }
                sleep(dayStart - 9L * 24L * hour, 2) // outside the 8-day read window
                sleep(dayStart - 2L * hour, 2)
                sleep(dayStart - hour, 3) // ends before the day
                sleep(dayStart + hour, 4) // overlaps the day start
                sleep(dayStart + 2L * hour, 1)
                sleep(dayStart + 3L * hour, 0) // unmeasurable stage is not drawn
                sleep(dayStart + 4L * hour, 2)
                sleep(dayEnd + 10L * minute, 3) // outside the bounded query end

                fun activity(start: Long, seconds: Double) {
                    db.execSQL(
                        "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit) VALUES('band-a','activity_duration',?,?,'s')",
                        arrayOf(start.toString(), seconds.toString())
                    )
                }
                activity(dayStart - 2L * hour, 7200.0) // ends exactly at the day start
                activity(dayStart - hour, 7200.0) // overlaps the day
                activity(dayStart + 2L * hour, 3600.0)
                activity(dayEnd, 3600.0) // starts exactly at the day end
                activity(dayEnd + hour, 3600.0)
            }
            var helperCreations = 0
            var refreshCalls = 0
            val port = DatabaseDayTimelineStripsReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                refreshProjection = { refreshCalls++ }
            )

            val snapshot = port.read(DayTimelineStripRequest(dayStart, dayEnd))

            assertEquals(1, helperCreations)
            assertEquals(1, refreshCalls)
            assertEquals(
                listOf(
                    SleepStages.Segment(dayStart - hour, dayStart + hour, SleepStages.REM),
                    SleepStages.Segment(dayStart + hour, dayStart + 2L * hour, SleepStages.AWAKE),
                    SleepStages.Segment(dayStart + 3L * hour, dayStart + 4L * hour, SleepStages.LIGHT)
                ),
                snapshot.sleep
            )
            assertEquals(
                listOf(dayStart - hour, dayStart + 2L * hour).sorted(),
                snapshot.activities.map { it.startMs }.sorted()
            )
            assertEquals(listOf(7200.0, 3600.0), snapshot.activities.map { it.durationSeconds }.sortedDescending())
        } finally {
            root.deleteRecursively()
        }
    }
}
