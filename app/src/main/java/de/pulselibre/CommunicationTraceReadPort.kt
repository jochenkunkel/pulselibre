package de.pulselibre

import android.content.Context

/** Bounded window and opt-in for archived communication notifications. */
internal data class CommunicationTraceReadRequest(
    val fromMs: Long,
    val toMs: Long,
    val withPayloads: Boolean
)

/** Database-free boundary for the bounded communication trace. */
internal fun interface CommunicationTraceReadPort {
    fun read(request: CommunicationTraceReadRequest): CommunicationTrace.Trace
}

/** Preserves the diagnostics sheet's unreadable-archive result. */
internal fun readCommunicationTraceOrNull(
    port: CommunicationTraceReadPort,
    request: CommunicationTraceReadRequest
): CommunicationTrace.Trace? = try {
    port.read(request)
} catch (_: Exception) { null }

/** SQLite adapter retaining the existing `CommunicationTrace.read` query and limits. */
internal class DatabaseCommunicationTraceReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : CommunicationTraceReadPort {
    override fun read(request: CommunicationTraceReadRequest): CommunicationTrace.Trace = helperFactory(context).use { db ->
        CommunicationTrace.read(db.readableDatabase, request.fromMs, request.toMs, request.withPayloads)
    }
}
