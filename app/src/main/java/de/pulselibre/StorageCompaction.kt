package de.pulselibre

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteTableLockedException

/**
 * VACUUM only succeeds when no other connection reads or writes. A dashboard read or the recorder briefly holding the
 * database must not turn the whole maintenance run into an error (#859, S10 04.12.2026): wait patiently, and when it
 * is still locked leave the compaction pending for the next app entry. Other failures propagate.
 */
internal object StorageCompaction {
    /**
     * A full SQLite VACUUM builds a complete replacement database alongside the current file. On S25, startup
     * maintenance tried this on a large CIRQA store and native SQLite exhausted Scudo while inserting a B-tree page.
     * Compaction is optional, so automatic VACUUM is limited to small database+WAL footprints.
     */
    const val MAX_AUTOMATIC_VACUUM_BYTES = 64L * 1024L * 1024L

    fun mayRunAutomaticVacuum(databaseBytes: Long, walBytes: Long): Boolean =
        databaseBytes >= 0L && walBytes >= 0L &&
            databaseBytes <= MAX_AUTOMATIC_VACUUM_BYTES &&
            walBytes <= MAX_AUTOMATIC_VACUUM_BYTES - databaseBytes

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
