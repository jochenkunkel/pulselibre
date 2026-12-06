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

    /** S10 05./06.12.: readers must not fail while another connection holds the write lock. */
    @Test fun readerSkipsRefreshWhileAnotherConnectionWritesAndStillReads() {
        val file = java.io.File.createTempFile("unified-busy", ".db")
        try {
            val writer = SQLiteDatabase.openOrCreateDatabase(file, null)
            writer.enableWriteAheadLogging()
            writer.execSQL("CREATE TABLE t(x INTEGER)"); writer.execSQL("INSERT INTO t VALUES(1)")
            val reader = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
            writer.beginTransactionNonExclusive(); writer.execSQL("INSERT INTO t VALUES(2)")
            try {
                val refreshed = UnifiedMeasurements.bestEffort { reader.execSQL("INSERT INTO t VALUES(3)") }
                assertEquals(false, refreshed)
                assertEquals(1L, reader.rawQuery("SELECT COUNT(*) FROM t", null).use { it.moveToFirst(); it.getLong(0) })
            } finally { writer.endTransaction(); reader.close(); writer.close() }
            org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                UnifiedMeasurements.bestEffort { throw IllegalStateException("corrupt") } }
        } finally { file.delete(); java.io.File(file.path + "-wal").delete(); java.io.File(file.path + "-shm").delete() }
    }

    /** S10 06.12.: the analysis dashboard showed its error card while a history download held the lock. */
    @Test fun retryWhileBusyWaitsForTheLockAndStillFailsOnRealErrors() {
        var calls = 0; val slept = mutableListOf<Long>()
        val value = UnifiedMeasurements.retryWhileBusy(attempts = 5, delayMs = 7, sleep = { slept += it }) {
            if (++calls < 3) throw android.database.sqlite.SQLiteDatabaseLockedException("busy") else 42 }
        assertEquals(42, value); assertEquals(listOf(7L, 7L), slept)
        calls = 0
        org.junit.Assert.assertThrows(android.database.sqlite.SQLiteDatabaseLockedException::class.java) {
            UnifiedMeasurements.retryWhileBusy(attempts = 3, delayMs = 0, sleep = {}) { calls++; throw android.database.sqlite.SQLiteDatabaseLockedException("busy") } }
        assertEquals(3, calls)
        calls = 0
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            UnifiedMeasurements.retryWhileBusy(sleep = {}) { calls++; throw IllegalStateException("corrupt") } }
        assertEquals(1, calls)
    }
}
