package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseWearableStatusReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private fun reading(time: String, service: Int, fields: String) =
        """{"schema":1,"type":"reading","received_at_utc":"$time","service":$service$fields}"""

    @Test fun readsRespirationPulseAndNewestLiveBatteryOnOneHelperWithFourQueries() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "wearable-status-port-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                listOf(
                    reading("2026-12-22T11:58:00Z", 6, ""","bpm":65"""),
                    reading("2026-12-22T11:59:00Z", 6, ""","bpm":500"""),
                    reading("2026-12-22T11:59:30Z", 21, ""","breaths_per_min":14"""),
                    reading("2026-12-22T12:00:00Z", 21, ""","breaths_per_min":15"""),
                    reading("2026-12-22T12:00:00Z", 7, ""","steps":100""")
                ).forEach { assertTrue(helper.insertLine(it)) }
                fun metadata(field: String, value: String, source: String, observedAt: Long) {
                    db.execSQL(
                        "INSERT INTO live_device_metadata(field_key,value_text,unit,source,observed_at_ms,stored_at_ms) VALUES(?,?,?,?,?,?)",
                        arrayOf(field, value, null, source, observedAt.toString(), observedAt.toString())
                    )
                }
                metadata("battery_level_percent", "67", "GATT_BATTERY", 12_000)
                metadata("battery_status", "CHARGING", "GATT_BATTERY", 11_500)
                metadata("firmware_version", "1.2.3", "GATT_DEVICE_INFO", 10_000)
                val sourceSha = "a".repeat(64)
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sourceSha, "1", "fit/a.fit", "1000", "1", "1")
                )
                db.execSQL(
                    "INSERT INTO fit_device_metadata(source_sha256,record_ordinal,observed_at_ms,battery_status_code,battery_level_percent) VALUES(?,?,?,?,?)",
                    arrayOf(sourceSha, "1", "11000", "6", "50")
                )
            }
            var helperCreations = 0
            var queries = 0
            val port = DatabaseWearableStatusReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                queryObserver = { queries++ }
            )

            val inputs = readWearableStatusOrNull(port)!!

            assertEquals(1, helperCreations)
            assertEquals(4, queries)
            assertEquals(RespirationSample(Instant.parse("2026-12-22T12:00:00Z").toEpochMilli(), 15.0), inputs.respiration)
            assertEquals(Instant.parse("2026-12-22T11:58:00Z").toEpochMilli(), inputs.lastPulseMs)
            val battery = inputs.battery!!
            assertEquals(67, battery.percent)
            assertEquals("GATT_BATTERY", battery.source)
            assertEquals("CHARGING", battery.statusLabel)
            assertEquals(12_000L, battery.observedAtMs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fallsBackToFitBatteryAndReturnsNullsWhenMissing() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "wearable-status-fallback-").toFile()
        try {
            val context = IsolatedContext(base, root)
            var helperCreations = 0
            var queries = 0
            fun port() = DatabaseWearableStatusReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) },
                queryObserver = { queries++ }
            )

            val empty = port().read()

            assertNull(empty.respiration)
            assertNull(empty.lastPulseMs)
            assertNull(empty.battery)
            assertEquals(1, helperCreations)
            assertEquals(4, queries)

            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                val sourceSha = "b".repeat(64)
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sourceSha, "1", "fit/b.fit", "1000", "1", "1")
                )
                db.execSQL(
                    "INSERT INTO fit_device_metadata(source_sha256,record_ordinal,observed_at_ms,battery_status_code,battery_level_percent) VALUES(?,?,?,?,?)",
                    arrayOf(sourceSha, "1", "5000", "6", "42")
                )
            }

            val fitOnly = port().read()

            assertNull(fitOnly.respiration)
            assertNull(fitOnly.lastPulseMs)
            assertEquals(BatteryReading(42, 6, 5_000L), fitOnly.battery)
            assertEquals(2, helperCreations)
            assertEquals(8, queries)
        } finally {
            root.deleteRecursively()
        }
    }
}
