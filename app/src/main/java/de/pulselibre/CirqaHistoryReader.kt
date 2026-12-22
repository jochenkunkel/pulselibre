package de.pulselibre

import android.content.Context
import android.os.CancellationSignal
import java.time.Instant

/** Read-only history projection. SQL emits bounded time/value histograms instead of materializing raw chart points. */
class CirqaHistoryReader internal constructor(private val readPort: HistoryReadPort) {
    constructor(context: Context) : this(DatabaseHistoryReadPort(context))

    /** [sections]: History layout keys currently shown; hidden charts and a hidden table are not queried. null = all. */
    fun read(
        range: HistoryRange,
        now: Instant = Instant.now(),
        offset: Int = 0,
        sections: Set<String>? = null,
        cancellation: CancellationSignal? = null
    ): HistorySnapshot =
        CirqaSqliteBusyRetry.runPatiently {
            cancellation?.throwIfCanceled()
            readPort.read(HistoryReadRequest(range, now, offset, sections), cancellation)
        }
}
