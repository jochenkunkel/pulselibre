package de.pulselibre

import android.content.Context
import java.io.File

/** Read boundary for the settings screen's current FIT raw-field and original-file sizes. */
internal fun interface FitStorageSizesReadPort {
    fun read(): FitStorageSettings.Sizes
}

/**
 * SQLite adapter preserving `FitStorageSettings.sizes`: one application-context helper, `fitRawFieldSize` and
 * `fitOriginalSize` against the configured FIT root.
 */
internal class DatabaseFitStorageSizesReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it.applicationContext) },
    private val fitRoot: (Context) -> File = { FitStorageSettings.fitRoot(it) }
) : FitStorageSizesReadPort {
    override fun read(): FitStorageSettings.Sizes =
        helperFactory(context).use { db ->
            val (rows, bytes) = db.fitRawFieldSize()
            val (files, originalBytes) = db.fitOriginalSize(fitRoot(context))
            FitStorageSettings.Sizes(rows, bytes, files, originalBytes)
        }
}
