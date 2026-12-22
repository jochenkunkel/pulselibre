package de.pulselibre

import android.content.Context
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/** Raw SpO₂ readings (phone live and band FIT) of the last completed clock night (22:00–06:00 local); no sleep intervals involved. */
internal class NightOxygenReader(
    private val context: Context,
    private val eventReadPort: NightOxygenEventReadPort = DatabaseNightOxygenEventReadPort(context),
    private val bandProjectionReadPort: BandProjectionReadPort = DatabaseBandProjectionReadPort(context)
) {
    data class Night(val start: Instant, val end: Instant, val samples: List<NocturnalOxygen.Sample>)

    fun lastNightWindow(now: Instant, zone: ZoneId): Pair<Instant, Instant> = window(now, zone)

    fun read(now: Instant, zone: ZoneId): Night {
        val (start, end) = lastNightWindow(now, zone)
        val out = eventReadPort.read(NightOxygenEventReadRequest(start, end)).mapTo(ArrayList()) { row ->
            NocturnalOxygen.Sample(row.receivedAt, row.value.toInt())
        }
        // #1032: the band's own night SpO₂ (FIT, band time) counts too; without it the card showed ~1 % coverage
        // whenever the phone was not recording live overnight. The query port filters source before paging and the
        // shared duplicate rule keeps the same FIT file as the display projection.
        val bandSamples = runCatching { readBandSamples(start, end) }.getOrNull()
        if (bandSamples != null) out.addAll(bandSamples) else {
            // Until the port can pin multi-page reads, fall back to the single projection query when one bounded page
            // is insufficient or the direct read fails. Never truncate this overnight series.
            val fallbackSamples = readBandProjectionOrNull(
                bandProjectionReadPort,
                BandProjectionReadRequest(start.toEpochMilli(), end.toEpochMilli(), setOf("spo2"))
            )?.get("spo2")?.map { (ms, value) ->
                NocturnalOxygen.Sample(Instant.ofEpochMilli(ms), value.toInt())
            }
            if (fallbackSamples != null) out.addAll(fallbackSamples)
        }
        return Night(start, end, out)
    }

    /** Returns null when a single consistent page is insufficient or the query port is unavailable. */
    private fun readBandSamples(start: Instant, end: Instant): List<NocturnalOxygen.Sample>? {
        val repository = HistoricalObservationRepository(context)
        val page = repository.read(HistoricalObservationQuery(
            startInclusive = start,
            endExclusive = end,
            metric = "spo2",
            limit = 5_000,
            source = HistoricalObservationSource.FIT
        ))
        if (page.next != null) return null
        return CrossFileDuplicates.countOnce(page.observations).map { observation ->
            NocturnalOxygen.Sample(observation.measuredAt, observation.value.toInt())
        }
    }

    companion object {
        /** Last completed clock night 22:00–06:00 local time; real elapsed time across daylight-saving changes. */
        fun window(now: Instant, zone: ZoneId): Pair<Instant, Instant> {
            val today = now.atZone(zone).toLocalDate()
            val endDay = if (now.atZone(zone).toLocalTime() >= LocalTime.of(6, 0)) today else today.minusDays(1)
            val end = endDay.atTime(6, 0).atZone(zone).toInstant()
            val start = endDay.minusDays(1).atTime(22, 0).atZone(zone).toInstant()
            return start to end
        }
    }
}
