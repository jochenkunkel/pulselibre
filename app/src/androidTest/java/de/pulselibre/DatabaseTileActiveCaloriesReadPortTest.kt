package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseTileActiveCaloriesReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private fun insertFixture(
        context: Context,
        dayStart: Long,
        hour: Long,
        endAt: Long,
        secondHourCalories: Double = 140.0
    ) {
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            val activeSha = "a".repeat(64)
            val inactiveSha = "c".repeat(64)
            val activeGen = "1".repeat(64)
            val inactiveGen = "2".repeat(64)
            for ((sha, path) in listOf(activeSha to "fit/a.fit", inactiveSha to "fit/c.fit")) {
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sha, "1", path, "1000", "1", "1")
                )
            }
            for ((gen, sha) in listOf(activeGen to activeSha, inactiveGen to inactiveSha)) {
                db.execSQL(
                    "INSERT INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,decoded_field_count,completed_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(gen, sha, "1", "1", "b".repeat(64), "4", "0", "1000")
                )
            }
            db.execSQL(
                "INSERT INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)",
                arrayOf(activeSha, activeGen)
            )
            var sample = 0
            fun observation(gen: String, at: Long, ordinal: Int, metric: String, value: Double, field: Int) {
                sample++
                db.execSQL(
                    """INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,
                       received_at_ms,record_ordinal,global_message_number,field_number,quality,timestamp_origin)
                       VALUES(?,?,?,?,?,?,?,?,?,55,?,'PROFILE_VALID','DIRECT')""",
                    arrayOf(gen, "sample-$sample", "band-a", metric, at.toString(), value.toString(), "unit",
                        null, ordinal.toString(), field.toString())
                )
            }
            fun counter(gen: String, at: Long, calories: Double, activityType: Double, baseOrdinal: Int) {
                observation(gen, at, baseOrdinal, "active_calories", calories, 19)
                observation(gen, at, baseOrdinal + 1, "monitoring_activity_type", activityType, 5)
            }
            // Midnight closing record belongs to the previous local day and must not count today.
            counter(activeGen, dayStart, 30.0, 6.0, 100)
            counter(activeGen, dayStart + hour, 100.0, 6.0, 110)
            counter(activeGen, dayStart + 2 * hour, secondHourCalories, 6.0, 120)
            // End boundary is inclusive in the existing query.
            counter(activeGen, endAt, 180.0, 6.0, 130)
            // Inactive generation must be ignored.
            counter(inactiveGen, dayStart + hour, 999.0, 6.0, 200)
        }
    }

    private val day = LocalDate.of(2026, 10, 10)
    private val zone = ZoneOffset.UTC
    private val hour = 3_600_000L
    private val dayStart = day.atStartOfDay(zone).toInstant().toEpochMilli()

    @Test fun readsCounterWithLocalDayFilterAndMonotonicTotal() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "tile-active-calories-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val endAt = dayStart + 20 * hour
            insertFixture(context, dayStart, hour, endAt)
            var helperCreations = 0
            var queries = 0
            val port = DatabaseTileActiveCaloriesReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                queryObserver = { queries++ }
            )

            val snapshot = port.read(TileActiveCaloriesReadRequest(dayStart, endAt, day, zone))

            assertEquals(1, helperCreations)
            assertEquals(1, queries)
            assertEquals(MonitoringDailyTotals.DayTotal(day, 180.0, 1, true), snapshot.dayTotal)
            assertEquals(endAt, snapshot.latestMs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun decreasingCounterSuppressesDayTotalButKeepsLatestSample() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "tile-active-calories-decrease-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val endAt = dayStart + 20 * hour
            insertFixture(context, dayStart, hour, endAt, secondHourCalories = 80.0)
            val port = DatabaseTileActiveCaloriesReadPort(context)

            val snapshot = port.read(TileActiveCaloriesReadRequest(dayStart, endAt, day, zone))

            assertNull(snapshot.dayTotal)
            assertEquals(endAt, snapshot.latestMs)
        } finally {
            root.deleteRecursively()
        }
    }
}
