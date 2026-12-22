package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseDeviceBatteryReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun newestNonNullFitBatteryMatchesExistingQuery() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "device-battery-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { db ->
                val writable = db.writableDatabase
                val sha = "a".repeat(64)
                writable.execSQL(
                    "INSERT INTO fit_sources(source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version) VALUES (?,?,?,?,?,?)",
                    arrayOf(sha, "1", "fit/a.fit", "1000", "1", "1")
                )
                fun row(ordinal: Int, observed: Long?, status: Int?, level: Int?) {
                    writable.execSQL(
                        "INSERT INTO fit_device_metadata(source_sha256, record_ordinal, observed_at_ms, battery_status_code, battery_level_percent) VALUES (?,?,?,?,?)",
                        arrayOf(sha, ordinal.toString(), observed?.toString(), status?.toString(), level?.toString())
                    )
                }
                row(1, 500, 6, 37)
                row(2, 700, null, 88)
                row(3, 900, 2, null)
                row(4, null, 1, 50)
            }

            val port = DatabaseDeviceBatteryReadPort(context)
            assertEquals(BatteryReading(88, null, 700), port.read())
            assertEquals(BatteryReading(88, null, 700), DeviceBatteryReader.read(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun missingBatteryRowReturnsNull() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "device-battery-empty-").toFile()
        try {
            val port = DatabaseDeviceBatteryReadPort(IsolatedContext(base, root))
            assertNull(port.read())
        } finally {
            root.deleteRecursively()
        }
    }
}
