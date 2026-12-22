package de.pulselibre

import android.content.Context

/** Typed read boundary for the stored unknown-FIT-field inventory. */
internal fun interface UnknownFieldsInventoryReadPort {
    fun read(): List<StoredFitUnmappedField>
}

/** SQLite adapter retaining the existing stored inventory query on the application context. */
internal class DatabaseUnknownFieldsInventoryReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : UnknownFieldsInventoryReadPort {
    override fun read(): List<StoredFitUnmappedField> =
        helperFactory(context.applicationContext).use { it.storedFitUnmappedFields() }
}
