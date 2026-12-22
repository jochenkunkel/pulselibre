package de.pulselibre

/**
 * Pure keyset page assembly for canonical historical observations. The storage adapter fetches limit+1 rows in
 * the documented order and passes them here; no Android/storage types cross this boundary.
 */
fun historicalObservationPage(rows: List<HistoricalObservation>, limit: Int): HistoricalObservationPage {
    require(limit > 0) { "limit must be positive" }
    if (rows.size <= limit) return HistoricalObservationPage(rows, null)
    val page = rows.take(limit)
    val last = page.last()
    val cursor = HistoricalObservationQuery.Cursor(
        measuredAtEpochMillis = last.measuredAt.toEpochMilli(),
        deviceId = last.deviceId,
        metric = last.metric,
        sampleId = last.sampleId
    )
    return HistoricalObservationPage(page, cursor)
}
