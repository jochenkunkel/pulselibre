package de.pulselibre

import android.database.sqlite.SQLiteDatabaseLockedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageCompactionTest {
    @Test fun compactsWhenTheLockIsReleasedDuringTheWait() {
        var calls = 0
        val done = StorageCompaction.compactOrDefer(pause = {}) {
            calls++
            if (calls < 3) throw SQLiteDatabaseLockedException("database is locked")
        }
        assertTrue(done)
        assertEquals(3, calls)
    }

    @Test fun defersInsteadOfFailingWhenTheDatabaseStaysLocked() {
        var calls = 0
        val done = StorageCompaction.compactOrDefer(pause = {}) {
            calls++
            throw SQLiteDatabaseLockedException("database is locked")
        }
        assertFalse(done)
        assertEquals(6, calls)
    }

    @Test(expected = IllegalStateException::class)
    fun otherFailuresStillPropagate() {
        StorageCompaction.compactOrDefer(pause = {}) { throw IllegalStateException("disk") }
    }
}
