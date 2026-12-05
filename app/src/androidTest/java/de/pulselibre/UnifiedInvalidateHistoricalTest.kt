package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class UnifiedInvalidateHistoricalTest {
    @Test fun deletionKeepsLiveProjectionAndOnlyForcesHistoricalRebuild() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE unified_state(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
            db.execSQL("CREATE TABLE unified_measurements(origin TEXT, metric TEXT)")
            db.execSQL("INSERT INTO unified_state VALUES('schema','4'),('live_event_id','99'),('historical_signature','x')")
            db.execSQL("INSERT INTO unified_measurements VALUES('live','bpm'),('band','heart_rate')")
            UnifiedMeasurements.invalidateHistorical(db)
            val keys = db.rawQuery("SELECT key FROM unified_state ORDER BY key", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            assertEquals(listOf("live_event_id", "schema"), keys)
            assertEquals(2L, db.rawQuery("SELECT COUNT(*) FROM unified_measurements", null).use { it.moveToFirst(); it.getLong(0) })
        }
    }

    @Test fun invalidateWithoutStateTableIsHarmless() {
        SQLiteDatabase.create(null).use { db -> UnifiedMeasurements.invalidateHistorical(db) }
    }

    @Test fun exclusiveSectionWaitsForNoOneButBlocksAConcurrentOne() {
        val inside = CountDownLatch(1); val release = CountDownLatch(1); val order = mutableListOf<String>()
        val a = Thread { UnifiedMeasurements.exclusiveOfRefresh { inside.countDown(); release.await(5, TimeUnit.SECONDS); synchronized(order) { order += "a" } } }
        a.start(); inside.await(5, TimeUnit.SECONDS)
        val b = Thread { UnifiedMeasurements.exclusiveOfRefresh { synchronized(order) { order += "b" } } }
        b.start(); Thread.sleep(200)
        synchronized(order) { assertEquals(emptyList<String>(), order) }
        release.countDown(); a.join(5000); b.join(5000)
        assertEquals(listOf("a", "b"), order)
    }
}
