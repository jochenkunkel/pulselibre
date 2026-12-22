package de.pulselibre

import java.time.Instant

/** Typed read session for one dashboard-day projection; implementations own database lifetime and SQL. */
internal interface DashboardDayReadPort {
    fun <T> read(
        metric: DashboardMeasurement,
        day: DashboardDay,
        now: Instant,
        block: DashboardDayReadSession.() -> T
    ): T
}

/** Bounded operations needed by the day projection, without exposing SQLite handles to domain code. */
internal interface DashboardDayReadSession {
    /** Streams rows in the SQL ordering; implementations must not materialize the full day window. */
    fun forEachEventPayload(consume: (String) -> Unit)

    /** Returns null when raw history is still authoritative; an empty list means compacted but no matching rollups. */
    fun rollupsIfCompacted(): List<ObservationRollups.Rollup>?
}
