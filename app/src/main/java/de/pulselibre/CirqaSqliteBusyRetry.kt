package de.pulselibre

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteTableLockedException

/** Small bounded retry for SQLite BUSY/LOCKED during database open/short archive transactions. */
internal object CirqaSqliteBusyRetry {
    private val delaysMillis = longArrayOf(50, 100, 250, 500)

    fun <T> run(
        pause: (Long) -> Unit = { Thread.sleep(it) },
        retryable: (Exception) -> Boolean = {
            it is SQLiteDatabaseLockedException || it is SQLiteTableLockedException
        },
        operation: () -> T
    ): T = runWithDelays(delaysMillis, pause, retryable, operation)

    /** Background-only retry for derived-table refreshes; never call from a BLE callback. */
    fun <T> runForDatabaseContention(
        pause: (Long) -> Unit = { Thread.sleep(it) },
        retryable: (Exception) -> Boolean = {
            it is SQLiteDatabaseLockedException || it is SQLiteTableLockedException
        },
        operation: () -> T
    ): T = runWithDelays(longArrayOf(250, 500, 1_000, 2_000, 4_000, 8_000, 16_000, 32_000), pause, retryable, operation)

    /**
     * One retry for the sync DB open + idempotent import boundary. A native
     * SQLiteOpenHelper busy wait may already take several seconds.
     */
    fun <T> runOnce(
        pause: (Long) -> Unit = { Thread.sleep(it) },
        retryable: (Exception) -> Boolean = {
            it is SQLiteDatabaseLockedException || it is SQLiteTableLockedException
        },
        operation: () -> T
    ): T = runWithDelays(longArrayOf(250), pause, retryable, operation)

    /**
     * Longer wait for a user-started backup snapshot: the live recorder may hold its write lock for a moment
     * (S10 28.11.2026: "database is locked … PRAGMA journal_mode" aborted the backup). About 8 s in total.
     */
    fun <T> runPatiently(
        pause: (Long) -> Unit = { Thread.sleep(it) },
        retryable: (Exception) -> Boolean = {
            it is SQLiteDatabaseLockedException || it is SQLiteTableLockedException
        },
        operation: () -> T
    ): T = runWithDelays(longArrayOf(250, 500, 1000, 2000, 4000), pause, retryable, operation)

    private fun <T> runWithDelays(
        delays: LongArray,
        pause: (Long) -> Unit,
        retryable: (Exception) -> Boolean,
        operation: () -> T
    ): T {
        var attempt = 0
        while (true) {
            try {
                return operation()
            } catch (failure: Exception) {
                if (!retryable(failure)) throw failure
                if (attempt >= delays.size) throw failure
                val delay = delays[attempt++]
                try {
                    pause(delay)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw interrupted
                }
            }
        }
    }
}
