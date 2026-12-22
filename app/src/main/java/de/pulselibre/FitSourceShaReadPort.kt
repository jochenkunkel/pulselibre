package de.pulselibre

import android.content.Context

/** Expected raw FIT source checksums for the originals archive completeness check. */
internal fun interface FitSourceShaReadPort {
    fun read(): Set<String>
}

/** Preserves the export flow's unknown-completeness fallback. */
internal fun readFitSourceShasOrNull(port: FitSourceShaReadPort): Set<String>? = try {
    port.read()
} catch (_: Exception) { null }

/** SQLite adapter retaining `CirqaDatabase.fitSourceSha256s` on one helper. */
internal class DatabaseFitSourceShaReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : FitSourceShaReadPort {
    override fun read(): Set<String> = helperFactory(context).use { it.fitSourceSha256s() }
}
