package de.pulselibre

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteTableLockedException

/**
 * VACUUM only succeeds when no other connection reads or writes. A dashboard read or the recorder briefly holding the
 * database must not turn the whole maintenance run into an error (#859, S10 04.12.2026): wait patiently, and when it
 * is still locked leave the compaction pending for the next app entry. Other failures propagate.
 */
internal object StorageCompaction {
    fun compactOrDefer(
        pause: (Long) -> Unit = { Thread.sleep(it) },
        vacuum: () -> Unit,
    ): Boolean = try {
        CirqaSqliteBusyRetry.runPatiently(pause = pause) { vacuum() }
        true
    } catch (_: SQLiteDatabaseLockedException) {
        false
    } catch (_: SQLiteTableLockedException) {
        false
    }
}
