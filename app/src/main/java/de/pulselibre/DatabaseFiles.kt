package de.pulselibre

import android.content.Context
import java.io.File

internal data class DatabaseFileSizes(val databaseBytes: Long, val walBytes: Long)

/** Storage-layer path/size resolution kept out of UI and administrative callers. */
internal object DatabaseFiles {
    fun sqliteFile(context: Context): File = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)

    fun sizes(context: Context): DatabaseFileSizes {
        val databaseFile = sqliteFile(context)
        return DatabaseFileSizes(
            databaseBytes = databaseFile.length(),
            walBytes = File(databaseFile.path + "-wal").length()
        )
    }
}
