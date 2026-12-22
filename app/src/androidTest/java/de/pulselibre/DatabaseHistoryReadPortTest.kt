package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseHistoryReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun matchesReaderForBoundedDayWindowOnOneHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "history-read-port-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val now = Instant.parse("2026-11-17T12:00:00Z")
            fun row(time: Instant, service: Int, field: String, value: Int) =
                """{"schema":1,"type":"reading","received_at_utc":"$time","service":$service,"$field":$value}"""
            CirqaDatabase(context).use { db ->
                listOf(
                    row(now.minusSeconds(1), 6, "bpm", 71),
                    row(now.minusSeconds(60), 19, "spo2_percent", 97),
                    row(now.minusSeconds(3600), 6, "bpm", 75),
                    row(now, 7, "steps", 20)
                ).forEach { assertTrue(db.insertLine(it)) }
            }
            var helperCreations = 0
            val port = DatabaseHistoryReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )

            val snapshot = port.read(HistoryReadRequest(HistoryRange.DAY, now, 0, null), null)

            assertEquals(1, helperCreations)
            val direct = CirqaHistoryReader(context).read(HistoryRange.DAY, now)
            assertEquals(direct, snapshot)
            assertEquals(2, snapshot.liveHeartRateCount)
            assertEquals(2, snapshot.chartSeries?.get("heart_rate")?.count)
            assertEquals(1, snapshot.chartSeries?.get("spo2")?.count)
        } finally {
            root.deleteRecursively()
        }
    }
}
