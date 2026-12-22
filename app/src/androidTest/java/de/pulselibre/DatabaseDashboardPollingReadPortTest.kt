package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseDashboardPollingReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private fun reading(service: Int, time: String, fields: String) =
        """{"schema":1,"type":"reading","received_at_utc":"$time","service":$service$fields}"""

    @Test fun readsEventsStatusAgeMetadataAndFitVersionOnTheProvidedHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-polling-port-").toFile()
        val context = IsolatedContext(base, root)
        val helper = CirqaDatabase(context)
        try {
            assertTrue(helper.insertLine(reading(6, "2026-12-22T11:58:00Z", ""","bpm":65""")))
            assertTrue(helper.insertLine(reading(7, "2026-12-22T11:59:00Z", ""","steps":100""")))
            assertTrue(helper.insertLine(reading(6, "2026-12-22T12:00:00Z", ""","bpm":70""")))
            val db = helper.writableDatabase
            fun metadata(field: String, value: String, observedAt: Long, storedAt: Long) {
                db.execSQL(
                    "INSERT INTO live_device_metadata(field_key,value_text,unit,source,observed_at_ms,stored_at_ms) VALUES(?,?,?,?,?,?)",
                    arrayOf(field, value, null, "GATT_BATTERY", observedAt.toString(), storedAt.toString())
                )
            }
            metadata("battery_level_percent", "55", 1_000, 1_000)
            metadata("battery_status", "6", 1_100, 2_000)
            metadata("firmware_version", "9", 1_200, 9_999)
            val sha = "a".repeat(64)
            db.execSQL(
                "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                arrayOf(sha, "1", "fit/a.fit", "1000", "1", "1")
            )
            fun fitRow(ordinal: Int, observed: Long, version: String, product: String?) {
                db.execSQL(
                    "INSERT INTO fit_device_metadata(source_sha256,record_ordinal,observed_at_ms,software_version,product_code) VALUES(?,?,?,?,?)",
                    arrayOf(sha, ordinal.toString(), observed.toString(), version, product)
                )
            }
            fitRow(1, 5_000, "1.25", "100")
            fitRow(2, 6_000, "9.0", null)
            fitRow(3, 4_000, "2.0", "200")
            var providerCalls = 0
            val port = DatabaseDashboardPollingReadPort { providerCalls++; helper }

            assertEquals(3L, port.latestEventId())
            assertEquals(2_000L, port.latestDeviceStatusReceivedAtMs())
            assertEquals(helper.latestLiveDeviceMetadata(), port.latestLiveDeviceMetadata())
            val fitVersion = port.latestFitSoftwareVersion()
            assertEquals(helper.latestFitSoftwareVersion(), fitVersion)
            assertEquals(5_000L, fitVersion!!.observedAtMs)
            assertEquals("1.25", fitVersion.valueText)
            assertEquals(4, providerCalls)
        } finally {
            helper.close()
            root.deleteRecursively()
        }
    }

    @Test fun emptyDatabaseReturnsZeroAndNullsWithOneProvidedHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-polling-empty-").toFile()
        val context = IsolatedContext(base, root)
        val helper = CirqaDatabase(context)
        try {
            var providerCalls = 0
            val port = DatabaseDashboardPollingReadPort { providerCalls++; helper }
            assertEquals(0L, port.latestEventId())
            assertNull(port.latestDeviceStatusReceivedAtMs())
            assertTrue(port.latestLiveDeviceMetadata().isEmpty())
            assertNull(port.latestFitSoftwareVersion())
            assertEquals(4, providerCalls)
        } finally {
            helper.close()
            root.deleteRecursively()
        }
    }
}
